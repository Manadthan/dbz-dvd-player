package io.github.manadthan.dbzdvd.usb

import android.content.Context
import android.system.Os
import android.util.Log
import io.github.manadthan.dbzdvd.BuildConfig
import java.io.File

private const val TAG = "DbzDvd/NativeEnv"

/**
 * Configure les variables d'environnement lues par libdvdcss / libdvdread AVANT
 * toute création de l'instance LibVLC (setenv n'est pas thread-safe face à getenv).
 */
object NativeEnvConfig {

    fun configure(context: Context) {
        val cssCache = File(context.cacheDir, "dvdcss")
        if (cssCache.isDirectory || cssCache.mkdirs()) {
            Os.setenv("DVDCSS_CACHE", cssCache.absolutePath, true)
        } else {
            Log.w(TAG, "Impossible de créer ${cssCache.absolutePath} pour le cache CSS")
        }

        // Évite que libdvdread n'ouvre tous les VOB au démarrage (secondes de seek inutiles).
        Os.setenv("DVDREAD_NOKEYS", "1", true)

        if (BuildConfig.DEBUG) {
            Os.setenv("DVDCSS_VERBOSE", "2", true)
        }
    }
}
