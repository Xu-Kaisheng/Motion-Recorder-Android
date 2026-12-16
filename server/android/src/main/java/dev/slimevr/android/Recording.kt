package dev.slimevr.android

import android.content.Context
import android.os.PowerManager
import dev.slimevr.recording.MotionCapture
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

/** 独立于 Activity 的录制生命周期。切后台、旋转及返回主页均不停止采集。 */
internal object Recording {
	private const val RESERVE = 128L * 1024 * 1024
	private val worker = Executors.newSingleThreadExecutor()
	private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS")

	@Volatile var busy = false
		private set
	@Volatile var failure: String? = null
		private set
	@Volatile var latest: File? = null
		private set

	fun folder(context: Context) = File(context.noBackupFilesDir, "sessions")

	@Synchronized
	fun begin(context: Context) {
		if (busy) return
		val app = context.applicationContext
		busy = true
		failure = null
		worker.execute {
			var wake: PowerManager.WakeLock? = null
			try {
				val root = folder(app)
				check(root.isDirectory || root.mkdirs()) { "无法创建录制目录" }
				check(root.usableSpace > RESERVE) { "可用空间不足 128 MB" }
				val directory = File(root, stamp.format(LocalDateTime.now()))
				check(directory.mkdir()) { "无法创建本次录制" }
				wake = app.getSystemService(PowerManager::class.java)
					.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Recorder:MotionCapture")
				wake.acquire()
				latest = File(directory, "capture.hgc")
				MotionCapture.start(directory)
				while (!MotionCapture.awaitStopped(2000)) {
					if (root.usableSpace < RESERVE) {
						failure = "可用空间不足 128 MB，已停录"
						MotionCapture.stop()
					}
				}
			} catch (e: Exception) {
				MotionCapture.stop()
				failure = e.message ?: "无法录制"
			} finally {
				if (wake?.isHeld == true) wake.release()
				busy = false
			}
		}
	}
}
