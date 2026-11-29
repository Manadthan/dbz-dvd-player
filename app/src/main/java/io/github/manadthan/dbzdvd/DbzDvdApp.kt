package io.github.manadthan.dbzdvd

import android.app.Application
import io.github.manadthan.dbzdvd.catalog.CatalogRepository
import io.github.manadthan.dbzdvd.storage.UserPrefsStore
import io.github.manadthan.dbzdvd.usb.NativeEnvConfig
import io.github.manadthan.dbzdvd.usb.UsbDriveManager
import io.github.manadthan.dbzdvd.vlc.DiscClassifier
import io.github.manadthan.dbzdvd.vlc.VlcEngine

class DbzDvdApp : Application() {

    lateinit var prefs: UserPrefsStore
        private set
    lateinit var usbDriveManager: UsbDriveManager
        private set
    lateinit var vlcEngine: VlcEngine
        private set
    lateinit var discClassifier: DiscClassifier
        private set
    lateinit var catalogRepository: CatalogRepository
        private set

    override fun onCreate() {
        super.onCreate()
        // Doit impérativement être appelé avant l'instanciation de LibVLC.
        NativeEnvConfig.configure(this)

        prefs = UserPrefsStore(this)
        usbDriveManager = UsbDriveManager(this).apply { startMonitoring() }
        vlcEngine = VlcEngine(this)
        discClassifier = DiscClassifier(vlcEngine)
        catalogRepository = CatalogRepository(this)
    }

    override fun onTerminate() {
        usbDriveManager.stopMonitoring()
        vlcEngine.release()
        super.onTerminate()
    }
}
