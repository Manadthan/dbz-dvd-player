package io.github.manadthan.dbzdvd.vlc

import android.content.Context
import io.github.manadthan.dbzdvd.BuildConfig
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.interfaces.ILibVLC

/**
 * Instance unique de LibVLC 4 partagée entre la classification de disque
 * (laser-dir://<fd>) et la lecture DVD (laser/dvd://<fd>).
 */
class VlcEngine(context: Context) {

    val libVlc: ILibVLC = LibVLC(
        context.applicationContext,
        arrayListOf(
            "--menu-language=ja",
            "--audio-language=ja",
            "--disc-caching=1500",
        ).apply {
            if (BuildConfig.DEBUG) add("-vv")
        },
    )

    fun release() {
        libVlc.release()
    }
}
