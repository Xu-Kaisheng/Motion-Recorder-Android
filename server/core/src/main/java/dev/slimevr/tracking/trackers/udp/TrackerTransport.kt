package dev.slimevr.tracking.trackers.udp

import io.eiren.util.logging.LogManager
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel

// TCP 和 UDP 共用网络线程，避免不同设备并发访问协议解析器和追踪器状态。
internal class TrackerTransport(
	private val receivePacket: (SocketAddress, ByteBuffer) -> Unit,
) : Closeable {
	private val selector = Selector.open()
	private var udp: DatagramChannel? = null
	private var listener: ServerSocketChannel? = null
	private var requestedUdpPort = -1
	private var requestedTcpPort = -1
	private var lastBindNanos = 0L
	private val streams = mutableSetOf<TcpTracker>()
	private val discoveries = LinkedHashMap<InetAddress, Long>()
	private val packet = ByteBuffer.allocate(MAX_PACKET_SIZE)

	val udpPort get() = udp?.socket()?.localPort ?: -1
	val tcpPort get() = listener?.socket()?.localPort

	fun bind(port: Int, tcpPort: Int = 6970) {
		requestedUdpPort = port
		requestedTcpPort = tcpPort
		bindMissing(retry = false)
	}

	private fun bindMissing(retry: Boolean) {
		lastBindNanos = System.nanoTime()
		if (udp == null) {
			try {
				val channel = DatagramChannel.open()
				udp = channel
				channel.socket().broadcast = true
				channel.socket().receiveBufferSize = 512 * 1024
				channel.socket().bind(InetSocketAddress(requestedUdpPort))
				channel.configureBlocking(false)
				channel.register(selector, SelectionKey.OP_READ)
				if (retry) LogManager.info("[TrackerServer] 已恢复 UDP $udpPort 监听")
			} catch (e: IOException) {
				udp?.close()
				udp = null
				if (!retry) LogManager.warning("[TrackerServer] 无法监听 UDP $requestedUdpPort，将自动重试", e)
			}
		}
		if (listener != null) return
		try {
			val server = ServerSocketChannel.open()
			listener = server
			server.socket().reuseAddress = true
			server.socket().bind(InetSocketAddress(requestedTcpPort), MAX_CLIENTS)
			server.configureBlocking(false)
			server.register(selector, SelectionKey.OP_ACCEPT)
			if (retry) LogManager.info("[TrackerServer] 已恢复 TCP $tcpPort 监听")
		} catch (e: IOException) {
			listener?.close()
			listener = null
			if (!retry) LogManager.warning("[TrackerServer] 无法监听 TCP $requestedTcpPort，将自动重试", e)
		}
	}

	// TCP 追踪器的发现包只有板型、传感器和协议版本，MAC 在随后的 TCP 握手中上报。
	fun isDiscovery(from: InetSocketAddress, data: ByteBuffer): Boolean {
		if (data.remaining() != 40 || data.getInt(0) != UDPProtocolParser.PACKET_HANDSHAKE ||
			data.getLong(4) != 0L || data.getInt(36) != 22
		) return false
		// 端口暂不可用时仍要截住发现帧，不能将它当作无 MAC 的旧 UDP 设备。
		if (listener == null) return true
		if (discoveries.size >= MAX_CLIENTS * 2) discoveries.remove(discoveries.keys.first())
		discoveries[from.address] = System.nanoTime()
		return true
	}

	fun poll(timeoutMillis: Long = 250) {
		if ((udp == null || listener == null) && System.nanoTime() - lastBindNanos >= 1_000_000_000L) {
			bindMissing(retry = true)
		}
		if (selector.select(timeoutMillis) == 0) return
		val iterator = selector.selectedKeys().iterator()
		while (iterator.hasNext()) {
			val key = iterator.next()
			iterator.remove()
			if (!key.isValid) continue
			val stream = key.attachment() as? TcpTracker
			val channel = key.channel()
			try {
				when {
					channel is DatagramChannel -> {
						// 限制单轮读取数量，给其他连接及定时心跳保留处理机会。
						for (i in 0 until 64) {
							packet.clear()
							val from = channel.receive(packet) ?: break
							packet.flip()
							receivePacket(from, packet)
						}
					}
					key.isAcceptable -> accept()
					stream != null -> {
						if (key.isWritable) stream.flush()
						if (key.isReadable) stream.read(packet, receivePacket)
					}
				}
			} catch (e: Exception) {
				stream?.close()
				LogManager.warning("[TrackerServer] 接收追踪器数据失败，来源 ${stream ?: "UDP"}", e)
			}
		}
	}

	private fun accept() {
		val client = listener?.accept() ?: return
		try {
			val discoveredAt = discoveries[client.socket().inetAddress]
			if (streams.size >= MAX_CLIENTS || discoveredAt == null || System.nanoTime() - discoveredAt > 10_000_000_000L) {
				client.close()
				return
			}
			client.configureBlocking(false)
			client.socket().tcpNoDelay = true
			val key = client.register(selector, SelectionKey.OP_READ)
			val stream = TcpTracker(client, key)
			key.attach(stream)
			streams.add(stream)
		} catch (e: Exception) {
			client.close()
			throw e
		}
	}

	fun expireIdleClients() {
		val now = System.nanoTime()
		streams.removeAll { stream ->
			if (stream.isIdle(now)) stream.close()
			!stream.isOpen
		}
	}

	fun send(to: SocketAddress, data: ByteBuffer) {
		data.flip()
		try {
			if (to is TcpTracker) {
				if (to.isOpen) to.send(data)
			} else {
				udp?.send(data, to)
			}
		} catch (e: IOException) {
			if (to is TcpTracker) to.close()
			LogManager.warning("[TrackerServer] 向 $to 发送数据失败", e)
		}
	}

	override fun close() {
		streams.forEach { it.close() }
		listener?.close()
		udp?.close()
		selector.close()
	}

	companion object {
		private const val MAX_CLIENTS = 24
		const val MAX_PACKET_SIZE = 1472
	}
}

// 每次连接使用独立的键，即使源端口重用也不能继承旧连接的配对状态。
internal class TcpTracker(
	private val channel: SocketChannel,
	private val key: SelectionKey,
) : SocketAddress(), Closeable {
	val remote = channel.remoteAddress as InetSocketAddress
	val isOpen get() = channel.isOpen
	private val incoming = ByteBuffer.allocate(8192)
	private val outgoing = ByteBuffer.allocate(2048)
	private var lastPacketNanos = System.nanoTime()
	var paired = false

	fun isIdle(now: Long) = now - lastPacketNanos > if (paired) 8_000_000_000L else 3_000_000_000L

	fun read(packet: ByteBuffer, receivePacket: (SocketAddress, ByteBuffer) -> Unit) {
		if (channel.read(incoming) < 0) {
			close()
			return
		}
		incoming.flip()
		while (isOpen && incoming.remaining() >= 2) {
			val length = incoming.getShort(incoming.position()).toInt() and 0xffff
			if (length !in 12..packet.capacity()) throw ProtocolException("无效的 TCP 帧长 $length")
			if (incoming.remaining() < length + 2) break
			packet.clear()
			packet.put(incoming.array(), incoming.position() + 2, length)
			incoming.position(incoming.position() + length + 2)
			packet.flip()
			lastPacketNanos = System.nanoTime()
			receivePacket(this, packet)
		}
		incoming.compact()
	}

	fun send(data: ByteBuffer) {
		// 写入缓慢时仅保留有界积压，不能阻塞其他设备的读取。
		if (outgoing.remaining() < data.remaining() + 2) throw IOException("TCP 发送缓冲区已满")
		outgoing.putShort(data.remaining().toShort())
		outgoing.put(data)
		flush()
	}

	fun flush() {
		outgoing.flip()
		channel.write(outgoing)
		outgoing.compact()
		key.interestOps(if (outgoing.position() == 0) SelectionKey.OP_READ else SelectionKey.OP_READ or SelectionKey.OP_WRITE)
	}

	override fun close() = channel.close()

	override fun toString() = "tcp://$remote"
}
