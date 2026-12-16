package dev.slimevr.recording

import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

object CaptureCsv {
	/** 输出由调用方关闭。只索引设备与映射变化，逐条读取传感器和骨架记录。 */
	@JvmStatic
	fun export(file: File, output: OutputStream) {
		Exporter(output).run(file)
	}

	@JvmStatic
	fun main(args: Array<String>) {
		require(args.size == 2) { "需要输入文件路径和新建 CSV 的路径" }
		Files.newOutputStream(File(args[1]).toPath(), StandardOpenOption.CREATE_NEW).use {
			export(File(args[0]), it)
		}
	}

	private class Mapping(
		val ns: Long,
		val id: Int,
		val sensor: Int,
		val tracker: Int? = null,
		val body: String = "UNKNOWN",
		val imu: String = "",
		val origin: String = "",
		val status: String = "",
	)

	private class Channel(val id: Int, val sensor: Int, var firstNs: Long) {
		val mappings = ArrayList<Mapping>()

		fun at(ns: Long): Mapping? {
			var lo = 0
			var hi = mappings.size
			while (lo < hi) {
				val mid = (lo + hi) ushr 1
				if (mappings[mid].ns <= ns) lo = mid + 1 else hi = mid
			}
			return mappings.getOrNull(lo - 1)
		}
	}

	private fun ByteBuffer.u8(i: Int) = get(i).toInt() and 255
	private fun ByteBuffer.text(i: Int) = String(array(), i, limit() - i, Charsets.UTF_8)

	// 文本只在读取元数据时转义。来自设备的标识不得被表格软件当作公式。
	private fun escaped(text: String): String {
		val first = text.firstOrNull { !it.isWhitespace() && it != '\uFEFF' }
		val safe = if ((first != null && first in "=+-@") || text.startsWith('\t') ||
			text.startsWith('\n') || text.startsWith('\r')
		) "'" + text else text
		return if (safe.any { it in ",\"\n\r" }) "\"" + safe.replace("\"", "\"\"") + "\"" else safe
	}

	private class Exporter(output: OutputStream) {
		private val writer = output.writer(Charsets.UTF_8).buffered(64 * 1024)
		private val devices = HashMap<Int, String>()
		private val channels = LinkedHashMap<Long, Channel>()
		private val trackers = HashMap<Int, Mapping>()
		private var bones = emptyList<String>()
		private var frame = 0L
		private var startMs = 0L
		private var data = ByteBuffer.allocate(8192)
		private val line = StringBuilder(512)
		private var position = 0

		private fun key(id: Int, sensor: Int) = (id.toLong() shl 32) or (sensor.toLong() and 0xffffffffL)

		fun run(file: File) {
			scan(file, true)
			writer.write(HEADER)
			writer.write("\r\n")
			val changes = mutableListOf<Mapping>()
			for (channel in channels.values) {
				channel.mappings.sortBy { it.ns }
				var previous: Mapping? = null
				for (m in channel.mappings) {
					if (previous == null) {
						mapping(m)
					} else if (m.tracker != previous.tracker || m.body != previous.body ||
						m.imu != previous.imu || m.origin != previous.origin
					) {
						changes.add(m)
					}
					previous = m
				}
				if (previous == null) mapping(Mapping(channel.firstNs, channel.id, channel.sensor))
			}
			changes.sortBy { it.ns }
			changes.forEach { mapping(it) }
			scan(file, false)
			writer.flush()
		}

		private fun scan(file: File, indexing: Boolean) {
			DataInputStream(file.inputStream().buffered(128 * 1024)).use { input ->
				require(input.readInt() == 0x48474331) { "文件格式错误" }
				startMs = input.readLong()
				while (true) {
					val tag = input.read()
					if (tag < 0 || tag == 255) break
					val ns: Long
					try {
						ns = input.readLong()
						val length = input.readInt()
						require(length in 0..4 * 1024 * 1024) { "记录长度异常" }
						if (length > data.capacity()) data = ByteBuffer.allocate(length)
						data.clear()
						data.limit(length)
						data.order(ByteOrder.BIG_ENDIAN)
						input.readFully(data.array(), 0, length)
					} catch (_: EOFException) {
						// 录制中断时保留末尾之前的完整记录。
						break
					}
					when (tag) {
						1 -> if (indexing) devices[data.getInt(0)] = escaped(data.text(4))
						2, 3 -> sample(ns, tag == 3, indexing)
						4 -> if (!indexing) bones = data.text(0).split(',').map { escaped(it) }
						5 -> if (indexing) {
							val parts = data.text(12).split(',')
							require(parts.size == 4) { "追踪器映射错误" }
							val channel = channel(data.getInt(4), data.getInt(8), ns)
							channel.mappings.add(
								Mapping(
									ns, channel.id, channel.sensor, data.getInt(0),
									escaped(parts[1].ifEmpty { "UNASSIGNED" }), escaped(parts[3]),
									escaped(parts[0]), escaped(parts[2]),
								),
							)
						} else {
							val m = channels[key(data.getInt(4), data.getInt(8))]?.at(ns)
							if (m != null) trackers[data.getInt(0)] = m
						}
						6 -> if (!indexing) pose(ns)
					}
				}
			}
		}

		private fun channel(id: Int, sensor: Int, ns: Long): Channel {
			val channel = channels.getOrPut(key(id, sensor)) { Channel(id, sensor, ns) }
			channel.firstNs = minOf(ns, channel.firstNs)
			return channel
		}

		// 按列序号追加，空列只写分隔符。复用整行缓冲，骨架各分量直接写入。
		private fun column(index: Int): StringBuilder {
			check(index >= position)
			while (position < index) {
				line.append(',')
				position++
			}
			return line
		}

		private fun begin(type: String, ns: Long) {
			position = 0
			line.setLength(0)
			line.append(type)
			column(1).append(ns)
		}

		private fun identity(id: Int?, sensor: Int?, tracker: Int?, m: Mapping?) {
			if (id != null) column(2).append(devices[id] ?: "UNKNOWN")
			if (sensor != null) column(3).append(sensor)
			if (tracker != null) column(4).append(tracker)
			column(5).append(m?.body ?: "UNKNOWN")
			if (m != null) {
				column(6).append(m.imu)
				column(7).append(m.origin)
				column(8).append(m.status)
			}
		}

		private fun mapping(m: Mapping) {
			begin("mapping", m.ns)
			identity(m.id, m.sensor, m.tracker, m)
			column(LAST).append(startMs)
			end()
		}

		private fun end() {
			column(LAST).append("\r\n")
			writer.append(line)
		}

		private fun sample(ns: Long, hid: Boolean, indexing: Boolean) {
			val id = data.getInt(0)
			val packet = data.u8(if (hid) 4 else 12)
			val sensor = when {
				hid || packet == 1 -> 0
				packet == 16 -> 1
				packet == 4 -> if (data.limit() >= 26) data.u8(25) else 0
				packet == 105 -> {
					if ((data.limit() != 55 && data.limit() != 63) || data.u8(13) != 1 || data.u8(15) !in 1..2) return
					data.u8(14)
				}
				else -> data.u8(13)
			}
			val channel = channel(id, sensor, ns)
			if (indexing) return
			val m = channel.at(ns)
			fun row(type: String) {
				begin(type, ns)
				identity(id, sensor, m?.tracker, m)
				column(9).append(if (hid) "hid" else "network")
				if (!hid) column(10).append(data.getLong(4).toULong().toString())
				column(11).append(packet)
			}

			if (hid) {
				data.order(ByteOrder.LITTLE_ENDIAN)
				row("hid")
				val hex = column(HID_HEX)
				for (i in 4 until 20) {
					val byte = data.u8(i)
					hex.append(HEX[byte ushr 4]).append(HEX[byte and 15])
				}
				end()
				if ((packet == 0 || packet == 2) && data.u8(8) != 0) {
					row("temperature")
					column(TEMP).append(data.u8(8) / 2f - 39f)
					end()
				}
				if (packet != 1 && packet != 2 && packet != 4 && packet != 7) return
				row("rotation")
				column(14).append(1)
				val compact = packet == 2 || packet == 7
				if (compact) compactRotation(data.getInt(9)) else shorts(QX, 6, 4, 1f / 32768)
				end()
				val magnetic = packet == 4
				row(if (magnetic) "magnetic_field" else "linear_acceleration")
				shorts(if (magnetic) MX else AX, if (compact) 13 else 14, 3, if (magnetic) 1000f / 1024 else 1f / 128)
				end()
				return
			}

			when (packet) {
				105 -> {
					row("raw_imu")
					if (data.limit() == 63) column(12).append(data.getLong(16).toULong().toString())
					val integer = data.u8(15) == 1
					column(13).append(if (integer) "int32" else "float32")
					data.position(data.limit() - 39)
					for (i in GX..MX step 4) {
						for (j in i..i + 2) {
							if (integer) column(j).append(data.int) else column(j).append(data.float)
						}
						column(i + 3).append(data.get().toInt() and 255)
					}
				}
				1, 16, 17 -> {
					row("rotation")
					column(14).append(if (packet == 17) data.u8(14) else 1)
					if (packet == 17) column(15).append(data.u8(31))
					floats(QX, if (packet == 17) 15 else 13, 4)
				}
				23 -> {
					row("rotation")
					column(14).append(1)
					shorts(QX, 14, 4, 1f / 32768)
					end()
					row("linear_acceleration")
					shorts(AX, 22, 3, 1f / 128)
				}
				4 -> {
					row("linear_acceleration")
					floats(AX, 13, 3)
				}
				18, 20, 26 -> {
					val field = when (packet) {
						18 -> "mag_accuracy"
						20 -> "temperature"
						else -> "flex"
					}
					row(field)
					column(if (packet == 20) TEMP else if (packet == 18) TEMP + 1 else TEMP + 2).append(data.getFloat(14))
				}
				27 -> {
					row("position")
					floats(TEMP + 3, 14, 3)
				}
				else -> return
			}
			end()
		}

		private fun compactRotation(bits: Int) {
			val x = (bits and 1023) / 512.0 - 1
			val y = (bits ushr 10 and 2047) / 1024.0 - 1
			val z = (bits ushr 21) / 1024.0 - 1
			val d = x * x + y * y + z * z
			val inv = 1 / sqrt(d + 1e-6)
			val angle = PI * 0.5 * d * inv
			val k = sin(angle) * inv
			column(QX).append(k * x)
			column(QX + 1).append(k * y)
			column(QX + 2).append(k * z)
			column(QX + 3).append(cos(angle))
		}

		private fun shorts(first: Int, offset: Int, count: Int, scale: Float) {
			for (i in 0 until count) column(first + i).append(data.getShort(offset + i * 2) * scale)
		}

		private fun floats(first: Int, offset: Int, count: Int) {
			for (i in 0 until count) column(first + i).append(data.getFloat(offset + i * 4))
		}

		private fun pose(ns: Long) {
			val paused = data.u8(0)
			var offset = 1
			for (bone in bones) {
				begin("skeleton", ns)
				column(16).append(frame)
				column(17).append(paused)
				column(18).append(bone)
				floats(QX, offset + 24, 4)
				floats(HEAD, offset, 6)
				end()
				offset += 40
			}
			while (offset < data.limit()) {
				val tracker = data.getInt(offset)
				val m = trackers[tracker]
				begin("tracker", ns)
				identity(m?.id, m?.sensor, tracker, m)
				column(16).append(frame)
				column(17).append(paused)
				floats(QX, offset + 4, 4)
				end()
				offset += 20
			}
			frame++
		}
	}

	private const val HEADER = "record_type,elapsed_ns,device,sensor,tracker_id,body_part,imu,origin,status," +
		"source,sequence,packet,device_us,format,data_type,accuracy,frame,paused,bone," +
		"gx,gy,gz,g_accuracy,ax,ay,az,a_accuracy,mx,my,mz,m_accuracy," +
		"qx,qy,qz,qw,head_x,head_y,head_z,tail_x,tail_y,tail_z," +
		"temperature_c,mag_accuracy,flex,x,y,z,hid_hex,start_unix_ms"
	private const val GX = 19
	private const val AX = 23
	private const val MX = 27
	private const val QX = 31
	private const val HEAD = 35
	private const val TEMP = 41
	private const val HID_HEX = 47
	private const val LAST = 48
	private const val HEX = "0123456789abcdef"
}
