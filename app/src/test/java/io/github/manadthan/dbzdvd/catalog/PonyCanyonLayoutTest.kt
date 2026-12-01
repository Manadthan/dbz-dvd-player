package io.github.manadthan.dbzdvd.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PonyCanyonLayoutTest {
    @Test
    fun titlesThreeToEightMapToEpisodes() {
        assertEquals(103, PonyCanyonLayout.episodeNumber(18, 3))
        assertEquals(108, PonyCanyonLayout.episodeNumber(18, 8))
        assertEquals(1, PonyCanyonLayout.episodeNumber(1, 3))
        assertNull(PonyCanyonLayout.episodeNumber(18, 1)) // Play All
        assertNull(PonyCanyonLayout.episodeNumber(18, 2)) // Marathon
        assertNull(PonyCanyonLayout.episodeNumber(18, 9))
    }

    @Test
    fun parsesVolumeNumberFromLabels() {
        assertEquals(18, PonyCanyonLayout.parseVolumeNumber("DRAGON_BALL_Z_18"))
        assertEquals(18, PonyCanyonLayout.parseVolumeNumber("DRAGONBALL_Z_18")) // label du disque Vol. 18 vu par libVLC (RP6)
        assertEquals(18, PonyCanyonLayout.parseVolumeNumber("Dragonball Z 18.iso"))
        assertEquals(7, PonyCanyonLayout.parseVolumeNumber("DBZ_VOL07"))
        assertNull(PonyCanyonLayout.parseVolumeNumber("DBZ"))
        assertNull(PonyCanyonLayout.parseVolumeNumber("DBZ_103"))
    }

    @Test
    fun matchesRealFlacFileNames() {
        val fr = "DBZ_103_FR_dragon_box_synced_Team_Mirolo.flac"
        val jp = "DBZ 103 - Fuji - R2J DVD video synced - HKB.flac"
        assertTrue(CatalogRepository.matchesEpisode(fr, 103))
        assertTrue(CatalogRepository.matchesEpisode(jp, 103))
        assertFalse(CatalogRepository.matchesEpisode(jp, 2))
        assertFalse(CatalogRepository.matchesEpisode(fr, 10))
        assertTrue(CatalogRepository.matchesEpisode("DBZ_001_FR.flac", 1))
        assertEquals("fr_vf", CatalogRepository.classifyTrack("Team_Mirolo_French/$fr"))
        assertEquals("jp_broadcast_tv", CatalogRepository.classifyTrack(jp))
    }
}
