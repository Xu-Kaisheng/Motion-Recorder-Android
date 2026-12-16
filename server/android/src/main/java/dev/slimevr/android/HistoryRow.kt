package dev.slimevr.android

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import kotlin.math.abs

internal class HistoryRow(
	context: Context,
	content: View,
	private val onOpen: (HistoryRow) -> Unit,
	onDelete: () -> Unit,
) : FrameLayout(context) {
	private val exports = content as ViewGroup
	private val lastExport = exports.getChildAt(exports.childCount - 1)
	private val slop = ViewConfiguration.get(context).scaledTouchSlop
	private var startX = 0f
	private var startY = 0f
	private var dragging = false
	private var expanded = false
	private val deleteButton = Button(context).apply {
		text = "删除"
		textSize = 15f
		letterSpacing = 0f
		setTextColor(Color.WHITE)
		setPadding(0, 0, 0, 0)
		backgroundTintList = null
		stateListAnimator = null
		elevation = 0f
		background = RippleDrawable(
			ColorStateList.valueOf(0x33FFFFFF),
			GradientDrawable().apply {
				setColor(Color.rgb(192, 42, 55))
				cornerRadius = 7f * resources.displayMetrics.density
			},
			null,
		)
		visibility = INVISIBLE
		setOnClickListener {
			if (expanded) {
				close()
				onDelete()
			}
		}
	}

	init {
		addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
		addView(
			deleteButton,
			LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.RIGHT or Gravity.CENTER_VERTICAL),
		)
		importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
		ViewCompat.addAccessibilityAction(this, "切换删除按钮") { _, _ ->
			reveal(!expanded)
			true
		}
	}

	override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
		super.onMeasure(widthMeasureSpec, heightMeasureSpec)
		// 与最右侧导出按钮复用同一块空间，字体缩放时仍然与相邻文字分开。
		deleteButton.measure(
			MeasureSpec.makeMeasureSpec(lastExport.measuredWidth, MeasureSpec.EXACTLY),
			MeasureSpec.makeMeasureSpec(lastExport.measuredHeight, MeasureSpec.EXACTLY),
		)
	}

	fun close() = reveal(false)

	private fun reveal(show: Boolean) {
		if (expanded == show) return
		expanded = show
		deleteButton.animate().cancel()
		val offset = deleteButton.width.toFloat()
		if (show) {
			onOpen(this)
			lastExport.visibility = INVISIBLE
			deleteButton.translationX = offset
			deleteButton.visibility = VISIBLE
		}
		deleteButton.isEnabled = show
		deleteButton.animate().translationX(if (show) 0f else offset).setDuration(150).withEndAction {
			if (!expanded) {
				deleteButton.visibility = INVISIBLE
				lastExport.visibility = VISIBLE
			}
		}.start()
	}

	private fun track(event: MotionEvent): Boolean {
		val dx = event.x - startX
		val dy = event.y - startY
		if (!dragging && abs(dx) > slop && abs(dx) > abs(dy) * 1.5f) {
			dragging = true
			parent?.requestDisallowInterceptTouchEvent(true)
		}
		return dragging
	}

	override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
		when (event.actionMasked) {
			MotionEvent.ACTION_DOWN -> {
				startX = event.x
				startY = event.y
				dragging = false
				// 展开后点击行内其他区域只收起，避免误触导出。
				return expanded && (startX < deleteButton.x || startY < deleteButton.top || startY >= deleteButton.bottom)
			}
			MotionEvent.ACTION_MOVE -> return track(event)
		}
		return false
	}

	override fun onTouchEvent(event: MotionEvent): Boolean {
		when (event.actionMasked) {
			MotionEvent.ACTION_MOVE -> track(event)
			MotionEvent.ACTION_UP -> {
				val dx = event.x - startX
				if (dragging && abs(dx) >= 2 * slop) {
					reveal(dx < 0)
				} else if (!dragging && expanded && abs(event.y - startY) <= slop) {
					performClick()
				}
			}
		}
		return true
	}

	override fun performClick(): Boolean {
		super.performClick()
		close()
		return true
	}
}
