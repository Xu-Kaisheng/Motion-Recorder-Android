package dev.slimevr.tracking.trackers.udp

import org.junit.jupiter.api.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrackerTransportTest {
	private val localhost = InetAddress.getByName("127.0.0.1")
	private val parser = UDPProtocolParser()

	private fun discovery() = ByteBuffer.allocate(40)
		.putInt(0, 3)
		.putInt(36, 22)

	private fun TrackerTransport.pollUntil(done: () -> Boolean) {
		val start = System.nanoTime()
		while (!done() && System.nanoTime() - start < 5_000_000_000L) poll(20)
		assertTrue(done())
	}

	@Test
	fun retriesBusyPortsAndRecognizesDiscoveryBeforeTcpIsReady() {
		TrackerTransport { _, _ -> error("不应接收到帧") }.use { transport ->
			val tcpPort = ServerSocket(0).use { tcp ->
				val udpPort = DatagramSocket(0).use { udp ->
					transport.bind(udp.localPort, tcp.localPort)
					assertEquals(-1, transport.udpPort)
					assertTrue(transport.tcpPort == null)
					udp.localPort
				}
				transport.pollUntil { transport.udpPort == udpPort }
				assertTrue(transport.tcpPort == null)
				assertTrue(transport.isDiscovery(InetSocketAddress(localhost, 6969), discovery()))
				tcp.localPort
			}
			transport.pollUntil { transport.tcpPort == tcpPort }
		}
	}

	@Test
	fun requiresDiscoveryAndFullHandshake() {
		TrackerTransport { _, _ -> error("不应接收到帧") }.use { transport ->
			transport.bind(0, 0)
			Socket(localhost, transport.tcpPort!!).use { client ->
				transport.poll(500)
				client.soTimeout = 1500
				assertEquals(-1, client.getInputStream().read())
			}
			val from = InetSocketAddress(localhost, 6969)
			assertFalse(transport.isDiscovery(from, discovery().putInt(36, 20)))
			val full = ByteBuffer.allocate(51)
			full.put(discovery()).put(4).put("v1.0".toByteArray()).put(byteArrayOf(1, 2, 3, 4, 5, 6))
			full.flip()
			assertFalse(transport.isDiscovery(from, full))
			val handshake = parser.parse(full, null).single() as UDPPacket3Handshake
			assertEquals("01:02:03:04:05:06", handshake.macString)
			assertEquals(22, handshake.protocolVersion)
		}
	}

	@Test
	fun tenStreamsWithSplitPrefixesAndCoalescedPackets() {
		val received = mutableMapOf<TcpTracker, MutableList<Long>>()
		var discovered = false
		lateinit var transport: TrackerTransport
		transport = TrackerTransport { peer, data ->
			if (peer is InetSocketAddress && transport.isDiscovery(peer, data)) {
				val response = ByteBuffer.allocate(64)
				parser.writeHandshakeResponse(response, null)
				transport.send(peer, response)
				discovered = true
			} else {
				val stream = peer as TcpTracker
				val frames = received.getOrPut(stream) { mutableListOf() }
				if (frames.isEmpty()) {
					val response = ByteBuffer.allocate(12)
					parser.write(response, null, UDPPacket1Heartbeat)
					transport.send(stream, response)
				}
				assertEquals(12, data.remaining())
				assertEquals(0, data.int)
				frames.add(data.long)
			}
		}
		transport.use {
			it.bind(0, 0)
			DatagramSocket().use { socket ->
				socket.soTimeout = 1500
				socket.send(DatagramPacket(discovery().array(), 40, localhost, it.udpPort))
				it.pollUntil { discovered }
				val reply = DatagramPacket(ByteArray(64), 64)
				socket.receive(reply)
				assertContentEquals(byteArrayOf(3) + "Hey OVR =D 5".toByteArray(), reply.data.copyOf(13))
			}
			val clients = mutableListOf<Socket>()
			try {
				repeat(10) { _ ->
					val client = Socket(localhost, it.tcpPort!!)
					clients.add(client)
					client.soTimeout = 1500
					client.tcpNoDelay = true
					client.getOutputStream().write(0)
					it.poll(100)
					it.poll(100)
					assertTrue(received.isEmpty())
				}
				clients.forEachIndexed { index, client ->
					val batch = ByteBuffer.allocate(14 * 200)
					repeat(200) { sequence ->
						batch.putShort(12).putInt(0).putLong(index * 1000L + sequence)
					}
					client.getOutputStream().write(batch.array(), 1, batch.capacity() - 1)
				}
				it.pollUntil { received.values.sumOf { frames -> frames.size } == 2000 }
				assertEquals(10, received.size)
				for ((index, frames) in received.values.sortedBy { frames -> frames.first() }.withIndex()) {
					assertEquals(List(200) { seq -> index * 1000L + seq }, frames)
				}
				clients.forEach { client ->
					val input = DataInputStream(client.getInputStream())
					assertEquals(12, input.readUnsignedShort())
					assertEquals(1, input.readInt())
					assertEquals(0L, input.readLong())
				}
			} finally {
				clients.forEach { client -> client.close() }
			}
		}
	}

	@Test
	fun bundleCarriesRotationAndAcceleration() {
		val bundle = ByteBuffer.allocate(128)
		bundle.putInt(100).putLong(12)
		bundle.putShort(23).putInt(17).put(3).put(1)
		bundle.putFloat(0f).putFloat(0f).putFloat(0f).putFloat(1f).put(255.toByte())
		bundle.putShort(17).putInt(4).putFloat(2f).putFloat(3f).putFloat(-4f).put(3)
		bundle.flip()
		val packets = parser.parse(bundle, null)
		assertEquals(2, packets.size)
		assertEquals(3, (packets[0] as UDPPacket17RotationData).sensorId)
		assertEquals(3, (packets[1] as UDPPacket4Acceleration).sensorId)
	}

	@Test
	fun compactBundleAndInvalidPacketSizes() {
		val bundle = ByteBuffer.allocate(128)
		bundle.putInt(101).putLong(1)
		bundle.put(16).put(23).put(2)
		repeat(3) { bundle.putShort(0) }
		bundle.putShort(32767)
		repeat(3) { bundle.putShort(128) }
		bundle.flip()
		val rotation = parser.parse(bundle, null).single() as UDPPacket23RotationAndAcceleration
		assertEquals(2, rotation.sensorId)
		bundle.rewind()
		bundle.put(12, 17)
		assertFailsWith<IOException> { parser.parse(bundle, null) }
		bundle.rewind()
		bundle.putInt(0, 100).putShort(12, -1)
		assertFailsWith<IOException> { parser.parse(bundle, null) }
		bundle.rewind()
		bundle.putInt(0, 11).putInt(12, Int.MAX_VALUE)
		assertFailsWith<IOException> { parser.parse(bundle, null) }
	}
}
