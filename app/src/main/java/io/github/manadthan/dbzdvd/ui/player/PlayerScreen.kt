package io.github.manadthan.dbzdvd.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.manadthan.dbzdvd.video.GlVideoFilterView
import io.github.manadthan.dbzdvd.video.VideoFilterPreset
import io.github.manadthan.dbzdvd.vlc.DvdPlayerController
import io.github.manadthan.dbzdvd.vlc.MenuNavAction
import org.videolan.libvlc.util.VLCVideoLayout
import kotlin.math.abs

private val DbzOrange = Color(0xFFFF7A00)
private val HudBg = Color(0xBB000000)

@Composable
fun PlayerScreen(
    controller: DvdPlayerController,
    onExit: () -> Unit,
) {
    val ui by controller.state.collectAsState()
    var showHud by remember { mutableStateOf(true) }
    var showDpad by remember { mutableStateOf(false) }
    var surfaceSize by remember { mutableStateOf(IntSize.Zero) }

    DisposableEffect(controller) {
        onDispose {
            controller.close()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { surfaceSize = it }
            .pointerInput(ui.inMenu) {
                detectTapGestures { offset ->
                    if (ui.inMenu) {
                        controller.tapMenu(offset.x, offset.y, surfaceSize.width, surfaceSize.height)
                    } else {
                        showHud = !showHud
                    }
                }
            },
    ) {
        // Surface vidéo : Shader OpenGL ES 3.0 ou VLCVideoLayout standard
        if (ui.useGlShader) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    lateinit var glView: GlVideoFilterView
                    glView = GlVideoFilterView(
                        context = ctx,
                        onSurfaceReady = { surface ->
                            controller.attachGlSurface(glView, surface)
                        },
                        onSurfaceDestroyed = { controller.onGlSurfaceDestroyed(glView) },
                    )
                    glView
                },
                onRelease = { glView ->
                    glView.releaseSurface()
                },
            )
        } else {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    VLCVideoLayout(ctx).also { layout ->
                        controller.attachStandardLayout(layout)
                    }
                },
            )
        }

        // HUD escamotable (toujours visible en haut en mode menu pour le retour/D-pad)
        if (showHud || ui.inMenu) {
            // Barre supérieure : Retour, titre, télémétrie synchro, presets vidéo
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .background(HudBg)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = { controller.close(onExit) }) {
                        Text("Retour", color = Color.White)
                    }
                    Column {
                        Text(
                            text = ui.titleLabel + (ui.activeEpisodeNumber?.let { " — Ep. $it" } ?: ""),
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                        )
                        val subtitle = if (ui.inMenu) {
                            "MENU DVD (touche un bouton à l'écran ou ouvre le D-Pad)"
                        } else {
                            "Titre ${ui.currentTitleIndex} • Chap. ${ui.currentChapterIndex + 1}/${ui.chapterCount.coerceAtLeast(1)} • ${formatMs(ui.timeMs)} / ${formatMs(ui.lengthMs)}"
                        }
                        Text(subtitle, color = Color(0xFFD1D5DB), style = MaterialTheme.typography.bodySmall)
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Shader GL", color = Color.White, style = MaterialTheme.typography.labelSmall)
                        Switch(checked = ui.useGlShader, onCheckedChange = { controller.setGlShaderEnabled(it) })
                    }
                    if (!ui.inMenu && ui.selectedAudioId != "dvd_original") {
                        val drift = ui.syncTelemetry.driftMs
                        val driftColor = when {
                            abs(drift) <= 25 -> Color(0xFF34D399)
                            abs(drift) < 120 -> Color(0xFFFBBF24)
                            else -> Color(0xFFF87171)
                        }
                        Text(
                            text = "Drift ${"%+d".format(drift)} ms (${"%.3fx".format(ui.syncTelemetry.playbackSpeed)}) · seeks ${ui.syncTelemetry.hardSeekCount} · lat ${ui.syncTelemetry.seekLatencyMs} ms",
                            color = driftColor,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    OutlinedButton(onClick = { showDpad = !showDpad }) {
                        Text(if (showDpad) "Masquer D-Pad" else "D-Pad", color = Color.White)
                    }
                }
            }

            // D-Pad flottant pour naviguer dans les menus DVD japonais
            if (showDpad) {
                Column(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 20.dp)
                        .background(HudBg)
                        .padding(10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedButton(onClick = { controller.navigateMenu(MenuNavAction.UP) }) { Text("▲", color = Color.White) }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = { controller.navigateMenu(MenuNavAction.LEFT) }) { Text("◀", color = Color.White) }
                        Button(
                            onClick = { controller.navigateMenu(MenuNavAction.ACTIVATE) },
                            colors = ButtonDefaults.buttonColors(containerColor = DbzOrange),
                        ) { Text("OK") }
                        OutlinedButton(onClick = { controller.navigateMenu(MenuNavAction.RIGHT) }) { Text("▶", color = Color.White) }
                    }
                    OutlinedButton(onClick = { controller.navigateMenu(MenuNavAction.DOWN) }) { Text("▼", color = Color.White) }
                }
            }

            // Barre inférieure : Pistes Audio (DVD JP / VF FLAC / JP Broadcast TV) + Offset + Filtres + Transport
            if (!ui.inMenu) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .background(HudBg)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // Sélecteur des 3 pistes audio + calibration offset en direct
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            ui.audioOptions.forEach { opt ->
                                val selected = opt.id == ui.selectedAudioId
                                if (selected) {
                                    Button(
                                        onClick = { controller.selectAudioTrack(opt.id) },
                                        enabled = opt.available,
                                        colors = ButtonDefaults.buttonColors(containerColor = DbzOrange),
                                    ) {
                                        Text(opt.label, style = MaterialTheme.typography.labelSmall)
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = { controller.selectAudioTrack(opt.id) },
                                        enabled = opt.available,
                                    ) {
                                        Text(
                                            opt.label + if (!opt.available) " (absent)" else "",
                                            color = if (opt.available) Color.White else Color.Gray,
                                            style = MaterialTheme.typography.labelSmall,
                                        )
                                    }
                                }
                            }
                        }

                        if (ui.selectedAudioId != "dvd_original") {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedButton(onClick = { controller.nudgeOffsetMs(-50) }) { Text("-50", color = Color.White) }
                                OutlinedButton(onClick = { controller.nudgeOffsetMs(-10) }) { Text("-10", color = Color.White) }
                                Text(
                                    text = "Offset ${"%+d".format(ui.userOffsetMs)}ms",
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 4.dp),
                                )
                                OutlinedButton(onClick = { controller.nudgeOffsetMs(+10) }) { Text("+10", color = Color.White) }
                                OutlinedButton(onClick = { controller.nudgeOffsetMs(+50) }) { Text("+50", color = Color.White) }
                            }
                        }
                    }

                    // Contrôles transport + Presets filtres vidéo à la volée
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(onClick = { controller.previousChapter() }) { Text("⏮", color = Color.White) }
                            OutlinedButton(onClick = { controller.seekBy(-10_000) }) { Text("-10s", color = Color.White) }
                            Button(
                                onClick = { controller.togglePlayPause() },
                                colors = ButtonDefaults.buttonColors(containerColor = DbzOrange),
                            ) {
                                Text(if (ui.isPlaying) "Pause" else "Lecture")
                            }
                            OutlinedButton(onClick = { controller.seekBy(+10_000) }) { Text("+10s", color = Color.White) }
                            OutlinedButton(onClick = { controller.nextChapter() }) { Text("⏭", color = Color.White) }
                            OutlinedButton(onClick = { controller.navigateMenu(MenuNavAction.ROOT_MENU) }) {
                                Text("Menu DVD", color = Color.White)
                            }
                        }

                        if (ui.useGlShader) {
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                VideoFilterPreset.entries.forEach { preset ->
                                    val active = ui.videoConfig.preset == preset
                                    OutlinedButton(onClick = { controller.selectVideoPreset(preset) }) {
                                        Text(
                                            preset.displayName.substringBefore(" "),
                                            color = if (active) DbzOrange else Color.White,
                                            style = MaterialTheme.typography.labelSmall,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        ui.errorMessage?.let { err ->
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .background(Color(0xDD991B1B))
                    .padding(16.dp),
            ) {
                Text(err, color = Color.White)
            }
        }
    }
}

private fun formatMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val min = totalSec / 60
    val sec = totalSec % 60
    return "%02d:%02d".format(min, sec)
}
