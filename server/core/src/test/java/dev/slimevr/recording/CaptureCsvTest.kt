package dev.slimevr.recording

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.FileAlreadyExistsException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CaptureCsvTest {
	@TempDir lateinit var dir: File
	private val input get() = dir.resolve("input.hgc")

	private fun convert(): String {
		val output = ByteArrayOutputStream()
		CaptureCsv.export(input, output)
		return output.toString("UTF-8")
	}

	private fun rows(csv: String = convert()): List<Map<String, String>> {
		val lines = csv.trimEnd().split("\r\n")
		val names = lines.first().split(',')
		assertEquals("record_type", names.first())
		assertEquals(names.size, names.distinct().size)
		return lines.drop(1).map {
			val values = it.split(',')
			assertEquals(names.size, values.size, it)
			names.zip(values).toMap()
		}
	}

	private fun pose(ns: Long, position: String, status: String): Pose {
		val data = ByteBuffer.allocate(41).put(1)
		repeat(10) { data.putFloat(it.toFloat()) }
		val input = TrackerInput(32, "UDP", "A", 1, position, status, "IMU", 0f, 0f, 0f, 1f)
		return Pose(ns, "HEAD".toByteArray(), data.array(), listOf(input))
	}

	@Test
	fun mappingsPrecedeDataAndFollowSampleTime() {
		val raw = ByteBuffer.allocate(62).putInt(105).putLong(-1L).put(1).put(1).put(1)
		raw.putLong(1797433258730236L).putInt(-77).putInt(2).putInt(3).put(255.toByte())
		val rotation = ByteBuffer.allocate(31).putInt(17).putLong(9L).put(1).put(1)
		rotation.putFloat(-0.5f).putFloat(0f).putFloat(0f).putFloat(1f).put(123)
		CaptureWriter(input.outputStream()).use { writer ->
			writer.write(Sample(4, "A", raw.array(), false))
			writer.write(Sample(15, "A", raw.array(), false))
			writer.write(pose(10, "UNASSIGNED", "OK"))
			writer.write(pose(20, "HEAD", "OK"))
			writer.write(pose(30, "HEAD", "DISCONNECTED"))
			writer.write(Sample(20, "A", rotation.array(), false))
			writer.write(Sample(32, "A", rotation.put(12, 0).array(), false))
			writer.finish(40, 0)
		}
		val rows = rows()
		val mappings = rows.takeWhile { it["record_type"] == "mapping" }
		assertEquals(listOf("UNASSIGNED", "UNKNOWN", "HEAD"), mappings.map { it["body_part"] })
		assertTrue(mappings.first().getValue("start_unix_ms").toLong() > 0)
		val rawRows = rows.filter { it["record_type"] == "raw_imu" }
		assertEquals(listOf("UNKNOWN", "UNASSIGNED"), rawRows.map { it["body_part"] })
		val first = rawRows.first()
		assertEquals("1797433258730236", first["device_us"])
		assertEquals("18446744073709551615", first["sequence"])
		assertEquals("-77", first["gx"])
		assertEquals("255", first["g_accuracy"])
		val rotations = rows.filter { it["record_type"] == "rotation" }
		assertEquals(listOf("HEAD", "UNKNOWN"), rotations.map { it["body_part"] })
		assertEquals("-0.5", rotations.first()["qx"])
		assertEquals("123", rotations.first()["accuracy"])
		val bone = rows.first { it["record_type"] == "skeleton" }
		assertEquals("HEAD", bone["bone"])
		assertEquals("1", bone["paused"])
		assertEquals("0.0", bone["head_x"])
		assertEquals("5.0", bone["tail_z"])
		assertEquals("9.0", bone["qw"])
		val tracker = rows.last { it["record_type"] == "tracker" }
		assertEquals("32", tracker["tracker_id"])
		assertEquals("HEAD", tracker["body_part"])
		assertEquals("DISCONNECTED", tracker["status"])
		assertEquals("1.0", tracker["qw"])
	}

	@Test
	fun hidAndNetworkUnits() {
		val hid = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
		hid.put(4).put(1).putShort(16384).putShort(0).putShort(0).putShort(0).putShort(-512)
		val packet = ByteBuffer.allocate(27).putInt(23).putLong(8).put(1)
		packet.putShort(-32768).putShort(0).putShort(0).putShort(0).putShort(64)
		val temp = ByteBuffer.allocate(17).putInt(20).putLong(9).put(1).putFloat(25.5f)
		CaptureWriter(input.outputStream()).use {
			it.write(Sample(1, "A", hid.array(), true))
			it.write(Sample(2, "B", packet.array(), false))
			it.write(Sample(3, "B", temp.array(), false))
			it.finish(4, 0)
		}
		val rows = rows()
		assertEquals(32, rows.first { it["record_type"] == "hid" }.getValue("hid_hex").length)
		assertEquals(listOf("0.5", "-1.0"), rows.filter { it["record_type"] == "rotation" }.map { it["qx"] })
		assertEquals("-500.0", rows.first { it["record_type"] == "magnetic_field" }["mx"])
		assertEquals("0.5", rows.first { it["record_type"] == "linear_acceleration" }["ax"])
		assertEquals("25.5", rows.first { it["record_type"] == "temperature" }["temperature_c"])
	}

	@Test
	fun quotedDeviceNameAndIncompleteTail() {
		CaptureWriter(input.outputStream()).use {
			it.write(Sample(3, "=设备,\"B\"", ByteArray(16), true))
		}
		input.appendBytes(byteArrayOf(2, 0))
		val output = dir.resolve("out.csv")
		val args = arrayOf(input.path, output.path)
		CaptureCsv.main(args)
		assertTrue(output.readText().contains("\"'=设备,\"\"B\"\"\""))
		assertFailsWith<FileAlreadyExistsException> { CaptureCsv.main(args) }
	}

	@Test
	fun splitUsesSampleTimeAndPreservesGlobalFrames() {
		val cut = 120_000_000_000L
		val temp = ByteBuffer.allocate(17).putInt(20).putLong(9).put(1).putFloat(25.5f)
		CaptureWriter(input.outputStream()).use {
			it.write(pose(40, "HEAD", "OK"))
			it.write(pose(cut, "HEAD", "OK"))
			// 接收线程晚入队，样本仍属于第一段。
			it.write(Sample(cut - 1, "A", temp.array(), false))
			it.write(pose(cut + 500, "HIP", "OK"))
			it.write(pose(cut + 900, "HIP", "DISCONNECTED"))
			it.finish(cut + 2_000_000_001L, 0)
		}
		val results = linkedMapOf<String, String>()
		var opened = false
		val count = CaptureCsv.exportParts(input, "20261216_230844_929", 2) { name ->
			assertTrue(!opened)
			opened = true
			object : ByteArrayOutputStream() {
				override fun close() {
					opened = false
					results[name] = toString("UTF-8")
					super.close()
				}
			}
		}
		assertTrue(!opened)
		assertEquals(2, count)
		assertEquals(
			listOf("Motion_20261216_230844_929_P001_000000-000200.csv", "Motion_20261216_230844_929_P002_000200-000203.csv"),
			results.keys.toList(),
		)
		val first = rows(results.values.first())
		val second = rows(results.values.last())
		assertEquals(listOf("HEAD"), first.filter { it["record_type"] == "mapping" }.map { it["body_part"] })
		assertEquals((cut - 1).toString(), first.single { it["record_type"] == "temperature" }["elapsed_ns"])
		assertEquals(listOf("HEAD", "HIP"), second.takeWhile { it["record_type"] == "mapping" }.map { it["body_part"] })
		val trackers = second.filter { it["record_type"] == "tracker" }
		assertEquals(listOf("1", "2", "3"), trackers.map { it["frame"] })
		assertEquals(listOf("HEAD", "HIP", "HIP"), trackers.map { it["body_part"] })
		assertEquals(cut.toString(), trackers.first()["elapsed_ns"])
		assertEquals("DISCONNECTED", trackers.last()["status"])
		val complete = rows().filter { it["record_type"] != "mapping" }
		val split = (first + second).filter { it["record_type"] != "mapping" }
		assertEquals(complete.sortedBy { it["elapsed_ns"] }, split.sortedBy { it["elapsed_ns"] })
	}

	@Test
	fun splitCliSkipsEmptyPeriodsAndRespectsExactStop() {
		val minute = 60_000_000_000L
		CaptureWriter(input.outputStream()).use {
			it.write(pose(10, "HIP", "OK"))
			it.write(pose(2 * minute, "HEAD", "OK"))
			it.finish(3 * minute, 0)
		}
		val output = dir.resolve("parts")
		val args = arrayOf(input.path, output.path, "1", "20261216_230844_929")
		CaptureCsv.main(args)
		assertEquals(
			listOf("Motion_20261216_230844_929_P001_000000-000100.csv", "Motion_20261216_230844_929_P002_000200-000300.csv"),
			output.list()!!.sorted(),
		)
		val second = rows(output.listFiles()!!.maxBy { it.name }.readText())
		assertEquals(listOf("HEAD"), second.filter { it["record_type"] == "mapping" }.map { it["body_part"] })
		assertFailsWith<FileAlreadyExistsException> { CaptureCsv.main(args) }
	}

	@Test
	fun emptyRecordingAndWriteFailure() {
		val session = "20261216_230844_929"
		CaptureWriter(input.outputStream()).use {
			val diagnostic = ByteBuffer.allocate(13).putInt(105).putLong(1).put(2)
			it.write(Sample(0, "A", diagnostic.array(), false))
			it.finish(1, 0)
		}
		assertEquals(0, CaptureCsv.exportParts(input, session, 1) { error("不应创建空文件") })
		assertFailsWith<IllegalArgumentException> { CaptureCsv.exportParts(input, session, 0) { error("时长无效") } }
		CaptureWriter(input.outputStream()).use { it.write(pose(10, "HIP", "OK")) }
		var closed = false
		assertFailsWith<IOException> {
			CaptureCsv.exportParts(input, session, 1) {
				object : java.io.OutputStream() {
					override fun write(b: Int) = throw IOException("模拟存储空间不足")

					override fun close() {
						closed = true
					}
				}
			}
		}
		assertTrue(closed)
	}
}
