package io.github.manadthan.dbzdvd.catalog

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class CatalogModelsTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun parsesMultiFlacCatalogAndResolvesDiscAndEpisodes() {
        val raw = """
            {
              "schema_version": 1,
              "discs": [
                {
                  "disc_id": "abc123",
                  "volume_id": "DRAGON_BALL_Z_1",
                  "volume_number": 1,
                  "episodes": [
                    {
                      "episode": 1,
                      "dvd_title": 1,
                      "title_start_ms": 0,
                      "title_end_ms": 1440000,
                      "external_audio_tracks": [
                        { "id": "fr_vf", "label": "VF", "lang": "fr", "audio_file": "FR/001.flac", "offset_ms": 50 },
                        { "id": "jp_broadcast_tv", "label": "JP TV", "lang": "ja", "audio_file": "JP/001.flac", "offset_ms": -30 }
                      ]
                    },
                    {
                      "episode": 2,
                      "dvd_title": 1,
                      "title_start_ms": 1440000,
                      "title_end_ms": 2880000,
                      "external_audio_tracks": [
                        { "id": "fr_vf", "label": "VF", "lang": "fr", "audio_file": "FR/002.flac" }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val catalog = json.decodeFromString<DvdCatalog>(raw)
        val discById = catalog.findDisc("ABC123", null)
        assertNotNull(discById)
        assertEquals(1, discById!!.volumeNumber)

        val discByVol = catalog.findDisc(null, "DRAGON_BALL_Z_1")
        assertNotNull(discByVol)

        val ep1 = discByVol!!.resolveEpisode(dvdTitle = 1, timeMs = 300_000L)
        assertEquals(1, ep1?.episode)
        assertEquals(2, ep1?.externalAudioTracks?.size)

        val ep2 = discByVol.resolveEpisode(dvdTitle = 1, timeMs = 1_500_000L)
        assertEquals(2, ep2?.episode)
    }
}
