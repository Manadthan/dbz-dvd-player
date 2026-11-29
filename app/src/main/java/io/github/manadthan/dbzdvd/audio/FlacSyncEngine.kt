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

data class FlacSyncTelemetry(
    val activeTrackId: String? = null,
    val activeTrackLabel: String = "DVD Original (JP)",
    val flacPositionMs: Long = 0L,
    val targetFlacMs: Long = 0L,
    val driftMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val isReady: Boolean = false,
    val isPlaying: Boolean = false,
    val error: String? = null,
)

/**
 * Moteur audio secondaire (Media3 ExoPlayer) lisant les pistes FLAC externes
 * (Français VF ou Japonais Broadcast TV) en asservissement PLL sur l'horloge vidéo libVLC.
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

    private val pllLoop = object : Runnable {
        override fun run() {
            if (released) return
            tickPll()
            mainHandler.postDelayed(this, PLL_TICK_MS)
        }
    }

    init {
        exoPlayer.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                val ready = playbackState == Player.STATE_READY
                _telemetry.update { it.copy(isReady = ready) }
                if (ready && shouldPlayFlac()) {
                    forceAlignNow()
                    exoPlayer.play()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "Erreur lecteur FLAC : ${error.message}", error)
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
            Log.i(TAG, "Chargement piste FLAC [${track.id}] : $uri")
            exoPlayer.stop()
            exoPlayer.setMediaItem(MediaItem.fromUri(uri))
            exoPlayer.playbackParameters = PlaybackParameters(track.rateFactor.toFloat(), 1.0f)
            exoPlayer.prepare()
        }

        _telemetry.update {
            it.copy(
                activeTrackId = track.id,
                activeTrackLabel = track.label,
                error = null,
            )
        }

        if (shouldPlayFlac()) {
            forceAlignNow()
            exoPlayer.play()
        } else {
            exoPlayer.pause()
        }
    }

    /**
     * Repasse sur la piste audio native du DVD (met en pause le FLAC).
     */
    fun useDvdOriginal() {
        if (released) return
        currentTrack = null
        currentUri = null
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
        if (shouldPlayFlac()) {
            tickPll()
        }
    }

    fun onMenuStateChanged(inDvdMenu: Boolean) {
        inMenu = inDvdMenu
        if (inMenu) {
            exoPlayer.pause()
            syncPolicy.reset()
            _telemetry.update { it.copy(isPlaying = false, driftMs = 0L) }
        } else if (shouldPlayFlac()) {
            forceAlignNow()
            exoPlayer.play()
        }
    }

    fun onVideoPlayStateChanged(playing: Boolean) {
        videoPlaying = playing
        if (shouldPlayFlac()) {
            if (!exoPlayer.isPlaying) {
                forceAlignNow()
                exoPlayer.play()
            }
        } else {
            if (exoPlayer.isPlaying) exoPlayer.pause()
            _telemetry.update { it.copy(isPlaying = false) }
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
        if (shouldPlayFlac()) {
            forceAlignNow()
        }
    }

    private fun shouldPlayFlac(): Boolean =
        !released && !inMenu && videoPlaying && currentTrack != null && currentEpisode != null && currentUri != null

    private fun forceAlignNow() {
        val ep = currentEpisode ?: return
        val tr = currentTrack ?: return
        val estVideo = syncPolicy.estimateVideoMs(SystemClock.elapsedRealtime())
        val targetMs = syncPolicy.computeTargetFlacMs(estVideo, ep, tr, userOffsetMs)
        exoPlayer.seekTo(targetMs)
        exoPlayer.playbackParameters = PlaybackParameters(tr.rateFactor.toFloat(), 1.0f)
    }

    private fun tickPll() {
        if (!shouldPlayFlac() || exoPlayer.playbackState != Player.STATE_READY) {
            _telemetry.update { it.copy(isPlaying = exoPlayer.isPlaying) }
            return
        }
        val ep = currentEpisode ?: return
        val tr = currentTrack ?: return

        val now = SystemClock.elapsedRealtime()
        val flacPos = exoPlayer.currentPosition
        val action = syncPolicy.evaluate(
            wallClockMs = now,
            flacPositionMs = flacPos,
            episode = ep,
            track = tr,
            userOffsetAdjustmentMs = userOffsetMs,
        )

        val estVideo = syncPolicy.estimateVideoMs(now)
        val targetMs = syncPolicy.computeTargetFlacMs(estVideo, ep, tr, userOffsetMs)
        val driftMs = targetMs - flacPos
        var appliedSpeed = tr.rateFactor.toFloat()

        when (action) {
            is SyncAction.HoldNominal -> {
                appliedSpeed = action.speed
                if (exoPlayer.playbackParameters.speed != appliedSpeed) {
                    exoPlayer.playbackParameters = PlaybackParameters(appliedSpeed, 1.0f)
                }
            }
            is SyncAction.NudgeSpeed -> {
                appliedSpeed = action.speed
                if (exoPlayer.playbackParameters.speed != appliedSpeed) {
                    exoPlayer.playbackParameters = PlaybackParameters(appliedSpeed, 1.0f)
                }
            }
            is SyncAction.HardSeek -> {
                Log.d(TAG, "Recalage dur FLAC : drift=${action.driftMs}ms -> seekTo(${action.targetFlacMs}ms)")
                exoPlayer.seekTo(action.targetFlacMs)
                exoPlayer.playbackParameters = PlaybackParameters(tr.rateFactor.toFloat(), 1.0f)
            }
        }

        if (!exoPlayer.isPlaying) {
            exoPlayer.play()
        }

        _telemetry.update {
            it.copy(
                flacPositionMs = flacPos,
                targetFlacMs = targetMs,
                driftMs = driftMs,
                playbackSpeed = appliedSpeed,
                isPlaying = exoPlayer.isPlaying,
            )
        }
    }

    fun release() {
        if (released) return
        released = true
        mainHandler.removeCallbacks(pllLoop)
        exoPlayer.release()
    }
}
