package io.github.manadthan.dbzdvd.storage

import android.content.Context
import android.net.Uri
import io.github.manadthan.dbzdvd.video.VideoFilterPreset

/**
 * Stockage léger et synchrone des préférences utilisateur :
 *  - Dossier SAF racine contenant les FLAC (FR / JP Broadcast TV) et un éventuel catalogue JSON
 *  - Piste audio préférée ("fr_vf", "jp_broadcast_tv", "dvd_original")
 *  - Ajustements manuels d'offset calibrés par (discKey, episode, trackId)
 *  - Preset vidéo actif et activation du shader OpenGL ES 3.0
 */
class UserPrefsStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var flacTreeUri: Uri?
        get() = prefs.getString(KEY_FLAC_TREE_URI, null)?.let(Uri::parse)
        set(value) {
            prefs.edit().putString(KEY_FLAC_TREE_URI, value?.toString()).apply()
        }

    var preferredTrackId: String
        get() = prefs.getString(KEY_PREFERRED_TRACK, "fr_vf") ?: "fr_vf"
        set(value) {
            prefs.edit().putString(KEY_PREFERRED_TRACK, value).apply()
        }

    var videoPreset: VideoFilterPreset
        get() {
            val raw = prefs.getString(KEY_VIDEO_PRESET, VideoFilterPreset.DRAGON_BOX_BALANCED.name)
            return VideoFilterPreset.entries.firstOrNull { it.name == raw }
                ?: VideoFilterPreset.DRAGON_BOX_BALANCED
        }
        set(value) {
            prefs.edit().putString(KEY_VIDEO_PRESET, value.name).apply()
        }

    var useGlShader: Boolean
        get() = prefs.getBoolean(KEY_USE_GL_SHADER, true)
        set(value) {
            prefs.edit().putBoolean(KEY_USE_GL_SHADER, value).apply()
        }

    var limitDriveSpeed2x: Boolean
        get() = prefs.getBoolean(KEY_LIMIT_SPEED_2X, true)
        set(value) {
            prefs.edit().putBoolean(KEY_LIMIT_SPEED_2X, value).apply()
        }

    fun getUserOffsetMs(discKey: String, episode: Int, trackId: String): Long =
        prefs.getLong(offsetKey(discKey, episode, trackId), 0L)

    fun saveUserOffsetMs(discKey: String, episode: Int, trackId: String, offsetMs: Long) {
        prefs.edit().putLong(offsetKey(discKey, episode, trackId), offsetMs).apply()
    }

    private fun offsetKey(discKey: String, episode: Int, trackId: String): String =
        "offset_${discKey}_${episode}_${trackId}"

    companion object {
        private const val PREFS_NAME = "dbz_dvd_prefs"
        private const val KEY_FLAC_TREE_URI = "flac_tree_uri"
        private const val KEY_PREFERRED_TRACK = "preferred_track_id"
        private const val KEY_VIDEO_PRESET = "video_preset"
        private const val KEY_USE_GL_SHADER = "use_gl_shader"
        private const val KEY_LIMIT_SPEED_2X = "limit_drive_speed_2x"
    }
}
