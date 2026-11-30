package io.github.manadthan.dbzdvd.vlc

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import androidx.documentfile.provider.DocumentFile
import io.github.manadthan.dbzdvd.audio.FlacSyncEngine
import io.github.manadthan.dbzdvd.audio.FlacSyncTelemetry
import io.github.manadthan.dbzdvd.catalog.CatalogRepository
import io.github.manadthan.dbzdvd.catalog.PonyCanyonLayout
import io.github.manadthan.dbzdvd.catalog.DiscEntry
import io.github.manadthan.dbzdvd.catalog.EpisodeMapping
import io.github.manadthan.dbzdvd.catalog.ExternalAudioTrack
import io.github.manadthan.dbzdvd.storage.UserPrefsStore
import io.github.manadthan.dbzdvd.video.GlVideoFilterView
import io.github.manadthan.dbzdvd.video.VideoFilterConfig
import io.github.manadthan.dbzdvd.video.VideoFilterPreset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import kotlin.math.roundToInt

private const val TAG = "DbzDvd/Player"
private const val BUFFERING_PAUSE_DEBOUNCE_MS = 600L

enum class MenuNavAction { UP, DOWN, LEFT, RIGHT, ACTIVATE, ROOT_MENU }

sealed interface PlaybackSource {
    /** DVD physique via liblaser (avec ou sans menus). */
    data class PhysicalDvd(
        val mrl: String,
        val withMenus: Boolean,
        val discId: String?,
        val volumeId: String?,
    ) : PlaybackSource

    /** Fichier local de test (ISO DVD complet avec menus, VOB ou MP4) pour valider sans lecteur DVD. */
    data class LocalTestMedia(
        val uri: Uri,
        val displayTitle: String,
        val episodeNumber: Int = 1,
        val overrideFrFlacUri: Uri? = null,
        val overrideJpBroadcastFlacUri: Uri? = null,
    ) : PlaybackSource
}

data class AudioOptionUi(
    val id: String,
    val label: String,
    val isExternalFlac: Boolean,
    val available: Boolean,
)

data class PlayerUiState(
    val titleLabel: String = "",
    val isPlaying: Boolean = false,
    val inMenu: Boolean = false,
    val currentTitleIndex: Int = -1,
    val currentChapterIndex: Int = -1,
    val chapterCount: Int = 0,
    val timeMs: Long = 0L,
    val lengthMs: Long = 0L,
    val activeEpisodeNumber: Int? = null,
    val audioOptions: List<AudioOptionUi> = listOf(
        AudioOptionUi("dvd_original", "DVD Original (JP)", isExternalFlac = false, available = true),
    ),
    val selectedAudioId: String = "dvd_original",
    val userOffsetMs: Long = 0L,
    val syncTelemetry: FlacSyncTelemetry = FlacSyncTelemetry(),
    val videoConfig: VideoFilterConfig = VideoFilterConfig(),
    val useGlShader: Boolean = true,
    val errorMessage: String? = null,
    val ended: Boolean = false,
)

/**
 * Contrôleur principal orchestrant libVLC 4 (vidéo + menus dvdnav),
 * FlacSyncEngine (pistes FR VF & JP Broadcast TV) et les filtres vidéo temps réel.
 */
class DvdPlayerController(
    private val context: Context,
    private val vlcEngine: VlcEngine,
    private val catalogRepository: CatalogRepository,
    private val prefs: UserPrefsStore,
    private val source: PlaybackSource,
) {
    private val mediaPlayer = MediaPlayer(vlcEngine.libVlc)
    private val flacEngine = FlacSyncEngine(context)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var discEntry: DiscEntry? = null
    private var currentEpisode: EpisodeMapping? = null
    private var resolvedTrackUris: Map<String, Uri> = emptyMap()
    private var selectedTrackId: String = prefs.preferredTrackId
    private var localPfd: ParcelFileDescriptor? = null

    /**
     * Cache de l'auto-découverte FLAC par Title DVD. Sans lui, chaque TimeChanged (~4/s)
     * relançait un scan SAF récursif SUR LE THREAD PRINCIPAL : les événements libVLC
     * arrivaient en retard, l'horloge vidéo interpolée sautait de plusieurs centaines de ms
     * et la PLL déclenchait un recalage dur (pause/seek audible) toutes les 1-2 s.
     */
    private var autoDiscoveryCache: Pair<Int, EpisodeMapping?>? = null

    /** Pause FLAC différée : on ignore les micro-Buffering libVLC (changement de cellule DVD). */
    private var bufferingPausePending = false
    private val bufferingPause = Runnable {
        bufferingPausePending = false
        flacEngine.onVideoPlayStateChanged(false)
    }

    private val isLocalDvdIso: Boolean = when (source) {
        is PlaybackSource.LocalTestMedia -> {
            val name = DocumentFile.fromSingleUri(context, source.uri)?.name
                ?: source.uri.lastPathSegment
                ?: ""
            name.endsWith(".iso", ignoreCase = true)
        }
        is PlaybackSource.PhysicalDvd -> false
    }

    private val hasDvdMenus: Boolean = when (source) {
        is PlaybackSource.PhysicalDvd -> source.withMenus
        is PlaybackSource.LocalTestMedia -> isLocalDvdIso
    }

    private var videoLayout: VLCVideoLayout? = null
    private var glFilterView: GlVideoFilterView? = null
    private var started = false
    private var closing = false
    private var finished = false

    private val _state = MutableStateFlow(
        PlayerUiState(
            titleLabel = when (source) {
                is PlaybackSource.PhysicalDvd -> source.volumeId ?: "DVD Dragon Ball Z"
                is PlaybackSource.LocalTestMedia -> if (isLocalDvdIso) "ISO DVD — ${source.displayTitle}" else source.displayTitle
            },
            videoConfig = VideoFilterConfig.fromPreset(prefs.videoPreset),
            useGlShader = prefs.useGlShader,
            selectedAudioId = selectedTrackId,
        ),
    )
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    private val telemetryPoller = object : Runnable {
        override fun run() {
            if (finished) return
            _state.update { it.copy(syncTelemetry = flacEngine.telemetry.value) }
            mainHandler.postDelayed(this, 250L)
        }
    }

    /** N° de volume Pony Canyon (1..49) déduit du label UDF ou du nom de l'ISO. */
    private val parsedVolumeNumber: Int? = when (source) {
        is PlaybackSource.PhysicalDvd -> PonyCanyonLayout.parseVolumeNumber(source.volumeId)
        is PlaybackSource.LocalTestMedia -> PonyCanyonLayout.parseVolumeNumber(
            DocumentFile.fromSingleUri(context, source.uri)?.name ?: source.displayTitle,
        )
    }

    init {
        val catalog = catalogRepository.loadCatalog(prefs.flacTreeUri)
        discEntry = when (source) {
            is PlaybackSource.PhysicalDvd -> catalog.findDisc(source.discId, source.volumeId)
                ?: catalog.findDiscByVolume(parsedVolumeNumber)
            is PlaybackSource.LocalTestMedia -> if (isLocalDvdIso) catalog.findDiscByVolume(parsedVolumeNumber) else null
        }
    }

    fun attachStandardLayout(layout: VLCVideoLayout) {
        if (finished || videoLayout === layout) return
        detachOutputs()
        videoLayout = layout
        mediaPlayer.attachViews(layout, null, true, false)
        mediaPlayer.videoScale = MediaPlayer.ScaleType.SURFACE_BEST_FIT
        startIfNeeded()
    }

    fun attachGlSurface(view: GlVideoFilterView, surface: Surface) {
        if (finished) return
        glFilterView = view
        val vout = mediaPlayer.vlcVout
        if (vout.areViewsAttached()) vout.detachViews()
        vout.setVideoSurface(surface, null)
        vout.attachViews()
        val effectiveFilter = if (_state.value.inMenu) _state.value.videoConfig.forDvdMenu() else _state.value.videoConfig
        view.updateFilterConfig(effectiveFilter)
        startIfNeeded()
    }

    fun detachOutputs() {
        if (finished) return
        videoLayout = null
        glFilterView = null
        if (mediaPlayer.vlcVout.areViewsAttached()) {
            mediaPlayer.detachViews()
        }
    }

    fun setGlShaderEnabled(enabled: Boolean) {
        if (finished) return
        prefs.useGlShader = enabled
        _state.update { it.copy(useGlShader = enabled) }
    }

    fun onGlSurfaceDestroyed(view: GlVideoFilterView) {
        if (glFilterView === view) detachOutputs()
    }

    private fun startIfNeeded() {
        if (started || finished) return
        started = true

        val filterCfg = _state.value.videoConfig
        val media = when (source) {
            is PlaybackSource.PhysicalDvd -> Media(vlcEngine.libVlc, Uri.parse(source.mrl))
            is PlaybackSource.LocalTestMedia -> openLocalMedia(source.uri)
        }
        if (media == null) {
            _state.update { it.copy(errorMessage = "Impossible d'ouvrir le fichier local sélectionné") }
            return
        }

        filterCfg.toVlcMediaOptions(limitDriveSpeed2x = source is PlaybackSource.PhysicalDvd && prefs.limitDriveSpeed2x).forEach { opt ->
            media.addOption(opt)
        }
        media.addOption(":menu-language=ja")
        media.addOption(":audio-language=ja")
        media.setHWDecoderEnabled(!filterCfg.softwareMpeg2, false)

        mediaPlayer.media = media
        media.release()
        mediaPlayer.setVideoTitleDisplay(MediaPlayer.Position.Disable, 0)
        mediaPlayer.setEventListener(::onVlcEvent)
        mediaPlayer.play()

        mainHandler.post(telemetryPoller)

        if (source is PlaybackSource.LocalTestMedia && !isLocalDvdIso) {
            setupLocalTestEpisode(source)
        }
    }

    private fun openLocalMedia(uri: Uri): Media? {
        if (uri.scheme == "content") {
            val pfd = try {
                context.contentResolver.openFileDescriptor(uri, "r")
            } catch (e: Exception) {
                Log.e(TAG, "Erreur ouverture ParcelFileDescriptor pour $uri", e)
                null
            } ?: return null
            localPfd = pfd
            return Media(vlcEngine.libVlc, pfd.fileDescriptor)
        }
        return Media(vlcEngine.libVlc, uri)
    }

    fun togglePlayPause() {
        if (finished) return
        if (mediaPlayer.isPlaying) mediaPlayer.pause() else mediaPlayer.play()
    }

    fun seekBy(deltaMs: Long) {
        if (finished || _state.value.inMenu) return
        val length = mediaPlayer.length
        val target = (mediaPlayer.time + deltaMs).let {
            if (length > 0) it.coerceIn(0L, length - 1L) else it.coerceAtLeast(0L)
        }
        mediaPlayer.time = target
        flacEngine.onVideoSeeked(target)
        _state.update { it.copy(timeMs = target) }
    }

    fun nextChapter() {
        if (finished || _state.value.inMenu) return
        val next = mediaPlayer.chapter + 1
        val count = mediaPlayer.getChapters(-1)?.size ?: 0
        if (next in 0 until count) {
            mediaPlayer.chapter = next
        }
    }

    fun previousChapter() {
        if (finished || _state.value.inMenu) return
        val prev = mediaPlayer.chapter - 1
        if (prev >= 0) {
            mediaPlayer.chapter = prev
        } else {
            seekBy(-mediaPlayer.time)
        }
    }

    fun navigateMenu(action: MenuNavAction) {
        if (finished) return
        if (action == MenuNavAction.ROOT_MENU) {
            mediaPlayer.title = 0
            return
        }
        val nav = when (action) {
            MenuNavAction.UP -> MediaPlayer.Navigate.Up
            MenuNavAction.DOWN -> MediaPlayer.Navigate.Down
            MenuNavAction.LEFT -> MediaPlayer.Navigate.Left
            MenuNavAction.RIGHT -> MediaPlayer.Navigate.Right
            MenuNavAction.ACTIVATE -> MediaPlayer.Navigate.Activate
            MenuNavAction.ROOT_MENU -> return
        }
        mediaPlayer.navigate(nav)
    }

    /**
     * Transmet un clic tactile dans un menu DVD aux coordonnées exactes de la surface libVLC.
     */
    fun tapMenu(viewX: Float, viewY: Float, viewWidth: Int, viewHeight: Int) {
        if (finished || !_state.value.inMenu) return
        val rect = glFilterView?.currentVideoRect()
        val vx: Int
        val vy: Int
        if (rect != null && rect.width() > 0 && rect.height() > 0) {
            if (!rect.contains(viewX.roundToInt(), viewY.roundToInt())) return
            vx = ((viewX - rect.left) / rect.width() * 720f).roundToInt().coerceIn(0, 719)
            vy = ((viewY - rect.top) / rect.height() * 480f).roundToInt().coerceIn(0, 479)
        } else {
            if (viewWidth <= 0 || viewHeight <= 0) return
            vx = viewX.roundToInt().coerceIn(0, viewWidth - 1)
            vy = viewY.roundToInt().coerceIn(0, viewHeight - 1)
        }
        val vout = mediaPlayer.vlcVout
        vout.sendMouseEvent(MotionEvent.ACTION_DOWN, 0, vx, vy)
        vout.sendMouseEvent(MotionEvent.ACTION_UP, 0, vx, vy)
    }

    /**
     * Bascule instantanément entre DVD Original (JP), VF FLAC et JP Broadcast TV FLAC.
     */
    fun selectAudioTrack(trackId: String) {
        selectedTrackId = trackId
        prefs.preferredTrackId = trackId
        _state.update { it.copy(selectedAudioId = trackId) }
        applyActiveAudioSelection()
    }

    /**
     * Calibre l'offset audio en direct (ex: -50 ms / +50 ms / -10 ms / +10 ms)
     * et sauvegarde la correction pour cet épisode et cette piste.
     */
    fun nudgeOffsetMs(deltaMs: Long) {
        val ep = currentEpisode ?: return
        if (selectedTrackId == "dvd_original") return
        val newOffset = _state.value.userOffsetMs + deltaMs
        prefs.saveUserOffsetMs(discStorageKey(), ep.episode, selectedTrackId, newOffset)
        _state.update { it.copy(userOffsetMs = newOffset) }
        flacEngine.setUserOffsetAdjustmentMs(newOffset)
    }

    fun selectVideoPreset(preset: VideoFilterPreset) {
        prefs.videoPreset = preset
        val cfg = VideoFilterConfig.fromPreset(preset)
        _state.update { it.copy(videoConfig = cfg) }
        val effective = if (_state.value.inMenu) cfg.forDvdMenu() else cfg
        glFilterView?.updateFilterConfig(effective)
    }

    fun close(onStopped: () -> Unit = {}) {
        if (closing) return
        closing = true
        mainHandler.removeCallbacks(telemetryPoller)
        cancelBufferingPause()
        flacEngine.release()

        Thread({
            try {
                mediaPlayer.stop()
            } catch (e: Exception) {
                Log.w(TAG, "Erreur stop libVLC", e)
            }
            mainHandler.post {
                if (!finished) {
                    finished = true
                    mediaPlayer.setEventListener(null)
                    if (mediaPlayer.vlcVout.areViewsAttached()) {
                        mediaPlayer.detachViews()
                    }
                    mediaPlayer.release()
                    try {
                        localPfd?.close()
                    } catch (_: Exception) {
                    }
                    localPfd = null
                }
                onStopped()
            }
        }, "DbzPlayerStop").start()
    }

    private fun onVlcEvent(event: MediaPlayer.Event) {
        if (finished || closing) return
        when (event.type) {
            MediaPlayer.Event.Playing -> {
                _state.update { it.copy(isPlaying = true, errorMessage = null) }
                refreshDvdState()
                flacEngine.onVideoPlayStateChanged(true)
            }
            MediaPlayer.Event.Paused -> {
                _state.update { it.copy(isPlaying = false) }
                flacEngine.onVideoPlayStateChanged(false)
            }
            MediaPlayer.Event.Buffering -> {
                // libVLC émet des Buffering < 100 % brefs pendant la lecture DVD (reset PCR
                // aux changements de cellule/VOBU) sans que la vidéo ne s'arrête vraiment.
                // Mettre le FLAC en pause à chacun d'eux = coupure audible. On ne pause que
                // si le blocage dure (et TimeChanged annule la pause dès que la vidéo avance).
                if (event.buffering < 100f) {
                    if (!bufferingPausePending) {
                        bufferingPausePending = true
                        mainHandler.postDelayed(bufferingPause, BUFFERING_PAUSE_DEBOUNCE_MS)
                    }
                } else {
                    cancelBufferingPause()
                    if (mediaPlayer.isPlaying) flacEngine.onVideoPlayStateChanged(true)
                }
            }
            MediaPlayer.Event.TimeChanged -> {
                cancelBufferingPause()
                val timeMs = event.timeChanged
                _state.update { it.copy(timeMs = timeMs, currentChapterIndex = mediaPlayer.chapter) }
                flacEngine.onVideoTimeChanged(timeMs)
                if (source is PlaybackSource.PhysicalDvd || isLocalDvdIso) {
                    checkEpisodeTransition(timeMs)
                }
            }
            MediaPlayer.Event.LengthChanged -> {
                _state.update { it.copy(lengthMs = event.lengthChanged) }
                refreshDvdState()
            }
            MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESSelected -> {
                refreshDvdState()
            }
            MediaPlayer.Event.Vout -> {
                glFilterView?.updateSourceSize(720, 480, 4f / 3f)
            }
            MediaPlayer.Event.EndReached -> {
                _state.update { it.copy(isPlaying = false, ended = true) }
                flacEngine.onVideoPlayStateChanged(false)
            }
            MediaPlayer.Event.EncounteredError -> {
                _state.update {
                    it.copy(
                        isPlaying = false,
                        errorMessage = "Erreur de lecture DVD/vidéo (vérifie l'alimentation du lecteur ou l'AAR liblaser)",
                    )
                }
                flacEngine.onVideoPlayStateChanged(false)
            }
            MediaPlayer.Event.Stopped -> {
                _state.update { it.copy(isPlaying = false) }
                flacEngine.onVideoPlayStateChanged(false)
            }
        }
    }

    private fun refreshDvdState() {
        val titleIdx = mediaPlayer.title
        val chapters = mediaPlayer.getChapters(-1)
        val isMenu = if (!hasDvdMenus) {
            false
        } else {
            val titles = mediaPlayer.titles
            val currentTitle = titles?.getOrNull(titleIdx)
            currentTitle?.isMenu == true || (mediaPlayer.length <= 0L && titleIdx <= 0)
        }

        val previousMenu = _state.value.inMenu
        _state.update {
            it.copy(
                inMenu = isMenu,
                currentTitleIndex = titleIdx,
                currentChapterIndex = mediaPlayer.chapter,
                chapterCount = chapters?.size ?: 0,
            )
        }

        if (previousMenu != isMenu) {
            flacEngine.onMenuStateChanged(isMenu)
            val cfg = _state.value.videoConfig
            glFilterView?.updateFilterConfig(if (isMenu) cfg.forDvdMenu() else cfg)
        }

        if (isMenu) {
            // Dans les menus japonais : toujours laisser le son natif du DVD actif !
            mediaPlayer.volume = 100
        } else if (source is PlaybackSource.PhysicalDvd || isLocalDvdIso) {
            checkEpisodeTransition(mediaPlayer.time.coerceAtLeast(0L))
        } else {
            applyActiveAudioSelection()
        }
    }

    private fun checkEpisodeTransition(timeMs: Long) {
        val dvdTitle = mediaPlayer.title.takeIf { it > 0 } ?: return
        val localOverrides = localOverrideUris()
        val resolved = discEntry?.resolveEpisode(dvdTitle, timeMs)
            ?: cachedAutoDiscoveredEpisode(dvdTitle)
            ?: fallbackOverrideEpisode(dvdTitle, localOverrides)

        if (resolved?.episode != currentEpisode?.episode || resolved?.dvdTitle != currentEpisode?.dvdTitle) {
            currentEpisode = resolved
            refreshAvailableTracksForCurrentEpisode(localOverrides)
            applyActiveAudioSelection()
        }
    }

    private fun localOverrideUris(): Map<String, Uri> {
        val local = source as? PlaybackSource.LocalTestMedia ?: return emptyMap()
        return buildMap {
            local.overrideFrFlacUri?.let { put("fr_vf", it) }
            local.overrideJpBroadcastFlacUri?.let { put("jp_broadcast_tv", it) }
        }
    }

    private fun fallbackOverrideEpisode(dvdTitle: Int, overrides: Map<String, Uri>): EpisodeMapping? {
        if (overrides.isEmpty()) return null
        val tracks = buildList {
            if ("fr_vf" in overrides) add(ExternalAudioTrack("fr_vf", "Français (VF FLAC)", "fr", "local_fr.flac"))
            if ("jp_broadcast_tv" in overrides) add(ExternalAudioTrack("jp_broadcast_tv", "Japonais Broadcast TV (FLAC)", "ja", "local_jp_tv.flac"))
        }
        return EpisodeMapping(episode = dvdTitle, dvdTitle = dvdTitle, externalAudioTracks = tracks)
    }

    private fun cachedAutoDiscoveredEpisode(dvdTitle: Int): EpisodeMapping? {
        autoDiscoveryCache?.let { (title, mapping) -> if (title == dvdTitle) return mapping }
        val mapping = autoDiscoveredEpisode(dvdTitle)
        autoDiscoveryCache = dvdTitle to mapping
        return mapping
    }

    private fun cancelBufferingPause() {
        bufferingPausePending = false
        mainHandler.removeCallbacks(bufferingPause)
    }

    private fun autoDiscoveredEpisode(dvdTitle: Int): EpisodeMapping? {
        val volume = discEntry?.volumeNumber ?: parsedVolumeNumber
        // Pony Canyon : Title 3..8 = épisodes ; Title 1 (Play All) / 2 (Marathon) exigent le catalogue.
        val episodeNumber = if (volume != null) {
            PonyCanyonLayout.episodeNumber(volume, dvdTitle) ?: return null
        } else {
            PonyCanyonLayout.episodeIndexForTitle(dvdTitle) ?: return null
        }
        val discovered = catalogRepository.discoverTracksForEpisode(prefs.flacTreeUri, episodeNumber)
        if (discovered.isEmpty()) return null
        return EpisodeMapping(
            episode = episodeNumber,
            dvdTitle = dvdTitle,
            externalAudioTracks = discovered,
        )
    }

    private fun setupLocalTestEpisode(local: PlaybackSource.LocalTestMedia) {
        val tracks = mutableListOf<ExternalAudioTrack>()
        val directUris = mutableMapOf<String, Uri>()

        if (local.overrideFrFlacUri != null) {
            tracks.add(ExternalAudioTrack("fr_vf", "Français (VF FLAC)", "fr", "local_fr.flac"))
            directUris["fr_vf"] = local.overrideFrFlacUri
        }
        if (local.overrideJpBroadcastFlacUri != null) {
            tracks.add(ExternalAudioTrack("jp_broadcast_tv", "Japonais Broadcast TV (FLAC)", "ja", "local_jp_tv.flac"))
            directUris["jp_broadcast_tv"] = local.overrideJpBroadcastFlacUri
        }
        if (tracks.isEmpty()) {
            tracks.addAll(catalogRepository.discoverTracksForEpisode(prefs.flacTreeUri, local.episodeNumber))
        }

        currentEpisode = EpisodeMapping(
            episode = local.episodeNumber,
            dvdTitle = 1,
            externalAudioTracks = tracks,
        )
        refreshAvailableTracksForCurrentEpisode(directUris)
        flacEngine.onMenuStateChanged(false)
        applyActiveAudioSelection()
    }

    private fun refreshAvailableTracksForCurrentEpisode(directOverrides: Map<String, Uri> = emptyMap()) {
        val ep = currentEpisode
        val uriMap = mutableMapOf<String, Uri>()
        val options = mutableListOf(
            AudioOptionUi("dvd_original", "DVD Original (JP)", isExternalFlac = false, available = true),
        )

        ep?.externalAudioTracks?.forEach { track ->
            val resolvedUri = directOverrides[track.id]
                ?: catalogRepository.resolveFlacUri(prefs.flacTreeUri, track.audioFile)
            if (resolvedUri != null) {
                uriMap[track.id] = resolvedUri
            }
            options.add(
                AudioOptionUi(
                    id = track.id,
                    label = track.label,
                    isExternalFlac = true,
                    available = resolvedUri != null,
                ),
            )
        }

        resolvedTrackUris = uriMap
        _state.update {
            it.copy(
                activeEpisodeNumber = ep?.episode,
                audioOptions = options,
            )
        }
    }

    private fun applyActiveAudioSelection() {
        if (_state.value.inMenu) {
            mediaPlayer.volume = 100
            return
        }
        val ep = currentEpisode
        val track = ep?.externalAudioTracks?.firstOrNull { it.id == selectedTrackId }
        val uri = track?.let { resolvedTrackUris[it.id] }

        if (selectedTrackId == "dvd_original" || ep == null || track == null || uri == null) {
            flacEngine.useDvdOriginal()
            mediaPlayer.volume = 100
            _state.update { it.copy(userOffsetMs = 0L) }
            return
        }

        // Coupe le son natif du DVD tout en conservant le flux audio interne comme horloge PCR stable
        mediaPlayer.volume = 0
        val savedOffset = prefs.getUserOffsetMs(discStorageKey(), ep.episode, track.id)
        _state.update { it.copy(userOffsetMs = savedOffset) }
        flacEngine.loadExternalTrack(
            episode = ep,
            track = track,
            uri = uri,
            userOffsetAdjustmentMs = savedOffset,
        )
    }

    private fun discStorageKey(): String = when (source) {
        is PlaybackSource.PhysicalDvd -> source.discId ?: source.volumeId ?: "dvd_unknown"
        is PlaybackSource.LocalTestMedia -> "local_test"
    }
}
