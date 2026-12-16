package dev.slimevr.tracking.trackers.udp

import com.jme3.math.FastMath
import dev.slimevr.NetworkProtocol
import dev.slimevr.VRServer
import dev.slimevr.config.config
import dev.slimevr.protocol.rpc.MAG_TIMEOUT
import dev.slimevr.recording.MotionCapture
import dev.slimevr.tracking.trackers.*
import io.eiren.util.collections.FastList
import io.eiren.util.logging.LogManager
import io.github.axisangles.ktmath.Quaternion
import io.github.axisangles.ktmath.Quaternion.Companion.fromRotationVector
import kotlinx.coroutines.*
import solarxr_protocol.rpc.ResetType
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.function.Consumer
import kotlin.collections.HashMap
import kotlin.coroutines.resume

/**
 * Receives trackers data by UDP using extended owoTrack protocol.
 */
class TrackersUDPServer(private val port: Int, name: String, private val trackersConsumer: Consumer<Tracker>) : Thread(name) {
	private val random = Random()
	private val connections: MutableList<UDPDevice> = FastList()
	private val connectionsByAddress: MutableMap<SocketAddress, UDPDevice> = HashMap()
	private val connectionsByMAC: MutableMap<String, UDPDevice> = HashMap()
	private val broadcastAddresses: List<InetSocketAddress> = try {
		NetworkInterface.getNetworkInterfaces().asSequence().filter {
			// Ignore loopback, PPP, virtual and disabled interfaces
			!it.isLoopback && it.isUp && !it.isPointToPoint && !it.isVirtual
		}.flatMap {
			it.interfaceAddresses.asSequence()
		}.map {
			// This ignores IPv6 addresses
			it.broadcast
		}.filter { it != null && it.isSiteLocalAddress }.map { InetSocketAddress(it, this.port) }.toList()
	} catch (e: Exception) {
		LogManager.severe("[TrackerServer] Can't enumerate network interfaces", e)
		emptyList()
	}
	private val parser = UDPProtocolParser()

	// 1500 is a common network MTU. 1472 is the maximum size of a UDP packet (1500 - 20 for IPv4 header - 8 for UDP header)
	private val bb = ByteBuffer.allocate(TrackerTransport.MAX_PACKET_SIZE).order(ByteOrder.BIG_ENDIAN)

	// Gets initialized in this.run()
	private lateinit var transport: TrackerTransport
	private var lastKeepup = System.currentTimeMillis()

	private fun setUpNewConnection(socketAddr: SocketAddress, handshake: UDPPacket3Handshake) {
		LogManager.info("[TrackerServer] Handshake received from $socketAddr")
		val stream = socketAddr as? TcpTracker
		val addr = (stream?.remote ?: socketAddr as InetSocketAddress).address
		if (stream != null && handshake.macString == null) {
			stream.close()
			return
		}

		// Check if it's a known device
		VRServer.instance.configManager.vrConfig.let { vrConfig ->
			if (vrConfig.isKnownDevice(handshake.macString)) return@let
			val mac = handshake.macString ?: return@let

			VRServer.instance.handshakeHandler.sendUnknownHandshake(mac)
			stream?.close()
			return
		}

		// Get a connection either by an existing one, or by creating a new one
		val connection: UDPDevice = synchronized(connections) {
			// 不允许新连接抢占在线设备，或以相同的连接切换到其他设备身份。
			val existing = connectionsByAddress[socketAddr]
			val byMac = connectionsByMAC[handshake.macString]
			if (byMac != null && byMac.address != socketAddr && !byMac.timedOut &&
				(byMac.address as? TcpTracker)?.isOpen != false
			) {
				stream?.close()
				return
			}
			if (existing != null && existing.hardwareIdentifier != (handshake.macString ?: addr.hostAddress)) {
				if (stream != null || !existing.timedOut || handshake.macString == null) {
					stream?.close()
					return
				}
				// 热点可能把离线设备的 IP 重新分配给另一台已配对设备。
				connectionsByAddress.remove(socketAddr)
				queues.keys.filter { it.first == socketAddr }.forEach { queues.remove(it) }
			}
			byMac?.apply {
				// Look for an existing connection by the MAC address and update the
				// connection information
				if (address !== stream) (address as? TcpTracker)?.close()
				connectionsByAddress.remove(address, this)
				address = socketAddr
				lastPacketNumber = 0
				ipAddress = addr
				name = handshake.macString?.let { "udp://$it" }
				descriptiveName = "udp:/$addr"
				protocolVersion = handshake.protocolVersion
				firmwareVersion = handshake.firmware
				connectionsByAddress[address] = this

				val i = connections.indexOf(this)
				LogManager
					.info(
						"""
						[TrackerServer] Tracker $i handed over to address $socketAddr.
						Board type: ${handshake.boardType},
						firmware name: ${handshake.firmware},
						protocol version: $protocolVersion,
						mac: ${handshake.macString},
						name: $name
						""".trimIndent(),
					)
			} ?: connectionsByAddress[socketAddr]?.apply {
				// Look for an existing connection by the socket address (IP and port)
				// and update the connection information
				lastPacketNumber = 0
				ipAddress = addr
				name = handshake.macString?.let { "udp://$it" }
					?: "udp:/$addr"
				descriptiveName = "udp:/$addr"
				protocolVersion = handshake.protocolVersion
				firmwareVersion = handshake.firmware
				val i = connections.indexOf(this)
				LogManager
					.info(
						"""
						[TrackerServer] Tracker $i reconnected from address $socketAddr.
						Board type: ${handshake.boardType},
						firmware name: ${handshake.firmware},
						protocol version: $protocolVersion,
						mac: ${handshake.macString},
						name: $name
						""".trimIndent(),
					)
			}
		} ?: run {
			// No existing connection could be found, create a new one

			val connection = UDPDevice(
				socketAddr,
				addr,
				handshake.macString ?: addr.hostAddress,
				handshake.boardType,
				handshake.mcuType,
			)
			VRServer.instance.deviceManager.addDevice(connection)
			connection.protocolVersion = handshake.protocolVersion
			connection.protocol = if (handshake.firmware?.isEmpty() == true) {
				// Only old owoTrack doesn't report firmware and have different packet IDs with SlimeVR
				NetworkProtocol.OWO_LEGACY
			} else {
				NetworkProtocol.SLIMEVR_RAW
			}
			connection.name = handshake.macString?.let { "udp://$it" }
				?: "udp:/$addr"
			// TODO: The missing slash in udp:// was intended because InetAddress.toString()
			// 		returns "hostname/address" but it wasn't known that if hostname is empty
			// 		string it just looks like "/address" lol.
			// 		Fixing this would break config!
			connection.descriptiveName = "udp:/$addr"
			connection.firmwareVersion = handshake.firmware
			synchronized(connections) {
				// Register the new connection
				val i = connections.size
				connections.add(connection)
				connectionsByAddress[socketAddr] = connection
				if (handshake.macString != null) {
					connectionsByMAC[handshake.macString!!] = connection
				}
				LogManager
					.info(
						"""
						[TrackerServer] Tracker $i connected from address $socketAddr.
						Board type: ${handshake.boardType},
						firmware name: ${handshake.firmware},
						protocol version: ${connection.protocolVersion},
						mac: ${handshake.macString},
						name: ${connection.name}
						""".trimIndent(),
					)
			}
			if (connection.protocol == NetworkProtocol.OWO_LEGACY || connection.protocolVersion < 9) {
				// Set up new sensor for older firmware.
				// Firmware after 7 should send sensor status packet and sensor
				// will be created when it's received
				setUpSensor(
					connection,
					0,
					handshake.imuType,
					1,
					MagnetometerStatus.NOT_SUPPORTED,
					null,
					TrackerDataType.ROTATION,
					null,
				)
			}
			connection
		}
		connection.firmwareFeatures = FirmwareFeatures()
		connection.lastPacket = System.currentTimeMillis()
		connection.timedOut = false
		if (stream != null) {
			stream.paired = true
			return
		}
		bb.limit(bb.capacity())
		bb.rewind()
		parser.writeHandshakeResponse(bb, connection)
		transport.send(connection.address, bb)
	}

	private val mainScope = CoroutineScope(SupervisorJob())
	private fun setUpSensor(
		connection: UDPDevice,
		trackerId: Int,
		sensorType: IMUType,
		sensorStatus: Int,
		magStatus: MagnetometerStatus,
		trackerPosition: TrackerPosition?,
		trackerDataType: TrackerDataType,
		hasCompletedRestCalibration: Boolean?,
	) {
		LogManager.info("[TrackerServer] Sensor $trackerId for ${connection.name} status: $sensorStatus")
		var imuTracker = connection.getTracker(trackerId)
		if (imuTracker == null) {
			var formattedHWID = connection.hardwareIdentifier.replace(":", "").takeLast(5)
			if (trackerId != 0) {
				formattedHWID += " Extension"
				if (trackerId > 1) {
					formattedHWID += " $trackerId"
				}
			}

			imuTracker = Tracker(
				connection,
				VRServer.getNextLocalTrackerId(),
				connection.name + "/" + trackerId,
				"Tracker $formattedHWID",
				trackerPosition,
				trackerNum = trackerId,
				hasRotation = true,
				hasAcceleration = true,
				userEditable = true,
				imuType = if (trackerDataType == TrackerDataType.ROTATION) sensorType else null,
				allowFiltering = true,
				allowReset = true,
				allowMounting = true,
				usesTimeout = true,
				magStatus = magStatus,
				trackerDataType = trackerDataType,
			)
			connection.trackers[trackerId] = imuTracker
			trackersConsumer.accept(imuTracker)
			LogManager.info("[TrackerServer] Added sensor $trackerId for ${connection.name}, ImuType $sensorType, DataType $trackerDataType, default TrackerPosition $trackerPosition")
		}
		val status = UDPPacket15SensorInfo.getStatus(sensorStatus)
		if (status != null) imuTracker.status = status

		imuTracker.hasCompletedRestCalibration = hasCompletedRestCalibration

		if (magStatus == MagnetometerStatus.NOT_SUPPORTED) return
		if (magStatus == MagnetometerStatus.ENABLED &&
			(!VRServer.instance.configManager.vrConfig.server.useMagnetometerOnAllTrackers || imuTracker.config.shouldHaveMagEnabled == false)
		) {
			mainScope.launch {
				withTimeoutOrNull(MAG_TIMEOUT) {
					connection.setMag(MagnetometerStatus.DISABLED, trackerId)
				}
			}
		} else if (magStatus == MagnetometerStatus.DISABLED &&
			VRServer.instance.configManager.vrConfig.server.useMagnetometerOnAllTrackers &&
			imuTracker.config.shouldHaveMagEnabled == true
		) {
			mainScope.launch {
				withTimeoutOrNull(MAG_TIMEOUT) {
					connection.setMag(MagnetometerStatus.ENABLED, trackerId)
				}
			}
		}
	}

	private data class ConfigStateWaiter(
		val expectedState: Boolean,
		val channel: CancellableContinuation<Boolean>,
		var ran: Boolean = false,
	)

	private val queues: MutableMap<Triple<SocketAddress, ConfigTypeId, Int>, Deque<ConfigStateWaiter>> = ConcurrentHashMap()
	suspend fun setConfigFlag(device: UDPDevice, configTypeId: ConfigTypeId, state: Boolean, sensorId: Int = 255) {
		if (device.timedOut) return
		val triple = Triple(device.address, configTypeId, sensorId)
		val queue = queues.computeIfAbsent(triple) { _ -> ConcurrentLinkedDeque() }

		suspendCancellableCoroutine {
			val waiter = ConfigStateWaiter(state, it)
			queue.add(waiter)
			it.invokeOnCancellation {
				queue.remove(waiter)
			}
		}
	}

	private fun actualSetConfigFlag(device: UDPDevice, configTypeId: ConfigTypeId, state: Boolean, sensorId: Int) {
		val packet = UDPPacket25SetConfigFlag(sensorId, configTypeId, state)
		bb.limit(bb.capacity())
		bb.rewind()
		parser.write(bb, null, packet)
		transport.send(device.address, bb)
	}

	private fun receivePacket(from: SocketAddress, data: ByteBuffer) {
		if (data.remaining() < 12) return
		if (from is InetSocketAddress && transport.isDiscovery(from, data)) {
			if (transport.tcpPort == null) return
			bb.clear()
			parser.writeHandshakeResponse(bb, null)
			transport.send(from, bb)
			return
		}
		val connection = synchronized(connections) { connectionsByAddress[from] }
		val handshake = data.getInt(0) == UDPProtocolParser.PACKET_HANDSHAKE
		if (connection == null && !handshake) {
			(from as? TcpTracker)?.close()
			return
		}
		if (connection != null && !handshake) {
			// 保留合包原貌、调试包和迟到的样本，解算器仍按自身规则过滤重复或乱序数据。
			MotionCapture.packet(connection.hardwareIdentifier, data)
			data.rewind()
		}
		for (packet in parser.parse(data, connection)) {
			if (packet == null || (packet is UDPPacket3Handshake && !handshake)) continue
			processPacket(from, packet, connection)
		}
	}

	override fun run() {
		val serialBuffer2 = StringBuilder()
		try {
			transport = TrackerTransport(::receivePacket)
			transport.bind(port)
			var prevPacketTime = System.currentTimeMillis()
			while (!isInterrupted) {
				try {
					val hasActiveTrackers = synchronized(connections) { connections.any { it.trackers.size > 0 } }
					if (!hasActiveTrackers) {
						val discoveryPacketTime = System.currentTimeMillis()
						if (discoveryPacketTime - prevPacketTime >= 2000) {
							for (addr in broadcastAddresses) {
								bb.limit(bb.capacity())
								bb.rewind()
								parser.write(bb, null, UDPPacket0Heartbeat)
								transport.send(addr, bb)
							}
							prevPacketTime = discoveryPacketTime
						}
					}
					transport.poll()

					queues.forEach { (t, p) ->
						val q = p.firstOrNull() ?: return@forEach
						if (q.ran) return@forEach

						val device = synchronized(connections) { connectionsByAddress[t.first] } ?: run {
							p.removeFirst()
							LogManager.info("[TrackerServer] Device ${t.first} not connected, so can't communicate with it")
							return@forEach
						}
						actualSetConfigFlag(device, t.second, q.expectedState, t.third)
						if (!device.timedOut) q.ran = true
					}
				} catch (e: Exception) {
					LogManager.warning("[TrackerServer] 连接异常", e)
				}
				if (lastKeepup + 500 < System.currentTimeMillis()) {
					lastKeepup = System.currentTimeMillis()
					transport.expireIdleClients()
					synchronized(connections) {
						for (conn in connections) {
							if (connectionsByAddress[conn.address] !== conn) continue
							bb.limit(bb.capacity())
							bb.rewind()
							parser.write(bb, conn, UDPPacket1Heartbeat)
							transport.send(conn.address, bb)
							if (conn.lastPacket + 1000 < System.currentTimeMillis()) {
								if (!conn.timedOut) {
									conn.timedOut = true
									LogManager.info("[TrackerServer] Tracker timed out: $conn")
								}
							} else {
								conn.timedOut = false
							}

							if (conn.serialBuffer.isNotEmpty() &&
								conn.lastSerialUpdate + 500L < System.currentTimeMillis()
							) {
								serialBuffer2
									.append('[')
									.append(conn.name)
									.append("] ")
									.append(conn.serialBuffer)
								println(serialBuffer2)
								serialBuffer2.setLength(0)
								conn.serialBuffer.setLength(0)
							}

							if (conn.lastPingPacketTime + 500 < System.currentTimeMillis()) {
								conn.lastPingPacketId = random.nextInt()
								conn.lastPingPacketTime = System.currentTimeMillis()
								bb.limit(bb.capacity())
								bb.rewind()
								bb.putInt(10)
								bb.putLong(0)
								bb.putInt(conn.lastPingPacketId)
								transport.send(conn.address, bb)
							}
						}
					}
				}
			}
		} catch (e: Exception) {
			e.printStackTrace()
		} finally {
			if (::transport.isInitialized) {
				transport.close()
			}
		}
	}

	private fun processPacket(received: SocketAddress, packet: UDPPacket, connection: UDPDevice?) {
		when (packet) {
			is UDPPacket0Heartbeat, is UDPPacket1Heartbeat, is UDPPacket25SetConfigFlag -> {}

			is UDPPacket3Handshake -> setUpNewConnection(received, packet)

			is RotationPacket -> {
				var rot = packet.rotation
				rot = AXES_OFFSET.times(rot)
				val tracker = connection?.getTracker(packet.sensorId) ?: return
				if (tracker.status == TrackerStatus.DISCONNECTED || tracker.status == TrackerStatus.TIMED_OUT) {
					tracker.status = TrackerStatus.OK
				}
				tracker.setRotation(rot)
				if (packet is UDPPacket23RotationAndAcceleration) {
					// sensorOffset is applied correctly since protocol 22
					// See: https://github.com/SlimeVR/SlimeVR-Tracker-ESP/pull/480
					if (connection.protocolVersion >= 22) {
						tracker.setAcceleration(packet.acceleration)
					} else {
						tracker.setAcceleration(SENSOR_OFFSET_CORRECTION.sandwich(packet.acceleration))
					}
				}
				tracker.dataTick()
			}

			is UDPPacket17RotationData -> {
				val tracker = connection?.getTracker(packet.sensorId) ?: return
				if (tracker.status == TrackerStatus.DISCONNECTED || tracker.status == TrackerStatus.TIMED_OUT) {
					tracker.status = TrackerStatus.OK
				}
				var rot17 = packet.rotation
				rot17 = AXES_OFFSET * rot17
				when (packet.dataType) {
					UDPPacket17RotationData.DATA_TYPE_NORMAL -> {
						tracker.setRotation(rot17)
						tracker.dataTick()
						// tracker.calibrationStatus = rotationData.calibrationInfo;
						// Not implemented in server
					}

					UDPPacket17RotationData.DATA_TYPE_CORRECTION -> {
// 						tracker.rotMagQuaternion.set(rot17);
// 						tracker.magCalibrationStatus = rotationData.calibrationInfo;
// 						tracker.hasNewCorrectionData = true;
						// Not implemented in server
					}
				}
			}

			is UDPPacket18MagnetometerAccuracy -> {}

			is UDPPacket4Acceleration -> {
				val tracker = connection?.getTracker(packet.sensorId) ?: return
				if (tracker.status == TrackerStatus.DISCONNECTED || tracker.status == TrackerStatus.TIMED_OUT) {
					tracker.status = TrackerStatus.OK
				}
				// sensorOffset is applied correctly since protocol 22
				// See: https://github.com/SlimeVR/SlimeVR-Tracker-ESP/pull/480
				if (connection.protocolVersion >= 22) {
					tracker.setAcceleration(packet.acceleration)
				} else {
					tracker.setAcceleration(SENSOR_OFFSET_CORRECTION.sandwich(packet.acceleration))
				}
			}

			is UDPPacket10PingPong -> {
				if (connection == null) return
				if (connection.lastPingPacketId == packet.pingId) {
					for (t in connection.trackers.values) {
						t.ping = (System.currentTimeMillis() - connection.lastPingPacketTime).toInt() / 2
						t.dataTick()
					}
				} else {
					LogManager.debug(
						"[TrackerServer] Wrong ping id ${packet.pingId} != ${connection.lastPingPacketId}",
					)
				}
			}

			is UDPPacket11Serial -> {
				if (connection == null) return
				println("[${connection.name}] ${packet.serial}")
			}

			is UDPPacket12BatteryLevel -> connection?.trackers?.values?.forEach {
				it.batteryVoltage = packet.voltage
				// Firmware does not verify the voltage level at all
				// Instead guess if a battery is present or not
				// Too low or high voltage should mean there is no battery or there is a measurement error
				// Some ESP can run at 2.3V, set a limit at 2V
				// Below this the tracker is definitely dead if everything is working properly
				if (packet.voltage != null) {
					if (packet.voltage!! > 2f && packet.voltage!! < 6f) {
						// Assuming floor when converting to int
						it.batteryLevel = if (packet.level < 0.01f) -1f else packet.level * 100
					} else {
						it.batteryLevel = 0f
					}
				} else {
					it.batteryLevel = packet.level * 100
				}
				// Server displays 0% if received 255 or -1, otherwise 0 will hide battery icon
			}

			is UDPPacket13Tap -> {
				val tracker = connection?.getTracker(packet.sensorId) ?: return
				LogManager.info(
					"[TrackerServer] Tap packet received from ${tracker.name}: ${packet.tap}",
				)
			}

			is UDPPacket14Error -> {
				LogManager.severe(
					"[TrackerServer] Error received from $received: ${packet.errorNumber}",
				)
				val tracker = connection?.getTracker(packet.sensorId) ?: return
				tracker.status = TrackerStatus.ERROR
			}

			is UDPPacket15SensorInfo -> {
				if (connection == null) return
				val magStatus = packet.sensorConfig?.magStatus ?: MagnetometerStatus.NOT_SUPPORTED
				setUpSensor(
					connection,
					packet.sensorId,
					packet.sensorType,
					packet.sensorStatus,
					magStatus,
					packet.trackerPosition,
					packet.trackerDataType,
					packet.hasCompletedRestCalibration,
				)
				// Send ack
				bb.limit(bb.capacity())
				bb.rewind()
				parser.writeSensorInfoResponse(bb, connection, packet)
				transport.send(connection.address, bb)
				LogManager.info(
					"[TrackerServer] Sensor info for ${connection.descriptiveName}/${packet.sensorId}: ${packet.sensorStatus}, mag $magStatus",
				)
			}

			is UDPPacket19SignalStrength -> connection?.trackers?.values?.forEach {
				it.signalStrength = packet.signalStrength
			}

			is UDPPacket20Temperature -> {
				val tracker = connection?.getTracker(packet.sensorId) ?: return
				tracker.temperature = packet.temperature
			}

			is UDPPacket21UserAction -> {
				if (connection == null) return
				var name = ""
				when (packet.type) {
					UDPPacket21UserAction.RESET_FULL -> {
						name = "Full reset"
						VRServer.instance.scheduleResetTrackersFull(
							RESET_SOURCE_NAME,
							(VRServer.instance.configManager.vrConfig.resetsConfig.fullResetDelay * 1000).toLong(),
						)
					}

					UDPPacket21UserAction.RESET_YAW -> {
						name = "Yaw reset"
						VRServer.instance.scheduleResetTrackersYaw(RESET_SOURCE_NAME, (VRServer.instance.configManager.vrConfig.resetsConfig.yawResetDelay * 1000).toLong())
					}

					UDPPacket21UserAction.RESET_MOUNTING -> {
						name = "Mounting reset"
						VRServer
							.instance
							.resetHandler
							.sendStarted(ResetType.Mounting)
						VRServer.instance.scheduleResetTrackersMounting(RESET_SOURCE_NAME, (VRServer.instance.configManager.vrConfig.resetsConfig.mountingResetDelay * 1000).toLong())
					}

					UDPPacket21UserAction.PAUSE_TRACKING -> {
						name = "Pause tracking toggle"
						VRServer.instance.togglePauseTracking(RESET_SOURCE_NAME)
					}
				}

				LogManager.info(
					"[TrackerServer] User action from ${connection.descriptiveName} received. $name performed.",
				)
			}

			is UDPPacket22FeatureFlags -> {
				if (connection == null) return
				// Respond with server flags
				bb.limit(bb.capacity())
				bb.rewind()
				parser.write(bb, connection, packet)
				transport.send(connection.address, bb)
				connection.firmwareFeatures = packet.firmwareFeatures
			}

			is UDPPacket24AckConfigChange -> {
				if (connection == null) return
				val queue = queues[Triple(connection.address, packet.configType, packet.sensorId)] ?: run {
					LogManager.severe("[TrackerServer] Error, acknowledgment of config change that we don't have in our queue.")
					return
				}
				val changed = queue.removeFirst()
				changed.channel.resume(true)
				val trackers = if (SensorSpecificPacket.isGlobal(packet.sensorId)) {
					connection.trackers.values.toList()
				} else {
					listOf(connection.getTracker(packet.sensorId) ?: return)
				}
				LogManager.info("[TrackerServer] Acknowledged config change on ${connection.descriptiveName} (${trackers.map { it.trackerNum }.joinToString()}). Config changed on ${packet.configType}")
			}

			is UDPPacket26FlexData -> {
				val tracker = connection?.getTracker(packet.sensorId) ?: return
				if (tracker.trackerDataType == TrackerDataType.FLEX_RESISTANCE) {
					tracker.trackerFlexHandler.setFlexResistance(packet.flexData)
				} else if (tracker.trackerDataType == TrackerDataType.FLEX_ANGLE) {
					tracker.trackerFlexHandler.setFlexAngle(packet.flexData)
				}
				tracker.dataTick()
			}

			is UDPPacket27Position -> {
				val tracker = connection?.getTracker(packet.sensorId) ?: return
				tracker.position = packet.position
				// dont call dataTick here as this is just position update
			}

			is UDPPacket200ProtocolChange -> {}
		}
	}

	fun getConnections(): List<UDPDevice?> = connections

	// FIXME: for some reason it ends up disconnecting after 30 seconds have passed instead of immediately
	fun disconnectDevice(device: UDPDevice) {
		synchronized(connections) {
			connections.remove(device)
			connectionsByMAC.remove(device.hardwareIdentifier)
			(device.address as? TcpTracker)?.close()
			connectionsByAddress.filter { (_, dev) -> dev.id == device.id }.keys.forEach(
				connectionsByAddress::remove,
			)
		}
		device.trackers.forEach { (_, tracker) ->
			tracker.status = TrackerStatus.DISCONNECTED
		}

		LogManager.info(
			"[TrackerServer] Forcefully disconnected ${device.hardwareIdentifier} device.",
		)
	}

	companion object {
		/**
		 * Change between IMU axes and OpenGL/SteamVR axes
		 */
		private val AXES_OFFSET = fromRotationVector(-FastMath.HALF_PI, 0f, 0f)

		// TODO: Set this offset to Quaternion.IDENTITY when the firmware is corrected!
		// 270 deg (-90 deg) default for officials
		private val SENSOR_OFFSET_CORRECTION = Quaternion.rotationAroundZAxis(-FastMath.HALF_PI)
		private const val RESET_SOURCE_NAME = "TrackerServer"
	}
}
