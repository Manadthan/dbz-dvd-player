package io.github.manadthan.dbzdvd.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoFilterConfigTest {

    @Test
    fun generatesExpectedLibVlcOptions() {
        val cfg = VideoFilterConfig.fromPreset(VideoFilterPreset.DRAGON_BOX_BALANCED)
        val options = cfg.toVlcMediaOptions(limitDriveSpeed2x = true)

        assertTrue(":mediacodec-exclude=mpgv" in options)
        assertTrue(":deinterlace=1" in options)
        assertTrue(":deinterlace-mode=yadif" in options)
        assertTrue(":laser-speed=2" in options)
    }

    @Test
    fun dvdMenuModeDisablesOverscanAndScanlinesForAccurateTouchMapping() {
        val crt = VideoFilterConfig.fromPreset(VideoFilterPreset.CRT_90S)
        assertTrue(crt.overscan > 0f)
        assertTrue(crt.scanlineStrength > 0f)

        val menuSafe = crt.forDvdMenu()
        assertEquals(0f, menuSafe.overscan, 1e-6f)
        assertEquals(0f, menuSafe.scanlineStrength, 1e-6f)
    }
}
