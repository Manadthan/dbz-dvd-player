package io.github.manadthan.dbzdvd.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import kotlin.coroutines.resume

private const val TAG = "DbzDvd/UsbDrive"
private const val ACTION_USB_PERMISSION = "io.github.manadthan.dbzdvd.USB_PERMISSION"
private const val USB_PROTOCOL_BOT = 0x50 // Bulk-Only Transport (80)
private const val SCSI_TYPE_ROM = 5

data class UsbOpticalDrive(
    val deviceName: String,
    val displayName: String,
    val vendorId: Int,
    val productId: Int,
    val hasPermission: Boolean,
    val isConfirmedOptical: Boolean,
    val fd: Int? = null,
) {
    val vidPidHex: String
        get() = "%04x:%04x".format(vendorId, productId)
}

/**
 * Détecte les lecteurs optiques USB Mass Storage BOT (ex: Cocopa A11-SU3),
 * gère la permission UsbManager et conserve un descripteur (fd) unique par lecteur
 * jusqu'au débranchement (le fd est transmis à liblaser dans le MRL).
 */
class UsbDriveManager(private val context: Context) {

    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager

    private val connections = HashMap<String, UsbDeviceConnection>()
    private val _drives = MutableStateFlow<List<UsbOpticalDrive>>(emptyList())
    val drives: StateFlow<List<UsbOpticalDrive>> = _drives.asStateFlow()

    private val attachDetachReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> refresh()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    @Suppress("DEPRECATION")
                    val dev = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    if (dev != null) closeConnection(dev.deviceName)
                    refresh()
                }
            }
        }
    }

    fun startMonitoring() {
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        registerReceiverCompat(appContext, attachDetachReceiver, filter)
        refresh()
    }

    fun stopMonitoring() {
        try {
            appContext.unregisterReceiver(attachDetachReceiver)
        } catch (_: IllegalArgumentException) {
        }
        synchronized(this) {
            connections.values.forEach { it.close() }
            connections.clear()
        }
    }

    fun refresh() {
        val candidates = usbManager.deviceList.values
            .filter(::hasBotMassStorageInterface)
            .mapNotNull { device ->
                val sysfs = probeSysfsOptical(device)
                if (sysfs == SysfsOptical.NOT_OPTICAL) return@mapNotNull null
                val permitted = usbManager.hasPermission(device)
                val fd = synchronized(this) { connections[device.deviceName]?.fileDescriptor }
                val label = listOfNotNull(
                    device.manufacturerName?.trim()?.takeIf { it.isNotEmpty() },
                    device.productName?.trim()?.takeIf { it.isNotEmpty() },
                ).joinToString(" ").ifEmpty { "Lecteur USB (${"%04x:%04x".format(device.vendorId, device.productId)})" }

                UsbOpticalDrive(
                    deviceName = device.deviceName,
                    displayName = label,
                    vendorId = device.vendorId,
                    productId = device.productId,
                    hasPermission = permitted,
                    isConfirmedOptical = sysfs == SysfsOptical.OPTICAL,
                    fd = fd,
                )
            }
            .sortedBy { it.deviceName }

        _drives.value = candidates
    }

    fun findDevice(deviceName: String): UsbDevice? =
        usbManager.deviceList.values.firstOrNull { it.deviceName == deviceName }

    suspend fun requestPermission(deviceName: String): Boolean {
        val device = findDevice(deviceName) ?: return false
        if (usbManager.hasPermission(device)) {
            refresh()
            return true
        }

        val granted = suspendCancellableCoroutine { cont ->
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    if (intent.action != ACTION_USB_PERMISSION) return
                    @Suppress("DEPRECATION")
                    val returned = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    if (returned != null && returned.deviceName != device.deviceName) return
                    try {
                        appContext.unregisterReceiver(this)
                    } catch (_: IllegalArgumentException) {
                    }
                    if (cont.isActive) {
                        cont.resume(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
                    }
                }
            }

            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val pendingIntent = PendingIntent.getBroadcast(
                appContext,
                device.deviceId,
                Intent(ACTION_USB_PERMISSION).setPackage(appContext.packageName),
                flags,
            )

            registerReceiverCompat(appContext, receiver, IntentFilter(ACTION_USB_PERMISSION))
            cont.invokeOnCancellation {
                try {
                    appContext.unregisterReceiver(receiver)
                } catch (_: IllegalArgumentException) {
                }
            }
            usbManager.requestPermission(device, pendingIntent)
        }

        refresh()
        return granted
    }

    /**
     * Ouvre (ou réutilise) la connexion UsbDeviceConnection unique pour ce lecteur.
     * Retourne le file descriptor (token liblaser) ou null en cas d'échec.
     */
    @Synchronized
    fun openFd(deviceName: String): Int? {
        connections[deviceName]?.let { return it.fileDescriptor }
        val device = findDevice(deviceName) ?: return null
        if (!usbManager.hasPermission(device)) return null
        val conn = usbManager.openDevice(device) ?: return null
        connections[deviceName] = conn
        Log.i(TAG, "Lecteur ouvert : $deviceName (${"%04x:%04x".format(device.vendorId, device.productId)}) fd=${conn.fileDescriptor}")
        refresh()
        return conn.fileDescriptor
    }

    @Synchronized
    fun closeConnection(deviceName: String) {
        val conn = connections.remove(deviceName) ?: return
        Log.i(TAG, "Fermeture connexion USB $deviceName (fd=${conn.fileDescriptor})")
        conn.close()
    }

    private fun hasBotMassStorageInterface(device: UsbDevice): Boolean {
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE &&
                intf.interfaceProtocol == USB_PROTOCOL_BOT
            ) {
                return true
            }
        }
        return false
    }

    private enum class SysfsOptical { OPTICAL, NOT_OPTICAL, UNKNOWN }

    /**
     * Filtre les clés USB ordinaires via sysfs lorsque lisible (type SCSI 5 = CD/DVD ROM).
     * En cas d'accès restreint (SELinux), retourne UNKNOWN pour laisser liblaser vérifier via INQUIRY.
     */
    private fun probeSysfsOptical(device: UsbDevice): SysfsOptical {
        val parts = device.deviceName.split('/')
        val bus = parts.getOrNull(parts.size - 2)?.toIntOrNull() ?: return SysfsOptical.UNKNOWN
        val dev = parts.lastOrNull()?.toIntOrNull() ?: return SysfsOptical.UNKNOWN
        val scsiRegex = Regex("\\d+:\\d+:\\d+:\\d+")

        return try {
            val usbDir = File("/sys/bus/usb/devices").listFiles()?.firstOrNull { dir ->
                ':' !in dir.name &&
                    File(dir, "busnum").readTextSafe()?.trim()?.toIntOrNull() == bus &&
                    File(dir, "devnum").readTextSafe()?.trim()?.toIntOrNull() == dev
            } ?: return SysfsOptical.UNKNOWN

            fun File.subdirs(match: (String) -> Boolean): List<File> =
                listFiles()?.filter { it.isDirectory && match(it.name) }.orEmpty()

            val types = usbDir.subdirs { it.startsWith("${usbDir.name}:") }
                .flatMap { it.subdirs { n -> n.startsWith("host") } }
                .flatMap { it.subdirs { n -> n.startsWith("target") } }
                .flatMap { it.subdirs { n -> scsiRegex.matches(n) } }
                .mapNotNull { File(it, "type").readTextSafe()?.trim()?.toIntOrNull() }

            when {
                SCSI_TYPE_ROM in types -> SysfsOptical.OPTICAL
                types.isNotEmpty() -> SysfsOptical.NOT_OPTICAL
                else -> SysfsOptical.UNKNOWN
            }
        } catch (_: SecurityException) {
            SysfsOptical.UNKNOWN
        } catch (_: Exception) {
            SysfsOptical.UNKNOWN
        }
    }

    private fun File.readTextSafe(): String? =
        try {
            readText()
        } catch (_: Exception) {
            null
        }
}

internal fun registerReceiverCompat(
    context: Context,
    receiver: BroadcastReceiver,
    filter: IntentFilter,
) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
    } else {
        @Suppress("UnspecifiedRegisterReceiverFlag")
        context.registerReceiver(receiver, filter)
    }
}
