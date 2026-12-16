package dev.slimevr.android

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.WebView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import dev.slimevr.recording.MotionCapture
import dev.slimevr.recording.CaptureCsv
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread

/** 独立的原生采集页，关闭后 WebView 保留设备设置和当前路由。 */
internal class CapturePanel(
	private val activity: MainActivity,
	root: LinearLayout,
	private val web: WebView,
	saved: Bundle?,
) : DefaultLifecycleObserver {
	private val muted = Color.rgb(181, 183, 198)
	private val accent = Color.rgb(133, 237, 211)
	private val warn = Color.rgb(255, 160, 140)
	private val surface = Color.rgb(40, 40, 51)
	private val base = Color.rgb(25, 25, 31)
	private val body = column()
	private val page = ScrollView(activity)
	private val dock = row()
	private val title = label("动捕记录", 16, accent)
	private val clock = label("", 14, Color.WHITE, true)
	private val button = label("", 15)
	private val duration = label("", 34, Color.WHITE, true)
	private val state = label("", 15, accent)
	private val stats = listOf("原始 IMU", "四元数", "骨架帧", "队列丢弃").map { label("", 16, Color.WHITE, true) }
	private val sources = column()
	private val history = column()
	private var openedRow: HistoryRow? = null
	private var deleting = false
	private var historyVersion = 0
	private val message = label("", 14, accent)
	private val notice = label("", 14, warn)
	private var lastBusy: Boolean? = null
	private val settings = activity.getSharedPreferences("capture", 0)
	private val intervals = listOf(1, 2, 5, 10, 30, 0)
	private val intervalPicker = label("", 15, accent)
	private val restored = activity.savedStateRegistry.consumeRestoredStateForKey("export")
	private var pending = restored?.getString("session")
	private var minutes = restored?.getInt("minutes") ?: settings.getInt("minutes", 10)
	private fun exportTo(mime: String, csv: Boolean) = activity.registerForActivityResult(
		ActivityResultContracts.CreateDocument(mime),
	) { uri ->
		val id = pending
		pending = null
		if (uri != null && id != null) copyFile(id, uri, csv)
	}
	private val exportCsv = exportTo("text/csv", true)
	private val exportRaw = exportTo("application/octet-stream", false)
	private val exportDirectory = activity.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
		val id = pending
		pending = null
		if (uri != null && id != null) copyFile(id, uri, true, minutes)
	}
	private var exporting = false

	private val back = object : OnBackPressedCallback(false) {
		override fun handleOnBackPressed() = expand(false)
	}

	init {
		activity.savedStateRegistry.registerSavedStateProvider("export") {
			Bundle().apply {
				putString("session", pending)
				putInt("minutes", minutes)
			}
		}
		activity.onBackPressedDispatcher.addCallback(activity, back)
		page.addView(body)
		root.addView(page, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
		body.setPadding(dp(19), dp(20), dp(19), dp(20))
		body.addView(label("动捕记录", 22).apply { setTypeface(null, Typeface.BOLD) })
		body.addView(state)
		body.addView(duration)
		val metrics = row()
		for ((i, key) in listOf("原始 IMU", "四元数", "骨架帧", "队列丢弃").withIndex()) {
			metrics.addView(column().apply {
				addView(label(key, 12, muted))
				addView(stats[i])
			}, weight())
		}
		body.addView(metrics)
		body.addView(notice)
		heading("设备明细")
		body.addView(sourceRow("设备标识", "原始 IMU", "四元数", true))
		body.addView(sources)
		heading("本机录制")
		body.addView(row().apply {
			addView(label("CSV 分段", 15, muted), weight())
			addView(intervalPicker.apply {
				minimumHeight = dp(48)
				minWidth = dp(112)
				gravity = Gravity.CENTER_VERTICAL or Gravity.END
				setOnClickListener { showIntervals() }
			})
		})
		updateInterval()
		body.addView(message)
		body.addView(history)
		root.addView(dock, MATCH_PARENT, WRAP_CONTENT)
		dock.setBackgroundColor(surface)
		dock.setPadding(dp(14), dp(5), dp(10), dp(5))
		val toggle = row()
		toggle.addView(title, weight())
		toggle.addView(clock)
		toggle.minimumHeight = dp(48)
		toggle.setOnClickListener { expand(!back.isEnabled) }
		dock.addView(toggle, weight())
		button.gravity = Gravity.CENTER
		button.setPadding(dp(14), 0, dp(14), 0)
		button.setTypeface(null, Typeface.BOLD)
		button.setOnClickListener {
			if (MotionCapture.status().running) {
				MotionCapture.stop()
			} else if (!Recording.busy && vrServerInitialized) {
				Recording.begin(activity)
				if (!exporting) message.text = ""
			}
			draw()
		}
		dock.addView(button, LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)).apply { marginStart = dp(12) })
		expand(saved != null && pending != null)
		activity.lifecycle.addObserver(this)
	}

	private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

	private fun intervalLabel(value: Int) = if (value == 0) "不分段" else "每 $value 分钟"

	private fun updateInterval() {
		intervalPicker.text = intervalLabel(minutes) + "  ▾"
		intervalPicker.contentDescription = "CSV 分段，${intervalLabel(minutes)}"
	}

	private fun showIntervals() {
		if (exporting || pending != null) return
		PopupMenu(activity, intervalPicker).apply {
			intervals.forEachIndexed { index, value ->
				menu.add(1, index + 1, index, intervalLabel(value))
			}
			menu.setGroupCheckable(1, true, true)
			menu.findItem(intervals.indexOf(minutes) + 1)?.isChecked = true
			setOnMenuItemClickListener {
				minutes = intervals[it.itemId - 1]
				settings.edit().putInt("minutes", minutes).apply()
				updateInterval()
				true
			}
			show()
		}
	}
	private fun weight(w: Float = 1f) = LinearLayout.LayoutParams(0, WRAP_CONTENT, w)
	private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
	private fun row() = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
	private fun label(value: String, size: Int, ink: Int = Color.WHITE, mono: Boolean = false) =
		TextView(activity).apply {
			text = value
			textSize = size.toFloat()
			setTextColor(ink)
			if (mono) typeface = Typeface.MONOSPACE
			setPadding(0, dp(4), 0, dp(4))
		}

	private fun heading(name: String) {
		body.addView(label(name, 17).apply {
			setTypeface(null, Typeface.BOLD)
			setPadding(0, dp(26), 0, dp(12))
		})
	}

	private fun sourceRow(id: String, raw: String, rotations: String, header: Boolean = false) =
		row().apply {
			val ink = if (header) muted else Color.WHITE
			addView(label(id, 12, ink, !header), weight(2.1f))
			for (count in listOf(raw, rotations)) {
				addView(label(count, 13, ink, !header).apply { gravity = Gravity.END }, weight())
			}
			minimumHeight = dp(34)
		}

	private fun expand(open: Boolean) {
		openedRow?.close()
		back.isEnabled = open
		web.visibility = if (open) View.GONE else View.VISIBLE
		page.visibility = if (open) View.VISIBLE else View.GONE
		lastBusy = null
		draw()
	}

	private val tick = object : Runnable {
		override fun run() {
			draw()
			dock.postDelayed(this, 500)
		}
	}

	override fun onStart(owner: LifecycleOwner) = tick.run()
	override fun onStop(owner: LifecycleOwner) {
		dock.removeCallbacks(tick)
	}

	private fun draw() {
		val s = MotionCapture.status()
		val busy = Recording.busy || s.running || s.stopping
		val error = Recording.failure ?: s.error
		val seconds = s.elapsedMs / 1000
		val time = String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
		val ready = vrServerInitialized && vrServer.isAlive
		val action = when {
			s.running -> "停止录制"
			busy -> "处理中"
			!ready -> "连接中"
			else -> "开始录制"
		}
		if (button.text != action) {
			button.text = action
			button.setTextColor(base)
			button.background = GradientDrawable().apply {
				setColor(if (s.running) warn else accent)
				cornerRadius = dp(7).toFloat()
			}
		}
		button.isEnabled = s.running || (ready && !busy)
		button.alpha = if (button.isEnabled) 1f else .55f
		clock.text = time
		val open = back.isEnabled
		val devices = MotionCapture.sources()
		fun fresh(d: MotionCapture.Source) = d.lastSampleNs >= 0 && s.elapsedMs - d.lastSampleNs / 1_000_000 < 2000
		val active = devices.count(::fresh)
		title.text = when {
			open -> "返回追踪"
			error != null -> "录制出错"
			s.dropped > 0 -> "发生丢弃"
			s.running -> "录制中  $active/${s.devices}"
			else -> "动捕记录"
		}
		title.setTextColor(if (error != null || s.dropped > 0) warn else accent)
		if (!open) return
		duration.text = time
		state.text = when {
			s.running -> "正在采集   ·   $active 台有数据   /   累计 ${s.devices} 台"
			busy -> "处理中"
			error != null -> "录制异常"
			s.elapsedMs > 0 -> "已保存   /   ${s.devices} 台设备"
			ready -> "服务已就绪"
			else -> "服务启动中"
		}
		listOf(s.raw, s.rotations, s.frames, s.dropped).forEachIndexed { i, count ->
			stats[i].text = count.toString()
		}
		stats[3].setTextColor(if (s.dropped > 0) warn else Color.WHITE)
		notice.text = error ?: when {
			s.dropped > 0 -> "写入队列丢弃了 ${s.dropped} 条记录"
			s.running && seconds >= 2 && active < devices.size -> "标红设备近 2 秒无数据，正在等待恢复"
			seconds >= 2 && s.rotations == 0L -> "未收到设备四元数"
			seconds >= 2 && s.raw == 0L -> "未收到原始 IMU，检查固件的 Inspection 设置"
			else -> ""
		}
		notice.visibility = if (notice.text.isEmpty()) View.GONE else View.VISIBLE
		if (sources.tag != devices.size) {
			sources.tag = devices.size
			sources.removeAllViews()
			if (devices.isEmpty()) sources.addView(label("暂无采集数据", 14, muted))
			devices.forEach { sources.addView(sourceRow(it.id, "", "")) }
		}
		devices.forEachIndexed { i, device ->
			val line = sources.getChildAt(i) as LinearLayout
			(line.getChildAt(0) as TextView).apply {
				text = device.id
				setTextColor(if (s.running && !fresh(device)) warn else Color.WHITE)
			}
			(line.getChildAt(1) as TextView).text = device.raw.toString()
			(line.getChildAt(2) as TextView).text = device.rotations.toString()
		}
		if (lastBusy != busy) {
			lastBusy = busy
			refreshFiles()
		}
	}

	private fun refreshFiles() {
		val version = ++historyVersion
		thread(name = "CaptureIndex") {
			val entries = Recording.folder(activity).listFiles().orEmpty()
				.map { File(it, "capture.hgc") }
				.filter { it.isFile && (!Recording.busy || it != Recording.latest) }
				.sortedByDescending { it.parent }
				.map { it.parentFile!!.name to Formatter.formatFileSize(activity, it.length()) }
			activity.runOnUiThread {
				if (version != historyVersion || activity.isDestroyed) return@runOnUiThread
				openedRow = null
				history.removeAllViews()
				if (entries.isEmpty()) history.addView(label("暂无已完成的录制", 14, muted))
				for ((id, size) in entries) {
					val content = row().apply {
						addView(column().apply {
							addView(label(id, 13, Color.WHITE, true))
							addView(label(size, 12, muted))
						}, weight())
						addView(exportButton(id, false))
						addView(exportButton(id, true))
					}
					history.addView(HistoryRow(activity, content, { selected ->
						if (openedRow !== selected) openedRow?.close()
						openedRow = selected
					}) {
						confirmDeletion(id, size)
					})
				}
			}
		}
	}

	private fun confirmDeletion(id: String, size: String) {
		if (exporting || pending != null || deleting) {
			android.widget.Toast.makeText(activity, "请等待当前操作完成", android.widget.Toast.LENGTH_SHORT).show()
			return
		}
		val dialog = AlertDialog.Builder(activity)
			.setTitle("删除这段本机录制？")
			.setMessage("$id  ·  $size\n\n删除后无法恢复。已导出的文件会保留。")
			.setNegativeButton("取消", null)
			.setPositiveButton("删除") { _, _ -> deleteSession(id) }
			.show()
		dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(Color.rgb(206, 55, 64))
	}

	private fun deleteSession(id: String) {
		if (exporting || pending != null || deleting) return
		deleting = true
		thread(name = "CaptureDelete") {
			val result = runCatching {
				val root = Recording.folder(activity).canonicalFile
				val folder = File(root, id)
				val file = File(folder, "capture.hgc")
				check(folder.parentFile == root && file.canonicalFile == file && file.isFile) { "录制文件不可用" }
				check(!Recording.busy || Recording.latest?.canonicalFile != file) { "仍在录制中" }
				check(file.delete()) { "无法删除录制文件" }
				folder.delete() // 仅移除空目录，保留其他文件。
			}
			activity.runOnUiThread {
				deleting = false
				message.text = result.fold({ "已删除 $id" }, { "删除失败，${it.message}" })
				message.setTextColor(if (result.isSuccess) accent else warn)
				refreshFiles()
			}
		}
	}

	private fun exportButton(id: String, csv: Boolean) =
		label(if (csv) "导出 CSV" else "原始文件", 14, if (csv) accent else muted).apply {
			minWidth = dp(76)
			minimumHeight = dp(48)
			gravity = Gravity.CENTER
			setOnClickListener {
				if (exporting || pending != null || deleting) return@setOnClickListener
				openedRow?.close()
				pending = id
				when {
					!csv -> exportRaw.launch("Motion_$id.hgc")
					minutes == 0 -> exportCsv.launch("Motion_$id.csv")
					else -> exportDirectory.launch(null)
				}
			}
		}

	private fun copyFile(id: String, uri: Uri, csv: Boolean, partMinutes: Int = 0) {
		exporting = true
		intervalPicker.isEnabled = false
		val name = "Motion_$id." + if (csv) "csv" else "hgc"
		message.setTextColor(accent)
		message.text = if (partMinutes > 0) "正在读取录制索引…" else "正在导出 $name…"
		thread(name = "CaptureExport") {
			val result = runCatching {
				val file = File(Recording.folder(activity), "$id/capture.hgc")
				if (partMinutes > 0) {
					val count = writeParts(file, id, uri, partMinutes)
					check(count > 0) { "录制中没有可导出的数据" }
					return@runCatching "已导出 $count 个 CSV 文件，每段 $partMinutes 分钟"
				}
				checkNotNull(activity.contentResolver.openOutputStream(uri, "w")).use { output ->
					if (csv) {
						CaptureCsv.export(file, output)
					} else {
						file.inputStream().use { input -> input.copyTo(output, 256 * 1024) }
					}
				}
				"已导出 $name"
			}
			activity.runOnUiThread {
				exporting = false
				intervalPicker.isEnabled = true
				message.text = result.fold({ it }, { "导出失败，${it.message}" })
				message.setTextColor(if (result.isSuccess) accent else warn)
			}
		}
	}

	private fun writeParts(file: File, id: String, tree: Uri, interval: Int): Int {
		val resolver = activity.contentResolver
		val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
		var part = 0
		return CaptureCsv.exportParts(file, id, interval) { filename ->
			val index = ++part
			activity.runOnUiThread { message.text = "正在导出第 $index 段" }
			// 让系统创建新文件，重复导出时保留同名文件。
			val uri = checkNotNull(DocumentsContract.createDocument(resolver, parent, "text/csv", filename)) {
				"无法在所选目录创建第 $index 段"
			}
			checkNotNull(resolver.openOutputStream(uri, "w")) { "无法写入第 $index 段" }
		}
	}
}
