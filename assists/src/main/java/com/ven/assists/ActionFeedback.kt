package com.ven.assists

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.ven.assists.service.AssistsService
import java.util.concurrent.atomic.AtomicLong

/** 动作反馈仅用于展示，不参与无障碍动作的执行。 */
object ActionFeedback {
    private val main = Handler(Looper.getMainLooper())
    private val ids = AtomicLong()
    @Volatile private var active = true
    private var overlay: FeedbackView? = null
    private var manager: WindowManager? = null

    /** 是否显示动作反馈；关闭后立即移除已有反馈。 */
    var enabled: Boolean
        get() = active
        set(value) {
            active = value
            if (!value) clear()
        }

    internal data class Stroke(val path: Path, val delay: Long, val duration: Long)

    internal fun node(bounds: Rect, input: Boolean, success: Boolean) {
        if (!active || bounds.isEmpty) return
        val rect = Rect(bounds)
        post { view -> view.add(Item(ids.incrementAndGet(), SystemClock.uptimeMillis(), rect = rect, input = input, failed = !success)) }
    }

    internal fun gesture(strokes: List<Stroke>): Long {
        if (!active || strokes.isEmpty()) return 0
        val id = ids.incrementAndGet()
        val copies = strokes.map { Stroke(Path(it.path), it.delay, it.duration) }
        post { view -> view.add(Item(id, SystemClock.uptimeMillis(), strokes = copies)) }
        return id
    }

    internal fun finish(id: Long, success: Boolean) {
        if (id == 0L || success) return
        main.post { runCatching { overlay?.fail(id) } }
    }

    internal fun clear() {
        main.post {
            val view = overlay
            overlay = null
            if (view != null) runCatching { manager?.removeViewImmediate(view) }
            manager = null
        }
    }

    private fun post(block: (FeedbackView) -> Unit) {
        main.post {
            if (!active) return@post
            runCatching {
                val service = AssistsService.getOrNull() ?: return@runCatching
                var view = overlay
                if (view == null) {
                    val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                    val params = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        PixelFormat.TRANSLUCENT
                    )
                    params.gravity = Gravity.TOP or Gravity.START
                    if (Build.VERSION.SDK_INT >= 28) params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    view = FeedbackView(service)
                    wm.addView(view, params)
                    manager = wm
                    overlay = view
                }
                block(view)
            }
        }
    }

    private data class Item(
        val id: Long, val started: Long, val rect: Rect? = null, val input: Boolean = false,
        val strokes: List<Stroke> = emptyList(), var failed: Boolean = false, var failedAt: Long = 0
    )

    private class FeedbackView(context: Context) : View(context) {
        private val items = mutableListOf<Item>()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val density = resources.displayMetrics.density
        private val location = IntArray(2)
        fun add(item: Item) { items.add(item); invalidate() }
        fun isIdle() = items.isEmpty()
        fun fail(id: Long) {
            items.find { it.id == id }?.let { it.failed = true; it.failedAt = SystemClock.uptimeMillis(); invalidate() }
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val now = SystemClock.uptimeMillis()
            getLocationOnScreen(location)
            canvas.save()
            canvas.translate(-location[0].toFloat(), -location[1].toFloat())
            val iterator = items.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                val end = if (item.failedAt > 0) item.failedAt + 500 else item.started +
                    (item.strokes.maxOfOrNull { it.delay + it.duration } ?: 0L) + 500
                if (now >= end) { iterator.remove(); continue }
                paint.color = if (item.failed) Color.rgb(235, 67, 67) else Color.rgb(30, 145, 255)
                paint.alpha = 210
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 3 * density
                item.rect?.let { r ->
                    if (item.input) canvas.drawRoundRect(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat(), 6*density, 6*density, paint)
                    else {
                        paint.color = Color.RED
                        paint.style = Paint.Style.FILL
                        canvas.drawCircle(r.exactCenterX(), r.exactCenterY(), 6*density, paint)
                    }
                }
                item.strokes.forEach { stroke ->
                    val elapsed = now - item.started - stroke.delay
                    if (elapsed < 0) return@forEach
                    paint.color = if (item.failed) Color.rgb(235, 67, 67) else Color.rgb(30, 145, 255)
                    paint.alpha = 210
                    paint.style = Paint.Style.STROKE
                    val measure = PathMeasure(stroke.path, false)
                    val length = measure.length
                    val progress = (elapsed.toFloat() / stroke.duration.coerceAtLeast(1)).coerceIn(0f, 1f)
                    val visible = Path()
                    if (length > 0) measure.getSegment(0f, length * progress, visible, true)
                    canvas.drawPath(visible, paint)
                    val pos = FloatArray(2)
                    if (!measure.getPosTan(length * progress, pos, null)) {
                        val bounds = android.graphics.RectF()
                        stroke.path.computeBounds(bounds, true)
                        pos[0] = bounds.left; pos[1] = bounds.top
                    }
                    paint.color = Color.RED
                    paint.style = Paint.Style.FILL
                    canvas.drawCircle(pos[0], pos[1], 4*density, paint)
                }
            }
            canvas.restore()
            if (items.isNotEmpty()) postInvalidateOnAnimation()
            else main.post {
                if (ActionFeedback.overlay === this && isIdle()) {
                    ActionFeedback.overlay = null
                    runCatching { manager?.removeViewImmediate(this) }
                    manager = null
                }
            }
        }
    }
}
