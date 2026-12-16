package dev.slimevr.recording

import dev.slimevr.tracking.processor.HumanPoseManager
import dev.slimevr.tracking.trackers.Tracker
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object MotionCapture {
	data class Source(val id: String, val raw: Long, val rotations: Long, val lastSampleNs: Long = -1L)

	data class Status(
		val running: Boolean = false,
		val raw: Long = 0,
		val rotations: Long = 0,
		val frames: Long = 0,
		val dropped: Long = 0,
		val error: String? = null,
		val devices: Int = 0,
		val elapsedMs: Long = 0,
		val stopping: Boolean = false,
	)

	@Volatile private var session: Session? = null

	/** 在空目录内创建文件。禁止覆盖之前的录制。 */
	@Synchronized
	fun start(directory: File) {
		check(session?.finished != false) { "上一段录制仍在写入" }
		val path = directory.resolve("capture.hgc").toPath()
		val output = Files.newOutputStream(path, StandardOpenOption.CREATE_NEW)
		try {
			val next = Session(CaptureWriter(output))
			next.start()
			session = next
		} catch (e: Exception) {
			output.close()
			throw e
		}
	}

	/** 停止接收新数据，保留后台线程以写完队列。 */
	@Synchronized
	fun stop() {
		session?.stop()
	}

	fun status(): Status = session?.status() ?: Status()

	fun sources(): List<Source> = session?.sources() ?: emptyList()

	fun awaitStopped(timeoutMs: Long): Boolean =
		session?.done?.await(timeoutMs, TimeUnit.MILLISECONDS) ?: true

	fun packet(deviceId: String, buffer: ByteBuffer) {
		val s = session ?: return
		if (!s.running) return
		val time = s.elapsedNs()
		// 网络层会立即复用缓冲区，且解析器依赖原始 position/limit。
		if (buffer.remaining() !in 12..4096) {
			s.drop()
			return
		}
		val copy = ByteArray(buffer.remaining())
		if (buffer.hasArray()) {
			System.arraycopy(buffer.array(), buffer.arrayOffset() + buffer.position(), copy, 0, copy.size)
		} else {
			buffer.duplicate().get(copy)
		}
		s.offer(Sample(time, deviceId, copy, hid = false))
	}

	internal fun hid(deviceId: String, data: ByteArray, offset: Int) {
		val s = session ?: return
		if (!s.running) return
		if (offset < 0 || offset > data.size - 16) {
			s.drop()
			return
		}
		s.offer(Sample(s.elapsedNs(), deviceId, data.copyOfRange(offset, offset + 16), hid = true))
	}

	internal fun pose(manager: HumanPoseManager, trackers: List<Tracker>) {
		val s = session ?: return
		if (s.running) s.pose(manager, trackers)
	}

	private class Session(private val writer: CaptureWriter) {
		private val queue = ArrayBlockingQueue<CaptureEvent>(8192)
		val done = CountDownLatch(1)
		val finished: Boolean get() = done.count == 0L

		@Volatile private var stoppedNs = -1L
		@Volatile private var dropped = 0L
		@Volatile private var error: String? = null
		val running: Boolean get() = stoppedNs < 0L

		// 仅由 VRServer 线程更新。直接按单调时钟选择已解算帧，卡顿时不补造姿态。
		private var nextPoseNs = 0L
		private var boneNames: ByteArray? = null

		fun elapsedNs() = System.nanoTime() - writer.startNs

		fun sources() = writer.sources()

		fun start() {
			Thread(::drain, "MotionCapture").start()
		}

		@Synchronized
		fun stop() {
			if (running) stoppedNs = elapsedNs()
		}

		@Synchronized
		fun drop() {
			if (running) dropped++
		}

		// 停录和入队共享短临界区。临界区内不执行文件操作，也不等待空位。
		@Synchronized
		fun offer(event: CaptureEvent) {
			if (running && !queue.offer(event)) dropped++
		}

		fun pose(manager: HumanPoseManager, trackers: List<Tracker>) {
			val time = elapsedNs()
			if (time < nextPoseNs) return
			val period = 1_000_000_000L / 60
			nextPoseNs = maxOf(nextPoseNs + period, time + period / 2)
			val bones = manager.skeleton.allHumanBones
			val names = boneNames ?: bones.joinToString(",") { it.boneType.name }.toByteArray().also {
				boneNames = it
			}
			// 快照不保留可变骨骼和追踪器的引用。
			val pose = ByteBuffer.allocate(1 + bones.size * 40)
			pose.put(if (manager.getPauseTracking()) 1.toByte() else 0.toByte())
			for (bone in bones) {
				val head = bone.getPosition()
				val tail = bone.getTailPosition()
				val q = bone.getGlobalRotation()
				pose.putFloat(head.x).putFloat(head.y).putFloat(head.z)
				pose.putFloat(tail.x).putFloat(tail.y).putFloat(tail.z)
				pose.putFloat(q.x).putFloat(q.y).putFloat(q.z).putFloat(q.w)
			}
			val inputs = trackers.mapNotNull { tracker ->
				if (tracker.isInternal || tracker.isComputed || !tracker.hasRotation) return@mapNotNull null
				val device = tracker.device
				val q = tracker.getRawRotation()
				TrackerInput(
					tracker.id,
					device?.origin?.name ?: "EXTERNAL",
					device?.hardwareIdentifier?.takeUnless { it == "Unknown" } ?: tracker.name,
					tracker.trackerNum,
					tracker.trackerPosition?.name ?: "UNASSIGNED",
					tracker.status.name,
					tracker.imuType?.name ?: "UNKNOWN",
					q.x,
					q.y,
					q.z,
					q.w,
				)
			}
			offer(Pose(time, names, pose.array(), inputs))
		}

		fun status(): Status {
			val end = stoppedNs
			return Status(
				end < 0L,
				writer.raw,
				writer.rotations,
				writer.frames,
				dropped,
				error,
				writer.devices,
				(if (end < 0L) elapsedNs() else end) / 1_000_000,
				end >= 0L && !finished,
			)
		}

		private fun drain() {
			try {
				writer.use {
					var lastFlush = 0L
					while (running || queue.isNotEmpty()) {
						val event = queue.poll(100, TimeUnit.MILLISECONDS)
						if (event != null) writer.write(event)
						val now = elapsedNs()
						if (now - lastFlush >= 1_000_000_000L) {
							writer.flush()
							lastFlush = now
						}
					}
					writer.finish(stoppedNs, dropped)
				}
			} catch (e: Exception) {
				error = if (e is IOException) "写入失败：${e.message}" else "录制失败：${e.message}"
				stop()
				queue.clear()
			} finally {
				done.countDown()
			}
		}
	}
}
