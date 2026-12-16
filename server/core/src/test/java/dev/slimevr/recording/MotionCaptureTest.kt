package dev.slimevr.recording

import dev.slimevr.tracking.processor.HumanPoseManager
import dev.slimevr.tracking.trackers.Tracker
import dev.slimevr.tracking.trackers.TrackerPosition
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.FileAlreadyExistsException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MotionCaptureTest {
	@TempDir lateinit var dir: File

	@AfterEach
	fun stop() {
		MotionCapture.stop()
		assertTrue(MotionCapture.awaitStopped(5000))
	}

	private fun verifyFile(check: (Int, ByteBuffer) -> Unit) {
		val path = dir.resolve("capture.hgc")
		DataInputStream(path.inputStream().buffered()).use { input ->
			assertEquals(0x48474331, input.readInt())
			assertTrue(input.readLong() > 0)
			while (true) {
				val kind = input.readUnsignedByte()
				assertTrue(input.readLong() >= 0)
				val data = ByteArray(input.readInt())
				input.readFully(data)
				check(kind, ByteBuffer.wrap(data))
				if (kind == 255) break
			}
			assertEquals(-1, input.read())
		}
	}

	@Test
	fun mixedPacketsAndPose() {
		val tracker = Tracker(null, 123, "test", trackerPosition = TrackerPosition.HEAD, hasRotation = true)
		val manager = HumanPoseManager(listOf(tracker))
		manager.update()

		MotionCapture.start(dir)
		assertFailsWith<IllegalStateException> { MotionCapture.start(dir) }
		val raw = ByteBuffer.allocate(50).put(1).put(2).put(1).putLong(876543210L).putInt(-123).array()
		val buf = ByteBuffer.allocateDirect(100)
		buf.position(7)
		buf.putInt(105).putLong(11).put(raw)
		buf.limit(buf.position()).position(7)
		MotionCapture.packet("abc", buf)
		assertEquals(7, buf.position())
		buf.put(7, 123)

		val compact = ByteBuffer.allocate(12 + 17 + 44).putInt(101).putLong(20)
		compact.put(16).put(23).put(ByteArray(15))
		compact.put(43).put(105).put(1).put(0).put(2).put(ByteArray(39))
		MotionCapture.packet("abc", compact.flip())
		val hid = byteArrayOf(1, 6) + ByteArray(14)
		MotionCapture.hid("hid", hid, 0)
		hid[0] = 0
		MotionCapture.pose(manager, listOf(tracker))
		stop()

		val status = MotionCapture.status()
		assertFalse(status.running)
		assertFalse(status.stopping)
		assertNull(status.error)
		assertEquals(2L, status.raw)
		assertEquals(2L, status.rotations)
		assertEquals(1L, status.frames)
		assertEquals(0L, status.dropped)
		assertEquals(3, status.devices)
		var count = 0
		verifyFile { kind, data ->
			when (kind) {
				2 -> {
					count++
					assertEquals(0, data.int)
					if (data.long == 11L) {
						assertEquals(105, data.get().toInt())
						assertContentEquals(raw, data.array().copyOfRange(13, data.limit()))
					}
				}
				3 -> assertEquals(1, data.get(4).toInt())
				4 -> assertTrue(String(data.array()).contains("LEFT_LOWER_LEG"))
				5 -> assertTrue(String(data.array()).contains(",HEAD,"))
				6 -> assertEquals(1 + manager.skeleton.allHumanBones.size * 40 + 20, data.limit())
				255 -> assertEquals(0L, data.getLong(32))
			}
		}
		assertEquals(3, count)
		assertFailsWith<FileAlreadyExistsException> { MotionCapture.start(dir) }
	}

	@Test
	fun tenConcurrentDevices() {
		MotionCapture.start(dir)
		val pool = Executors.newFixedThreadPool(10)
		// 每路 500 帧，每帧包含原始 IMU 和四元数。总量小于队列上限，避免慢速 CI 偶发失败。
		try {
			val tasks = (0..9).map { id ->
				pool.submit {
					val name = "device-$id"
					val packet = ByteBuffer.allocate(93).putInt(100).putLong(0)
					packet.putShort(54).putInt(105).put(1).put(0).put(1).put(ByteArray(47))
					packet.putShort(23).putInt(17).put(ByteArray(19))
					packet.flip()
					repeat(500) {
						packet.putLong(4, it.toLong())
						MotionCapture.packet(name, packet)
					}
				}
			}
			tasks.forEach { it.get(10, TimeUnit.SECONDS) }
		} finally {
			pool.shutdownNow()
		}
		stop()
		val status = MotionCapture.status()
		println("10 路并发录制 $status")
		assertNull(status.error)
		assertEquals(10, status.devices)
		assertEquals(5000L, status.raw)
		assertEquals(5000L, status.rotations)
		assertEquals(0L, status.dropped)
		val sources = MotionCapture.sources()
		assertEquals(10, sources.size)
		assertTrue(sources.all { it.raw == 500L && it.rotations == 500L })
		val nextSequence = IntArray(10)
		verifyFile { kind, data ->
			if (kind == 2 && data.get(12).toInt() == 105) {
				val index = data.int
				assertEquals(nextSequence[index]++.toLong(), data.long)
			}
		}
		assertTrue(nextSequence.all { it == 500 })
	}

	@Test
	fun malformedBundleDoesNotTerminateWriter() {
		MotionCapture.start(dir)
		MotionCapture.packet("abc", ByteBuffer.allocate(13).putInt(100).putLong(0).put(1).flip())
		MotionCapture.packet("abc", ByteBuffer.allocate(13).putInt(101).putLong(1).put(80).flip())
		MotionCapture.hid("hid", byteArrayOf(4) + ByteArray(15), 0)
		stop()
		assertNull(MotionCapture.status().error)
		assertEquals(1L, MotionCapture.status().rotations)
		verifyFile { kind, data ->
			if (kind == 255) assertEquals(2L, data.getLong(32))
		}
	}
}
