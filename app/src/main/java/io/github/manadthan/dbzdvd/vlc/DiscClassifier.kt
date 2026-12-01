package io.github.manadthan.dbzdvd.vlc

import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.videolan.libvlc.Media
import org.videolan.libvlc.interfaces.IMedia
import kotlin.coroutines.resume

private const val TAG = "DbzDvd/DiscClassifier"
private const val CLASSIFY_TIMEOUT_MS = 25_000L

data class DetectedEpisode(
    val dvdTitle: Int,
    val durationMs: Long,
)

data class ClassifiedDisc(
    val volumeId: String?,
    val discId: String?,
    val regionWarning: String?,
    val menuMrl: String?,
    val noMenuMrl: String?,
    val episodes: List<DetectedEpisode>,
)

sealed interface DiscClassificationResult {
    data class Success(val disc: ClassifiedDisc) : DiscClassificationResult
    data object NoDisc : DiscClassificationResult
    data class Error(val message: String) : DiscClassificationResult
}

/**
 * Interroge le module access "laser-dir://<fd>" de libVLC/liblaser pour identifier
 * le DVD inséré (volume_id UDF, DISC_ID_META, titres/épisodes et MRL de lecture).
 */
class DiscClassifier(private val engine: VlcEngine) {

    suspend fun classify(fd: Int): DiscClassificationResult = withContext(Dispatchers.IO) {
        val dirMrl = "laser-dir://$fd"
        val dirMedia = Media(engine.libVlc, Uri.parse(dirMrl))
        // laser.c (vlc laser-media-player) ne lit laser-disc-id / laser-episodes / laser-region que si l'option
        // « laser-metadata » est active (nom utilisé par LaserMediaPlayer) ; « laser-disc-metadata » était ignorée.
        dirMedia.addOption(":laser-metadata")

        try {
            val parsed = withTimeoutOrNull(CLASSIFY_TIMEOUT_MS) {
                awaitParse(dirMedia)
            } ?: return@withContext DiscClassificationResult.Error("Délai dépassé lors de l'identification du disque")

            if (!parsed) {
                return@withContext DiscClassificationResult.Error(
                    "Échec de lecture laser-dir:// (vérifie que l'APK utilise libvlc-release.aar avec liblaser)"
                )
            }

            val subItems = dirMedia.subItems() ?: return@withContext DiscClassificationResult.NoDisc
            val count = subItems.count
            if (count <= 0) {
                subItems.release()
                return@withContext DiscClassificationResult.NoDisc
            }

            var menuMrl: String? = null
            var noMenuMrl: String? = null
            var volumeId: String? = null
            var discId: String? = null
            var regionWarning: String? = null
            val episodes = mutableListOf<DetectedEpisode>()

            for (i in 0 until count) {
                val item = subItems.getMediaAt(i) ?: continue
                val mrl = item.uri?.toString().orEmpty()
                if (volumeId.isNullOrBlank()) {
                    volumeId = item.getMeta(IMedia.Meta.Title)?.trim()?.takeIf { it.isNotEmpty() }
                }
                if (discId.isNullOrBlank()) {
                    discId = readMetaExtra(item, "laser-disc-id")?.trim()?.takeIf { it.isNotEmpty() }
                }
                if (regionWarning.isNullOrBlank()) {
                    regionWarning = readMetaExtra(item, "laser-region")?.trim()?.takeIf { it.isNotEmpty() }
                }
                if (episodes.isEmpty()) {
                    val rawEpisodes = readMetaExtra(item, "laser-episodes").orEmpty()
                    episodes.addAll(parseEpisodesMeta(rawEpisodes))
                }

                when {
                    mrl.startsWith("laser/dvd://") -> menuMrl = mrl
                    mrl.startsWith("laser/dvdsimple://") -> noMenuMrl = mrl
                }
                item.release()
            }
            subItems.release()

            if (menuMrl == null && noMenuMrl == null) {
                return@withContext DiscClassificationResult.NoDisc
            }

            Log.i(TAG, "DVD identifié : volumeId=$volumeId discId=$discId episodes=${episodes.size}")
            DiscClassificationResult.Success(
                ClassifiedDisc(
                    volumeId = volumeId,
                    discId = discId,
                    regionWarning = regionWarning,
                    menuMrl = menuMrl,
                    noMenuMrl = noMenuMrl,
                    episodes = episodes,
                ),
            )
        } catch (e: Exception) {
            Log.e(TAG, "Erreur classification DVD", e)
            DiscClassificationResult.Error(e.message ?: "Erreur inconnue")
        } finally {
            dirMedia.release()
        }
    }

    private suspend fun awaitParse(media: Media): Boolean = suspendCancellableCoroutine { cont ->
        val listener = IMedia.EventListener { event ->
            if (event.type == IMedia.Event.ParsedChanged) {
                val status = event.parsedStatus
                if (status != IMedia.ParsedStatus.Skipped && cont.isActive) {
                    media.setEventListener(null)
                    cont.resume(status == IMedia.ParsedStatus.Done)
                }
            }
        }
        media.setEventListener(listener)
        cont.invokeOnCancellation {
            media.setEventListener(null)
        }
        val started = media.parseAsync(IMedia.Parse.ParseNetwork, 20_000)
        if (!started && cont.isActive) {
            media.setEventListener(null)
            cont.resume(false)
        }
    }

    /**
     * Appelle IMedia.getMetaExtra(String) exposé par le patch liblaser dans libvlcjni
     * (et retourne null proprement lorsque l'app tourne avec libvlc-all EAP de secours).
     */
    private fun readMetaExtra(media: IMedia, key: String): String? =
        try {
            val method = media.javaClass.getMethod("getMetaExtra", String::class.java)
            method.invoke(media, key) as? String
        } catch (_: Exception) {
            null
        }

    companion object {
        /**
         * Parse le format "title:durationMs" ligne par ligne remonté par laser.c.
         */
        internal fun parseEpisodesMeta(raw: String): List<DetectedEpisode> =
            raw.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .mapNotNull { line ->
                    val parts = line.split(':', ',', '\t')
                    val title = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: return@mapNotNull null
                    val dur = parts.getOrNull(1)?.trim()?.toLongOrNull() ?: 0L
                    DetectedEpisode(dvdTitle = title, durationMs = dur)
                }
                .toList()
    }
}
