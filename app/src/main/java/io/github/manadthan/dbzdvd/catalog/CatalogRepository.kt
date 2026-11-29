package io.github.manadthan.dbzdvd.catalog

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import kotlinx.serialization.json.Json

private const val TAG = "DbzDvd/Catalog"
private const val CUSTOM_CATALOG_FILENAME = "pony_canyon_catalog.json"
private const val DEFAULT_ASSET_CATALOG = "default_catalog.json"

/**
 * Charge le catalogue des DVD Pony Canyon et résout les fichiers FLAC externes
 * (VF & JP Broadcast TV) dans le dossier SAF sélectionné par l'utilisateur
 * (stockage interne ou carte microSD).
 */
class CatalogRepository(private val context: Context) {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    @Volatile
    private var cachedCatalog: DvdCatalog? = null

    fun loadCatalog(flacTreeUri: Uri?): DvdCatalog {
        // 1. Priorité au fichier pony_canyon_catalog.json placé dans le dossier utilisateur (modifiable sans recompiler)
        if (flacTreeUri != null) {
            val root = DocumentFile.fromTreeUri(context, flacTreeUri)
            val customFile = root?.findFile(CUSTOM_CATALOG_FILENAME)
            if (customFile != null && customFile.isFile) {
                try {
                    context.contentResolver.openInputStream(customFile.uri)?.bufferedReader()?.use { reader ->
                        val parsed = json.decodeFromString<DvdCatalog>(reader.readText())
                        cachedCatalog = parsed
                        Log.i(TAG, "Catalogue utilisateur chargé (${parsed.discs.size} disques)")
                        return parsed
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Erreur lecture $CUSTOM_CATALOG_FILENAME, repli sur le catalogue embarqué", e)
                }
            }
        }

        // 2. Repli sur le catalogue embarqué dans assets/default_catalog.json
        cachedCatalog?.let { return it }
        return try {
            context.assets.open(DEFAULT_ASSET_CATALOG).bufferedReader().use { reader ->
                val parsed = json.decodeFromString<DvdCatalog>(reader.readText())
                cachedCatalog = parsed
                parsed
            }
        } catch (e: Exception) {
            Log.e(TAG, "Impossible de charger le catalogue embarqué", e)
            DvdCatalog()
        }
    }

    fun invalidateCache() {
        cachedCatalog = null
    }

    /**
     * Résout un chemin relatif (ex: "FR/DBZ_001_FR_dragon_box_synced_Team_Mirolo.flac"
     * ou "JP_BROADCAST/DBZ_001_JP_broadcast_tv.flac") dans l'arborescence SAF choisie.
     * Si le sous-dossier exact n'existe pas, tente aussi une recherche directe par nom de fichier à la racine.
     */
    fun resolveFlacUri(flacTreeUri: Uri?, relativePath: String): Uri? {
        flacTreeUri ?: return null
        val root = DocumentFile.fromTreeUri(context, flacTreeUri) ?: return null
        val segments = relativePath.trim('/').split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null

        var current: DocumentFile? = root
        for (segment in segments) {
            current = current?.findFile(segment)
            if (current == null) break
        }
        if (current != null && current.isFile) return current.uri

        // Repli : fichier placé directement à la racine du dossier FLAC
        val fileName = segments.last()
        return root.findFile(fileName)?.takeIf { it.isFile }?.uri
    }

    /**
     * Découverte automatique par numéro d'épisode si aucun catalogue JSON personnalisé
     * n'est encore renseigné pour le volume inséré (ex: DBZ_001_FR...flac / DBZ_001_JP...flac).
     */
    fun discoverTracksForEpisode(flacTreeUri: Uri?, episodeNumber: Int): List<ExternalAudioTrack> {
        flacTreeUri ?: return emptyList()
        val root = DocumentFile.fromTreeUri(context, flacTreeUri) ?: return emptyList()
        val epTag = "%03d".format(episodeNumber)
        val tracks = mutableListOf<ExternalAudioTrack>()

        fun scanDir(dir: DocumentFile, prefix: String) {
            for (child in dir.listFiles()) {
                val name = child.name ?: continue
                if (child.isDirectory) {
                    if (prefix.isEmpty()) scanDir(child, "$name/")
                    continue
                }
                if (!name.endsWith(".flac", ignoreCase = true)) continue
                if (!name.contains(epTag)) continue

                val lower = (prefix + name).lowercase()
                when {
                    ("jp" in lower || "jap" in lower || "broadcast" in lower || "vo" in lower) &&
                        tracks.none { it.id == "jp_broadcast_tv" } -> {
                        tracks.add(
                            ExternalAudioTrack(
                                id = "jp_broadcast_tv",
                                label = "Japonais Broadcast TV (FLAC)",
                                lang = "ja",
                                audioFile = "$prefix$name",
                            ),
                        )
                    }
                    ("fr" in lower || "vf" in lower || "mirolo" in lower) &&
                        tracks.none { it.id == "fr_vf" } -> {
                        tracks.add(
                            ExternalAudioTrack(
                                id = "fr_vf",
                                label = "Français (VF FLAC)",
                                lang = "fr",
                                audioFile = "$prefix$name",
                            ),
                        )
                    }
                }
            }
        }

        scanDir(root, "")
        return tracks.sortedBy { if (it.id == "fr_vf") 0 else 1 }
    }
}
