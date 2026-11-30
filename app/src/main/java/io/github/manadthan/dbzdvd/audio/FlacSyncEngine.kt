package io.github.manadthan.dbzdvd.audio

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import io.github.manadthan.dbzdvd.catalog.EpisodeMapping
import io.github.manadthan.dbzdvd.catalog.ExternalAudioTrack
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.abs

private const val TAG = "DbzDvd/FlacSync"
private const val PLL_TICK_MS = 200L
private const val INITIAL_SEEK_LATENCY_MS = 400L
/** Plancher de l'estimation de latence : un vrai seek SAF+FLAC bufferisé ne descend jamais sous ~50 ms. */
private const val MIN_SEEK_LATENCY_MS = 50L
private const val MAX_SEEK_LATENCY_MS = 3_000L
/** Après un seek, avance max au-delà de laquelle on re-seek (sinon la PLL met trop longtemps à absorber). */
private const val MAX_ALIGN_WAIT_MS = 3_000L
/** Après un seek, retard au-delà duquel on re-seek au lieu de laisser la vitesse absorber. */
private const val HARD_RESEEK_BEHIND_MS = 800L
/** Anti-flush Sonic : délai min entre deux changements de vitesse (hors retour nominal). */
private const val MIN_SPEED_CHANGE_INTERVAL_MS = 3_000L
/**
 * Drift à partir duquel un changement de vitesse est immédiat malgré l'intervalle.
 * Volontairement AU-DESSUS du seuil de HardSeek : une voie urgente provoquait un re-vidage
 * Sonic juste avant le recalage dur (log v0.3.0 : urgent 1,025->1,050 puis gap de lecture
 * ~600 ms puis hardseek -> saccade). Au-delà de 1,5 s, le hardseek arrive de toute façon.
 */
private const val URGENT_SPEED_DRIFT_MS = 1_500L
/** Intervalle min entre deux retours à la vitesse nominale (hystérésis anti-oscillation). */
private const val SETTLE_MIN_INTERVAL_MS = 1_500L
/** Quantum de vitesse : en dessous, aucun changement (chaque set PlaybackParameters re-vide Sonic). */
private const val SPEED_CHANGE_QUANTUM = 0.005f
/**
 * Seuil de latence "réelle" : un seek passé par BUFFERING mais atterri en < 150 ms est un seek
 * dans la zone déjà bufferisée (données prêtes, simple repositionnement) — il ne doit PAS
 * tirer l'EMA de latence vers le bas, sinon le prochain vrai seek SAF serait sous-compensé.
 */
private const val SEEK_REAL_LATENCY_MIN_MS = 150L
/** EMA de la latence de seek, appliquée UNIQUEMENT aux seeks passés par BUFFERING -> READY. */
private const val SEEK_LATENCY_ALPHA = 0.35
/** Laisse l'AudioTrack démarrer avant la première décision PLL. */
private const val POST_START_GRACE_MS = 300L

data class FlacSyncTelemetry(
    val activeTrackId: String? = null,
    val activeTrackLabel: String = "DVD Original (JP)",
    val flacPositionMs: Long = 0L,
    val targetFlacMs: Long = 0L,
    val driftMs: Long = 0L,
    /** Drift lissé (EMA) réellement utilisé pour les décisions PLL. */
    val smoothedDriftMs: Long = 0L,
    /** Ticks consécutifs hors seuil de HardSeek (hystérésis). */
    val outOfBandTicks: Int = 0,
    val playbackSpeed: Float = 1.0f,
    val isReady: Boolean = false,
    val isPlaying: Boolean = false,
    /** Nombre de seeks durs depuis le chargement de la piste (doit rester très bas). */
    val hardSeekCount: Int = 0,
    /** Latence de seek FLAC mesurée (SAF + recherche dans le FLAC, seeks bufferisés uniquement). */
    val seekLatencyMs: Long = INITIAL_SEEK_LATENCY_MS,
    val error: String? = null,
)

/**
 * Moteur audio secondaire (Media3 ExoPlayer) lisant les pistes FLAC externes
 * (Français VF ou Japonais Broadcast TV) en asservissement PLL sur l'horloge vidéo libVLC.
 *
 * Règle d'or : seule la boucle PLL ([tickPll]) décide des seeks/pauses/vitesses. Les seeks
 * se font EN LECTURE : ExoPlayer passe alors BUFFERING -> READY quand les données SAF sont
 * prêtes, ce qui rend la latence réellement mesurable (en pause, l'état resterait READY et
 * la position sauterait aussitôt à la cible, rendant la latence non mesurable).
 *
 * V2 (stabilité audio) — la continuité prime sur la précision instantanée (±100-150 ms de
 * dérive acceptables, jamais de coupure) :
 *  - décisions sur drift lissé + confirmation multi-ticks + cooldown post-correction (dans
 *    [SyncPolicy]) : plus de boucle « seek -> correction -> seek » ;
 *  - vitesse : quantum 0,5 %, changement toutes les 3 s minimum, retour à la vitesse nominale
 *    uniquement sur drift lissé rentré (moitié de zone morte) et après 1,5 s min, aucune voie
 *    urgente sous 1,5 s de drift (un changement urgent re-vidait Sonic et provoquait le gap
 *    suivi du hardseek) -> le pipeline Sonic n'est quasiment plus re-vidé ;
 *  - compensation de latence buffer-aware : un seek dans la zone déjà bufferisée est
 *    instantané (compensation 0), un seek hors buffer est compensé de la latence estimée ;
 *    seuls les seeks BUFFERING -> READY mettent à jour l'estimation (EMA), donc elle ne
 *    s'effondre plus vers 0 et ne sous-compense plus les vrais seeks SAF ;
 *  - sync.log enrichi : drift brut/lissé, ticks hors seuil, motif du HardSeek, état
 *    ExoPlayer, BUFFERING/READY, changements de vitesse avec raison, durée de seek mesurée.
 *
 * Toutes les méthodes doivent être appelées sur le thread principal (Main Looper),
 * qui est aussi le thread de livraison des événements libVLC et ExoPlayer.
 */
class FlacSyncEngine(context: Context) {

    private val appContext = context.applicationContext
    private var lastDiagWallMs = 0L

    private val exoPlayer: ExoPlayer = ExoPlayer.Builder(context.applicationContext).build()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val syncPolicy = SyncPolicy()

    private val _telemetry = MutableStateFlow(FlacSyncTelemetry())
    val telemetry: StateFlow<FlacSyncTelemetry> = _telemetry.asStateFlow()

    private var currentEpisode: EpisodeMapping? = null
    private var currentTrack: ExternalAudioTrack? = null
    private var currentUri: Uri? = null
    private var userOffsetMs: Long = 0L
    private var videoPlaying: Boolean = false
    private var inMenu: Boolean = true
    private var released: Boolean = false

    /** Seek en cours : instant d'émission (pour mesurer la latence réelle). La cible et le suivi
     *  (position à l'émission, BUFFERING) sont tenus par [SyncPolicy.beginSeek]. */
    private var pendingSeekWallMs: Long? = null
    /** Latence de seek estimée (EMA sur seeks BUFFERING -> READY uniquement). */
    private var seekLatencyEstMs: Long = INITIAL_SEEK_LATENCY_MS
    /** Attente volontaire (FLAC en avance) : pas d'évaluation PLL avant cet instant. */
    private var holdUntilWallMs: Long = 0L
    private var hardSeekCount: Int = 0
    private var lastSpeedChangeWallMs: Long = 0L

    private val pllLoop = object : Runnable {
        override fun run() {
            if (released) return
            tickPll()
            mainHandler.postDelayed(this, PLL_TICK_MS)
        }
    }

    private val resumeAfterHold = Runnable {
        holdUntilWallMs = 0L
        if (shouldPlayFlac() && exoPlayer.playbackState == Player.STATE_READY) {
            exoPlayer.play()
        }
    }

    init {
        exoPlayer.playWhenReady = false
        exoPlayer.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                val ready = playbackState == Player.STATE_READY
                // Tout état non-READY pendant un seek suivi = passage par BUFFERING (vraie latence).
                if (!ready) syncPolicy.noteSeekBuffering()
                _telemetry.update { it.copy(isReady = ready, seekLatencyMs = seekLatencyEstMs) }
                // PAS de seek ici (c'était la cause de la boucle) : on laisse la PLL décider.
                if (ready) tickPll()
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "Erreur lecteur FLAC : ${error.message}", error)
                pendingSeekWallMs = null
                syncPolicy.clearSeekTracking()
                _telemetry.update { it.copy(error = "Erreur FLAC : ${error.errorCodeName}") }
            }
        })
        mainHandler.postDelayed(pllLoop, PLL_TICK_MS)
    }

    /**
     * Charge une piste FLAC externe (VF ou JP Broadcast TV) pour l'épisode courant.
     */
    fun loadExternalTrack(
        episode: EpisodeMapping,
        track: ExternalAudioTrack,
        uri: Uri,
        userOffsetAdjustmentMs: Long,
    ) {
        if (released) return
        val sameSource = currentUri == uri && currentTrack?.id == track.id && currentEpisode?.episode == episode.episode
        currentEpisode = episode
        currentTrack = track
        userOffsetMs = userOffsetAdjustmentMs

        if (!sameSource) {
            currentUri = uri
            cancelHold()
            hardSeekCount = 0
            pendingSeekWallMs = null
            syncPolicy.clearSeekTracking()
            val now = SystemClock.elapsedRealtime()
            // Position de départ déjà compensée de la latence d'ouverture : évite un 2e seek.
            val target0 = syncPolicy.computeTargetFlacMs(
                syncPolicy.estimateVideoMs(now), episode, track, userOffsetMs,
            )
            val startMs = (target0 + effectiveSeekLatencyFor(target0) + 150L).coerceAtLeast(0L)
            Log.i(TAG, "Chargement piste FLAC [${track.id}] @${startMs}ms : $uri")
            exoPlayer.playWhenReady = false
            exoPlayer.stop()
            exoPlayer.setMediaItem(MediaItem.fromUri(uri), startMs)
            exoPlayer.playbackParameters = PlaybackParameters(track.rateFactor.toFloat(), 1.0f)
            lastSpeedChangeWallMs = now
            pendingSeekWallMs = now
            syncPolicy.beginSeek(startMs, 0L, 0L, now)
            exoPlayer.prepare()
        }

        _telemetry.update {
            it.copy(
                activeTrackId = track.id,
                activeTrackLabel = track.label,
                hardSeekCount = hardSeekCount,
                error = null,
            )
        }
        tickPll()
    }

    /**
     * Repasse sur la piste audio native du DVD (met en pause le FLAC).
     */
    fun useDvdOriginal() {
        if (released) return
        currentTrack = null
        currentUri = null
        cancelHold()
        pendingSeekWallMs = null
        syncPolicy.clearSeekTracking()
        exoPlayer.pause()
        _telemetry.update {
            it.copy(
                activeTrackId = null,
                activeTrackLabel = "DVD Original (JP)",
                isPlaying = false,
                driftMs = 0L,
                error = null,
            )
        }
    }

    fun setUserOffsetAdjustmentMs(offsetMs: Long) {
        userOffsetMs = offsetMs
        tickPll()
    }

    fun onMenuStateChanged(inDvdMenu: Boolean) {
        inMenu = inDvdMenu
        syncPolicy.setVideoRunning(!inDvdMenu, SystemClock.elapsedRealtime())
        if (inMenu) {
            cancelHold()
            pendingSeekWallMs = null
            exoPlayer.pause()
            syncPolicy.reset()
            _telemetry.update { it.copy(isPlaying = false, driftMs = 0L) }
        } else {
            tickPll()
        }
    }

    fun onVideoPlayStateChanged(playing: Boolean) {
        if (videoPlaying == playing) return
        videoPlaying = playing
        // Fige l'horloge vidéo pendant une pause / un buffering DVD : l'interpolation
        // wall-clock ne doit pas continuer à avancer pendant que la vidéo est arrêtée.
        syncPolicy.setVideoRunning(playing, SystemClock.elapsedRealtime())
        if (!playing) {
            cancelHold()
            if (exoPlayer.isPlaying) exoPlayer.pause()
            _telemetry.update { it.copy(isPlaying = false) }
        } else {
            tickPll()
        }
    }

    fun onVideoTimeChanged(vlcTimeMs: Long) {
        if (released || inMenu) return
        syncPolicy.onVlcTimeChanged(vlcTimeMs, SystemClock.elapsedRealtime())
    }

    fun onVideoSeeked(targetVideoMs: Long) {
        if (released || inMenu) return
        syncPolicy.reset()
        syncPolicy.onVlcTimeChanged(targetVideoMs, SystemClock.elapsedRealtime())
        cancelHold()
        pendingSeekWallMs = null
        syncPolicy.clearSeekTracking()
        tickPll()
    }

    private fun shouldPlayFlac(): Boolean =
        !released && !inMenu && videoPlaying && currentTrack != null && currentEpisode != null && currentUri != null

    private fun cancelHold() {
        holdUntilWallMs = 0L
        mainHandler.removeCallbacks(resumeAfterHold)
    }

    /** Journal de synchro lisible sans adb : Android/data/<pkg>/files/sync.log (tronqué à 512 Ko). */
    private fun diag(msg: String) {
        Log.d(TAG, msg)
        try {
            val f = java.io.File(appContext.getExternalFilesDir(null), "sync.log")
            if (f.length() > 512 * 1024) f.writeText("")
            f.appendText("${SystemClock.elapsedRealtime()} $msg\n")
        } catch (_: Exception) {
        }
    }

    /**
     * Latence à compenser pour un seek vers [targetMs] : 0 si la cible est dans la zone déjà
     * bufferisée (seek instantané, la position saute immédiatement), sinon l'estimation courante.
     */
    private fun effectiveSeekLatencyFor(targetMs: Long): Long {
        val buffered = exoPlayer.bufferedPosition
        return if (buffered != C.TIME_UNSET && targetMs <= buffered) 0L else seekLatencyEstMs
    }

    /** Cible de seek compensée de la latence (buffer-aware) + marge. */
    private fun compensatedSeekTarget(targetMs: Long): Long =
        (targetMs + effectiveSeekLatencyFor(targetMs) + 150L).coerceAtLeast(0L)

    private fun seekPlaying(targetMs: Long, rawDriftMs: Long) {
        // PAS de pause() avant le seek : en pause, ExoPlayer reste READY et la position saute
        // « optimistiquement » à la cible -> la « latence » mesurée ne serait que le délai du
        // tick (<= 200 ms). En lecture, le seek passe BUFFERING -> READY.
        val now = SystemClock.elapsedRealtime()
        pendingSeekWallMs = now
        hardSeekCount++
        // Suivi de génération : la PLL ne devra pas réagir à ce seek (reset EMA + cooldown au land).
        syncPolicy.beginSeek(targetMs, exoPlayer.currentPosition, rawDriftMs, now)
        exoPlayer.seekTo(targetMs)
    }

    /**
     * Applique [desired] si pertinent : quantum min, délai min entre deux changements (sauf
     * urgence ou retour à la vitesse nominale quand le drift est bien rentré dans la zone
     * morte) -> évite les oscillations 1.015 -> 1.0 -> 0.985 et les re-vidages Sonic.
     * Retourne true si la vitesse a changé.
     */
    private fun applySpeedIfNeeded(desired: Float, rawDriftMs: Long, now: Long, nominal: Float, reason: String): Boolean {
        val current = exoPlayer.playbackParameters.speed
        if (abs(desired - current) < SPEED_CHANGE_QUANTUM - 1e-6f) return false
        val holdElapsed = now - lastSpeedChangeWallMs >= MIN_SPEED_CHANGE_INTERVAL_MS
        val urgent = abs(rawDriftMs) >= URGENT_SPEED_DRIFT_MS
        // Hystérésis autour de la vitesse nominale : on n'y revient que si le drift LISSÉ est
        // bien rentré (moitié de zone morte) et après un intervalle min — décider sur le drift
        // brut (jitter ±150-500 ms) provoquait un retour au nominal toutes les ~1,5 s, soit un
        // re-vidage Sonic à chaque fois.
        val smooth = syncPolicy.diagnostics(now).smoothedDriftMs
        val settleToNominal = abs(desired - nominal) < 1e-6f &&
            abs(smooth) <= syncPolicy.deadbandMs / 2 &&
            now - lastSpeedChangeWallMs >= SETTLE_MIN_INTERVAL_MS
        if (!holdElapsed && !urgent && !settleToNominal) return false
        val why = when {
            urgent -> "urgent"
            settleToNominal -> "settle-nominal"
            else -> reason
        }
        exoPlayer.playbackParameters = PlaybackParameters(desired, 1.0f)
        lastSpeedChangeWallMs = now
        diag("EVENT speed ${"%.3f".format(current)} -> ${"%.3f".format(desired)} rawDrift=${rawDriftMs}ms smooth=${smooth}ms reason=$why")
        return true
    }

    private fun tickPll() {
        if (released) return
        if (!shouldPlayFlac()) {
            if (exoPlayer.isPlaying) exoPlayer.pause()
            _telemetry.update { it.copy(isPlaying = false) }
            return
        }
        val now = SystemClock.elapsedRealtime()
        // Seek/chargement en cours, ou attente volontaire : ne rien décider.
        if (exoPlayer.playbackState != Player.STATE_READY) return
        if (now < holdUntilWallMs) return

        val ep = currentEpisode ?: return
        val tr = currentTrack ?: return

        // Seek/chargement terminé (READY = données prêtes, position réelle) :
        // on aligne AVANT de démarrer, en une seule fois. Avant, le FLAC repartait
        // immédiatement en avance puis la PLL le remettait en pause -> double coupure.
        pendingSeekWallMs?.let { issued ->
            // On ne consomme le seek que quand la position FLAC a réellement atteint la cible
            // (ou en timeout). Le suivi de génération empêche un état READY obsolète de valider
            // prématurément le seek (position restée sur l'ancienne valeur).
            val landed = syncPolicy.hasSeekLanded(exoPlayer.currentPosition)
            if (!landed && now - issued < MAX_SEEK_LATENCY_MS) return
            val measured = now - issued
            val wentBuffering = syncPolicy.seekWentThroughBuffering()
            pendingSeekWallMs = null
            // Cooldown post-seek : aucune correction dure pendant la stabilisation.
            syncPolicy.onSeekLanded(now)
            syncPolicy.clearSeekTracking()
            if (landed && wentBuffering && measured >= SEEK_REAL_LATENCY_MIN_MS) {
                // Seek réellement lent (BUFFERING long -> vrai délai SAF+FLAC) : seule cette
                // mesure alimente l'EMA. Un seek passé par BUFFERING mais atterri en < 150 ms
                // est un repositionnement dans la zone bufferisée : il ne doit pas faire
                // s'effondrer l'estimation (sinon sous-compensation des vrais seeks SAF).
                seekLatencyEstMs = syncPolicy.updateSeekLatencyEstimate(
                    seekLatencyEstMs, measured, MIN_SEEK_LATENCY_MS, MAX_SEEK_LATENCY_MS, SEEK_LATENCY_ALPHA,
                )
            }
            val target = syncPolicy.computeTargetFlacMs(syncPolicy.estimateVideoMs(now), ep, tr, userOffsetMs)
            val aheadMs = exoPlayer.currentPosition - target
            diag("EVENT seek-landed measured=${measured}ms buffered=$wentBuffering landed=$landed ahead=${aheadMs}ms lat=${seekLatencyEstMs}ms state=${exoPlayer.playbackState}")
            when {
                aheadMs > MAX_ALIGN_WAIT_MS || -aheadMs >= HARD_RESEEK_BEHIND_MS ->
                    // Re-seek rare (atterrissage très décalé), lui-même suivi et soumis au cooldown.
                    seekPlaying(compensatedSeekTarget(target), -aheadMs)
                else -> {
                    // Aligné, légèrement en avance ou en retard : on démarre et on laisse la PLL
                    // absorber le reliquat en vitesse (NudgeSpeed) — aucune pause audible.
                    exoPlayer.play()
                    holdUntilWallMs = now + POST_START_GRACE_MS
                }
            }
            return
        }

        val flacPos = exoPlayer.currentPosition
        val action = syncPolicy.evaluate(
            wallClockMs = now,
            flacPositionMs = flacPos,
            episode = ep,
            track = tr,
            userOffsetAdjustmentMs = userOffsetMs,
        )
        val targetMs = syncPolicy.computeTargetFlacMs(syncPolicy.estimateVideoMs(now), ep, tr, userOffsetMs)
        val driftMs = targetMs - flacPos
        val nominal = tr.rateFactor.toFloat()
        var appliedSpeed = exoPlayer.playbackParameters.speed
        val d = syncPolicy.diagnostics(now)

        when (action) {
            is SyncAction.HoldNominal, is SyncAction.NudgeSpeed -> {
                val desired = if (action is SyncAction.NudgeSpeed) action.speed else (action as SyncAction.HoldNominal).speed
                // Correction douce par vitesse (priorité 1) : changements quantifiés et espacés.
                if (applySpeedIfNeeded(desired, driftMs, now, nominal, "pll")) appliedSpeed = desired
                if (!exoPlayer.isPlaying) exoPlayer.play()
            }
            is SyncAction.HardSeek -> {
                diag("EVENT hardseek reason=${action.reason} raw=${action.driftMs}ms smooth=${action.smoothedDriftMs}ms oob=${action.confirmedTicks} state=${exoPlayer.playbackState} playing=${exoPlayer.isPlaying}")
                // Retour à la vitesse nominale avant une correction dure.
                if (abs(exoPlayer.playbackParameters.speed - nominal) >= 1e-6f) {
                    exoPlayer.playbackParameters = PlaybackParameters(nominal, 1.0f)
                    lastSpeedChangeWallMs = now
                    appliedSpeed = nominal
                }
                // Drift confirmé (lissé) pour le choix wait/seek ; latence buffer-aware pour le seek.
                val estForSeek = effectiveSeekLatencyFor(targetMs)
                when (val c = syncPolicy.planHardCorrection(targetMs, action.smoothedDriftMs, estForSeek)) {
                    is HardCorrection.Wait -> {
                        diag("EVENT wait ${c.durationMs}ms (FLAC en avance, smooth=${action.smoothedDriftMs}ms raw=${action.driftMs}ms) state=${exoPlayer.playbackState}")
                        exoPlayer.pause()
                        holdUntilWallMs = now + c.durationMs
                        mainHandler.removeCallbacks(resumeAfterHold)
                        mainHandler.postDelayed(resumeAfterHold, c.durationMs)
                        // Cooldown = wait + stabilisation : aucune nouvelle correction dure entre-temps.
                        syncPolicy.noteWaitIssued(c.durationMs, action.driftMs, now)
                    }
                    is HardCorrection.Seek -> {
                        diag("EVENT seek drift=${action.driftMs}ms smooth=${action.smoothedDriftMs}ms -> seekTo(${c.seekToMs}ms) lat=${estForSeek}ms reason=${action.reason}")
                        seekPlaying(c.seekToMs, action.driftMs)
                    }
                }
            }
        }

        if (now - lastDiagWallMs >= 1_000L) {
            lastDiagWallMs = now
            diag("TICK raw=${driftMs}ms smooth=${d.smoothedDriftMs}ms oob=${d.outOfBandTicks} flac=${flacPos} target=${targetMs} speed=${"%.3f".format(exoPlayer.playbackParameters.speed)} act=${action::class.simpleName} state=${exoPlayer.playbackState} playing=${exoPlayer.isPlaying} hardSeeks=${hardSeekCount} lat=${seekLatencyEstMs} cd=${d.cooldownRemainingMs}ms")
        }

        _telemetry.update {
            it.copy(
                flacPositionMs = flacPos,
                targetFlacMs = targetMs,
                driftMs = driftMs,
                smoothedDriftMs = d.smoothedDriftMs,
                outOfBandTicks = d.outOfBandTicks,
                playbackSpeed = appliedSpeed,
                isPlaying = exoPlayer.isPlaying,
                hardSeekCount = hardSeekCount,
                seekLatencyMs = seekLatencyEstMs,
            )
        }
    }

    fun release() {
        if (released) return
        released = true
        mainHandler.removeCallbacks(pllLoop)
        mainHandler.removeCallbacks(resumeAfterHold)
        exoPlayer.release()
    }
}
