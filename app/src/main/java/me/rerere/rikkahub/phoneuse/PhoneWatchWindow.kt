package me.rerere.rikkahub.phoneuse

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.widget.FrameLayout
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import me.rerere.rikkahub.R
import kotlin.coroutines.resume
import kotlin.math.roundToInt

internal interface PhoneWatchHost {
    val phoneWindow: PhoneWatchWindow
}

// v1084：与操作指示点共用无障碍服务的窗口类型。正文永不拿焦点、永不吃触摸；
// 两个按钮独立成窗，只有手势从按钮处起步才需要让位。所有窗口操作在主线程。
// v1092：上面是最初的取舍。现在标题和正文都需要手指操作；AI 派发手势时整窗临时穿透。
class PhoneWatchWindow internal constructor(private val service: AccessibilityService) {
    private val wm = service.getSystemService(WindowManager::class.java)
    private val barrier = WatchBarrier()
    private var content: Caption? = null
    private var location: WatchOffset? = null
    private var reading = PhoneReading()
    private var feed: Feed? = null
    private var bound: WatchOwner? = null
    private var disposed = false
    private val recent = RecentCaption()
    internal fun captureMask(): CaptionMask? = content?.mask()
    internal fun priorMask() = recent.mask(SystemClock.uptimeMillis())
    internal fun recentlyVisible() = recent.pending(SystemClock.uptimeMillis())

    private fun removeCaption() {
        val old = content ?: return
        recent.record(old.lastDrawn, SystemClock.uptimeMillis())
        detach(old.root)
        check(!old.root.isAttachedToWindow) { "Caption is still attached." }
        content = null
    }
    internal val showing: Boolean get() = content != null

    private class Feed(val owner: WatchOwner, val status: String, val text: String, val expand: () -> Unit, val stop: () -> Unit)

    internal fun show(owner: WatchOwner, status: String, text: String, expand: () -> Unit, stop: () -> Unit): Boolean {
        if (disposed) return false
        feed = Feed(owner, status, text, expand, stop)
        refresh()
        return feed != null
    }

    internal fun hide() {
        feed = null
        refresh()
    }

    internal fun dispose() {
        disposed = true
        hide()
    }

    internal suspend fun <T> forDisplayCapture(forceRemoval: Boolean, capture: suspend () -> T): T {
        return barrier.yielding(true, ::refresh) {
            // 等窗口真的从上一帧撤下；期间即使收到新字也不能抢先重现。
            // v1085：刚撤下的上一帧也可能还在合成，不能仅看 content 是否非空。
            // 没有可核对的字形或系统未确认透明帧时，真正撤窗，不把超时当成功。
            if (forceRemoval || content?.awaitBlank() == false) removeCaption()
            awaitWindowFrames()
            if (forceRemoval) check(!showing)
            capture()
        }
    }

    internal suspend fun <T> forGesture(x: Float, y: Float, send: suspend () -> T): T {
        if (!coversGesture(x, y)) return send()
        return barrier.yielding(false, ::refresh) {
            awaitWindowFrames()
            send()
        }
    }

    // v1092：远处手势不打断阅读、不关闭停止按钮。真正送出前再检查拖动后的最新位置。
    internal fun coversGesture(x: Float, y: Float): Boolean {
        val caption = content ?: return false
        if (!caption.acceptsTouch) return false
        val panel = caption.root
        val pos = IntArray(2)
        panel.getLocationOnScreen(pos)
        val bounds = TouchRect(pos[0], pos[1], pos[0] + panel.width, pos[1] + panel.height)
        return gestureNeedsSpace(bounds, panel.isLaidOut && !panel.isLayoutRequested, x, y)
    }

    private fun detach(view: View) {
        try {
            wm.removeViewImmediate(view)
        } catch (e: IllegalArgumentException) {
            if (view.isAttachedToWindow) throw e // 还在屏幕上就不能假装已让位
        }
    }

    private fun refresh() {
        val current = feed
        val layer = barrier.layer(current != null)
        if (current?.owner != bound) {
            removeCaption()
            reading = PhoneReading()
            bound = current?.owner
        }
        if (current == null) {
            removeCaption()
            return
        }
        try {
            if (layer == WatchLayer.HIDDEN) {
                // v1085：保留原视图，避免厂商移除窗口时的残影，隐藏期间不重建、不恢复。
                content?.let { caption ->
                    try {
                        caption.interactive(false)
                        caption.transparent(true)
                    } catch (_: RuntimeException) {
                        removeCaption()
                    }
                }
                return
            }
            val caption = content ?: Caption(current.owner).also {
                wm.addView(it.root, params())
                content = it
            }
            caption.update(current)
            caption.interactive(layer == WatchLayer.WITH_BUTTONS)
            caption.transparent(false)
        } catch (e: RuntimeException) {
            // 服务正在断开、厂商拒绝加窗等：不能留一个看得到却无法停止的孤立面板。
            Log.w("PhoneWatch", "Caption unavailable: ${e.javaClass.simpleName}")
            hide()
        }
    }

    private fun available(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = wm.currentWindowMetrics
            val bars = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            return (metrics.bounds.width() - bars.left - bars.right).coerceAtLeast(1) to
                (metrics.bounds.height() - bars.top - bars.bottom).coerceAtLeast(1)
        }
        val screen = service.resources.displayMetrics
        return screen.widthPixels to screen.heightPixels
    }

    private fun panelWidth(width: Int) = (width * 4 / 5).coerceIn(dp(248), dp(332)).coerceAtMost(width)

    private fun params(): WindowManager.LayoutParams {
        val (w, h) = available()
        val width = panelWidth(w)
        val origin = (location ?: WatchOffset(w - width - dp(12), dp(8))).moved(0, 0, w, h, width, dp(44))
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return WindowManager.LayoutParams(
            width, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, flags, PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = origin.x
            y = origin.y
            windowAnimations = 0
        }
    }

    private fun dp(value: Int) = (service.resources.displayMetrics.density * value).roundToInt()

    private fun button(label: Int, color: Int, click: () -> Unit) = TextView(service).apply {
        layoutParams = LinearLayout.LayoutParams(dp(54), dp(44))
        gravity = Gravity.CENTER
        textSize = 14f
        maxLines = 1
        setTextColor(color)
        setText(label)
        setOnClickListener { click() }
    }

    private inner class Caption(private val owner: WatchOwner) {
        private val cursor = reading
        private var enabled = false
        val acceptsTouch: Boolean get() = enabled
        private val actions = LinearLayout(service).apply { visibility = View.INVISIBLE }
        private var moving = false
        private var title = ""
        private var displayed = ""
        private val slop = ViewConfiguration.get(service).scaledTouchSlop
        val root: LinearLayout = object : LinearLayout(service) {
            override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
                super.onConfigurationChanged(newConfig)
                post { place() }
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().also {
                it.setColor(CAPTION_BG)
                it.cornerRadius = dp(18).toFloat()
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val header = FrameLayout(service).also { root.addView(it, LinearLayout.LayoutParams(-1, dp(44))) }
        private val status = TextView(service).apply {
            setTextColor(CAPTION_INK)
            textSize = 13f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(14), 0, dp(108), 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            header.addView(this, FrameLayout.LayoutParams(-1, -1))
        }
        private val body = TextView(service).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setTextColor(Color.WHITE)
            textSize = 15f
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        private var arranging = false
        private val scroll = object : ScrollView(service) {
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                arranging = true
                try {
                    super.onLayout(changed, l, t, r, b)
                    scrollTo(0, cursor.position((body.height - height).coerceAtLeast(0)))
                } finally { arranging = false }
            }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val lines = if (resources.configuration.screenHeightDp < 480) 2 else 4
                val limit = body.lineHeight * lines + dp(4)
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
            }
        }.apply {
            visibility = View.GONE
            isVerticalScrollBarEnabled = true
            addView(body)
            root.addView(this, LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(dp(14), 0, dp(14), dp(12))
            })
            setOnScrollChangeListener { _, _, y, _, _ ->
                if (!arranging && !cursor.following) {
                    cursor.scrolled(y, (body.height - height).coerceAtLeast(0))
                    refreshTitle()
                }
            }
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> cursor.begin(scrollY)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> cursor.end(scrollY, (body.height - height).coerceAtLeast(0))
                }
                refreshTitle()
                false
            }
        }

        var lastDrawn: CaptionMask? = null
            private set
        private var changed = true

        private fun invoke(action: (Feed) -> Unit) {
            val live = feed ?: return
            if (enabled && content === this) owner.invokeIfCurrent(live.owner) { action(live) }
        }

        private fun refreshTitle() {
            val value = if (cursor.following) "↕  $title" else "↕  ↓ ${service.getString(R.string.chat_page_scroll_to_bottom)}"
            if (status.text != value) {
                changed = true
                status.text = value
            }
        }

        private fun place(request: WatchOffset? = null) {
            if (content !== this || !root.isAttachedToWindow) return
            val lp = root.layoutParams as WindowManager.LayoutParams
            val (w, h) = available()
            val width = panelWidth(w)
            val pos = (request ?: WatchOffset(lp.x, lp.y)).moved(0, 0, w, h, width, root.height)
            location = pos
            if (lp.x == pos.x && lp.y == pos.y && width == lp.width) return
            lp.x = pos.x
            lp.y = pos.y
            lp.width = width
            changed = true
            try {
                wm.updateViewLayout(root, lp)
            } catch (e: RuntimeException) {
                Log.w("PhoneWatch", "Unable to move: ${e.javaClass.simpleName}")
                hide()
            }
        }

        fun interactive(allow: Boolean) {
            if (enabled == allow) return
            val lp = root.layoutParams as WindowManager.LayoutParams
            val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            lp.flags = if (allow) lp.flags and flag.inv() else lp.flags or flag
            enabled = allow
            actions.visibility = if (allow) View.VISIBLE else View.INVISIBLE
            if (!allow) moving = false
            wm.updateViewLayout(root, lp)
        }

        init {
            actions.addView(button(R.string.code_block_expand, Color.WHITE) { invoke { it.expand() } })
            actions.addView(button(R.string.stop, 0xffffaaaa.toInt()) { invoke { it.stop() } })
            header.addView(actions, FrameLayout.LayoutParams(dp(108), dp(44), Gravity.END))
            root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> place() }
            var startX = 0f
            var startY = 0f
            var start = WatchOffset(0, 0)
            var dragged = false
            status.setOnClickListener {
                if (enabled && content === this) {
                    cursor.latest()
                    scroll.scrollTo(0, body.height)
                    refreshTitle()
                }
            }
            status.setOnTouchListener { v, event ->
                if (!enabled || content !== this) return@setOnTouchListener false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        val lp = root.layoutParams as WindowManager.LayoutParams
                        start = WatchOffset(lp.x, lp.y)
                        startX = event.rawX
                        startY = event.rawY
                        moving = true
                        dragged = false
                    }
                    MotionEvent.ACTION_MOVE -> if (moving) {
                        val dx = (event.rawX - startX).roundToInt()
                        val dy = (event.rawY - startY).roundToInt()
                        if (kotlin.math.abs(dx) > slop || kotlin.math.abs(dy) > slop) dragged = true
                        if (dragged) place(WatchOffset(start.x + dx, start.y + dy))
                    }
                    MotionEvent.ACTION_UP -> {
                        if (moving && !dragged) v.performClick()
                        moving = false
                    }
                    MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> moving = false
                }
                true
            }
            root.viewTreeObserver.addOnPreDrawListener {
                if (root.alpha > 0f) mask()
                true
            }
        }

        fun mask(): CaptionMask? {
            if (!status.isLaidOut || !status.isAttachedToWindow || status.isLayoutRequested ||
                status.width <= 0 || status.height <= 0) return null
            val xy = IntArray(2)
            status.getLocationOnScreen(xy)
            val band = CaptionBand(xy[0], xy[1], status.width, status.height)
            // 正文滚动不重画检测样本。仅缓存本机工具状态字的形状，不含正文或目标应用画面。
            if (!changed && lastDrawn?.band == band) return lastDrawn
            val tile = Bitmap.createBitmap(band.width, band.height, Bitmap.Config.ARGB_8888)
            return try {
                status.draw(Canvas(tile))
                val pixels = IntArray(band.width * band.height)
                tile.getPixels(pixels, 0, band.width, 0, 0, band.width, band.height)
                band.mask(pixels).also { next ->
                    lastDrawn?.let { old -> if (!old.sameAs(next)) recent.record(old, SystemClock.uptimeMillis()) }
                    lastDrawn = next
                    changed = false
                }
            } finally {
                tile.recycle()
            }
        }

        suspend fun awaitBlank(): Boolean {
            if (Build.VERSION.SDK_INT < 29 || !root.isAttachedToWindow || !root.isHardwareAccelerated) return false
            val observer = root.viewTreeObserver
            val sent = CompletableDeferred<Unit>()
            val callback = Runnable { sent.complete(Unit) }
            observer.registerFrameCommitCallback(callback)
            try {
                root.invalidate()
                return withTimeoutOrNull(100L) { sent.await() } != null
            } finally {
                if (observer.isAlive) observer.unregisterFrameCommitCallback(callback)
            }
        }

        fun transparent(hide: Boolean) {
            val target = if (hide) 0f else 1f
            if (root.alpha == target) return
            val params = root.layoutParams as WindowManager.LayoutParams
            root.alpha = target
            params.alpha = target
            wm.updateViewLayout(root, params)
        }

        fun update(next: Feed) {
            title = next.status
            refreshTitle()
            if (next.text == displayed) return
            if (displayed.isNotEmpty() && next.text.startsWith(displayed)) {
                body.append(next.text, displayed.length, next.text.length)
            } else {
                body.setText(next.text, TextView.BufferType.EDITABLE)
            }
            displayed = next.text
            scroll.visibility = if (displayed.isBlank()) View.GONE else View.VISIBLE
        }
    }
}

// Choreographer callbacks run before traversal. The second frame follows a full layout/composition pass.
internal suspend fun awaitWindowFrames() {
    repeat(2) {
        suspendCancellableCoroutine { continuation ->
            Choreographer.getInstance().postFrameCallback { if (continuation.isActive) continuation.resume(Unit) }
        }
    }
}
