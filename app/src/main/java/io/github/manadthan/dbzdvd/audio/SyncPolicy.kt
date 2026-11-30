package io.github.manadthan.dbzdvd.audio

import io.github.manadthan.dbzdvd.catalog.EpisodeMapping
import io.github.manadthan.dbzdvd.catalog.ExternalAudioTrack
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Décision d'asservissement produite par la boucle PLL toutes les ~200 ms.
 */
sealed interface SyncAction {
    /** Dans la zone morte (< [SyncPolicy.deadbandMs]) : vitesse nominale, aucune correction. */
    data class HoldNominal(val speed: Float) : SyncAction

    /** Dérive modérée : ajustement de vitesse proportionnel (0,5..5 %, pitch conservé), sans clic audio. */
    data class NudgeSpeed(val speed: Float, val driftMs: Long) : SyncAction

    /**
     * Écart soutenu confirmé : |drift lissé| >= [SyncPolicy.hardSeekThresholdMs] pendant
     * [confirmedTicks] ticks consécutifs, hors période de stabilisation post-correction.
     * [driftMs] = drift BRUT au moment de la décision (télémétrie), [smoothedDriftMs] = drift
     * lissé qui a déclenché la décision, [reason] = motif exact ("sustained-behind"/"sustained-ahead").
     */
    data class HardSeek(
        val targetFlacMs: Long,
        val driftMs: Long,
        val smoothedDriftMs: Long,
        val confirmedTicks: Int,
        val reason: String,
    ) : SyncAction
}

/**
 * Instantané de diagnostic de la PLL, destiné à sync.log :
 * drift brut vs lissé, ticks consécutifs hors seuil, cooldown restant, état du seek suivi.
 */
data class SyncDiagnostics(
    val rawDriftMs: Long = 0L,
    val smoothedDriftMs: Long = 0L,
    val outOfBandTicks: Int = 0,
    val cooldownRemainingMs: Long = 0L,
    val seekTracked: Boolean = false,
    val seekWentThroughBuffering: Boolean = false,
    /** Ticks consécutifs hors zone morte (confirmation avant toute correction de vitesse, V2.1). */
    val nudgeTicks: Int = 0,
    /** Mesures de drift brut rejetées comme aberrantes depuis le dernier réancrage (V2.1). */
    val rejectedOutliers: Int = 0,
    /** Motif de la dernière discontinuité de timeline confirmée (V2.1), null si aucune. */
    val lastDiscontinuityReason: String? = null,
)

/**
 * Horloge vidéo interpolée + politique PLL 3 zones pour synchroniser un lecteur FLAC
 * (VF ou JP Broadcast TV) sur le flux DVD-Video lu par libVLC 4.
 *
 * V2 (stabilité) : la continuité audio prime sur la précision instantanée —
 *  - zone morte élargie (80 ms) : aucune correction (donc aucun vidage Sonic) sous ce seuil ;
 *  - HardSeek sur dérive SOUTENUE uniquement : seuil 500 ms sur le drift lissé, confirmé
 *    pendant [hardSeekConfirmTicks] ticks consécutifs (hystérésis anti-pic) ;
 *  - cooldown post-correction ([postCorrectionStabilizeMs]) : jamais de nouvelle correction
 *    dure tant qu'une précédente (seek ou wait) n'est pas stabilisée, et le filtre EMA du
 *    drift est réinitialisé à chaque correction pour ne pas réagir à ses propres corrections ;
 *  - suivi de seek avec génération : un seek n'est "arrivé" que si la position a réellement
 *    bougé (ou si le seek est passé par BUFFERING), ce qui empêche un état READY obsolète
 *    de valider prématurément un nouveau seek.
 *
 * V2.1 (réduction des saccades audio, sans toucher à la synchro V2) :
 *  - hystérésis de la zone de correction douce ([nudgeHysteresisMs]) : une fois entré en nudge,
 *    on y reste jusqu'à |drift| < deadband - nudgeHysteresis -> plus d'oscillation autour de
 *    la zone morte (chaque changement de PlaybackParameters re-vide le pipeline Sonic) ;
 *  - aucune correction de vitesse sur une mesure isolée : [minNudgeConfirmTicks] ticks
 *    consécutifs hors zone morte sont exigés avant un NudgeSpeed ;
 *  - plage de correction limitée à ±[maxNudgeRatio] (3 %) : avec un intervalle min de 5 s entre
 *    deux changements côté moteur, 3 % x 5 s = 150 ms de rattrapage par intervalle, ce qui
 *    couvre la dérive max induite par la vitesse elle-même (3 % = 30 ms/s x 5 s = 150 ms) ;
 *    au-delà, seule une dérive soutenue confirmée mène au HardSeek ;
 *  - protection du filtre contre les mesures aberrantes : un saut de drift brut
 *    |raw - lissé| > [outlierJumpMs] (ex. rawDrift=108493 ms sur un seul tick du log) n'est PAS
 *    injecté dans l'EMA ; les vraies discontinuités de timeline ([noteTimelineDiscontinuity],
 *    [reset] après un seek utilisateur) réamorcent proprement le filtre sur la mesure brute ;
 *    un saut qui persiste [outlierAcceptAfterTicks] ticks est une dérive réelle -> réancrage ;
 *  - HardSeek : en plus des [hardSeekConfirmTicks] ticks hors seuil sur le drift lissé, le drift
 *    BRUT au tick de décision doit corroborer ([hardSeekRawCorroborationMs]) : une mesure isolée
 *    ou un filtre contaminé ne peut pas déclencher de recalage dur.
 *
 * Pure Kotlin sans dépendance Android afin d'être facilement testable unitairement.
 */
class SyncPolicy(
    /**
     * Zone morte : sous ce |drift| lissé, vitesse nominale (aucune correction, donc pas de
     * Sonic). 100 ms reste dans la bande ±100-150 ms de dérive acceptée par la V2.
     */
    val deadbandMs: Long = 100L,
    /**
     * Seuil de recalage dur sur le drift LISSÉ, confirmé [hardSeekConfirmTicks] ticks de suite.
     * En dessous, rattrapage par la vitesse seule : avec Sonic (pitch conservé) un changement
     * de vitesse est inaudible, alors qu'un seek/wait coupe le son.
     */
    val hardSeekThresholdMs: Long = 500L,
    /** Nombre de ticks consécutifs hors seuil exigés avant un HardSeek (hystérésis anti-pic). */
    val hardSeekConfirmTicks: Int = 3,
    /**
     * Période de stabilisation après une correction dure (seek ou wait) : pendant ce délai,
     * [evaluate] ne renvoie jamais de HardSeek (rattrapage doux par la vitesse uniquement).
     */
    private val postCorrectionStabilizeMs: Long = 1_200L,
    private val nudgeRatio: Double = 0.005, // ±0,5 % minimum
    /**
     * Plage de correction limitée (V2.1) : ±3 % max au lieu de ±5 % (pitch conservé par Sonic).
     * Capacité de compensation vérifiée : à ±3 % pendant l'intervalle min de 5 s entre deux
     * changements, on rattrape 150 ms par intervalle, soit exactement la dérive max que la
     * vitesse peut induire (3 % = 30 ms/s x 5 s). Une dérive plus rapide n'est de toute façon
     * pas corrigeable en vitesse : elle relève du HardSeek confirmé (500 ms x 3 ticks).
     */
    private val maxNudgeRatio: Double = 0.03, // ±3 % max (pitch conservé par Sonic)
    /** Horizon de rattrapage doux : ratio = |drift| / horizon (borné). */
    private val nudgeHorizonMs: Double = 8_000.0,
    /**
     * Au-delà de cet écart, un TimeChanged est un vrai saut (chapitre, seek) -> réancrage.
     * En dessous, c'est du jitter / un événement livré en retard -> simple lissage, sinon
     * un seul événement en retard faisait reculer l'horloge et déclenchait un recalage dur.
     */
    private val reanchorThresholdMs: Long = 1_000L,
    /**
     * Clamp du delta appliqué à chaque événement de lissage : un TimeChanged livré en retard
     * ou en rafale (thread principal occupé par un seek SAF de 400-1000 ms) ne doit pas
     * déplacer l'ancre de plus de ±35 ms (0,35 x 100 ms) par événement, sinon l'horloge vidéo
     * estimée saute de plusieurs centaines de ms et la PLL déclenche un recalage dur.
     */
    private val maxSmoothDeltaMs: Long = 100L,
    /**
     * EMA appliquée au drift à chaque tick (200 ms) AVANT toute décision de zone. Le drift brut
     * est bruité (±100-300 ms à la seconde : jitter des TimeChanged livrés en rafale, à-coups de
     * currentPosition ExoPlayer, vidage Sonic à chaque changement de vitesse) : décider sur le
     * drift brut provoquait des seeks/waits toutes les 1-2 s (coupures). On ne recalage que sur
     * une dérive soutenue ET confirmée. 1.0 = pas de lissage (tests).
     */
    private val driftAlpha: Double = 0.3,
    /**
     * Hystérésis de la zone de correction douce (V2.1) : une fois en nudge, on y reste jusqu'à
     * |drift| < deadbandMs - nudgeHysteresisMs -> aucune oscillation autour de la zone morte
     * (le retour à la vitesse nominale côté moteur teste deadbandMs / 2, cohérent avec 50 ms).
     */
    private val nudgeHysteresisMs: Long = 50L,
    /**
     * Ticks consécutifs hors zone morte exigés avant toute correction de vitesse (V2.1) :
     * une mesure isolée ne déclenche jamais de changement de PlaybackParameters.
     */
    private val minNudgeConfirmTicks: Int = 2,
    /**
     * Saut de drift brut considéré comme aberrant (V2.1 ; log : rawDrift=108493 ms sur un tick,
     * puis drift lissé à 32497 ms) : |raw - lissé| > outlierJumpMs -> la mesure n'est PAS
     * injectée dans l'EMA. Les vraies discontinuités (seek utilisateur via [reset], seek FLAC /
     * transition via [noteTimelineDiscontinuity]) réamorcent le filtre ; un saut persistant
     * [outlierAcceptAfterTicks] ticks consécutifs est une dérive réelle soutenue -> réancrage.
     */
    private val outlierJumpMs: Long = 2_000L,
    private val outlierAcceptAfterTicks: Int = 10,
    /**
     * Corroboration du drift BRUT exigée au tick de décision d'un HardSeek (V2.1) : en plus des
     * [hardSeekConfirmTicks] ticks hors seuil sur le drift lissé, il faut |rawDrift| >= cette
     * valeur, pour qu'une mesure isolée contradictoire bloque le recalage dur.
     */
    private val hardSeekRawCorroborationMs: Long = hardSeekThresholdMs / 2,
) {
    private var anchorVideoMs: Long = 0L
    private var anchorWallMs: Long = 0L
    private var anchored: Boolean = false
    private var smoothedDriftMs: Long = 0L
    private var lastRawDriftMs: Long = 0L
    private var outOfBandTicks: Int = 0
    private var hardCooldownUntilWallMs: Long = 0L
    private var seekTracker: SeekTracker? = null
    /** V2.1 : amorçage du filtre de drift — false après [reset]/[noteTimelineDiscontinuity] :
     *  le prochain [evaluate] réamorce le lissé sur le drift brut (vérité confirmée). */
    private var filterPrimed: Boolean = false
    /** V2.1 : hystérésis de la zone de nudge + confirmation multi-ticks avant correction. */
    private var nudgeZone: Boolean = false
    private var softOutTicks: Int = 0
    /** V2.1 : rejet des mesures de drift aberrantes (protection de l'EMA). */
    private var consecutiveOutliers: Int = 0
    private var rejectedOutliers: Int = 0
    private var lastDiscontinuityReason: String? = null

    /**
     * Faux quand la vidéo est en pause ou bloquée (buffering DVD) : l'horloge interpolée ne doit
     * PAS avancer avec le wall-clock pendant un blocage, sinon la cible FLAC dérive de toute la
     * durée du blocage -> faux drift positif -> seek dur inutile au réveil.
     */
    private var videoRunning: Boolean = true

    /** Seek suivi (génération) : cible, position au moment de l'émission, passage par BUFFERING. */
    private class SeekTracker(
        val targetMs: Long,
        val positionAtIssueMs: Long,
        var wentThroughBuffering: Boolean = false,
    )

    companion object {
        /**
         * Tolérance « seek arrivé » : la position FLAC est considérée comme ayant atteint la
         * cible du seek quand elle est à ±[SEEK_LANDED_TOLERANCE_MS] de celle-ci. Conservée à
         * 250 ms : à un tick près (200 ms) après le READY, la position a pu avancer d'environ
         * 210 ms à vitesse max, et un hard seek vise toujours à plusieurs centaines de ms de
         * l'ancienne position. La protection contre un READY obsolète n'est PAS faite en
         * réduisant cette tolérance (un seek instantané atterrit exactement sur sa cible) :
         * elle est faite par [SEEK_MIN_MOVE_MS] + le suivi de génération ([beginSeek]).
         */
        const val SEEK_LANDED_TOLERANCE_MS = 250L
        /**
         * Déplacement minimal exigé quand le seek n'est PAS passé par BUFFERING (seek instantané,
         * état resté READY) : sans cela, une ancienne position proche de la cible (petit seek)
         * serait validée prématurément par un état READY obsolète.
         */
        const val SEEK_MIN_MOVE_MS = 50L
    }

    fun reset() {
        anchored = false
        anchorVideoMs = 0L
        anchorWallMs = 0L
        smoothedDriftMs = 0L
        lastRawDriftMs = 0L
        outOfBandTicks = 0
        hardCooldownUntilWallMs = 0L
        seekTracker = null
        // V2.1 : seek utilisateur / sortie de menu -> le prochain evaluate réamorce le filtre
        // sur le drift brut (vrai changement de position, préservé tel quel).
        filterPrimed = false
        nudgeZone = false
        softOutTicks = 0
        consecutiveOutliers = 0
        rejectedOutliers = 0
        lastDiscontinuityReason = null
    }

    /**
     * V2.1 : une discontinuité RÉELLE de la timeline FLAC a été observée (signalée par
     * ExoPlayer `onPositionDiscontinuity` : seek, transition de période, repositionnement du
     * renderer audio) : le prochain [evaluate] réamorce le filtre de drift sur la mesure brute
     * au lieu de la rejeter comme outlier -> réancrage propre après une discontinuité confirmée.
     */
    fun noteTimelineDiscontinuity(reason: String) {
        lastDiscontinuityReason = reason
        filterPrimed = false
    }

    /**
     * Met à jour l'ancre à chaque événement libVLC MediaPlayer.Event.TimeChanged.
     */
    fun onVlcTimeChanged(vlcTimeMs: Long, wallClockMs: Long) {
        if (!anchored) {
            anchorVideoMs = vlcTimeMs
            anchorWallMs = wallClockMs
            anchored = true
            return
        }
        val predicted = estimateVideoMs(wallClockMs)
        val delta = vlcTimeMs - predicted
        if (abs(delta) >= reanchorThresholdMs) {
            // Saut brutal (seek, changement de chapitre) : réancrage immédiat.
            anchorVideoMs = vlcTimeMs
        } else {
            // Filtre passe-bas (EMA 35 %) pour lisser le jitter des callbacks libVLC,
            // delta clampé à ±maxSmoothDeltaMs pour absorber les événements tardifs/rafale.
            val clampedDelta = delta.coerceIn(-maxSmoothDeltaMs, maxSmoothDeltaMs)
            anchorVideoMs = predicted + (clampedDelta * 0.35).roundToLong()
        }
        anchorWallMs = wallClockMs
    }

    /**
     * Fige/défige l'horloge vidéo. En pause/blocage : on capture l'estimation courante comme
     * temps vidéo figé. Au réveil : on repart de ce point (anchorWallMs = now) ; le prochain
     * TimeChanged ré-ancrera si besoin.
     */
    fun setVideoRunning(running: Boolean, wallClockMs: Long) {
        if (running == videoRunning) return
        if (running) {
            videoRunning = true
            anchorWallMs = wallClockMs
        } else {
            if (anchored) anchorVideoMs = estimateVideoMs(wallClockMs)
            videoRunning = false
        }
    }

    fun estimateVideoMs(wallClockMs: Long): Long {
        if (!anchored) return 0L
        if (!videoRunning) return anchorVideoMs
        return anchorVideoMs + (wallClockMs - anchorWallMs).coerceAtLeast(0L)
    }

    /**
     * Vrai si un seek vers [seekTargetMs] est réellement arrivé : la position courante du
     * lecteur FLAC est à moins de [toleranceMs] de la cible.
     */
    fun hasSeekLanded(
        seekTargetMs: Long,
        currentPositionMs: Long,
        toleranceMs: Long = SEEK_LANDED_TOLERANCE_MS,
    ): Boolean = abs(currentPositionMs - seekTargetMs) <= toleranceMs

    /**
     * Vrai si le seek SUIVI ([beginSeek]) est réellement arrivé. Outre la tolérance de position,
     * exige — quand le seek n'est pas passé par BUFFERING (état resté READY, seek potentiellement
     * instantané) — que la position ait bougé d'au moins [SEEK_MIN_MOVE_MS] depuis l'émission :
     * un ancien état READY ne peut ainsi pas valider prématurément un nouveau seek.
     */
    fun hasSeekLanded(currentPositionMs: Long): Boolean {
        val t = seekTracker ?: return true
        if (!hasSeekLanded(t.targetMs, currentPositionMs)) return false
        if (!t.wentThroughBuffering && abs(currentPositionMs - t.positionAtIssueMs) < SEEK_MIN_MOVE_MS) return false
        return true
    }

    /**
     * Démarre le suivi d'un seek émis en lecture : mémorise la cible et la position au moment de
     * l'émission, réinitialise le filtre EMA du drift sur le drift brut courant et le compteur de
     * confirmation (le moteur ne doit pas réagir à sa propre correction -> boucle de seeks).
     */
    fun beginSeek(targetMs: Long, positionAtIssueMs: Long, rawDriftMs: Long, wallClockMs: Long) {
        seekTracker = SeekTracker(targetMs, positionAtIssueMs)
        smoothedDriftMs = rawDriftMs
        outOfBandTicks = 0
        softOutTicks = 0
        consecutiveOutliers = 0
        filterPrimed = true
    }

    /** Le seek suivi est passé par BUFFERING (données non bufferisées -> vraie latence SAF). */
    fun noteSeekBuffering() {
        seekTracker?.wentThroughBuffering = true
    }

    /** Vrai si le seek suivi est passé par BUFFERING. */
    fun seekWentThroughBuffering(): Boolean = seekTracker?.wentThroughBuffering == true

    /**
     * Le seek suivi a atterri : démarre la période de stabilisation (cooldown) pendant laquelle
     * aucune nouvelle correction dure ne sera décidée.
     */
    fun onSeekLanded(wallClockMs: Long) {
        hardCooldownUntilWallMs = wallClockMs + postCorrectionStabilizeMs
    }

    /** Arrête le suivi du seek courant (seek consommé ou annulé). */
    fun clearSeekTracking() {
        seekTracker = null
    }

    /**
     * Une pause volontaire (Wait) vient d'être appliquée : réinitialise le filtre EMA et le
     * compteur de confirmation, et bloque toute correction dure pendant la durée du wait
     * + la période de stabilisation (évite de réagir au propre wait qu'on vient de poser).
     */
    fun noteWaitIssued(durationMs: Long, rawDriftMs: Long, wallClockMs: Long) {
        smoothedDriftMs = rawDriftMs
        outOfBandTicks = 0
        softOutTicks = 0
        consecutiveOutliers = 0
        hardCooldownUntilWallMs = wallClockMs + durationMs + postCorrectionStabilizeMs
    }

    /** Instantané de diagnostic pour sync.log. */
    fun diagnostics(wallClockMs: Long): SyncDiagnostics = SyncDiagnostics(
        rawDriftMs = lastRawDriftMs,
        smoothedDriftMs = smoothedDriftMs,
        outOfBandTicks = outOfBandTicks,
        cooldownRemainingMs = (hardCooldownUntilWallMs - wallClockMs).coerceAtLeast(0L),
        seekTracked = seekTracker != null,
        seekWentThroughBuffering = seekWentThroughBuffering(),
        nudgeTicks = softOutTicks,
        rejectedOutliers = rejectedOutliers,
        lastDiscontinuityReason = lastDiscontinuityReason,
    )

    /** EMA de la latence de seek mesurée, clampée dans [minMs, maxMs]. alpha = 0,5 -> moyenne 50/50. */
    fun updateSeekLatencyEstimate(
        currentEstimateMs: Long,
        measuredMs: Long,
        minMs: Long,
        maxMs: Long,
        alpha: Double = 0.5,
    ): Long = (currentEstimateMs * (1.0 - alpha) + measuredMs * alpha)
        .roundToLong()
        .coerceIn(minMs, maxMs)

    /**
     * Calcule la position cible exacte dans le fichier FLAC actif.
     */
    fun computeTargetFlacMs(
        estimatedVideoMs: Long,
        episode: EpisodeMapping,
        track: ExternalAudioTrack,
        userOffsetAdjustmentMs: Long = 0L,
    ): Long {
        val episodeLocalMs = (estimatedVideoMs - episode.titleStartMs).coerceAtLeast(0L)
        val offsetMs = track.effectiveOffsetMs(episodeLocalMs, userOffsetAdjustmentMs)
        val scaled = (episodeLocalMs * track.rateFactor).roundToLong()
        return (scaled + offsetMs).coerceAtLeast(0L)
    }

    /**
     * Évalue l'action PLL à appliquer au lecteur FLAC (Media3 ExoPlayer).
     */
    fun evaluate(
        wallClockMs: Long,
        flacPositionMs: Long,
        episode: EpisodeMapping,
        track: ExternalAudioTrack,
        userOffsetAdjustmentMs: Long = 0L,
    ): SyncAction {
        val estVideoMs = estimateVideoMs(wallClockMs)
        val targetMs = computeTargetFlacMs(estVideoMs, episode, track, userOffsetAdjustmentMs)
        val rawDriftMs = targetMs - flacPositionMs // > 0 : FLAC en retard, < 0 : FLAC en avance
        lastRawDriftMs = rawDriftMs

        if (!filterPrimed) {
            // Premier échantillon après amorçage (démarrage, [reset] sur seek utilisateur,
            // [noteTimelineDiscontinuity]) : le drift brut courant est la vérité -> réamorçage
            // propre du filtre, aucune mesure rejetée.
            smoothedDriftMs = rawDriftMs
            outOfBandTicks = 0
            softOutTicks = 0
            consecutiveOutliers = 0
            filterPrimed = true
        } else if (abs(rawDriftMs - smoothedDriftMs) > outlierJumpMs) {
            // V2.1 — protection du PLL contre les valeurs aberrantes (log : rawDrift=108493 ms
            // sur un tick, puis drift lissé à 32497 ms) : un saut brutal isolé n'est PAS injecté
            // dans l'EMA, la décision se prend sur le drift lissé inchangé. Si le même saut
            // persiste [outlierAcceptAfterTicks] ticks (2 s), c'est une dérive réelle soutenue
            // (pas un pic) : on réancre alors le filtre sur la mesure.
            consecutiveOutliers++
            if (consecutiveOutliers >= outlierAcceptAfterTicks) {
                // Saut soutenu (2 s) : dérive réelle, pas un pic -> réancrage du filtre.
                smoothedDriftMs = rawDriftMs
                outOfBandTicks = 0
                consecutiveOutliers = 0
            } else {
                rejectedOutliers++
            }
        } else {
            consecutiveOutliers = 0
            // Lissage du drift avant décision : on ne réagit qu'à une dérive soutenue, pas aux pics.
            smoothedDriftMs += (driftAlpha * (rawDriftMs - smoothedDriftMs)).roundToLong()
        }
        val drift = smoothedDriftMs
        val nominalSpeed = track.rateFactor.toFloat()

        // Stabilisation post-correction : jamais de HardSeek tant qu'une correction précédente
        // (seek/wait) n'est pas stabilisée — seulement un rattrapage doux par la vitesse.
        if (wallClockMs < hardCooldownUntilWallMs) {
            outOfBandTicks = 0
            return softAction(drift, rawDriftMs, nominalSpeed)
        }

        if (abs(drift) >= hardSeekThresholdMs) {
            // Hystérésis : un HardSeek exige plusieurs ticks consécutifs hors seuil, pas un pic,
            // ET (V2.1) la corroboration du drift BRUT au tick de décision : le lissé seul ne
            // suffit pas, une mesure isolée contradictoire bloque le recalage dur.
            outOfBandTicks++
            if (outOfBandTicks >= hardSeekConfirmTicks && abs(rawDriftMs) >= hardSeekRawCorroborationMs) {
                val reason = if (drift > 0) "sustained-behind" else "sustained-ahead"
                return SyncAction.HardSeek(targetMs, rawDriftMs, drift, outOfBandTicks, reason)
            }
        } else {
            outOfBandTicks = 0
        }
        return softAction(drift, rawDriftMs, nominalSpeed)
    }

    /**
     * Correction douce : vitesse nominale dans la zone morte, sinon nudge proportionnel
     * quantifié par pas de 0,5 % (chaque changement de PlaybackParameters vide le pipeline
     * Sonic d'ExoPlayer, on évite donc de changer de vitesse à chaque tick).
     * V2.1 : hystérésis de zone ([nudgeHysteresisMs]) + confirmation multi-ticks
     * ([minNudgeConfirmTicks]) — aucune correction de vitesse sur une mesure isolée.
     */
    private fun softAction(drift: Long, rawDriftMs: Long, nominalSpeed: Float): SyncAction {
        if (nudgeZone) {
            // Hystérésis de sortie : on reste en correction douce jusqu'à rentrer sous
            // deadband - nudgeHysteresis, sinon on oscillerait autour de la zone morte.
            if (abs(drift) < deadbandMs - nudgeHysteresisMs) {
                nudgeZone = false
                softOutTicks = 0
                return SyncAction.HoldNominal(nominalSpeed)
            }
        } else if (abs(drift) >= deadbandMs) {
            softOutTicks++
            if (softOutTicks < minNudgeConfirmTicks) return SyncAction.HoldNominal(nominalSpeed)
            nudgeZone = true
        } else {
            softOutTicks = 0
            return SyncAction.HoldNominal(nominalSpeed)
        }
        val rawRatio = (abs(drift) / nudgeHorizonMs).coerceIn(nudgeRatio, maxNudgeRatio)
        val ratio = (Math.round(rawRatio / nudgeRatio) * nudgeRatio).coerceIn(nudgeRatio, maxNudgeRatio)
        return if (drift > 0) {
            SyncAction.NudgeSpeed((nominalSpeed * (1.0 + ratio)).toFloat(), rawDriftMs)
        } else {
            SyncAction.NudgeSpeed((nominalSpeed * (1.0 - ratio)).toFloat(), rawDriftMs)
        }
    }

    /**
     * Stratégie de recalage pour un gros écart confirmé (zone HardSeek), sans boucle de seeks :
     *  - FLAC en avance (drift < 0) de moins de [maxWaitMs] : simple pause de |drift| ms
     *    (aucun seek, aucune latence SAF, décision en ~1 tick audio) ;
     *  - FLAC en retard (ou très en avance) : seek compensé de la latence estimée + marge.
     * Le [seekLatencyEstimateMs] fourni par l'appelant vaut 0 quand la cible est dans la zone
     * déjà bufferisée (seek instantané : aucune compensation de latence).
     */
    fun planHardCorrection(
        targetFlacMs: Long,
        driftMs: Long,
        seekLatencyEstimateMs: Long,
        maxWaitMs: Long = 2_000L,
        seekMarginMs: Long = 150L,
    ): HardCorrection = if (driftMs < 0 && -driftMs <= maxWaitMs) {
        HardCorrection.Wait(-driftMs)
    } else {
        HardCorrection.Seek((targetFlacMs + seekLatencyEstimateMs + seekMarginMs).coerceAtLeast(0L))
    }
}

sealed interface HardCorrection {
    /** Mettre le FLAC en pause pendant [durationMs] puis reprendre. */
    data class Wait(val durationMs: Long) : HardCorrection

    /** Seek vers [seekToMs], déjà compensé de la latence de seek. */
    data class Seek(val seekToMs: Long) : HardCorrection
}
