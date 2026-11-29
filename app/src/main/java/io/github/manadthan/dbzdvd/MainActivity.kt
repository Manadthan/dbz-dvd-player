package io.github.manadthan.dbzdvd

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import io.github.manadthan.dbzdvd.ui.home.HomeScreen
import io.github.manadthan.dbzdvd.ui.home.HomeUiState
import io.github.manadthan.dbzdvd.ui.player.PlayerScreen
import io.github.manadthan.dbzdvd.usb.UsbOpticalDrive
import io.github.manadthan.dbzdvd.video.VideoFilterPreset
import io.github.manadthan.dbzdvd.vlc.ClassifiedDisc
import io.github.manadthan.dbzdvd.vlc.DiscClassificationResult
import io.github.manadthan.dbzdvd.vlc.DvdPlayerController
import io.github.manadthan.dbzdvd.vlc.PlaybackSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val app: DbzDvdApp get() = application as DbzDvdApp
    private val homeState = MutableStateFlow(HomeUiState())
    private var activeController by mutableStateOf<DvdPlayerController?>(null)

    private val pickFlacFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            try {
                contentResolver.takePersistableUriPermission(uri, flags)
            } catch (_: SecurityException) {
            }
            app.prefs.flacTreeUri = uri
            app.catalogRepository.invalidateCache()
            homeState.update { it.copy(flacTreeUri = uri) }
        }
    }

    private val pickLocalVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) homeState.update { it.copy(localVideoUri = uri) }
    }

    private val pickLocalFrFlac = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) homeState.update { it.copy(localFrFlacUri = uri) }
    }

    private val pickLocalJpFlac = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) homeState.update { it.copy(localJpFlacUri = uri) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        homeState.update {
            it.copy(
                flacTreeUri = app.prefs.flacTreeUri,
                useGlShader = app.prefs.useGlShader,
                limitSpeed2x = app.prefs.limitDriveSpeed2x,
                videoPreset = app.prefs.videoPreset,
            )
        }

        lifecycleScope.launch {
            app.usbDriveManager.drives.collect { drives ->
                homeState.update { it.copy(drives = drives) }
            }
        }

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val controller = activeController
                if (controller != null) {
                    PlayerScreen(
                        controller = controller,
                        onExit = { activeController = null },
                    )
                } else {
                    val state by homeState.collectAsState()
                    HomeScreen(
                        state = state,
                        onRefreshDrives = { app.usbDriveManager.refresh() },
                        onRequestPermissionAndIdentify = ::identifyDrive,
                        onPlayDvd = ::launchDvdPlayback,
                        onPickFlacFolder = { pickFlacFolder.launch(null) },
                        onToggleGlShader = { enabled ->
                            app.prefs.useGlShader = enabled
                            homeState.update { it.copy(useGlShader = enabled) }
                        },
                        onToggleLimitSpeed = { enabled ->
                            app.prefs.limitDriveSpeed2x = enabled
                            homeState.update { it.copy(limitSpeed2x = enabled) }
                        },
                        onSelectVideoPreset = { preset ->
                            app.prefs.videoPreset = preset
                            homeState.update { it.copy(videoPreset = preset) }
                        },
                        onPickLocalVideo = { pickLocalVideo.launch(arrayOf("video/*", "application/octet-stream", "*/*")) },
                        onPickLocalFrFlac = { pickLocalFrFlac.launch(arrayOf("audio/flac", "audio/*", "*/*")) },
                        onPickLocalJpFlac = { pickLocalJpFlac.launch(arrayOf("audio/flac", "audio/*", "*/*")) },
                        onPlayLocalTest = ::launchLocalTest,
                    )
                }
            }
        }
    }

    private fun identifyDrive(drive: UsbOpticalDrive) {
        lifecycleScope.launch {
            homeState.update { it.copy(classifying = true, statusMessage = null, classifiedDisc = null) }
            val granted = app.usbDriveManager.requestPermission(drive.deviceName)
            if (!granted) {
                homeState.update {
                    it.copy(classifying = false, statusMessage = "Permission USB refusée pour ${drive.displayName}")
                }
                return@launch
            }
            val fd = app.usbDriveManager.openFd(drive.deviceName)
            if (fd == null) {
                homeState.update {
                    it.copy(classifying = false, statusMessage = "Impossible d'ouvrir le descripteur USB du lecteur")
                }
                return@launch
            }

            when (val result = app.discClassifier.classify(fd)) {
                is DiscClassificationResult.Success -> {
                    homeState.update {
                        it.copy(classifying = false, classifiedDisc = result.disc, statusMessage = null)
                    }
                }
                DiscClassificationResult.NoDisc -> {
                    homeState.update {
                        it.copy(classifying = false, statusMessage = "Aucun DVD-Video détecté dans le lecteur (tiroir vide ou disque illisible)")
                    }
                }
                is DiscClassificationResult.Error -> {
                    homeState.update {
                        it.copy(classifying = false, statusMessage = result.message)
                    }
                }
            }
        }
    }

    private fun launchDvdPlayback(disc: ClassifiedDisc, withMenus: Boolean) {
        val mrl = if (withMenus) disc.menuMrl else disc.noMenuMrl
        if (mrl == null) return
        activeController = DvdPlayerController(
            context = this,
            vlcEngine = app.vlcEngine,
            catalogRepository = app.catalogRepository,
            prefs = app.prefs,
            source = PlaybackSource.PhysicalDvd(
                mrl = mrl,
                withMenus = withMenus,
                discId = disc.discId,
                volumeId = disc.volumeId,
            ),
        )
    }

    private fun launchLocalTest() {
        val state = homeState.value
        val videoUri = state.localVideoUri ?: return
        activeController = DvdPlayerController(
            context = this,
            vlcEngine = app.vlcEngine,
            catalogRepository = app.catalogRepository,
            prefs = app.prefs,
            source = PlaybackSource.LocalTestMedia(
                uri = videoUri,
                displayTitle = "Test Local DBZ",
                episodeNumber = 1,
                overrideFrFlacUri = state.localFrFlacUri,
                overrideJpBroadcastFlacUri = state.localJpFlacUri,
            ),
        )
    }
}
