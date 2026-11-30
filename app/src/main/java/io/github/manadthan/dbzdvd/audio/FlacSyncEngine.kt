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
import androidx.media3.exoplayer.analytics.AnalyticsListener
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
/**
 * Anti-flush Sonic (V2.1) : délai min entre deux changements de vitesse (hors retour nominal).
 * 5 s au lieu de 3 s (log V2 : 143 changements en ~7 min, soit un toutes les ~3 s) — chaque
 * set PlaybackParameters re-vide le pipeline Sonic. Capacité de compensation vérifiée :
 * la correction est plafonnée à ±3 % (SyncPolicy.maxNudgeRatio), donc 3 % x 5 s = 150 ms de
 * rattrapage par intervalle, ce qui couvre la dérive max que la vitesse peut induire
 * (3 % = 30 ms/s x 5 s = 150 ms) ; au-delà, la dérive est réelle et passe par le HardSeek
 * confirmé (500 ms x 3 ticks), pas par la vitesse.
 */
private const val MIN_SPEED_CHANGE_INTERVAL_MS = 5_000L
/**
 * Intervalle min entre deux retours à la vitesse nominale (hystérésis anti-oscillation autour
 * de 1.000, V2.1 : 3 s aligné sur l'intervalle min général ; le retour n'a lieu que si le drift
 * LISSÉ est rentré dans la moitié de la zone morte).
 */
private const val SETTLE_MIN_INTERVAL_MS = 3_000L
/**
 * V2.1 — détection des blocages audio (instrumentation seule, aucun HardSeek automatique) :
 * un tick est classé STALLED si le lecteur est READY + PLAYING, que >= STALL_WALL_MIN_MS se
 * sont écoulées et que currentPosition a progressé de moins du quart du temps écoulé.
 */
private const val STALL_WALL_MIN_MS = 150L
/** Un underrun récent (<= cette durée) classe le tick UNDERRUN. */
private const val UNDERRUN_RECENT_MS = 1_000L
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
 * V2.1 (réduction des saccades restantes, synchro V2 préservée) :
 *  - vitesse : intervalle min 5 s entre deux changements (capacité de compensation vérifiée :
 *    ±3 % x 5 s = 150 ms >= dérive max induite par la vitesse 30 ms/s x 5 s), retour au nominal
 *    après 3 s min, AUCUNE voie urgente sur le drift brut (une mesure isolée ne change plus
 *    jamais la vitesse — les grosses dérives passent par le HardSeek confirmé) ; côté
 *    [SyncPolicy] : hystérésis de zone 50 ms, confirmation 2 ticks hors zone morte, plage de
 *    correction limitée à ±3 % ;
 *  - protection du PLL contre les mesures aberrantes (log ligne 150 : rawDrift=108493 ms ->
 *    lissé 32497 ms) : un saut de drift brut > 2 s vs le lissé n'est pas injecté dans l'EMA ;
 *    seules les vraies discontinuités (seek utilisateur, onPositionDiscontinuity ExoPlayer)
 *    réamorcent le filtre ; un saut persistant 10 ticks (2 s) est traité comme réel ;
 *  - HardSeek : le drift brut doit corroborer le lissé au tick de décision (>= 250 ms) ;
 *  - instrumentation des blocages audio (SANS déclencher de HardSeek automatique) :
 *    delta de currentPosition / delta wall entre deux ticks, classification du tick
 *    (NORMAL/HELD/BUFFERING/UNDERRUN/STALLED), AnalyticsListener.onAudioUnderrun,
 *    transitions BUFFERING/READY, onPositionDiscontinuity -> sync.log (EVENT stall/underrun/
 *    state/discontinuity, et fd=/wd=/cls=/sinceSpd=/und=/rej= dans chaque TICK).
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

    /** V2.1 — instrumentation de la progression réelle du renderer audio entre deux ticks. */
    private var lastTickWallMs = 0L
    private var lastTickFlacPosMs = 0L
    private var lastWallDeltaMs = 0L
    private var lastFlacDeltaMs = 0L
    private var lastProgressionClass = ProgressionClass.NORMAL
    private var underrunCount = 0
    private var lastUnderrunWallMs = 0L

    /**
     * V2.1 — classification d'un tick de la PLL selon la progression réelle de
     * ExoPlayer.currentPosition (distingue dérive de synchro, blocage renderer, underrun,
     * pause/attente volontaire). Purement diagnostique : aucun HardSeek automatique.
     */
    private enum class ProgressionClass { NORMAL, HELD, BUFFERING, UNDERRUN, STALLED }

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
                diag("EVENT state=$playbackState pos=${exoPlayer.currentPosition}ms playing=${exoPlayer.isPlaying}")
                // Tout état non-READY pendant un seek suivi = passage par BUFFERING (vraie latence).
                if (!ready) syncPolicy.noteSeekBuffering()
                _telemetry.update { it.copy(isReady = ready, seekLatencyMs = seekLatencyEstMs) }
                // PAS de seek ici (c'était la cause de la boucle) : on laisse la PLL décider.
                if (ready) tickPll()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                // Discontinuité RÉELLE de la timeline FLAC (seek, transition, repositionnement
                // du renderer) : la PLL réamorce proprement son filtre au prochain tick
                // (aucun rejet d'outlier sur ce saut).
                syncPolicy.noteTimelineDiscontinuity("exo-reason=$reason")
                diag("EVENT discontinuity reason=$reason ${oldPosition.positionMs}ms -> ${newPosition.positionMs}ms state=${exoPlayer.playbackState}")
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "Erreur lecteur FLAC : ${error.message}", error)
                pendingSeekWallMs = null
                syncPolicy.clearSeekTracking()
                _telemetry.update { it.copy(error = "Erreur FLAC : ${error.errorCodeName}") }
            }
        })
        exoPlayer.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioUnderrun(
                eventTime: AnalyticsListener.EventTime,
                bufferSize: Int,
                bufferSizeMs: Long,
                elapsedSinceLastFeedMs: Long,
            ) {
                underrunCount++
                lastUnderrunWallMs = SystemClock.elapsedRealtime()
                diag("EVENT underrun #$underrunCount pos=${exoPlayer.currentPosition}ms state=${exoPlayer.playbackState} bufferSizeMs=$bufferSizeMs elapsedSinceLastFeedMs=$elapsedSinceLastFeedMs")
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
     * Applique [desired] si pertinent : quantum min, délai min entre deux changements (V2.1 :
     * 5 s, AUCUNE voie urgente — une mesure isolée de drift brut ne change plus jamais la
     * vitesse ; les grosses dérives soutenues passent par le HardSeek confirmé), ou retour à
     * la vitesse nominale quand le drift LISSÉ est bien rentré dans la moitié de la zone morte
     * après SETTLE_MIN_INTERVAL_MS -> évite les oscillations 1.015 -> 1.0 -> 0.985 et les
     * re-vidages Sonic. Retourne true si la vitesse a changé.
     */
    private fun applySpeedIfNeeded(desired: Float, rawDriftMs: Long, now: Long, nominal: Float, reason: String): Boolean {
        val current = exoPlayer.playbackParameters.speed
        if (abs(desired - current) < SPEED_CHANGE_QUANTUM - 1e-6f) return false
        val sinceLastMs = now - lastSpeedChangeWallMs
        val holdElapsed = sinceLastMs >= MIN_SPEED_CHANGE_INTERVAL_MS
        // Hystérésis autour de la vitesse nominale : on n'y revient que si le drift LISSÉ est
        // bien rentré (moitié de zone morte) et après un intervalle min — décider sur le drift
        // brut (jitter ±150-500 ms) provoquait un retour au nominal toutes les ~1,5 s, soit un
        // re-vidage Sonic à chaque fois.
        val smooth = syncPolicy.diagnostics(now).smoothedDriftMs
        val settleToNominal = abs(desired - nominal) < 1e-6f &&
            abs(smooth) <= syncPolicy.deadbandMs / 2 &&
            sinceLastMs >= SETTLE_MIN_INTERVAL_MS
        if (!holdElapsed && !settleToNominal) return false
        val why = if (settleToNominal) "settle-nominal" else reason
        exoPlayer.playbackParameters = PlaybackParameters(desired, 1.0f)
        lastSpeedChangeWallMs = now
        diag("EVENT speed ${"%.3f".format(current)} -> ${"%.3f".format(desired)} rawDrift=${rawDriftMs}ms smooth=${smooth}ms reason=$why since=${sinceLastMs}ms")
        return true
    }

    /**
     * V2.1 — tick PLL avec instrumentation de la progression réelle du renderer audio :
     * delta de currentPosition et delta wall depuis le tick précédent, puis classification
     * (dérive normale / attente volontaire / BUFFERING / underrun / blocage renderer).
     */
    private fun tickPll() {
        if (released) return
        val now = SystemClock.elapsedRealtime()
        val wallDeltaMs = if (lastTickWallMs > 0L) (now - lastTickWallMs).coerceAtLeast(0L) else 0L
        val flacPosNow = exoPlayer.currentPosition
        val flacDeltaMs = if (lastTickWallMs > 0L) flacPosNow - lastTickFlacPosMs else 0L
        lastTickWallMs = now
        lastTickFlacPosMs = flacPosNow
        lastWallDeltaMs = wallDeltaMs
        lastFlacDeltaMs = flacDeltaMs
        val cls = classifyProgression(wallDeltaMs, flacDeltaMs, now)
        // Instrumentation SEULEMENT : une progression anormale n'entraîne AUCUN HardSeek
        // automatique tant que la cause n'est pas identifiée (le HardSeek reste régi par la
        // PLL : drift lissé confirmé + corroboration brute + cooldown post-correction).
        if (cls == ProgressionClass.STALLED && lastProgressionClass != ProgressionClass.STALLED) {
            diag("EVENT stall flacDelta=${flacDeltaMs}ms wallDelta=${wallDeltaMs}ms pos=${flacPosNow}ms state=${exoPlayer.playbackState} playing=${exoPlayer.isPlaying} cause=unknown (no auto hardseek)")
        }
        if (cls == ProgressionClass.UNDERRUN && lastProgressionClass != ProgressionClass.UNDERRUN) {
            diag("EVENT underrun-recent und=$underrunCount flacDelta=${flacDeltaMs}ms wallDelta=${wallDeltaMs}ms pos=${flacPosNow}ms")
        }
        lastProgressionClass = cls
        tickPllInternal(now)
    }

    /**
     * V2.1 — distingue une dérive de synchro normale d'un blocage du renderer audio, d'un
     * underrun, ou d'une pause/attente volontaire du moteur (wait) ou de la vidéo.
     */
    private fun classifyProgression(wallDeltaMs: Long, flacDeltaMs: Long, now: Long): ProgressionClass {
        if (exoPlayer.playbackState != Player.STATE_READY) return ProgressionClass.BUFFERING
        if (now < holdUntilWallMs || !exoPlayer.isPlaying) return ProgressionClass.HELD
        if (now - lastUnderrunWallMs <= UNDERRUN_RECENT_MS) return ProgressionClass.UNDERRUN
        // Progression anormalement faible ou nulle alors que READY + PLAYING.
        if (wallDeltaMs >= STALL_WALL_MIN_MS && flacDeltaMs < wallDeltaMs / 4) return ProgressionClass.STALLED
        return ProgressionClass.NORMAL
    }

    private fun tickPllInternal(now: Long) {
        if (!shouldPlayFlac()) {
            if (exoPlayer.isPlaying) exoPlayer.pause()
            _telemetry.update { it.copy(isPlaying = false) }
            return
        }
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
                diag("EVENT hardseek reason=${action.reason} raw=${action.driftMs}ms smooth=${action.smoothedDriftMs}ms oob=${action.confirmedTicks} state=${exoPlayer.playbackState} playing=${exoPlayer.isPlaying} cls=$lastProgressionClass fd=${lastFlacDeltaMs}ms wd=${lastWallDeltaMs}ms rej=${d.rejectedOutliers} disc=${d.lastDiscontinuityReason}")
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
            diag("TICK raw=${driftMs}ms smooth=${d.smoothedDriftMs}ms oob=${d.outOfBandTicks} flac=${flacPos} target=${targetMs} speed=${"%.3f".format(exoPlayer.playbackParameters.speed)} act=${action::class.simpleName} state=${exoPlayer.playbackState} playing=${exoPlayer.isPlaying} hardSeeks=${hardSeekCount} lat=${seekLatencyEstMs} cd=${d.cooldownRemainingMs}ms fd=${lastFlacDeltaMs}ms wd=${lastWallDeltaMs}ms cls=$lastProgressionClass nudge=${d.nudgeTicks} sinceSpd=${now - lastSpeedChangeWallMs}ms und=$underrunCount rej=${d.rejectedOutliers}")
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
