package dev.slimevr.recording

import java.io.ByteArrayOutputStream
import java.io.File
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

	private fun rows(): List<Map<String, String>> {
		val lines = convert().trimEnd().split("\r\n")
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
}
