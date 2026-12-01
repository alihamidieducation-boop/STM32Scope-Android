package com.stm32scope.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.ProbeTable
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.io.IOException

/**
 * Manages USB-C OTG serial connection to STM32H562 (native USB CDC-ACM, ST-LINK VCP, or USB-UART bridge).
 * Fully compliant with Android 14/15/16 PendingIntent & BroadcastReceiver export restrictions.
 */
class UsbSerialHelper(
    private val context: Context,
    private val onDataReceived: (ByteArray) -> Unit,
    private val onStatusChanged: (connected: Boolean, message: String) -> Unit
) : SerialInputOutputManager.Listener {

    companion object {
        private const val ACTION_USB_PERMISSION = "com.stm32scope.app.USB_PERMISSION"
        private const val DEFAULT_BAUD = 921600
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private var serialPort: UsbSerialPort? = null
    private var ioManager: SerialInputOutputManager? = null
    private var receiversRegistered = false

    val isConnected: Boolean
        get() = serialPort?.isOpen == true

    private val customProber: UsbSerialProber by lazy {
        val table = ProbeTable().apply {
            // STMicroelectronics VID 0x0483 (STM32 USB CDC VCP + ST-LINK V2-1 / V3)
            addProduct(0x0483, 0x5740, CdcAcmSerialDriver::class.java)
            addProduct(0x0483, 0x374B, CdcAcmSerialDriver::class.java)
            addProduct(0x0483, 0x374E, CdcAcmSerialDriver::class.java)
            addProduct(0x0483, 0x374F, CdcAcmSerialDriver::class.java)
            addProduct(0x0483, 0x3752, CdcAcmSerialDriver::class.java)
            addProduct(0x0483, 0x3754, CdcAcmSerialDriver::class.java)
        }
        UsbSerialProber(table)
    }

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
            if (granted && device != null) {
                openDevice(device)
            } else {
                onStatusChanged(false, "USB permission denied")
            }
        }
    }

    private val attachDetachReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> connect()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    disconnect()
                    onStatusChanged(false, "USB disconnected")
                }
            }
        }
    }

    fun register() {
        if (receiversRegistered) return
        ContextCompat.registerReceiver(
            context,
            permissionReceiver,
            IntentFilter(ACTION_USB_PERMISSION),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        val usbFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(
            context,
            attachDetachReceiver,
            usbFilter,
            ContextCompat.RECEIVER_EXPORTED
        )
        receiversRegistered = true
    }

    fun unregister() {
        disconnect()
        if (!receiversRegistered) return
        try { context.unregisterReceiver(permissionReceiver) } catch (_: Exception) {}
        try { context.unregisterReceiver(attachDetachReceiver) } catch (_: Exception) {}
        receiversRegistered = false
    }

    private fun findDriver(targetDevice: UsbDevice? = null): UsbSerialDriver? {
        if (targetDevice != null) {
            return UsbSerialProber.getDefaultProber().probeDevice(targetDevice)
                ?: customProber.probeDevice(targetDevice)
                ?: CdcAcmSerialDriver(targetDevice)
        }
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        if (drivers.isNotEmpty()) return drivers[0]

        val customDrivers = customProber.findAllDrivers(usbManager)
        if (customDrivers.isNotEmpty()) return customDrivers[0]

        // Fallback: try any attached STMicroelectronics device as CDC-ACM
        val stmDevice = usbManager.deviceList.values.firstOrNull { it.vendorId == 0x0483 }
        return stmDevice?.let { CdcAcmSerialDriver(it) }
    }

    fun connect(baudRate: Int = DEFAULT_BAUD) {
        val driver = findDriver()
        if (driver == null) {
            onStatusChanged(false, "No STM32 / USB serial device found")
            return
        }
        val device = driver.device
        if (!usbManager.hasPermission(device)) {
            // Explicit package intent is required for FLAG_MUTABLE on Android 14+
            val permIntent = Intent(ACTION_USB_PERMISSION).apply {
                setPackage(context.packageName)
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getBroadcast(context, 0, permIntent, flags)
            onStatusChanged(false, "Requesting USB permission...")
            usbManager.requestPermission(device, pendingIntent)
            return
        }
        openDevice(device, baudRate)
    }

    private fun openDevice(device: UsbDevice, baudRate: Int = DEFAULT_BAUD) {
        disconnect()
        val driver = findDriver(device) ?: run {
            onStatusChanged(false, "Unsupported USB device")
            return
        }
        val connection = usbManager.openDevice(device) ?: run {
            onStatusChanged(false, "Failed to open USB connection")
            return
        }

        try {
            val port = driver.ports[0]
            port.open(connection)
            port.setParameters(baudRate, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            // CRITICAL for STM32 USB CDC-ACM: assert DTR/RTS so firmware starts streaming
            try {
                port.dtr = true
                port.rts = true
            } catch (_: UnsupportedOperationException) {
                // Some UART bridges don't support DTR/RTS
            }

            val manager = SerialInputOutputManager(port, this).apply {
                readBufferSize = 16384
                try {
                    setReadQueue(4)
                } catch (_: Throwable) {
                    // Fallback to standard single read buffer if unsupported
                }
            }
            manager.start()

            serialPort = port
            ioManager = manager

            val label = device.productName?.takeIf { it.isNotBlank() }
                ?: String.format("USB %04X:%04X", device.vendorId, device.productId)
            onStatusChanged(true, "USB: $label")
        } catch (e: IOException) {
            disconnect()
            onStatusChanged(false, "USB Error: ${e.message}")
        }
    }

    fun write(bytes: ByteArray) {
        ioManager?.writeAsync(bytes)
    }

    fun disconnect() {
        ioManager?.listener = null
        ioManager?.stop()
        ioManager = null
        try {
            serialPort?.close()
        } catch (_: IOException) {}
        serialPort = null
    }

    override fun onNewData(data: ByteArray) {
        onDataReceived(data)
    }

    override fun onRunError(e: Exception) {
        disconnect()
        onStatusChanged(false, "USB Lost: ${e.message ?: "disconnected"}")
    }
}
