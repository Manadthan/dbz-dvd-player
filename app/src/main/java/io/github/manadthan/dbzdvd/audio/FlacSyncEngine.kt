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

private const val TAG = "DbzDvd/FlacSync"
private const val PLL_TICK_MS = 200L
private const val INITIAL_SEEK_LATENCY_MS = 400L
private const val MAX_SEEK_LATENCY_MS = 3_000L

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
 * se font FLAC en pause, compensés de la latence mesurée, puis une courte pause absorbe
 * le reliquat -> plus de boucle « seek -> BUFFERING -> READY -> seek ».
 *
 * Toutes les méthodes doivent être appelées sur le thread principal (Main Looper),
 * qui est aussi le thread de livraison des événements libVLC et ExoPlayer.
 */
class FlacSyncEngine(context: Context) {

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
    private var seekLatencyEstMs: Long = INITIAL_SEEK_LATENCY_MS
    /** Attente volontaire (FLAC en avance) : pas d'évaluation PLL avant cet instant. */
    private var holdUntilWallMs: Long = 0L
    private var hardSeekCount: Int = 0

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
                if (ready) {
                    // PAS de mesure ici : un seek émis en pause se termine quasi
                    // instantanément (STATE_READY sans rebuffering), ce qui effondrerait
                    // l'EMA vers son plancher et sous-compenserait systématiquement
                    // les recalages -> boucle de re-seeks audibles (~1 Hz).
                    // La latence réelle est mesurée dans onIsPlayingChanged.
                }
                _telemetry.update { it.copy(isReady = ready, seekLatencyMs = seekLatencyEstMs) }
                // PAS de seek ici (c'était la cause de la boucle) : on laisse la PLL décider.
                if (ready) tickPll()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying || pendingSeekWallMs == null) return
                val issued = pendingSeekWallMs ?: return
                val measured = SystemClock.elapsedRealtime() - issued
                // Plancher 250 ms : une sous-estimation coûte un re-seek audible,
                // une surestimation est absorbée sans clic par un départ légèrement en avance.
                seekLatencyEstMs = ((seekLatencyEstMs + measured) / 2).coerceIn(250L, MAX_SEEK_LATENCY_MS)
                pendingSeekWallMs = null
                Log.d(TAG, "Seek+reprise en ${measured}ms (estimation=${seekLatencyEstMs}ms)")
                // Grâce : laisser la latence de reprise se consumer avant toute nouvelle décision PLL.
                holdUntilWallMs = SystemClock.elapsedRealtime() + seekLatencyEstMs + 300L
                mainHandler.removeCallbacks(resumeAfterHold)
                mainHandler.postDelayed(resumeAfterHold, seekLatencyEstMs + 300L)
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

    private fun seekPaused(targetMs: Long) {
        exoPlayer.pause()
        pendingSeekWallMs = SystemClock.elapsedRealtime()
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
        // Garde-fou : un seek "perdu" ne doit jamais bloquer la PLL.
        pendingSeekWallMs?.let { if (exoPlayer.playbackState == Player.STATE_READY && now - it > 2 * MAX_SEEK_LATENCY_MS) pendingSeekWallMs = null }
        // Seek/chargement en cours, ou attente volontaire : ne rien décider.
        if (exoPlayer.playbackState != Player.STATE_READY) return
        if (now < holdUntilWallMs) return
        // Seek/chargement en cours : reprendre la lecture dès READY (la latence réelle
        // sera mesurée à la reprise), mais ne rien décider d'autre.
        if (pendingSeekWallMs != null) {
            if (exoPlayer.playbackState == Player.STATE_READY && shouldPlayFlac() && !exoPlayer.playWhenReady) {
                exoPlayer.playWhenReady = true
                exoPlayer.play()
            }
            return
        }

        val ep = currentEpisode ?: return
        val tr = currentTrack ?: return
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
                if (exoPlayer.playbackParameters.speed != appliedSpeed) {
                    exoPlayer.playbackParameters = PlaybackParameters(appliedSpeed, 1.0f)
                }
                if (!exoPlayer.isPlaying) exoPlayer.play()
            }
            is SyncAction.HardSeek -> {
                exoPlayer.playbackParameters = PlaybackParameters(appliedSpeed, 1.0f)
                when (val c = syncPolicy.planHardCorrection(targetMs, driftMs, seekLatencyEstMs)) {
                    is HardCorrection.Wait -> {
                        Log.d(TAG, "FLAC en avance de ${-driftMs}ms -> pause ${c.durationMs}ms")
                        exoPlayer.pause()
                        holdUntilWallMs = now + c.durationMs
                        mainHandler.removeCallbacks(resumeAfterHold)
                        mainHandler.postDelayed(resumeAfterHold, c.durationMs)
                    }
                    is HardCorrection.Seek -> {
                        Log.d(TAG, "Recalage FLAC : drift=${driftMs}ms -> seekTo(${c.seekToMs}ms) [lat≈${seekLatencyEstMs}ms]")
                        seekPaused(c.seekToMs)
                    }
                }
            }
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
