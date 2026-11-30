package io.github.manadthan.dbzdvd.audio

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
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
/** Un seek dans la zone déjà bufferisée est instantané : la latence réelle peut tendre vers 0. */
private const val MIN_SEEK_LATENCY_MS = 0L
private const val MAX_SEEK_LATENCY_MS = 3_000L
/** Après un seek, avance max au-delà de laquelle on re-seek (sinon la PLL met trop longtemps à absorber). */
private const val MAX_ALIGN_WAIT_MS = 3_000L
/** Après un seek, retard au-delà duquel on re-seek au lieu de laisser la vitesse absorber. */
private const val HARD_RESEEK_BEHIND_MS = 800L
/** Anti-flush Sonic : délai min entre deux changements de vitesse (sauf dérive forte). */
private const val MIN_SPEED_CHANGE_INTERVAL_MS = 800L
/** Dérive à partir de laquelle on change de vitesse immédiatement malgré l'intervalle. */
private const val URGENT_SPEED_DRIFT_MS = 400L
/** Laisse l'AudioTrack démarrer avant la première décision PLL. */
private const val POST_START_GRACE_MS = 300L

data class FlacSyncTelemetry(
    val activeTrackId: String? = null,
    val activeTrackLabel: String = "DVD Original (JP)",
    val flacPositionMs: Long = 0L,
    val targetFlacMs: Long = 0L,
    val driftMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val isReady: Boolean = false,
    val isPlaying: Boolean = false,
    /** Nombre de seeks durs depuis le chargement de la piste (doit rester très bas). */
    val hardSeekCount: Int = 0,
    /** Latence de seek FLAC mesurée (SAF + recherche dans le FLAC). */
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
 * la position sauterait aussitôt à la cible, rendant la latence non mesurable). Le seek est
 * compensé de la latence mesurée, puis une courte pause absorbe le reliquat -> plus de
 * boucle « seek -> BUFFERING -> READY -> seek ».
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

    /** Seek en cours : instant d'émission (pour mesurer la latence réelle). */
    private var pendingSeekWallMs: Long? = null
    /** Cible du seek en cours : permet de détecter que le seek est réellement arrivé. */
    private var pendingSeekTargetMs: Long = 0L
    /** Vrai si le seek en cours est passé par BUFFERING (données non bufferisées -> vraie latence). */
    private var seekWentThroughBuffering: Boolean = false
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
                if (!ready && pendingSeekWallMs != null) seekWentThroughBuffering = true
                _telemetry.update { it.copy(isReady = ready, seekLatencyMs = seekLatencyEstMs) }
                // PAS de seek ici (c'était la cause de la boucle) : on laisse la PLL décider.
                if (ready) tickPll()
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "Erreur lecteur FLAC : ${error.message}", error)
                pendingSeekWallMs = null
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
            // Position de départ déjà compensée de la latence d'ouverture : évite un 2e seek.
            val startMs = syncPolicy.computeTargetFlacMs(
                syncPolicy.estimateVideoMs(SystemClock.elapsedRealtime()), episode, track, userOffsetMs,
            ) + seekLatencyEstMs + 150L
            Log.i(TAG, "Chargement piste FLAC [${track.id}] @${startMs}ms : $uri")
            exoPlayer.playWhenReady = false
            exoPlayer.stop()
            exoPlayer.setMediaItem(MediaItem.fromUri(uri), startMs)
            exoPlayer.playbackParameters = PlaybackParameters(track.rateFactor.toFloat(), 1.0f)
            pendingSeekWallMs = SystemClock.elapsedRealtime()
            pendingSeekTargetMs = startMs
            seekWentThroughBuffering = false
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

    private fun seekPlaying(targetMs: Long) {
        // PAS de pause() avant le seek : en pause, ExoPlayer reste READY et la position saute
        // « optimistiquement » à la cible -> la « latence » mesurée ne serait que le délai du
        // tick (<= 200 ms, clampé à 250 ms). En lecture, le seek passe BUFFERING -> READY.
        pendingSeekWallMs = SystemClock.elapsedRealtime()
        pendingSeekTargetMs = targetMs
        seekWentThroughBuffering = false
        hardSeekCount++
        exoPlayer.seekTo(targetMs)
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
            // (ou en timeout). Le seek étant fait en lecture, au READY (post-BUFFERING) la
            // position est réelle et measured = vraie latence SAF+FLAC (400-1000 ms).
            val landed = syncPolicy.hasSeekLanded(pendingSeekTargetMs, exoPlayer.currentPosition)
            if (!landed && now - issued < MAX_SEEK_LATENCY_MS) return
            pendingSeekWallMs = null
            val measured = now - issued
            if (landed) {
                // Seek réellement bufferisé (BUFFERING -> READY) : measured = vraie latence SAF+FLAC.
                // Seek instantané (données déjà en buffer, état resté READY) : latence réelle ~0,
                // on fait tendre l'estimation vers 0 pour ne PAS sur-compenser le seek suivant
                // (sinon chaque seek atterrit ~400 ms en avance -> pause/wait audible juste après).
                val effective = if (seekWentThroughBuffering && measured <= MAX_SEEK_LATENCY_MS) measured else 0L
                seekLatencyEstMs = syncPolicy.updateSeekLatencyEstimate(
                    seekLatencyEstMs, effective, MIN_SEEK_LATENCY_MS, MAX_SEEK_LATENCY_MS,
                )
            }
            seekWentThroughBuffering = false
            val target = syncPolicy.computeTargetFlacMs(syncPolicy.estimateVideoMs(now), ep, tr, userOffsetMs)
            val aheadMs = exoPlayer.currentPosition - target
            Log.d(TAG, "Seek prêt en ${measured}ms (estimation=${seekLatencyEstMs}ms), avance FLAC=${aheadMs}ms")
            when {
                aheadMs > MAX_ALIGN_WAIT_MS || -aheadMs >= HARD_RESEEK_BEHIND_MS ->
                    seekPlaying(target + seekLatencyEstMs + 150L)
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
        var appliedSpeed = tr.rateFactor.toFloat()

        when (action) {
            is SyncAction.HoldNominal, is SyncAction.NudgeSpeed -> {
                appliedSpeed = if (action is SyncAction.NudgeSpeed) action.speed else (action as SyncAction.HoldNominal).speed
                // Anti-flush Sonic : n'appliquer une nouvelle vitesse que si elle diffère d'au
                // moins un quantum (0,5 %), au plus toutes les 800 ms (sauf dérive > 400 ms) ;
                // chaque changement de PlaybackParameters re-vide le pipeline Sonic -> micro-coupure.
                if (
                    abs(appliedSpeed - exoPlayer.playbackParameters.speed) >= 0.005f - 1e-6f &&
                    (now - lastSpeedChangeWallMs >= MIN_SPEED_CHANGE_INTERVAL_MS || abs(driftMs) >= URGENT_SPEED_DRIFT_MS)
                ) {
                    exoPlayer.playbackParameters = PlaybackParameters(appliedSpeed, 1.0f)
                    lastSpeedChangeWallMs = now
                }
                if (!exoPlayer.isPlaying) exoPlayer.play()
            }
            is SyncAction.HardSeek -> {
                if (exoPlayer.playbackParameters.speed != appliedSpeed) {
                    exoPlayer.playbackParameters = PlaybackParameters(appliedSpeed, 1.0f)
                }
                when (val c = syncPolicy.planHardCorrection(targetMs, driftMs, seekLatencyEstMs)) {
                    is HardCorrection.Wait -> {
                        diag("EVENT wait ${c.durationMs}ms (FLAC en avance de ${-driftMs}ms)")
                        exoPlayer.pause()
                        holdUntilWallMs = now + c.durationMs
                        mainHandler.removeCallbacks(resumeAfterHold)
                        mainHandler.postDelayed(resumeAfterHold, c.durationMs)
                    }
                    is HardCorrection.Seek -> {
                        diag("EVENT seek drift=${driftMs}ms -> seekTo(${c.seekToMs}ms) lat=${seekLatencyEstMs}ms")
                        seekPlaying(c.seekToMs)
                    }
                }
            }
        }

        if (now - lastDiagWallMs >= 1_000L) {
            lastDiagWallMs = now
            diag("drift=${driftMs}ms flac=${flacPos} target=${targetMs} speed=${appliedSpeed} act=${action::class.simpleName} playing=${exoPlayer.isPlaying} hardSeeks=${hardSeekCount} lat=${seekLatencyEstMs}")
        }

        _telemetry.update {
            it.copy(
                flacPositionMs = flacPos,
                targetFlacMs = targetMs,
                driftMs = driftMs,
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
