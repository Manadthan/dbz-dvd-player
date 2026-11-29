package io.github.manadthan.dbzdvd.catalog

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Catalogue complet des 49 DVD japonais Dragon Ball Z (Pony Canyon)
 * et de leurs pistes audio FLAC externes associées (VF, JP Broadcast TV, etc.).
 */
@Serializable
data class DvdCatalog(
    @SerialName("schema_version") val schemaVersion: Int = 1,
    @SerialName("default_track_preference")
    val defaultTrackPreference: List<String> = listOf("fr_vf", "jp_broadcast_tv", "dvd_original"),
    val discs: List<DiscEntry> = emptyList(),
) {
    /**
     * Identifie le DVD inséré en priorité par DISC_ID_META, puis par label UDF volume_id.
     */
    fun findDisc(discId: String?, volumeId: String?): DiscEntry? {
        if (!discId.isNullOrBlank()) {
            discs.firstOrNull { it.discId.equals(discId, ignoreCase = true) }?.let { return it }
        }
        if (!volumeId.isNullOrBlank()) {
            discs.firstOrNull { it.volumeId.equals(volumeId, ignoreCase = true) }?.let { return it }
        }
        return null
    }

    fun findDiscByVolume(volumeNumber: Int?): DiscEntry? =
        volumeNumber?.let { n -> discs.firstOrNull { it.volumeNumber == n } }
}

/**
 * Structure réelle des DVD Pony Canyon DBZ (constatée via `lsdvd -c` sur le Vol. 18) :
 *  - Title 1 : Play All (6 épisodes avec OP/ED, 32 chapitres)
 *  - Title 2 : mode "Story/Marathon" (6 épisodes SANS OP/ED)
 *  - Titles 3..8 : les 6 épisodes individuels (Ch1 OP 1:49, Ch2 Partie A, Ch3 Partie B,
 *    Ch4 ED 1:36, Ch5 Jikai Yokoku 0:30.7, Ch6 cellule de fin 0.5 s)
 */
object PonyCanyonLayout {
    const val PLAY_ALL_TITLE = 1
    const val MARATHON_TITLE = 2
    const val FIRST_EPISODE_TITLE = 3
    const val EPISODES_PER_VOLUME = 6
    const val TOTAL_EPISODES = 291
    const val TOTAL_VOLUMES = 49
    /** Durée de l'opening "Cha-La Head-Cha-La" (chapitre 1 de chaque titre épisode). */
    const val OPENING_MS = 109_000L

    /** Index 1..6 de l'épisode sur le disque, ou null pour Play All / Marathon / menus. */
    fun episodeIndexForTitle(dvdTitle: Int): Int? =
        (dvdTitle - FIRST_EPISODE_TITLE + 1).takeIf { it in 1..EPISODES_PER_VOLUME }

    /** Ex: Vol. 18, Title 3 -> épisode 103. */
    fun episodeNumber(volumeNumber: Int, dvdTitle: Int): Int? {
        if (volumeNumber !in 1..TOTAL_VOLUMES) return null
        val idx = episodeIndexForTitle(dvdTitle) ?: return null
        return ((volumeNumber - 1) * EPISODES_PER_VOLUME + idx).takeIf { it in 1..TOTAL_EPISODES }
    }

    private val trailingNumber = Regex("""(?<!\d)(\d{1,2})(?!.*\d)""")

    /** Extrait le n° de volume d'un label UDF / nom d'ISO ("DRAGON_BALL_Z_18", "Dragonball Z 18.iso"). */
    fun parseVolumeNumber(label: String?): Int? {
        if (label.isNullOrBlank()) return null
        val base = label.substringBeforeLast('.').takeIf { label.endsWith(".iso", true) } ?: label
        return trailingNumber.find(base)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..TOTAL_VOLUMES }
    }
}

@Serializable
data class DiscEntry(
    @SerialName("disc_id") val discId: String? = null,
    @SerialName("volume_id") val volumeId: String? = null,
    @SerialName("volume_number") val volumeNumber: Int,
    val title: String = "",
    val episodes: List<EpisodeMapping> = emptyList(),
) {
    /**
     * Résout l'épisode en cours à partir du numéro de titre DVD (base 1) et du timestamp
     * courant (pour supporter aussi bien "1 titre = 1 épisode" que le mode "Play All").
     */
    fun resolveEpisode(dvdTitle: Int, timeMs: Long): EpisodeMapping? {
        val candidates = episodes.filter { it.dvdTitle == dvdTitle }
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates.first()
        return candidates.firstOrNull { ep ->
            timeMs >= ep.titleStartMs && (ep.titleEndMs == null || timeMs < ep.titleEndMs)
        } ?: candidates.lastOrNull { timeMs >= it.titleStartMs }
    }
}

@Serializable
data class EpisodeMapping(
    val episode: Int,
    @SerialName("dvd_title") val dvdTitle: Int,
    @SerialName("title_start_ms") val titleStartMs: Long = 0L,
    @SerialName("title_end_ms") val titleEndMs: Long? = null,
    @SerialName("external_audio_tracks")
    val externalAudioTracks: List<ExternalAudioTrack> = emptyList(),
)

/**
 * Une piste audio FLAC externe sélectionnable (ex: VF Team Mirolo, JP Broadcast TV).
 */
@Serializable
data class ExternalAudioTrack(
    val id: String,
    val label: String,
    val lang: String,
    @SerialName("audio_file") val audioFile: String,
    @SerialName("offset_ms") val offsetMs: Long = 0L,
    @SerialName("rate_factor") val rateFactor: Double = 1.0,
    @SerialName("segment_offsets") val segmentOffsets: List<SegmentOffset> = emptyList(),
) {
    /**
     * Retourne l'offset effectif en millisecondes pour une position donnée dans l'épisode.
     * Prend en compte d'éventuelles corrections après un eyecatch / changement de segment.
     */
    fun effectiveOffsetMs(episodeLocalMs: Long, userAdjustmentMs: Long = 0L): Long {
        val segmentOverride = segmentOffsets
            .asSequence()
            .filter { episodeLocalMs >= it.fromVideoMs }
            .maxByOrNull { it.fromVideoMs }
            ?.offsetMs
        return (segmentOverride ?: offsetMs) + userAdjustmentMs
    }
}

@Serializable
data class SegmentOffset(
    @SerialName("from_video_ms") val fromVideoMs: Long,
    @SerialName("offset_ms") val offsetMs: Long,
)

/**
 * Représente la piste audio activement sélectionnée dans le lecteur.
 */
sealed interface ActiveAudioSelection {
    /** Piste audio originale du DVD (toujours forcée automatiquement dans les menus). */
    data object DvdOriginal : ActiveAudioSelection

    /** Une piste audio FLAC externe (VF, JP Broadcast TV, etc.). */
    data class ExternalFlac(val track: ExternalAudioTrack) : ActiveAudioSelection
}
