package io.github.manadthan.dbzdvd.ui.home

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.manadthan.dbzdvd.BuildConfig
import io.github.manadthan.dbzdvd.usb.UsbOpticalDrive
import io.github.manadthan.dbzdvd.video.VideoFilterPreset
import io.github.manadthan.dbzdvd.vlc.ClassifiedDisc

private val DbzOrange = Color(0xFFFF7A00)
private val CardSurface = Color(0xFF141418)

data class HomeUiState(
    val drives: List<UsbOpticalDrive> = emptyList(),
    val classifying: Boolean = false,
    val classifiedDisc: ClassifiedDisc? = null,
    val statusMessage: String? = null,
    val flacTreeUri: Uri? = null,
    val useGlShader: Boolean = true,
    val limitSpeed2x: Boolean = true,
    val videoPreset: VideoFilterPreset = VideoFilterPreset.DRAGON_BOX_BALANCED,
    val localVideoUri: Uri? = null,
    val localFrFlacUri: Uri? = null,
    val localJpFlacUri: Uri? = null,
)

@Composable
fun HomeScreen(
    state: HomeUiState,
    onRefreshDrives: () -> Unit,
    onRequestPermissionAndIdentify: (UsbOpticalDrive) -> Unit,
    onPlayDvd: (ClassifiedDisc, Boolean) -> Unit,
    onPickFlacFolder: () -> Unit,
    onToggleGlShader: (Boolean) -> Unit,
    onToggleLimitSpeed: (Boolean) -> Unit,
    onSelectVideoPreset: (VideoFilterPreset) -> Unit,
    onPickLocalVideo: () -> Unit,
    onPickLocalFrFlac: () -> Unit,
    onPickLocalJpFlac: () -> Unit,
    onPlayLocalTest: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    text = "DBZ Portable DVD Player  v${BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.headlineSmall,
                    color = DbzOrange,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = if (BuildConfig.HAS_LIBLASER_AAR) {
                        "Build #${BuildConfig.VERSION_CODE} • Moteur : libVLC 4 + liblaser (DVD USB actif)"
                    } else {
                        "Build #${BuildConfig.VERSION_CODE} • Moteur : libVLC 4 EAP (test ISO/fichiers locaux)"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (BuildConfig.HAS_LIBLASER_AAR) Color(0xFF6EE7B7) else Color(0xFFFBBF24),
                )
            }
            OutlinedButton(onClick = onRefreshDrives) {
                Text("Actualiser USB", color = Color.White)
            }
        }

        // Section 1 : Lecteur DVD USB externe (Cocopa A11-SU3)
        Card(
            colors = CardDefaults.cardColors(containerColor = CardSurface),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "1. Lecteur DVD USB (Cocopa A11-SU3)",
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                )

                if (state.drives.isEmpty()) {
                    Text(
                        text = "Aucun lecteur optique USB détecté. Branche le Cocopa en USB-C (avec alimentation externe INIU si nécessaire).",
                        color = Color(0xFF9CA3AF),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    state.drives.forEach { drive ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(drive.displayName, color = Color.White, fontWeight = FontWeight.Medium)
                                Text(
                                    text = "VID:PID ${drive.vidPidHex} • Permission: ${if (drive.hasPermission) "OK" else "requise"}",
                                    color = Color(0xFF9CA3AF),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            Button(
                                onClick = { onRequestPermissionAndIdentify(drive) },
                                enabled = !state.classifying,
                                colors = ButtonDefaults.buttonColors(containerColor = DbzOrange),
                            ) {
                                Text(if (drive.hasPermission) "Identifier DVD" else "Autoriser USB")
                            }
                        }
                    }
                }

                if (state.classifying) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.height(20.dp).width(20.dp), color = DbzOrange)
                        Spacer(Modifier.width(10.dp))
                        Text("Identification du disque via liblaser…", color = Color.White)
                    }
                }

                state.statusMessage?.let { msg ->
                    Text(msg, color = Color(0xFFFBBF24), style = MaterialTheme.typography.bodySmall)
                }

                state.classifiedDisc?.let { disc ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF1F2937))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "Disque : ${disc.volumeId ?: "DVD-Video"}",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "DISC_ID : ${disc.discId ?: "inconnu"} • Titres détectés : ${disc.episodes.size}",
                            color = Color(0xFFD1D5DB),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        disc.regionWarning?.let {
                            Text("Avertissement région : $it", color = Color(0xFFF87171), style = MaterialTheme.typography.bodySmall)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (disc.menuMrl != null) {
                                Button(
                                    onClick = { onPlayDvd(disc, true) },
                                    colors = ButtonDefaults.buttonColors(containerColor = DbzOrange),
                                ) {
                                    Text("Lire avec menus JP")
                                }
                            }
                            if (disc.noMenuMrl != null) {
                                OutlinedButton(onClick = { onPlayDvd(disc, false) }) {
                                    Text("Lire sans menus", color = Color.White)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Section 2 : Dossier Audio FLAC (VF & JP Broadcast TV) + Filtres vidéo
        Card(
            colors = CardDefaults.cardColors(containerColor = CardSurface),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "2. Pistes Audio FLAC (VF & JP Broadcast TV) & Filtres Vidéo",
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = state.flacTreeUri?.lastPathSegment?.let { "Dossier FLAC : $it" }
                            ?: "Aucun dossier FLAC sélectionné (interne ou microSD)",
                        color = Color(0xFFD1D5DB),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = onPickFlacFolder) {
                        Text("Choisir dossier FLAC", color = Color.White)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Shader OpenGL ES 3.0 à la volée (Color + CAS + Bicubic)", color = Color.White)
                    Switch(checked = state.useGlShader, onCheckedChange = onToggleGlShader)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Limiter vitesse lecteur DVD à 2× (silence + économie)", color = Color.White)
                    Switch(checked = state.limitSpeed2x, onCheckedChange = onToggleLimitSpeed)
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VideoFilterPreset.entries.forEach { preset ->
                        val selected = preset == state.videoPreset
                        if (selected) {
                            Button(
                                onClick = { onSelectVideoPreset(preset) },
                                colors = ButtonDefaults.buttonColors(containerColor = DbzOrange),
                            ) {
                                Text(preset.displayName, style = MaterialTheme.typography.labelSmall)
                            }
                        } else {
                            OutlinedButton(onClick = { onSelectVideoPreset(preset) }) {
                                Text(preset.displayName, color = Color.White, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        }

        // Section 3 : Mode Test Local (sans attendre le lecteur DVD physique)
        Card(
            colors = CardDefaults.cardColors(containerColor = CardSurface),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "3. Mode Test Local (valider synchro FLAC & filtres sans lecteur DVD)",
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onPickLocalVideo) {
                        Text(
                            if (state.localVideoUri != null) "Vidéo/ISO : OK" else "Choisir Vidéo / ISO",
                            color = Color.White,
                        )
                    }
                    OutlinedButton(onClick = onPickLocalFrFlac) {
                        Text(
                            if (state.localFrFlacUri != null) "FLAC VF : OK" else "Choisir FLAC VF",
                            color = Color.White,
                        )
                    }
                    OutlinedButton(onClick = onPickLocalJpFlac) {
                        Text(
                            if (state.localJpFlacUri != null) "FLAC JP TV : OK" else "Choisir FLAC JP TV",
                            color = Color.White,
                        )
                    }
                }
                Button(
                    onClick = onPlayLocalTest,
                    enabled = state.localVideoUri != null,
                    colors = ButtonDefaults.buttonColors(containerColor = DbzOrange),
                ) {
                    Text("Lancer le test local")
                }
            }
        }
    }
}
