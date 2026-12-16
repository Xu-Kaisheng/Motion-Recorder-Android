package dev.slimevr.recording

import java.io.Closeable
import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList

internal sealed interface CaptureEvent

internal class Sample(
	val ns: Long,
	val device: String,
	val data: ByteArray,
	val hid: Boolean,
) : CaptureEvent

internal class Pose(
	val ns: Long,
	val names: ByteArray,
	val bones: ByteArray,
	val inputs: List<TrackerInput>,
) : CaptureEvent

internal class TrackerInput(
	val id: Int,
	val origin: String,
	val device: String,
	val sensor: Int,
	val position: String,
	val status: String,
	val imu: String,
	val x: Float,
	val y: Float,
	val z: Float,
	val w: Float,
) {
	fun sameMapping(other: TrackerInput) =
		position == other.position && status == other.status && imu == other.imu &&
			origin == other.origin && device == other.device && sensor == other.sensor
}

/** HGC1 格式见 tools/CAPTURE.md。拆包、编号和所有 I/O 仅在写线程执行。 */
internal class CaptureWriter(output: OutputStream) : Closeable {
	private class Counts(val id: String) {
		@Volatile var raw = 0L
		@Volatile var rotations = 0L
		@Volatile var lastSampleNs = -1L
	}

	private val out = DataOutputStream(output.buffered(256 * 1024))
	private val ids = HashMap<String, Int>()
	private val counts = CopyOnWriteArrayList<Counts>()
	private val mappings = HashMap<Int, TrackerInput>()
	private var malformed = 0L
	val startNs = System.nanoTime()

	@Volatile var raw = 0L
		private set
	@Volatile var rotations = 0L
		private set
	@Volatile var frames = 0L
		private set
	@Volatile var devices = 0
		private set

	init {
		out.writeBytes("HGC1")
		out.writeLong(System.currentTimeMillis())
		out.flush()
	}

	private fun header(tag: Int, ns: Long, length: Int) {
		out.writeByte(tag)
		out.writeLong(ns)
		out.writeInt(length)
	}

	private fun device(ns: Long, name: String): Int =
		ids.getOrPut(name) {
			val index = ids.size
			val text = name.toByteArray()
			header(1, ns, text.size + 4)
			out.writeInt(index)
			out.write(text)
			counts.add(Counts(name))
			devices = index + 1
			index
		}

	fun sources() = counts.map { MotionCapture.Source(it.id, it.raw, it.rotations, it.lastSampleNs) }

	private fun countRotation(index: Int, ns: Long) {
		counts[index].lastSampleNs = ns
		counts[index].rotations++
		rotations++
	}

	fun write(event: CaptureEvent) {
		when (event) {
			is Sample -> if (event.hid) writeHid(event) else writeNetwork(event)
			is Pose -> writePose(event)
		}
	}

	private fun writeNetwork(event: Sample) {
		val data = ByteBuffer.wrap(event.data)
		val kind = data.int
		val seq = data.long
		if (kind != 100 && kind != 101) {
			writePacket(event, seq, kind, data.position(), data.remaining())
			return
		}

		val compact = kind == 101
		val typeBytes = if (compact) 1 else 4
		while (data.hasRemaining()) {
			if (!compact && data.remaining() < 2) {
				malformed++
				return
			}
			val size = if (compact) data.get().toInt() and 255 else data.short.toInt() and 65535
			if (size == 0) continue
			if (size < typeBytes || size > data.remaining()) {
				malformed++
				return
			}
			val id = if (compact) data.get().toInt() and 255 else data.int
			val length = size - typeBytes
			writePacket(event, seq, id, data.position(), length)
			data.position(data.position() + length)
		}
	}

	private fun writePacket(event: Sample, seq: Long, type: Int, offset: Int, length: Int) {
		// 限定传感器包，排除串口文本、握手等可能包含隐私的信息。
		val minLength = when (type) {
			1, 16 -> 16
			4 -> 12
			17 -> 19
			18, 20, 26 -> 5
			23 -> 15
			27 -> 13
			105 -> 1
			else -> return
		}
		if (length < minLength) {
			malformed++
			return
		}
		val index = device(event.ns, event.device)
		header(2, event.ns, length + 13)
		out.writeInt(index)
		out.writeLong(seq)
		out.writeByte(type)
		out.write(event.data, offset, length)

		when (type) {
			1, 16, 17, 23 -> countRotation(index, event.ns)
			105 -> if (event.data[offset].toInt() == 1) {
				if ((length == 42 || length == 50) && event.data[offset + 2].toInt() in 1..2) {
					counts[index].raw++
					counts[index].lastSampleNs = event.ns
					raw++
				} else {
					malformed++
				}
			}
		}
	}

	private fun writeHid(event: Sample) {
		val index = device(event.ns, event.device)
		header(3, event.ns, 4 + event.data.size)
		out.writeInt(index)
		out.write(event.data)
		when (event.data[0].toInt()) {
			1, 2, 4, 7 -> countRotation(index, event.ns)
		}
	}

	private fun writePose(event: Pose) {
		if (frames == 0L) {
			header(4, event.ns, event.names.size)
			out.write(event.names)
		}
		for (input in event.inputs) {
			if (mappings[input.id]?.sameMapping(input) == true) continue
			mappings[input.id] = input
			val index = device(event.ns, input.device)
			val metadata = "${input.origin},${input.position},${input.status},${input.imu}".toByteArray()
			header(5, event.ns, 12 + metadata.size)
			out.writeInt(input.id)
			out.writeInt(index)
			out.writeInt(input.sensor)
			out.write(metadata)
		}

		header(6, event.ns, event.bones.size + event.inputs.size * 20)
		out.write(event.bones)
		for (input in event.inputs) {
			out.writeInt(input.id)
			out.writeFloat(input.x)
			out.writeFloat(input.y)
			out.writeFloat(input.z)
			out.writeFloat(input.w)
		}
		frames++
	}

	fun flush() = out.flush()

	fun finish(ns: Long, dropped: Long) {
		header(255, ns, 40)
		out.writeLong(raw)
		out.writeLong(rotations)
		out.writeLong(frames)
		out.writeLong(dropped)
		out.writeLong(malformed)
	}

	override fun close() = out.close()
}
