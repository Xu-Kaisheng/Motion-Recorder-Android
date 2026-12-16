package dev.slimevr.android.serial

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.HandlerThread
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import dev.slimevr.serial.SerialHandler
import dev.slimevr.serial.SerialLines
import dev.slimevr.serial.SerialListener
import dev.slimevr.serial.TrackerSerial
import dev.slimevr.tracking.trackers.hid.HIDCommon
import io.eiren.util.logging.LogManager
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.stream.Stream
import kotlin.streams.asSequence
import kotlin.streams.asStream
import dev.slimevr.serial.SerialPort as SlimeSerialPort

class SerialPortWrapper(val port: UsbSerialPort) : SlimeSerialPort() {
	override val portLocation: String
		get() = port.device.deviceName
	override val descriptivePortName: String
		get() = "${port.device.productName} (${port.device.deviceName})"

	override val vendorId: Int
		get() = port.device.vendorId

	override val productId: Int
		get() = port.device.productId
}

class AndroidSerialHandler(activity: AppCompatActivity) : SerialHandler() {

	private val context = activity.applicationContext
	private val usbEvents = HandlerThread("SlimeVR USB events").apply { start() }
	private var usbIoManager: SerialInputOutputManager? = null

	private val listeners: MutableList<SerialListener> = CopyOnWriteArrayList()
	private var lastKnownPorts = setOf<SerialPortWrapper>()
	private val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
	@Volatile
	private var currentPort: SerialPortWrapper? = null
	private var requestingPermission: String = ""
	private var pendingPort: String? = null

	override val isConnected: Boolean
		get() = currentPort?.port?.isOpen ?: false

	override val knownPorts: Stream<SerialPortWrapper>
		get() = getPorts()
			.asSequence()
			.map { SerialPortWrapper(it.ports[0]) }
			.filter { isKnownBoard(it) || HIDCommon.matchesAny(it.vendorId, it.productId) }
			.asStream()

	val usbReceiver: BroadcastReceiver = object : BroadcastReceiver() {
		override fun onReceive(context: Context, intent: Intent) {
			when (intent.action) {
				UsbManager.ACTION_USB_DEVICE_ATTACHED, UsbManager.ACTION_USB_DEVICE_DETACHED -> {
					// Use device from `UsbManager.EXTRA_DEVICE` if this is a problem
					detectNewPorts()
				}

				ACTION_USB_PERMISSION -> onPermissionResult(intent.getStringExtra(EXTRA_PORT))
			}
		}
	}

	init {
		val intentFilter = IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED)
		intentFilter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
		intentFilter.addAction(ACTION_USB_PERMISSION)

		// Listen for USB device attach/detach
		ContextCompat.registerReceiver(
			context,
			usbReceiver,
			intentFilter,
			null,
			Handler(usbEvents.looper),
			ContextCompat.RECEIVER_NOT_EXPORTED,
		)

		// Detect initial serial ports
		detectNewPorts()
	}

	private fun getPorts(): List<UsbSerialDriver> = UsbSerialProber.getDefaultProber().findAllDrivers(manager)

	@Synchronized
	private fun onPermissionResult(port: String?) {
		if (port == null || port != requestingPermission) return
		// 不依赖系统向不可变 PendingIntent 追加数据。拒绝后直到重新插拔才再次弹窗。
		val device = manager.deviceList[port] ?: return
		if (!manager.hasPermission(device)) return
		requestingPermission = ""
		if (port == pendingPort && !isConnected) {
			try {
				openSerial(port, false, false)
			} catch (e: Exception) {
				LogManager.warning("[SerialHandler] Cannot open USB device after permission grant", e)
			}
		}
	}

	private fun onNewDevice(port: SerialPortWrapper) {
		// If we missed clearing this on disconnect/close, clear it on discovery
		if (requestingPermission == port.portLocation) {
			requestingPermission = ""
		}

		LogManager.info("[SerialHandler] Device added: ${port.descriptivePortName}")
		listeners.forEach { it.onNewSerialDevice(port) }
	}

	private fun onDeviceDel(port: SerialPortWrapper) {
		// Remove permission request on disconnect so reconnecting re-requests
		if (requestingPermission == port.portLocation) {
			requestingPermission = ""
		}

		// If we're currently using this port, close it
		currentPort?.portLocation.let { currentPortLocation ->
			if (currentPortLocation == port.portLocation) {
				closeSerial()
			}
		}

		// If this port is still open for whatever reason, close it
		if (port.port.isOpen) {
			runCatching { port.port.close() }
		}

		LogManager.info("[SerialHandler] Device removed: ${port.descriptivePortName}")
		listeners.forEach { it.onSerialDeviceDeleted(port) }
	}

	@Synchronized
	private fun detectNewPorts() {
		val ports = knownPorts.asSequence().toSet()
		val addDifferences = ports - lastKnownPorts
		val delDifferences = lastKnownPorts - ports
		lastKnownPorts = ports
		delDifferences.forEach { onDeviceDel(it) }
		addDifferences.forEach { onNewDevice(it) }
	}

	override fun addListener(channel: SerialListener) {
		listeners.add(channel)
	}

	override fun removeListener(channel: SerialListener) {
		listeners.removeIf { channel === it }
	}

	@Synchronized
	override fun openSerial(portLocation: String?, auto: Boolean, autoIncludeHid: Boolean): Boolean {
		LogManager.info("[SerialHandler] Trying to open: $portLocation, auto: $auto")
		lastKnownPorts = knownPorts.asSequence().toSet()
		val newPort = lastKnownPorts.find {
			(!auto && it.portLocation == portLocation) || (auto && isKnownBoard(it)) || (auto && autoIncludeHid && HIDCommon.matchesAny(it.vendorId, it.productId))
		}

		if (newPort == null) {
			LogManager.info(
				"[SerialHandler] No serial ports found to connect to (${lastKnownPorts.size}) total ports",
			)
			return false
		}

		if (isConnected) {
			val port = currentPort!!
			if (newPort != port) {
				LogManager.info(
					"[SerialHandler] Closing current serial port " +
						port.descriptivePortName,
				)
				closeSerial()
			} else {
				LogManager.info("[SerialHandler] Reusing already open port")
				listeners.forEach { it.onSerialConnected(port) }
				return true
			}
		}

		LogManager.info(
			"[SerialHandler] Trying to connect to new serial port " +
				newPort.descriptivePortName,
		)

		if (!manager.hasPermission(newPort.port.device)) {
			pendingPort = newPort.portLocation
			val usbPermissionIntent = PendingIntent.getBroadcast(
				context,
				newPort.port.device.deviceId,
				Intent(ACTION_USB_PERMISSION)
					.setPackage(context.packageName)
					.putExtra(EXTRA_PORT, newPort.portLocation),
				PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
			)
			if (requestingPermission != newPort.portLocation) {
				LogManager.info("[SerialHandler] Requesting permission for ${newPort.portLocation}")
				manager.requestPermission(newPort.port.device, usbPermissionIntent)
				requestingPermission = newPort.portLocation
			} else {
				LogManager.info("[SerialHandler] Already requested permission for ${newPort.portLocation}, skipping")
			}
			LogManager.warning(
				"[SerialHandler] Can't open serial port ${newPort.descriptivePortName}, invalid permissions",
			)
			return false
		}

		// If we have permission, we aren't requesting anymore
		requestingPermission = ""
		pendingPort = null

		val connection = manager.openDevice(newPort.port.device)
		if (connection == null) {
			LogManager.warning(
				"[SerialHandler] Can't open serial port ${newPort.descriptivePortName}, connection failed",
			)
			return false
		}
		try {
			newPort.port.open(connection)
			newPort.port.setParameters(115200, 8, 1, UsbSerialPort.PARITY_NONE)
			currentPort = newPort
			usbIoManager = SerialInputOutputManager(newPort.port, PortListener(newPort))
			usbIoManager?.start()
		} catch (e: Exception) {
			LogManager.warning("[SerialHandler] Failed to initialize USB serial port", e)
			if (currentPort === newPort) closeSerial()
			if (newPort.port.isOpen) runCatching { newPort.port.close() }
			connection.close()
			return false
		}
		listeners.forEach { it.onSerialConnected(newPort) }
		LogManager.info("[SerialHandler] Serial port ${newPort.descriptivePortName} is open")
		return true
	}

	@Synchronized
	private fun writeSerial(serialText: String): Boolean {
		val port = currentPort?.port ?: return false
		try {
			port.write("${serialText}\n".toByteArray(), 1000)
			return true
		} catch (e: IOException) {
			addLog("[!] Serial error: ${e.message}\n")
			LogManager.warning("[SerialHandler] Serial port write error", e)
			closeSerial()
			return false
		}
	}

	override fun rebootRequest() {
		writeSerial("REBOOT")
	}

	override fun factoryResetRequest() {
		writeSerial("FRST")
	}

	override fun infoRequest() {
		writeSerial("GET INFO")
	}

	override fun wifiScanRequest() {
		writeSerial("GET WIFISCAN")
	}

	override fun customCommandRequest(command: String) {
		writeSerial(command)
	}

	@Synchronized
	override fun closeSerial() {
		pendingPort = null
		val port = currentPort ?: return
		currentPort = null
		usbIoManager?.stop()
		usbIoManager = null
		try {
			if (port.port.isOpen) port.port.close()
			LogManager.info(
				"[SerialHandler] Port ${port.descriptivePortName} closed okay",
			)
		} catch (e: Exception) {
			LogManager.warning(
				"[SerialHandler] Error closing port ${port.descriptivePortName}",
				e,
			)
		} finally {
			listeners.forEach { it.onSerialDisconnected() }
		}
	}

	override fun write(buff: ByteArray) {
		currentPort?.port?.write(buff, 0)
	}

	@Synchronized
	override fun setWifi(ssid: String, passwd: String) {
		val command = TrackerSerial.wifiCommand(ssid, passwd)
		if (command == null) {
			addLog("[!] SSID 应为 1–32 字节，密码最多 64 字节。\n")
		} else if (writeSerial(command)) {
			addLog("-> SET WIFI ***\n")
		}
	}

	override fun getCurrentPort(): SlimeSerialPort? = this.currentPort

	private fun addLog(str: String, server: Boolean = true) {
		LogManager.info("[Serial] $str")
		listeners.forEach { it.onSerialLog(str, server) }
	}

	private inner class PortListener(private val source: SerialPortWrapper) : SerialInputOutputManager.Listener {
		private val lines = SerialLines()

		override fun onNewData(data: ByteArray) {
			// Collect serial in a buffer until newline (or character limit)
			// This is somewhat of a workaround for Android serial buffer being smaller
			//  than on desktop, so we don't read full lines and it causes parsing issues
			lines.receive(data) { line ->
				synchronized(this@AndroidSerialHandler) {
					if (currentPort === source) addLog(line, false)
				}
			}
		}

		override fun onRunError(e: Exception) {
			synchronized(this@AndroidSerialHandler) {
				if (currentPort !== source) return
				LogManager.warning("[SerialHandler] USB serial disconnected", e)
				closeSerial()
			}
		}
	}

	companion object {
		private const val ACTION_USB_PERMISSION = "dev.slimevr.USB_PERMISSION"
		private const val EXTRA_PORT = "port"
	}
}
