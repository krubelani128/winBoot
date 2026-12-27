package com.winboot.usb.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import com.winboot.usb.model.UsbDriveInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Monitors USB OTG mass-storage devices using Android's UsbManager without requiring root.
 */
class UsbDriveMonitor(private val context: Context) {

    companion object {
        const val ACTION_USB_PERMISSION = "com.winboot.usb.USB_PERMISSION"
        private const val SUBCLASS_SCSI_TRANSPARENT = 0x06
        private const val PROTOCOL_BULK_ONLY_TRANSPORT = 0x50
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager

    private val _drives = MutableStateFlow<List<UsbDriveInfo>>(emptyList())
    val drives: StateFlow<List<UsbDriveInfo>> = _drives.asStateFlow()

    private val capacityCache = mutableMapOf<Int, Long>()
    private var onPermissionCallback: ((UsbDevice, Boolean) -> Unit)? = null
    private var isRegistered = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED,
                UsbManager.ACTION_USB_DEVICE_DETACHED -> refreshDevices()

                ACTION_USB_PERMISSION -> {
                    val device = getUsbDeviceExtra(intent)
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    refreshDevices()
                    if (device != null) {
                        onPermissionCallback?.invoke(device, granted)
                    }
                }
            }
        }
    }

    fun start(onPermissionResult: ((UsbDevice, Boolean) -> Unit)? = null) {
        onPermissionCallback = onPermissionResult
        if (!isRegistered) {
            val filter = IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                addAction(ACTION_USB_PERMISSION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(usbReceiver, filter)
            }
            isRegistered = true
        }
        refreshDevices()
    }

    fun stop() {
        if (isRegistered) {
            runCatching { context.unregisterReceiver(usbReceiver) }
            isRegistered = false
        }
        onPermissionCallback = null
    }

    fun refreshDevices() {
        val currentIds = usbManager.deviceList.values.map { it.deviceId }.toSet()
        capacityCache.keys.retainAll(currentIds)
        val found = usbManager.deviceList.values.mapNotNull { device ->
            val massStorageIfIndex = findMassStorageInterfaceIndex(device) ?: return@mapNotNull null
            val hasPerm = usbManager.hasPermission(device)
            UsbDriveInfo(
                deviceId = device.deviceId,
                deviceName = device.deviceName,
                productName = device.productName ?: "USB Flash Drive",
                manufacturerName = device.manufacturerName,
                vendorId = device.vendorId,
                productId = device.productId,
                interfaceIndex = massStorageIfIndex,
                hasPermission = hasPerm,
                capacityBytes = if (hasPerm) capacityCache[device.deviceId] else null
            )
        }
        _drives.value = found
    }

    fun probeCapacity(drive: UsbDriveInfo): Long? {
        val device = findDeviceById(drive.deviceId) ?: return null
        if (!usbManager.hasPermission(device)) return null
        return runCatching {
            UsbMassStorageTransport(usbManager, device, drive.interfaceIndex).use { usb ->
                usb.open()
                val cap = usb.readCapacity().totalCapacityBytes
                capacityCache[drive.deviceId] = cap
                refreshDevices()
                cap
            }
        }.getOrNull()
    }

    fun findDeviceById(deviceId: Int): UsbDevice? =
        usbManager.deviceList.values.firstOrNull { it.deviceId == deviceId }

    fun hasPermission(device: UsbDevice): Boolean = usbManager.hasPermission(device)

    fun requestPermission(device: UsbDevice) {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        val pendingIntent = PendingIntent.getBroadcast(context, 0, intent, flags)
        usbManager.requestPermission(device, pendingIntent)
    }

    fun findMassStorageInterfaceIndex(device: UsbDevice): Int? {
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            val isMassStorage = intf.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE
            val isScsiBot = intf.interfaceSubclass == SUBCLASS_SCSI_TRANSPARENT &&
                intf.interfaceProtocol == PROTOCOL_BULK_ONLY_TRANSPORT
            if (isMassStorage && isScsiBot) {
                return i
            }
        }
        // Fallback: accept any Mass Storage interface in case a drive uses a vendor subclass
        for (i in 0 until device.interfaceCount) {
            if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE) {
                return i
            }
        }
        return null
    }

    private fun getUsbDeviceExtra(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }
}
