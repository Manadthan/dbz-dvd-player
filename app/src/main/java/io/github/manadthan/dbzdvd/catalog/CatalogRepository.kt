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

        // Repli : recherche du nom de fichier à la racine puis dans les sous-dossiers (2 niveaux)
        val fileName = segments.last()
        fun search(dir: DocumentFile, depth: Int): Uri? {
            dir.findFile(fileName)?.takeIf { it.isFile }?.let { return it.uri }
            if (depth >= 2) return null
            return dir.listFiles().asSequence().filter { it.isDirectory }.firstNotNullOfOrNull { search(it, depth + 1) }
        }
        return search(root, 0)
    }

    /**
     * Découverte automatique par numéro d'épisode si aucun catalogue JSON personnalisé
     * n'est encore renseigné pour le volume inséré. Noms réels supportés :
     *  - VF  : "DBZ_103_FR_dragon_box_synced_Team_Mirolo.flac"
     *  - JP TV : "DBZ 103 - Fuji - R2J DVD video synced - HKB.flac"
     */
    fun discoverTracksForEpisode(flacTreeUri: Uri?, episodeNumber: Int): List<ExternalAudioTrack> {
        flacTreeUri ?: return emptyList()
        val root = DocumentFile.fromTreeUri(context, flacTreeUri) ?: return emptyList()
        val tracks = mutableListOf<ExternalAudioTrack>()

        fun scanDir(dir: DocumentFile, prefix: String, depth: Int) {
            for (child in dir.listFiles()) {
                val name = child.name ?: continue
                if (child.isDirectory) {
                    if (depth < 2) scanDir(child, "$prefix$name/", depth + 1)
                    continue
                }
                if (!name.endsWith(".flac", ignoreCase = true)) continue
                if (!matchesEpisode(name, episodeNumber)) continue

                when (classifyTrack(prefix + name)) {
                    "jp_broadcast_tv" -> if (tracks.none { it.id == "jp_broadcast_tv" }) tracks.add(
                        ExternalAudioTrack(
                            id = "jp_broadcast_tv",
                            label = "Japonais Broadcast TV (FLAC)",
                            lang = "ja",
                            audioFile = "$prefix$name",
                            offsetMs = DEFAULT_JP_TV_OFFSET_MS,
                        ),
                    )
                    "fr_vf" -> if (tracks.none { it.id == "fr_vf" }) tracks.add(
                        ExternalAudioTrack(
                            id = "fr_vf",
                            label = "Français (VF FLAC)",
                            lang = "fr",
                            audioFile = "$prefix$name",
                            offsetMs = DEFAULT_FR_VF_OFFSET_MS,
                        ),
                    )
                }
            }
        }

        scanDir(root, "", 0)
        return tracks.sortedBy { if (it.id == "fr_vf") 0 else 1 }
    }

    companion object {
        /** Offsets mesurés avec check_sync.py sur Vol. 18 Ép. 103 (à confirmer en lecture réelle). */
        const val DEFAULT_FR_VF_OFFSET_MS = -55L
        const val DEFAULT_JP_TV_OFFSET_MS = -180L

        /** "DBZ_103_..." ou "DBZ 103 - ..." : numéro isolé (pas 1103, ni le "2" de R2J). */
        fun matchesEpisode(fileName: String, episodeNumber: Int): Boolean {
            val re = Regex("""(?<![0-9A-Za-z])0*$episodeNumber(?![0-9])""")
            return re.containsMatchIn(fileName.substringBeforeLast('.'))
        }

        /** Classe une piste d'après son chemin relatif ; null si indéterminée. */
        fun classifyTrack(relativePath: String): String? {
            val tokens = relativePath.lowercase().split(Regex("""[^a-z0-9]+""")).filter { it.isNotEmpty() }.toSet()
            val jpKeys = setOf("jp", "jap", "japanese", "japonais", "broadcast", "fuji", "hkb", "r2j", "tv")
            val frKeys = setOf("fr", "vf", "french", "francais", "mirolo")
            return when {
                tokens.any { it in frKeys } -> "fr_vf"
                tokens.any { it in jpKeys } -> "jp_broadcast_tv"
                else -> null
            }
        }
    }
}
