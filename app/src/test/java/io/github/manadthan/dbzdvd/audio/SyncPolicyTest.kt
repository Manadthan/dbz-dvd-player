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
    fun defaultV21ThresholdsAreContinuityFirst() {
        val policy = SyncPolicy()
        // Zone morte élargie (100 ms, dans la bande ±100-150 ms acceptée par la V2) + seuil dur
        // + confirmation multi-ticks (V2), plage de nudge limitée à ±3 % (V2.1).
        assertEquals(100L, policy.deadbandMs)
        assertEquals(500L, policy.hardSeekThresholdMs)
        assertEquals(3, policy.hardSeekConfirmTicks)
    }

    @Test
    fun deadbandHoldsNominalSpeed() {
        val policy = SyncPolicy(driftAlpha = 1.0) // sans lissage pour ce test de valeur exacte
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)

        // Est video à t=1_100 -> 10_100 ms ; target FLAC = 10_100 + 120 = 10_220 ms
        val action = policy.evaluate(
            wallClockMs = 1_100L,
            flacPositionMs = 10_210L, // drift = +10 ms (< 80 ms deadband V2)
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

        // Target FLAC = 10_120 ms ; FLAC est à 10_020 ms -> drift = +100 ms (>= zone morte 100 ms)
        // V2.1 : une mesure isolée ne corrige pas (confirmation 2 ticks) -> 1er tick HoldNominal.
        val a1 = policy.evaluate(
            wallClockMs = 1_000L,
            flacPositionMs = 10_020L,
            episode = singleTitleEp,
            track = frTrack,
        )
        assertTrue(a1 is SyncAction.HoldNominal)
        // 2e tick consécutif hors zone morte : NudgeSpeed.
        val action = policy.evaluate(
            wallClockMs = 1_200L,
            flacPositionMs = 10_220L, // drift = +100 ms à nouveau
            episode = singleTitleEp,
            track = frTrack,
        )
        assertTrue(action is SyncAction.NudgeSpeed)
        val nudge = action as SyncAction.NudgeSpeed
        // horizon 8 s : ratio = 100/8000 = 0,0125 -> quantifié à 1,5 % -> vitesse 1,015
        assertEquals(1.015f, nudge.speed, 1e-5f)
        assertEquals(100L, nudge.driftMs)
    }

    @Test
    fun largeDriftTriggersHardSeek() {
        val policy = SyncPolicy(driftAlpha = 1.0, hardSeekConfirmTicks = 1)
        policy.onVlcTimeChanged(vlcTimeMs = 50_000L, wallClockMs = 2_000L)

        val action = policy.evaluate(
            wallClockMs = 2_000L,
            flacPositionMs = 10_000L,
            episode = singleTitleEp,
            track = frTrack,
        )
        assertTrue(action is SyncAction.HardSeek)
        val hs = action as SyncAction.HardSeek
        assertEquals(50_120L, hs.targetFlacMs)
        assertEquals(40_120L, hs.driftMs)
        assertEquals("sustained-behind", hs.reason)
    }

    @Test
    fun hardSeekRequiresConsecutiveConfirmedTicks() {
        val policy = SyncPolicy(driftAlpha = 1.0) // confirmation par défaut : 3 ticks
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)

        // drift soutenu ~+600..1000 ms : les 2 premiers ticks ne doivent PAS faire de HardSeek
        val a1 = policy.evaluate(1_000L, 9_520L, singleTitleEp, frTrack) // raw +600
        val a2 = policy.evaluate(1_200L, 9_520L, singleTitleEp, frTrack) // raw +800
        assertFalse(a1 is SyncAction.HardSeek)
        assertFalse(a2 is SyncAction.HardSeek)
        // 3e tick consécutif hors seuil (+ corroboration du brut >= 250 ms) : HardSeek confirmé
        val a3 = policy.evaluate(1_400L, 9_520L, singleTitleEp, frTrack) // raw +1000
        assertTrue(a3 is SyncAction.HardSeek)
        assertEquals(3, (a3 as SyncAction.HardSeek).confirmedTicks)
    }

    @Test
    fun singleSpikeNeverTriggersHardSeek() {
        val policy = SyncPolicy(driftAlpha = 1.0) // confirmation 3 ticks par défaut
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)

        // Pic isolé de +1000 ms (tick 1) puis retour à 0 : jamais de HardSeek.
        val a1 = policy.evaluate(1_000L, 9_120L, singleTitleEp, frTrack)
        assertFalse(a1 is SyncAction.HardSeek) // oob=1 < 3
        val a2 = policy.evaluate(1_200L, 10_320L, singleTitleEp, frTrack) // raw 0 -> oob retombe à 0
        assertTrue(a2 is SyncAction.HoldNominal)
        repeat(5) {
            val a = policy.evaluate(1_400L + 200L * it, 10_520L + 200L * it, singleTitleEp, frTrack)
            assertFalse(a is SyncAction.HardSeek)
        }
    }

    @Test
    fun cooldownAfterWaitBlocksImmediateRetrigger() {
        val policy = SyncPolicy(driftAlpha = 1.0, hardSeekConfirmTicks = 1)
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)

        // Tick 1 : drift +1000 -> HardSeek ; le moteur applique un Wait de 500 ms.
        val a1 = policy.evaluate(1_000L, 9_120L, singleTitleEp, frTrack)
        assertTrue(a1 is SyncAction.HardSeek)
        policy.noteWaitIssued(durationMs = 500L, rawDriftMs = 1_000L, wallClockMs = 1_000L)

        // Pendant wait + stabilisation (cooldown jusqu'à 2700 ms), même avec un drift brut
        // toujours à +1000 ms, AUCUNE nouvelle correction dure : c'est la fin de la boucle
        // « le moteur réagit à sa propre correction ».
        val a2 = policy.evaluate(1_200L, 9_320L, singleTitleEp, frTrack)
        val a3 = policy.evaluate(2_600L, 10_720L, singleTitleEp, frTrack)
        assertFalse(a2 is SyncAction.HardSeek)
        assertTrue(a3 is SyncAction.NudgeSpeed)
        // Cooldown écoulé : une dérive soutenue re-déclenche bien un HardSeek.
        val a4 = policy.evaluate(2_800L, 10_920L, singleTitleEp, frTrack)
        assertTrue(a4 is SyncAction.HardSeek)
    }

    @Test
    fun beginSeekResetsFilterAndCooldownBlocksRetriggerAfterSeek() {
        val policy = SyncPolicy(driftAlpha = 1.0, hardSeekConfirmTicks = 1)
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)

        val a1 = policy.evaluate(1_000L, 9_120L, singleTitleEp, frTrack)
        assertTrue(a1 is SyncAction.HardSeek)
        // Le moteur émet le seek (suivi) puis constate l'atterrissage à t=1_600.
        policy.beginSeek(targetMs = 20_120L, positionAtIssueMs = 9_120L, rawDriftMs = 1_000L, wallClockMs = 1_000L)
        policy.onSeekLanded(1_600L)

        // Le FLAC a sauté à 20_120 ms : drift brut énorme (-9200 ms), mais on est en cooldown
        // post-seek -> aucune correction dure (sinon boucle de seeks successifs).
        val a2 = policy.evaluate(1_800L, 20_120L, singleTitleEp, frTrack)
        assertFalse(a2 is SyncAction.HardSeek)
        assertEquals(0, policy.diagnostics(1_800L).outOfBandTicks)
        assertTrue(policy.diagnostics(1_800L).cooldownRemainingMs > 0L)
    }

    @Test
    fun trackedSeekIsNotValidatedByStaleReadyState() {
        val policy = SyncPolicy()
        // Petit seek (100 ms) : l'ancienne position est DANS la tolérance de la cible.
        policy.beginSeek(targetMs = 10_100L, positionAtIssueMs = 10_000L, rawDriftMs = 100L, wallClockMs = 1_000L)
        // Position inchangée (état READY obsolète, seek pas encore appliqué) : PAS arrivé.
        assertFalse(policy.hasSeekLanded(10_000L))
        // La position a réellement bougé (>= SEEK_MIN_MOVE_MS) et est dans la tolérance : arrivé.
        assertTrue(policy.hasSeekLanded(10_060L))

        // Seek passé par BUFFERING : pas d'exigence de déplacement, juste la tolérance.
        policy.clearSeekTracking()
        policy.beginSeek(targetMs = 20_000L, positionAtIssueMs = 10_000L, rawDriftMs = 10_000L, wallClockMs = 1_000L)
        policy.noteSeekBuffering()
        assertTrue(policy.seekWentThroughBuffering())
        assertTrue(policy.hasSeekLanded(19_900L))
        assertFalse(policy.hasSeekLanded(10_000L))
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
    fun flacVeryAheadBeyondWaitCapSeeks() {
        // Avance > maxWaitMs (2 s) : une pause de 2,5 s serait un trou audible -> seek.
        val c = SyncPolicy().planHardCorrection(targetFlacMs = 60_000L, driftMs = -2_500L, seekLatencyEstimateMs = 900L)
        assertEquals(HardCorrection.Seek(60_000L + 900L + 150L), c)
    }

    @Test
    fun flacBehindSeeksAheadByMeasuredLatency() {
        val c = SyncPolicy().planHardCorrection(targetFlacMs = 60_000L, driftMs = 5_000L, seekLatencyEstimateMs = 900L)
        assertEquals(HardCorrection.Seek(60_000L + 900L + 150L), c)
    }

    @Test
    fun bufferedSeekTargetNeedsNoLatencyCompensation() {
        // Seek dans la zone déjà bufferisée (latence 0 passée par l'appelant) : marge seule.
        val c = SyncPolicy().planHardCorrection(targetFlacMs = 60_000L, driftMs = 5_000L, seekLatencyEstimateMs = 0L)
        assertEquals(HardCorrection.Seek(60_000L + 150L), c)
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
    fun seekLatencyEstimateUsesEmaAlphaWhenProvided() {
        val policy = SyncPolicy()
        // EMA alpha=0,35 (mesures bufferisées uniquement côté moteur) : 400 -> 505 avec 700 ms.
        val est = policy.updateSeekLatencyEstimate(400L, 700L, 50L, 3_000L, alpha = 0.35)
        assertEquals(505L, est)
        // Plancher : le résultat ne descend jamais sous minMs.
        assertEquals(50L, policy.updateSeekLatencyEstimate(50L, 0L, 50L, 3_000L, alpha = 0.35))
    }

    @Test
    fun singleNoiseSpikeIsSmoothedAndDoesNotHardSeek() {
        val policy = SyncPolicy() // driftAlpha = 0,3 par défaut
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)
        // target = 10_120 ; FLAC à 9_120 -> drift brut +1000 ms (gros pic de bruit / blocage
        // vidéo) : le pic isolé ne fait PAS de HardSeek.
        val a1 = policy.evaluate(1_000L, 9_120L, singleTitleEp, frTrack)
        assertFalse(a1 is SyncAction.HardSeek)
        // Tick suivant revenu à la normale (raw 0) : toujours pas de HardSeek.
        val a2 = policy.evaluate(1_200L, 10_320L, singleTitleEp, frTrack)
        assertFalse(a2 is SyncAction.HardSeek)
    }

    @Test
    fun sustainedDriftStillTriggersHardSeekAfterSmoothing() {
        val policy = SyncPolicy() // driftAlpha = 0,3 par défaut
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)
        // drift soutenu de +1000 ms : l'EMA converge vers 1000 >= 500 -> HardSeek après
        // confirmation (3 ticks consécutifs hors seuil).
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
        // V2.1 : confirmation 2 ticks hors zone morte avant le 1er nudge.
        policy.evaluate(1_000L, 9_920L, singleTitleEp, frTrack)
        val action = policy.evaluate(1_200L, 10_120L, singleTitleEp, frTrack) // drift +200 ms
        assertTrue(action is SyncAction.NudgeSpeed)
        val speed = (action as SyncAction.NudgeSpeed).speed
        assertTrue("speed=$speed", speed > 1.005f && speed <= 1.03f)
    }

    @Test
    fun diagnosticsExposeRawSmoothedDriftAndCooldown() {
        val policy = SyncPolicy(driftAlpha = 1.0, hardSeekConfirmTicks = 1)
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)
        val action = policy.evaluate(1_000L, 9_120L, singleTitleEp, frTrack) // raw +1000
        assertTrue(action is SyncAction.HardSeek)
        policy.noteWaitIssued(durationMs = 500L, rawDriftMs = 1_000L, wallClockMs = 1_000L)

        val d = policy.diagnostics(1_600L)
        assertEquals(1_000L, d.rawDriftMs)
        assertEquals(0, d.outOfBandTicks)
        assertEquals(1_100L, d.cooldownRemainingMs) // 2700 - 1600
        assertFalse(d.seekTracked)
    }

    @Test
    fun aberrantDriftSpikeIsRejectedAndDoesNotCorruptEma() {
        // Log V2 ligne 150 : rawDrift=108493 ms sur un tick, puis drift lissé à 32497 ms.
        // V2.1 : la mesure aberrante ne doit PAS être injectée dans l'EMA.
        val policy = SyncPolicy() // driftAlpha = 0,3
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)
        // Amorçage + régime normal (raw 0) : target à t = 10_120 + (t - 1_000).
        repeat(5) { i ->
            val w = 1_000L + 200L * i
            policy.evaluate(w, 10_120L + (w - 1_000L), singleTitleEp, frTrack)
        }
        // Tick aberrant : rawDrift = +108493 ms d'un seul coup.
        val spikeWall = 2_000L
        val spikeTarget = 10_120L + (spikeWall - 1_000L) // 11_120
        val action = policy.evaluate(spikeWall, spikeTarget - 108_493L, singleTitleEp, frTrack)
        val d = policy.diagnostics(spikeWall)
        assertEquals(108_493L, d.rawDriftMs)
        assertFalse(action is SyncAction.HardSeek)
        assertTrue(action is SyncAction.HoldNominal) // aucune correction sur la mesure aberrante
        assertEquals(1, d.rejectedOutliers)
        // Le lissé n'a PAS bougé : la mesure aberrante n'a pas contaminé l'EMA.
        assertEquals(0L, d.smoothedDriftMs)
        // Tick suivant revenu à la normale : toujours pas de HardSeek, compteur d'outliers remis à 0.
        val w2 = spikeWall + 200L
        val a2 = policy.evaluate(w2, 10_120L + (w2 - 1_000L), singleTitleEp, frTrack)
        assertFalse(a2 is SyncAction.HardSeek)
        assertEquals(1, policy.diagnostics(w2).rejectedOutliers) // cumulé depuis le début
        assertEquals(0L, policy.diagnostics(w2).smoothedDriftMs)
    }

    @Test
    fun persistentDriftJumpIsReanchoredAfterAcceptTicks() {
        // Un saut qui persiste 10 ticks (2 s) n'est plus un pic : dérive réelle soutenue,
        // le filtre se réancre dessus (sinon un vrai gros écart resterait indéfiniment rejeté).
        val policy = SyncPolicy()
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)
        policy.evaluate(1_000L, 10_120L, singleTitleEp, frTrack) // amorçage, raw 0
        var last: SyncAction = SyncAction.HoldNominal(1.0f)
        repeat(10) { i ->
            val w = 1_200L + 200L * i
            val target = 10_120L + (w - 1_000L)
            last = policy.evaluate(w, target - 5_000L, singleTitleEp, frTrack) // raw +5000 soutenu
        }
        val d = policy.diagnostics(3_000L)
        assertEquals(9, d.rejectedOutliers) // 9 rejets, le 10e tick réancre le filtre
        assertEquals(5_000L, d.smoothedDriftMs)
        assertFalse(last is SyncAction.HardSeek) // oob remis à 0 au réancrage, confirmation = 3 ticks
    }

    @Test
    fun confirmedTimelineDiscontinuityReanchorsFilterImmediately() {
        val policy = SyncPolicy()
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)
        policy.evaluate(1_000L, 10_120L, singleTitleEp, frTrack) // amorçage, raw 0
        // Sans notification, un gros saut est rejeté comme outlier :
        policy.evaluate(1_200L, 10_320L - 9_000L, singleTitleEp, frTrack) // raw +9000 -> rejeté
        assertEquals(1, policy.diagnostics(1_200L).rejectedOutliers)
        // Discontinuité confirmée (ex. onPositionDiscontinuity ExoPlayer) : réancrage immédiat.
        policy.noteTimelineDiscontinuity("exo-reason=1")
        policy.evaluate(1_400L, 10_520L - 9_000L, singleTitleEp, frTrack) // raw +9000 -> accepté
        val d = policy.diagnostics(1_400L)
        assertEquals(9_000L, d.smoothedDriftMs)
        assertEquals(1, d.rejectedOutliers) // pas de nouveau rejet après la discontinuité
        assertEquals("exo-reason=1", d.lastDiscontinuityReason)
    }

    @Test
    fun resetAfterUserSeekReanchorsFilterOnNextEvaluate() {
        // Seek utilisateur vidéo : reset() puis le prochain evaluate prend le drift brut comme
        // vérité (vrai changement de position préservé, jamais rejeté comme outlier).
        val policy = SyncPolicy(driftAlpha = 1.0, hardSeekConfirmTicks = 1)
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)
        policy.evaluate(1_000L, 10_120L, singleTitleEp, frTrack)
        policy.reset()
        policy.onVlcTimeChanged(vlcTimeMs = 300_000L, wallClockMs = 1_200L)
        val action = policy.evaluate(1_200L, 10_120L, singleTitleEp, frTrack) // raw +290_000
        val d = policy.diagnostics(1_200L)
        assertEquals(0, d.rejectedOutliers)
        assertEquals(290_000L, d.smoothedDriftMs)
        assertTrue(action is SyncAction.HardSeek)
        assertEquals("sustained-behind", (action as SyncAction.HardSeek).reason)
    }

    @Test
    fun nudgeHysteresisPreventsOscillationAroundDeadband() {
        val policy = SyncPolicy(driftAlpha = 1.0)
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)
        fun evalAt(wall: Long, raw: Long): SyncAction {
            val target = 10_120L + (wall - 1_000L)
            return policy.evaluate(wall, target - raw, singleTitleEp, frTrack)
        }
        // +100 ms (>= deadband 100) : 1er tick = HoldNominal (confirmation 2 ticks), 2e = NudgeSpeed.
        assertTrue(evalAt(1_000L, 100L) is SyncAction.HoldNominal)
        assertTrue(evalAt(1_200L, 100L) is SyncAction.NudgeSpeed)
        // Retour à +60 ms (entre 50 et 100) : hystérésis -> on RESTE en NudgeSpeed.
        assertTrue(evalAt(1_400L, 60L) is SyncAction.NudgeSpeed)
        // +40 ms (< deadband - hystérésis = 50) : sortie de zone -> HoldNominal.
        assertTrue(evalAt(1_600L, 40L) is SyncAction.HoldNominal)
        // Re-sortie à +100 ms : de nouveau 1 tick de confirmation, pas de NudgeSpeed immédiat
        // (pas d'oscillation autour de la zone morte).
        assertTrue(evalAt(1_800L, 100L) is SyncAction.HoldNominal)
        assertTrue(evalAt(2_000L, 100L) is SyncAction.NudgeSpeed)
    }

    @Test
    fun hardSeekNeedsRawCorroborationAtDecidingTick() {
        val policy = SyncPolicy(driftAlpha = 0.3) // confirmation 3 ticks par défaut
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)
        fun evalAt(wall: Long, raw: Long): SyncAction {
            val target = 10_120L + (wall - 1_000L)
            return policy.evaluate(wall, target - raw, singleTitleEp, frTrack)
        }
        evalAt(1_000L, 1_000L) // amorçage : lissé = 1000, oob=1
        evalAt(1_200L, 1_000L) // oob=2
        // 3e tick hors seuil MAIS drift BRUT faible (+200 ms < 250 ms de corroboration) :
        // le HardSeek est bloqué, le lissé seul ne suffit pas.
        assertFalse(evalAt(1_400L, 200L) is SyncAction.HardSeek)
        // Tick suivant avec brut corroborant : HardSeek confirmé.
        assertTrue(evalAt(1_600L, 1_000L) is SyncAction.HardSeek)
    }

    @Test
    fun nudgeRangeIsCappedAtThreePercent() {
        // V2.1 : plage de correction limitée à ±3 % (au lieu de ±5 %). Capacité vérifiée :
        // 3 % x 5 s d'intervalle min entre changements = 150 ms de rattrapage par intervalle,
        // >= dérive max induite par la vitesse (3 % = 30 ms/s x 5 s = 150 ms).
        val policy = SyncPolicy(driftAlpha = 1.0)
        policy.onVlcTimeChanged(vlcTimeMs = 10_000L, wallClockMs = 1_000L)
        policy.evaluate(1_000L, 5_120L, singleTitleEp, frTrack) // raw +5000, amorçage
        val action = policy.evaluate(1_200L, 5_320L, singleTitleEp, frTrack) // raw +5000, 2e tick
        assertTrue(action is SyncAction.NudgeSpeed)
        assertEquals(1.03f, (action as SyncAction.NudgeSpeed).speed, 1e-5f)
    }
}
