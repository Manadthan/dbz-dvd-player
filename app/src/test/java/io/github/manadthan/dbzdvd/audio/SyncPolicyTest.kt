package io.github.manadthan.dbzdvd.audio

import io.github.manadthan.dbzdvd.catalog.EpisodeMapping
import io.github.manadthan.dbzdvd.catalog.ExternalAudioTrack
import io.github.manadthan.dbzdvd.catalog.SegmentOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPolicyTest {

    private val frTrack = ExternalAudioTrack(
        id = "fr_vf",
        label = "Français (VF FLAC)",
        lang = "fr",
        audioFile = "FR/DBZ_001_FR.flac",
        offsetMs = 120L,
        rateFactor = 1.0,
    )

    private val jpBroadcastTrack = ExternalAudioTrack(
        id = "jp_broadcast_tv",
        label = "Japonais Broadcast TV (FLAC)",
        lang = "ja",
        audioFile = "JP_BROADCAST/DBZ_001_JP_TV.flac",
        offsetMs = -40L,
        rateFactor = 1.0005,
        segmentOffsets = listOf(
            SegmentOffset(fromVideoMs = 600_000L, offsetMs = 110L),
        ),
    )

    private val singleTitleEp = EpisodeMapping(episode = 1, dvdTitle = 1, titleStartMs = 0L)
    private val playAllEp2 = EpisodeMapping(episode = 2, dvdTitle = 1, titleStartMs = 1_440_000L)

    @Test
    fun deadbandHoldsNominalSpeed() {
        val policy = SyncPolicy(driftAlpha = 1.0) // sans lissage pour ce test de valeur exacte
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)

        // Est video à t=1_100 -> 10_100 ms ; target FLAC = 10_100 + 120 = 10_220 ms
        val action = policy.evaluate(
            wallClockMs = 1_100L,
            flacPositionMs = 10_210L, // drift = +10 ms (< 20 ms deadband)
            episode = singleTitleEp,
            track = frTrack,
        )
        assertTrue(action is SyncAction.HoldNominal)
        assertEquals(1.0f, (action as SyncAction.HoldNominal).speed, 1e-5f)
    }

    @Test
    fun moderateLagNudgesSpeedUpWithoutHardSeek() {
        val policy = SyncPolicy(driftAlpha = 1.0)
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)

        // Target FLAC = 10_120 ms ; FLAC est à 10_060 ms -> drift = +60 ms
        val action = policy.evaluate(
            wallClockMs = 1_000L,
            flacPositionMs = 10_060L,
            episode = singleTitleEp,
            track = frTrack,
        )
        assertTrue(action is SyncAction.NudgeSpeed)
        val nudge = action as SyncAction.NudgeSpeed
        // horizon 8 s : ratio = 60/8000 = 0,0075 -> quantifié à 1 % -> vitesse 1,01
        assertEquals(1.01f, nudge.speed, 1e-5f)
        assertEquals(60L, nudge.driftMs)
    }

    @Test
    fun largeDriftTriggersHardSeek() {
        val policy = SyncPolicy(driftAlpha = 1.0)
        policy.onVlcTimeChanged(vlcTimeMs = 50_000L, wallClockMs = 2_000L)

        val action = policy.evaluate(
            wallClockMs = 2_000L,
            flacPositionMs = 10_000L,
            episode = singleTitleEp,
            track = frTrack,
        )
        assertTrue(action is SyncAction.HardSeek)
        assertEquals(50_120L, (action as SyncAction.HardSeek).targetFlacMs)
    }

    @Test
    fun jpBroadcastTrackAppliesRateFactorAndEyecatchSegmentOffset() {
        val policy = SyncPolicy()
        // Avant l'eyecatch (100_000 ms) : scaled = 100_050, offset = -40 -> 100_010 ms
        val beforeEyecatch = policy.computeTargetFlacMs(
            estimatedVideoMs = 100_000L,
            episode = singleTitleEp,
            track = jpBroadcastTrack,
        )
        assertEquals(100_010L, beforeEyecatch)

        // Après l'eyecatch (700_000 ms) : scaled = 700_350, segment offset = +110, userAdj = +20 -> 700_480 ms
        val afterEyecatch = policy.computeTargetFlacMs(
            estimatedVideoMs = 700_000L,
            episode = singleTitleEp,
            track = jpBroadcastTrack,
            userOffsetAdjustmentMs = 20L,
        )
        assertEquals(700_480L, afterEyecatch)
    }

    @Test
    fun playAllEpisodeSubtractsTitleStartOffset() {
        val policy = SyncPolicy()
        // Dans un titre Play All, l'épisode 2 démarre à 24:00 (1_440_000 ms)
        // À t_video = 1_450_000 ms -> episodeLocalMs = 10_000 ms + 120 ms offset = 10_120 ms
        val target = policy.computeTargetFlacMs(
            estimatedVideoMs = 1_450_000L,
            episode = playAllEp2,
            track = frTrack,
        )
        assertEquals(10_120L, target)
    }

    @Test
    fun flacAheadIsCorrectedByWaitingNotSeeking() {
        val c = SyncPolicy().planHardCorrection(targetFlacMs = 60_000L, driftMs = -400L, seekLatencyEstimateMs = 900L)
        assertEquals(HardCorrection.Wait(400L), c)
    }

    @Test
    fun flacBehindSeeksAheadByMeasuredLatency() {
        val c = SyncPolicy().planHardCorrection(targetFlacMs = 60_000L, driftMs = 5_000L, seekLatencyEstimateMs = 900L)
        assertEquals(HardCorrection.Seek(60_000L + 900L + 150L), c)
    }

    @Test
    fun lateTimeChangedEventIsSmoothedNotReanchored() {
        val policy = SyncPolicy()
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)
        // Événement livré 400 ms en retard (thread principal occupé) : la vidéo semble à
        // 10_250 alors que l'horloge prédit 10_650. Avant : réancrage brutal (-400 ms) ->
        // recalage dur audible. Maintenant : lissage, delta clampé à -100 ms -> -35 ms.
        policy.onVlcTimeChanged(vlcTimeMs = 10_250L, wallClockMs = 1_650L)
        assertEquals(10_650L - 35L, policy.estimateVideoMs(1_650L))
    }

    @Test
    fun largeSubReanchorJumpMovesAnchorByAtMost35MsPerEvent() {
        val policy = SyncPolicy()
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)
        // delta = +500 ms (< seuil de réancrage 1000 ms) : clampé à +100 ms -> ancre +35 ms
        // seulement, l'horloge vidéo ne saute pas et la PLL ne re-seek pas.
        policy.onVlcTimeChanged(vlcTimeMs = 10_750L, wallClockMs = 1_250L)
        assertEquals(10_250L + 35L, policy.estimateVideoMs(1_250L))
    }

    @Test
    fun realJumpStillReanchorsImmediately() {
        val policy = SyncPolicy()
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)
        policy.onVlcTimeChanged(vlcTimeMs = 300_000L, wallClockMs = 1_250L)
        assertEquals(300_000L, policy.estimateVideoMs(1_250L))
    }

    @Test
    fun seekIsLandedOnlyWhenPositionReachesTarget() {
        val policy = SyncPolicy()
        assertTrue(policy.hasSeekLanded(seekTargetMs = 10_000L, currentPositionMs = 10_000L))
        assertTrue(policy.hasSeekLanded(seekTargetMs = 10_000L, currentPositionMs = 10_200L))
        assertTrue(policy.hasSeekLanded(seekTargetMs = 10_000L, currentPositionMs = 9_800L))
        // Position encore à l'ancienne valeur (seek pas arrivé) : pas « landed ».
        assertFalse(policy.hasSeekLanded(seekTargetMs = 10_000L, currentPositionMs = 9_000L))
    }

    @Test
    fun seekLatencyEstimateRisesWithRealMeasurementInsteadOfStickingToMinimum() {
        val policy = SyncPolicy()
        // Avant : la mesure ne captait que le délai du tick PLL (<= 200 ms), clampé à 250 ms,
        // alors qu'un vrai seek SAF+FLAC fait ~600 ms -> seeks compensés trop courts.
        val est = policy.updateSeekLatencyEstimate(
            currentEstimateMs = 250L, measuredMs = 600L, minMs = 250L, maxMs = 3_000L,
        )
        assertEquals(425L, est)
        assertTrue(est > 250L)
        // Clamp haut et bas.
        assertEquals(3_000L, policy.updateSeekLatencyEstimate(2_900L, 9_000L, 250L, 3_000L))
        assertEquals(250L, policy.updateSeekLatencyEstimate(250L, 10L, 250L, 3_000L))
    }

    @Test
    fun singleNoiseSpikeIsSmoothedAndDoesNotHardSeek() {
        val policy = SyncPolicy() // driftAlpha = 0,3 par défaut
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)
        // target = 10_120 ; FLAC à 9_120 -> drift brut +1000 ms (gros pic de bruit / blocage
        // vidéo) : lissé à ~+300 ms < seuil 800 ms -> NudgeSpeed, PAS de HardSeek.
        val action = policy.evaluate(1_000L, 9_120L, singleTitleEp, frTrack)
        assertTrue(action is SyncAction.NudgeSpeed)
    }

    @Test
    fun sustainedDriftStillTriggersHardSeekAfterSmoothing() {
        val policy = SyncPolicy() // driftAlpha = 0,3 par défaut
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)
        // drift soutenu de +1000 ms : l'EMA converge vers 1000 >= 800 -> HardSeek après quelques ticks.
        var action: SyncAction = SyncAction.HoldNominal(1.0f)
        repeat(12) { action = policy.evaluate(1_000L, 9_120L, singleTitleEp, frTrack) }
        assertTrue(action is SyncAction.HardSeek)
    }

    @Test
    fun videoClockFreezesWhileVideoPausedOrBuffering() {
        val policy = SyncPolicy()
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)
        // Pause/blocage à t=1_500 : l'horloge vidéo est figée à 10_500 ms.
        policy.setVideoRunning(false, 1_500L)
        assertEquals(10_500L, policy.estimateVideoMs(1_500L))
        // Pendant le blocage, l'interpolation wall-clock ne doit PAS avancer.
        assertEquals(10_500L, policy.estimateVideoMs(5_000L))
        // Reprise à t=5_000 : on repart du point figé, pas du wall-clock écoulé.
        policy.setVideoRunning(true, 5_000L)
        assertEquals(10_500L, policy.estimateVideoMs(5_000L))
        assertEquals(10_800L, policy.estimateVideoMs(5_300L))
    }

    @Test
    fun driftUnderHardThresholdIsCaughtUpBySpeedNotCut() {
        val policy = SyncPolicy(driftAlpha = 1.0)
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)
        // Target = 10_120 ; FLAC à 9_920 -> drift = +200 ms : plus de coupure, vitesse accrue.
        val action = policy.evaluate(1_000L, 9_920L, singleTitleEp, frTrack)
        assertTrue(action is SyncAction.NudgeSpeed)
        val speed = (action as SyncAction.NudgeSpeed).speed
        assertTrue("speed=$speed", speed > 1.005f && speed <= 1.03f)
    }
}
