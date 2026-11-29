package io.github.manadthan.dbzdvd.video

/**
 * Modes de désentrelacement libVLC (Étage 1 CPU — 720x480 NTSC).
 */
enum class DeinterlaceMode(val vlcMode: String?) {
    OFF(null),
    YADIF("yadif"),
    YADIF_2X("yadif2x"),
    IVTC("ivtc"),
}

/**
 * Presets utilisateur de filtres vidéo à la volée (Étage 1 libVLC + Étage 2 shader GLSL).
 */
enum class VideoFilterPreset(val displayName: String) {
    PURIST("Puriste (Original)"),
    DRAGON_BOX_BALANCED("Dragon Box Balanced"),
    AMOLED_VIVID("AMOLED Vivid"),
    CRT_90S("CRT 90s"),
}

/**
 * Paramètres envoyés à libVLC et au shader fragment dbz_enhance.frag.
 */
data class VideoFilterConfig(
    val preset: VideoFilterPreset = VideoFilterPreset.DRAGON_BOX_BALANCED,
    val softwareMpeg2: Boolean = true,
    val deinterlace: DeinterlaceMode = DeinterlaceMode.YADIF,
    val useBicubic: Boolean = true,
    val overscan: Float = 0.02f,         // 2 % par défaut en lecture épisode (forcé à 0 % dans les menus DVD)
    val casStrength: Float = 0.35f,      // Netteté adaptative AMD CAS légère (préserve le grain 16 mm)
    val redGain: Float = 1.02f,          // Correction douce de la dérive verte Dragon Box / Pony Canyon
    val greenGain: Float = 0.96f,
    val blueGain: Float = 1.03f,
    val gamma: Float = 1.02f,
    val blackLift: Float = -0.01f,       // Noirs propres sur Super AMOLED
    val saturation: Float = 1.02f,
    val debandStrength: Float = 0.45f,
    val scanlineStrength: Float = 0.0f,
) {
    /**
     * Génère les options libVLC 4 correspondantes pour l'ouverture du média DVD.
     */
    fun toVlcMediaOptions(limitDriveSpeed2x: Boolean = true): List<String> = buildList {
        if (softwareMpeg2) {
            add(":mediacodec-exclude=mpgv")
        }
        if (deinterlace.vlcMode != null) {
            add(":deinterlace=1")
            add(":deinterlace-mode=${deinterlace.vlcMode}")
        } else {
            add(":deinterlace=0")
        }
        if (limitDriveSpeed2x) {
            add(":laser-speed=2")
        }
    }

    /**
     * Retourne une configuration sécurisée pendant la navigation dans les menus DVD
     * (overscan à 0 pour préserver la correspondance exacte des clics tactiles).
     */
    fun forDvdMenu(): VideoFilterConfig = copy(
        overscan = 0.0f,
        scanlineStrength = 0.0f,
    )

    companion object {
        fun fromPreset(preset: VideoFilterPreset): VideoFilterConfig = when (preset) {
            VideoFilterPreset.PURIST -> VideoFilterConfig(
                preset = preset,
                useBicubic = false,
                overscan = 0.0f,
                casStrength = 0.0f,
                redGain = 1.0f,
                greenGain = 1.0f,
                blueGain = 1.0f,
                gamma = 1.0f,
                blackLift = 0.0f,
                saturation = 1.0f,
                debandStrength = 0.0f,
                scanlineStrength = 0.0f,
            )
            VideoFilterPreset.DRAGON_BOX_BALANCED -> VideoFilterConfig(
                preset = preset,
            )
            VideoFilterPreset.AMOLED_VIVID -> VideoFilterConfig(
                preset = preset,
                overscan = 0.02f,
                casStrength = 0.48f,
                redGain = 1.03f,
                greenGain = 0.95f,
                blueGain = 1.04f,
                gamma = 1.06f,
                blackLift = -0.015f,
                saturation = 1.07f,
                debandStrength = 0.55f,
                scanlineStrength = 0.0f,
            )
            VideoFilterPreset.CRT_90S -> VideoFilterConfig(
                preset = preset,
                overscan = 0.025f,
                casStrength = 0.20f,
                redGain = 1.02f,
                greenGain = 0.96f,
                blueGain = 1.03f,
                gamma = 1.05f,
                blackLift = -0.01f,
                saturation = 1.04f,
                debandStrength = 0.35f,
                scanlineStrength = 0.25f,
            )
        }
    }
}
