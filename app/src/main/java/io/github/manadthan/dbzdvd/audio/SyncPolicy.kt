package io.github.manadthan.dbzdvd.audio

import io.github.manadthan.dbzdvd.catalog.EpisodeMapping
import io.github.manadthan.dbzdvd.catalog.ExternalAudioTrack
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Décision d'asservissement produite par la boucle PLL toutes les ~200 ms.
 */
sealed interface SyncAction {
    /** Dans la zone morte (< 45 ms) : vitesse nominale. */
    data class HoldNominal(val speed: Float) : SyncAction

    /** Dérive légère (45..800 ms) : ajustement de vitesse proportionnel (0,5..5 %, pitch conservé), sans clic audio. */
    data class NudgeSpeed(val speed: Float, val driftMs: Long) : SyncAction

    /** Écart important soutenu (>= 800 ms sur le drift lissé) : recalage dur (pause ou seek FLAC). */
    data class HardSeek(val targetFlacMs: Long, val driftMs: Long) : SyncAction
}

/**
 * Horloge vidéo interpolée + politique PLL 3 zones pour synchroniser un lecteur FLAC
 * (VF ou JP Broadcast TV) sur le flux DVD-Video lu par libVLC 4.
 *
 * Pure Kotlin sans dépendance Android afin d'être facilement testable unitairement.
 */
class SyncPolicy(
    private val deadbandMs: Long = 45L, // < seuil perceptible lip-sync : évite d'activer Sonic
    /**
     * Seek/wait seulement sur une dérive SOUTENUE >= 800 ms (décision sur le drift lissé, dont le
     * bruit est < ±150 ms). En dessous, rattrapage par la vitesse seule : avec Sonic (pitch
     * conservé) un changement de vitesse est inaudible, alors qu'un seek/wait coupe le son.
     */
    private val hardSeekThresholdMs: Long = 800L,
    private val nudgeRatio: Double = 0.005, // ±0,5 % minimum
    private val maxNudgeRatio: Double = 0.05, // ±5 % max (pitch conservé par Sonic)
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
     * drift brut avec un seuil dur à 250 ms provoquait un seek/wait toutes les 1-2 s (coupures).
     * On ne recalage que sur une dérive soutenue. 1.0 = pas de lissage (tests).
     */
    private val driftAlpha: Double = 0.3,
) {
    private var anchorVideoMs: Long = 0L
    private var anchorWallMs: Long = 0L
    private var anchored: Boolean = false
    private var smoothedDriftMs: Long = 0L
    /**
     * Faux quand la vidéo est en pause ou bloquée (buffering DVD) : l'horloge interpolée ne doit
     * PAS avancer avec le wall-clock pendant un blocage, sinon la cible FLAC dérive de toute la
     * durée du blocage -> faux drift positif -> seek dur inutile au réveil.
     */
    private var videoRunning: Boolean = true

    companion object {
        /**
         * Tolérance « seek arrivé » : la position FLAC est considérée comme ayant atteint la
         * cible du seek quand elle est à ±[SEEK_LANDED_TOLERANCE_MS] de celle-ci. Un hard seek
         * vise toujours à au moins ~400 ms de l'ancienne position, donc une position ancienne
         * ne peut pas être confondue avec un seek arrivé.
         */
        const val SEEK_LANDED_TOLERANCE_MS = 250L
    }

    fun reset() {
        anchored = false
        anchorVideoMs = 0L
        anchorWallMs = 0L
        smoothedDriftMs = 0L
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
     * lecteur FLAC est à moins de [toleranceMs] de la cible. Tant que ce n'est pas le cas,
     * mesurer la « latence » ne donnerait que le délai du tick PLL (<= 200 ms), clampé au
     * minimum : les seeks seraient compensés trop courts, le FLAC atterrirait en retard et
     * la PLL re-seekerait toutes les 1-2 s (coupures audibles).
     */
    fun hasSeekLanded(
        seekTargetMs: Long,
        currentPositionMs: Long,
        toleranceMs: Long = SEEK_LANDED_TOLERANCE_MS,
    ): Boolean = abs(currentPositionMs - seekTargetMs) <= toleranceMs

    /** Moyenne mobile (50/50) de la latence de seek mesurée, clampée dans [minMs, maxMs]. */
    fun updateSeekLatencyEstimate(currentEstimateMs: Long, measuredMs: Long, minMs: Long, maxMs: Long): Long =
        ((currentEstimateMs + measuredMs) / 2).coerceIn(minMs, maxMs)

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
        val driftMs = targetMs - flacPositionMs // > 0 : FLAC en retard, < 0 : FLAC en avance
        // Lissage du drift avant décision : on ne réagit qu'à une dérive soutenue, pas aux pics.
        smoothedDriftMs += (driftAlpha * (driftMs - smoothedDriftMs)).roundToLong()
        val drift = smoothedDriftMs
        val nominalSpeed = track.rateFactor.toFloat()
        // Quantifié par pas de 0,5 % : chaque changement de PlaybackParameters re-vide le
        // pipeline Sonic d'ExoPlayer, on évite donc de changer de vitesse à chaque tick.
        val rawRatio = (abs(drift) / nudgeHorizonMs).coerceIn(nudgeRatio, maxNudgeRatio)
        val ratio = (Math.round(rawRatio / nudgeRatio) * nudgeRatio).coerceIn(nudgeRatio, maxNudgeRatio)

        return when {
            abs(drift) < deadbandMs -> SyncAction.HoldNominal(nominalSpeed)
            abs(drift) >= hardSeekThresholdMs -> SyncAction.HardSeek(targetMs, driftMs) // ampleur réelle
            drift > 0 -> SyncAction.NudgeSpeed(
                speed = (track.rateFactor * (1.0 + ratio)).toFloat(),
                driftMs = driftMs,
            )
            else -> SyncAction.NudgeSpeed(
                speed = (track.rateFactor * (1.0 - ratio)).toFloat(),
                driftMs = driftMs,
            )
        }
    }

    /**
     * Stratégie de recalage pour un gros écart (zone HardSeek), sans boucle de seeks :
     *  - FLAC en avance (drift < 0) de moins de [maxWaitMs] : simple pause de |drift| ms
     *    (aucun seek, aucune latence, précision ~1 tick audio) ;
     *  - FLAC en retard (ou très en avance) : seek volontairement en avance de
     *    latence de seek estimée + marge, FLAC en pause ; la pause/attente finale absorbe le reste.
     */
    fun planHardCorrection(
        targetFlacMs: Long,
        driftMs: Long,
        seekLatencyEstimateMs: Long,
        maxWaitMs: Long = 3_000L,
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

    /** Seek (FLAC en pause) vers [seekToMs], déjà compensé de la latence de seek. */
    data class Seek(val seekToMs: Long) : HardCorrection
}
