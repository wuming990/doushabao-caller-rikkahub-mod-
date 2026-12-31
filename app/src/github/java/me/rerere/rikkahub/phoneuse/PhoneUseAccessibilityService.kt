package me.rerere.rikkahub.phoneuse

import android.accessibilityservice.AccessibilityService
import me.rerere.rikkahub.data.ai.tools.local.PhoneBranch
import me.rerere.rikkahub.data.ai.tools.local.visiblePhoneLabel
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import androidx.core.graphics.scale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val TAG = "PhoneUseService"
private const val MAX_ELEMENTS = 150
private const val MAX_LABEL_CHARS = 80

// 没有自己文字的可点击容器，用里面的前几段文字当名字
private const val MAX_LABEL_PARTS = 3
private const val JPEG_QUALITY = 80

/**
 * Phone Use 的执行端：用户在系统无障碍设置里开启后，把自己登记到 [PhoneUseManager]。
 * 不监听无障碍事件，只在工具调用时读取窗口、派发手势。
 */
class PhoneUseAccessibilityService : AccessibilityService(), PhoneController, PhoneWatchHost, GestureGate {
    override val phoneWindow by lazy { PhoneWatchWindow(this) }
    private val manager: PhoneUseManager by inject()
    private val indicator by lazy { GestureIndicator(this) }

    // 和最近一次 captureScreen 返回的元素一一对应，setText 靠它找到节点
    @Volatile
    private var nodes: List<AccessibilityNodeInfo> = emptyList()
    private var textTree = false

    override fun onServiceConnected() {
        Log.i(TAG, "onServiceConnected")
        manager.attach(this)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        manager.detach(this)
        phoneWindow.hide()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        manager.detach(this)
        indicator.dismiss()
        phoneWindow.dispose()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    // ---- 读取屏幕 ----

    override fun visiblePackages(): Set<String> = targetRoots().packages()

    private fun List<AccessibilityNodeInfo>.packages(): Set<String> =
        mapNotNullTo(mutableSetOf()) { it.packageName?.toString() }

    override suspend fun captureScreen(): PhoneScreen = readScreen(false)
    override suspend fun captureTextScreen(): PhoneScreen = readScreen(true)
    override val touchSlopPixels: Int get() = android.view.ViewConfiguration.get(this).scaledTouchSlop

    private suspend fun readScreen(rich: Boolean): PhoneScreen = withContext(Dispatchers.Default) {
        val size = screenSize()
        val screenBounds = Rect(0, 0, size.x, size.y)
        val roots = targetRoots()
        val elements = mutableListOf<PhoneElement>()
        val collected = mutableListOf<AccessibilityNodeInfo>()
        var truncated = false
        val extraTouches = mutableListOf<ExtraTouch>()
        val scope = currentCoroutineContext()
        val top = roots.firstOrNull()?.windowId

        // 到达列表上限后的本地命中信息。分屏各窗也需核对，既不读更多标签也不保存节点对象。
        fun remaining(root: AccessibilityNodeInfo) {
            val pending = ArrayDeque<AccessibilityNodeInfo>()
            val seen = HashSet<AccessibilityNodeInfo>()
            val bounds = Rect()
            pending.add(root)
            while (pending.isNotEmpty()) {
                scope.ensureActive()
                val node = pending.removeLast()
                if (!seen.add(node)) continue
                node.getBoundsInScreen(bounds)
                if (node.isVisibleToUser && bounds.intersect(screenBounds)) {
                    extraTouches += ExtraTouch(node.windowId, node.hashCode(), bounds.left, bounds.top,
                        bounds.right, bounds.bottom, node.isClickable || node.isLongClickable ||
                            node.isEditable || node.isScrollable || node.isCheckable)
                }
                // 不进入屏外滚动容器的不可见列表，避免长页反复拉取离屏节点。
                if (!node.isVisibleToUser && !bounds.isEmpty && !Rect.intersects(bounds, screenBounds) && node.isScrollable) continue
                for (i in node.childCount - 1 downTo 0) {
                    scope.ensureActive()
                    node.getChild(i)?.let(pending::add)
                }
            }
        }

        // v1092：文字模式分批返回，但定位和去重针对整棵可见树；不把第 151 个同名按钮漏算。
        val parents = mutableListOf<PhoneBranch?>()
        val visited = if (rich) HashSet<AccessibilityNodeInfo>() else null
        fun visit(node: AccessibilityNodeInfo, absorbed: Boolean, parent: PhoneBranch? = null, parentEnabled: Boolean = true) {
            scope.ensureActive()
            if (visited?.add(node) == false) return
            if (!rich && elements.size >= MAX_ELEMENTS) {
                truncated = true
                remaining(node)
                return
            }
            val enabled = !rich || parentEnabled && node.isEnabled
            var childrenAbsorbed = absorbed
            var listedIndex: Int? = null
            var branchName: String? = null
            if (node.isVisibleToUser) {
                val bounds = Rect().also(node::getBoundsInScreen)
                val interactive = node.isClickable || node.isLongClickable || node.isEditable ||
                    node.isScrollable || node.isCheckable
                val eligible = !rich || !node.isPassword && Rect.intersects(screenBounds, bounds)
                var label = if (eligible) node.ownLabel() else ""
                if (label.isEmpty() && node.isClickable && eligible) {
                    label = node.descendantLabels(if (rich) screenBounds else null).joinToString(" ")
                    // 文字已经算进这个容器了，子节点里的纯文字不再单独列一遍
                    childrenAbsorbed = label.isNotEmpty()
                }
                if (rich && eligible) {
                    branchName = (if (Build.VERSION.SDK_INT >= 28) node.paneTitle else null)?.toString()?.clean()?.takeIf { it.isNotBlank() }
                        ?: label.clean().takeIf { !node.isEditable && it.isNotBlank() }
                }
                // 纯文字不能让父容器三段摘要吞掉后面的可见文字；保留子项、父编号和行归属。
                val listed = interactive || (label.isNotEmpty() && (rich || !absorbed))
                if (listed && bounds.intersect(screenBounds)) {
                    listedIndex = elements.size
                    if (rich) {
                        parents += parent
                        if (!interactive && label.isNotBlank()) parent?.noteLabel(label.clean())
                    }
                    elements += PhoneElement(
                        index = elements.size,
                        className = node.className?.toString()?.substringAfterLast('.') ?: "View",
                        label = label.clean(),
                        // 形如 com.example:id/btn_send，只留名字
                        resourceId = node.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.isNotBlank() },
                        left = bounds.left,
                        top = bounds.top,
                        right = bounds.right,
                        bottom = bounds.bottom,
                        clickable = node.isClickable,
                        editable = node.isEditable,
                        scrollable = node.isScrollable,
                        checked = if (node.isCheckable) node.isChecked else null,
                        focused = node.isEditable && node.isFocused,
                        windowId = node.windowId,
                        enabled = enabled,
                        longClickable = rich && node.isLongClickable,
                        selected = rich && node.isSelected,
                        heading = rich && Build.VERSION.SDK_INT >= 28 && node.isHeading,
                        parentIndex = parent?.nearest,
                        state = if (rich && Build.VERSION.SDK_INT >= 30 && !node.isPassword) node.stateDescription?.toString()?.clean() else null,
                    )
                    collected += node
                }
            }
            if (rich && node.isPassword) return
            val branch = if (rich && node.childCount > 0) {
                PhoneBranch(parent, branchName, listedIndex, node.isScrollable || parent == null,
                    node.viewIdResourceName?.substringAfterLast('/'), row = node.isClickable || node.isLongClickable)
            } else null
            if (listedIndex != null && branch != null) parents[listedIndex] = branch.ownerOfItem()
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { visit(it, childrenAbsorbed, branch, enabled) }
            }
        }
        roots.forEach { visit(it, absorbed = false) }
        if (rich) parents.forEachIndexed { index, branch ->
            if (branch != null) elements[index] = elements[index].copy(groups = branch.names())
        }
        nodes = collected
        textTree = rich

        val topPackage = roots.firstOrNull()?.packageName?.toString()
        PhoneScreen(
            packageName = topPackage,
            appLabel = topPackage?.let(::appLabel),
            packages = roots.packages(),
            width = size.x,
            height = size.y,
            keyboardVisible = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD },
            elements = elements,
            truncated = truncated,
            windowId = top,
        ).also { it.extraTouches = extraTouches }
    }

    /**
     * 要读取的窗口根节点，最上层的在前。只看应用窗口和拿着焦点的系统窗口（比如下拉的通知栏），
     * 状态栏、导航栏、输入法的按键不列出来；本应用自己的窗口（悬浮窗）也跳过。
     */
    private fun targetRoots(): List<AccessibilityNodeInfo> {
        val roots = windows
            .filter {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                    (it.type == AccessibilityWindowInfo.TYPE_SYSTEM && it.isFocused)
            }
            .mapNotNull { it.root }
        // 个别系统拿不到窗口列表，退回当前活动窗口
        return roots.ifEmpty { listOfNotNull(rootInActiveWindow) }.filter { it.packageName != packageName }
    }

    private fun AccessibilityNodeInfo.ownLabel(): String =
        text?.toString()?.takeIf { it.isNotBlank() }
            ?: contentDescription?.toString()?.takeIf { it.isNotBlank() }
            ?: hintText?.toString()?.takeIf { it.isNotBlank() }
            ?: ""

    private fun AccessibilityNodeInfo.descendantLabels(visible: Rect? = null): List<String> {
        val labels = mutableListOf<String>()
        fun collect(node: AccessibilityNodeInfo) {
            for (i in 0 until node.childCount) {
                if (labels.size >= MAX_LABEL_PARTS) return
                val child = node.getChild(i) ?: continue
                // 可点击的子节点自己会单独列出
                if (child.isClickable) continue
                if (visible == null) {
                    child.ownLabel().takeIf { it.isNotEmpty() }?.let(labels::add)
                } else {
                    if (child.isPassword || !child.isVisibleToUser) continue
                    val bounds = Rect().also(child::getBoundsInScreen)
                    visiblePhoneLabel(child.isPassword, child.isVisibleToUser, Rect.intersects(visible, bounds)) {
                        child.ownLabel()
                    }?.let(labels::add)
                }
                collect(child)
            }
        }
        collect(this)
        return labels
    }

    private fun String.clean() = replace('\n', ' ').trim().let {
        if (it.length > MAX_LABEL_CHARS) it.take(MAX_LABEL_CHARS) + "…" else it
    }

    private fun screenSize(): Point {
        val windowManager = getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            return Point(bounds.width(), bounds.height())
        }
        @Suppress("DEPRECATION")
        return Point().also { windowManager.defaultDisplay.getRealSize(it) }
    }

    private fun appLabel(packageName: String): String? = runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0)).toString()
    }.getOrNull()

    // ---- 截图 ----

    override suspend fun screenshot(maxSide: Int): ByteArray {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) { "Screenshots need Android 11 or later." }
        // v1081：系统限频交给工具层重试，每一次都先复核当前窗口。
        val owners = visiblePackages()
        val bitmap = withContext(Dispatchers.Main.immediate) { captureWithoutCaption(owners) }
        // 一张全屏位图十几 MB，连续截图时等 GC 回收来不及，用完立刻释放
        return try {
            check(visiblePackages() == owners) { "Window changed while taking screenshot." }
            withContext(Dispatchers.Default) {
                val ratio = maxSide.toFloat() / maxOf(bitmap.width, bitmap.height)
                val scaled = if (ratio < 1f) {
                    bitmap.scale((bitmap.width * ratio).toInt(), (bitmap.height * ratio).toInt())
                } else {
                    bitmap
                }
                try {
                    ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
                        .toByteArray()
                } finally {
                    if (scaled !== bitmap) scaled.recycle()
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    // v1084：只在单个、整屏、坐标完全重合的目标应用中走分窗截图。
    // 分屏、键盘、菜单、系统面板或无法确认时，撤下本应用图层，仍取原来的全屏。
    @RequiresApi(34)
    private fun captureCandidate(target: Int?): WindowCandidate? {
        if (!phoneWindow.showing) return null
        val all = windows
        val app = all.singleOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION } ?: return null
        if (!app.isFocused || app.isInPictureInPictureMode || app.displayId != Display.DEFAULT_DISPLAY) return null
        val size = screenSize()
        val bounds = Rect().also(app::getBoundsInScreen)
        val insets = getSystemService(WindowManager::class.java).maximumWindowMetrics.windowInsets
            .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars())
        val interior = Rect(insets.left, insets.top, size.x - insets.right, size.y - insets.bottom)
        val blocked = all.any { other ->
            when {
                other.id == app.id -> false
                other.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> false
                other.type == AccessibilityWindowInfo.TYPE_SYSTEM -> other.isFocused ||
                    Rect.intersects(interior, Rect().also(other::getBoundsInScreen))
                else -> true
            }
        }
        return WindowCandidate(app.id, size.x, size.y, bounds.left, bounds.top, bounds.right, bounds.bottom, blocked)
            .takeIf { it.canCapture(Build.VERSION.SDK_INT, target, phoneWindow.showing) }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun hasCaption(bitmap: Bitmap, mask: CaptionMask): Boolean {
        val band = mask.band
        if (!band.fits(bitmap.width, bitmap.height)) return true
        val pixels = IntArray(band.width * band.height)
        bitmap.getPixels(pixels, 0, band.width, band.x, band.y, band.width, band.height)
        return mask.containsCaption(pixels)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun captureWithoutCaption(owners: Set<String>): Bitmap {
        val target = targetRoots().firstOrNull()?.windowId
        val size = screenSize()
        fun verifyCurrent() {
            check(manager.controller.value === this && screenSize() == size && visiblePackages() == owners &&
                target == targetRoots().firstOrNull()?.windowId) { "Window changed while taking screenshot." }
        }
        indicator.dismiss()
        fun CaptionMask?.usable() = this?.band?.fits(size.x, size.y) == true
        val wasShowing = phoneWindow.showing || phoneWindow.recentlyVisible()
        val preceding = phoneWindow.priorMask()
        if (phoneWindow.showing && !phoneWindow.captureMask().usable()) awaitWindowFrames()
        val initial = phoneWindow.captureMask()
        if (Build.VERSION.SDK_INT >= 34 && initial != null && initial.usable() &&
            (preceding == null || preceding.usable())
        ) {
            val candidate = captureCandidate(target)
            if (candidate != null) {
                verifyCurrent()
                val image = try {
                    takeScreenshot(candidate.id)
                } catch (e: WindowCaptureException) {
                    // 不把限频、受保护内容和权限拒绝误判成可以换一种方式截取。
                    if (e.code != ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR &&
                        e.code != ERROR_TAKE_SCREENSHOT_INVALID_WINDOW) throw e
                    null
                } catch (_: UnsupportedOperationException) {
                    null
                }
                if (image != null) {
                    var use = false
                    try {
                        verifyCurrent()
                        // v1085：窗口和尺寸相符不能证明厂商回传的画面里没有我们的图层。
                        use = candidate.accepts(image.width, image.height, captureCandidate(target)) &&
                            initial.sameAs(phoneWindow.captureMask()) && !hasCaption(image, initial) &&
                            (preceding == null || !hasCaption(image, preceding)) &&
                            phoneWindow.priorMask()?.let { !hasCaption(image, it) } != false
                        if (use) return image
                    } finally {
                        if (!use) image.recycle()
                    }
                    // 已有一帧回执，给共享截图频率的设备留出间隔；不在隐藏期间等待。
                    kotlinx.coroutines.delay(400L)
                }
            }
        }
        val latest = phoneWindow.captureMask()
        val known = listOfNotNull(preceding, initial, phoneWindow.priorMask(), latest).distinct()
        val uncertain = (wasShowing || phoneWindow.showing || phoneWindow.recentlyVisible()) &&
            (!latest.usable() || known.any { !it.usable() })
        return phoneWindow.forDisplayCapture(forceRemoval = uncertain) {
            // 布局中取不到新状态时，真正撤窗才交回最后画出的状态。跨重取间隔保留这份本地引用。
            val masks = (known + listOfNotNull(phoneWindow.priorMask())).distinct().filter { it.usable() }
            // 首次没有可用位置时，不凭空集合放行；确保窗口已撤离，废弃旧帧再取。
            var discardFirst = uncertain
            cleanDisplayFrame(
                take = { verifyCurrent(); takeScreenshot(null) },
                validate = { frame ->
                    verifyCurrent()
                    check(frame.width == size.x && frame.height == size.y) { "Screenshot dimensions changed." }
                    when {
                        discardFirst -> { discardFirst = false; false }
                        masks.isNotEmpty() -> masks.none { hasCaption(frame, it) }
                        else -> !phoneWindow.showing
                    }
                },
                discard = { it.recycle() },
            )
        }
    }

    private class WindowCaptureException(val code: Int) : IllegalStateException("Screenshot failed (code $code).")

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun takeScreenshot(target: Int?): Bitmap = suspendCancellableCoroutine { continuation ->
        val callback = object : TakeScreenshotCallback {
            override fun onSuccess(screenshot: ScreenshotResult) {
                // 硬件位图不能缩放和压缩，转成普通位图；硬件位图自己还引用着屏幕缓冲区，拷完就释放
                val bitmap = screenshot.hardwareBuffer.use { buffer ->
                    val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                    try {
                        hardware?.copy(Bitmap.Config.ARGB_8888, false)
                    } finally {
                        hardware?.recycle()
                    }
                }
                if (bitmap != null) {
                    continuation.resume(bitmap) { _, unused, _ -> unused.recycle() }
                } else {
                    continuation.resumeWithException(IllegalStateException("Screenshot failed."))
                }
            }

            override fun onFailure(errorCode: Int) {
                continuation.resumeWithException(
                    if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                        PhoneScreenshotIntervalException()
                    } else {
                        WindowCaptureException(errorCode)
                    }
                )
            }
        }
        if (target != null && Build.VERSION.SDK_INT >= 34) {
            takeScreenshotOfWindow(target, mainExecutor, callback)
        } else {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, callback)
        }
    }

    // ---- 操作 ----

    override suspend fun withGestureSpace(x: Float, y: Float, send: suspend () -> Boolean): Boolean =
        withContext(Dispatchers.Main.immediate) { phoneWindow.forGesture(x, y, send) }

    override suspend fun gesture(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long): Boolean {
        // 坐标不能为负；点击也补一段到原地的线，保证路径不为空
        val path = Path().apply {
            moveTo(fromX.coerceAtLeast(0f), fromY.coerceAtLeast(0f))
            lineTo(toX.coerceAtLeast(0f), toY.coerceAtLeast(0f))
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        return withContext(Dispatchers.Main.immediate) {
            check(manager.controller.value === this@PhoneUseAccessibilityService) { "Phone service changed." }
            // 效果和手势同时开始；覆盖层不接收触摸，不会挡住手势
            check(!phoneWindow.coversGesture(fromX, fromY)) { "Watch moved before gesture. Observe again." }
            indicator.show(fromX, fromY, toX, toY, durationMs)
            sendGesture(gesture)
        }
    }

    private suspend fun sendGesture(gesture: GestureDescription): Boolean =
        suspendCancellableCoroutine { continuation ->
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) continuation.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) continuation.resume(false)
                    }
                },
                null,
            )
            if (!dispatched && continuation.isActive) continuation.resume(false)
        }

    // v1081：只对刚刚核实过的当前控件执行一次系统动作。动作被接受后绝不补发手势。
    override suspend fun activate(element: PhoneElement, longPress: Boolean): PhoneActivation = withContext(Dispatchers.Default) {
        val node = checkNotNull(nodes.getOrNull(element.index)) { "Target is no longer available." }
        check(node.refresh() && node.isVisibleToUser && node.isEnabled && node.windowId == element.windowId) {
            "Target changed. Observe the screen again."
        }
        val action = if (longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        if (node.actionList.none { it.id == action }) return@withContext PhoneActivation.UNSUPPORTED
        val bounds = Rect().also(node::getBoundsInScreen)
        val visible = if (textTree) screenSize().let { Rect(0, 0, it.x, it.y) } else null
        val label = if (textTree && node.isPassword) "" else node.ownLabel().ifEmpty {
            if (node.isClickable) node.descendantLabels(visible).joinToString(" ") else ""
        }
        check(label.clean() == element.label && bounds.contains(
            (element.left + element.right) / 2, (element.top + element.bottom) / 2,
        )) { "Target moved. Observe the screen again." }
        if (node.performAction(action)) PhoneActivation.ACCEPTED else PhoneActivation.UNCONFIRMED
    }

    // v1092：只在控件明确提供相应移动动作时使用。派发后结果不明不补滑。
    override suspend fun scrollNode(element: PhoneElement, direction: String): PhoneActivation = withContext(Dispatchers.Default) {
        val node = checkNotNull(nodes.getOrNull(element.index)) { "List disappeared. Observe again." }
        check(node.refresh() && node.windowId == element.windowId && node.isVisibleToUser && node.isEnabled &&
            node.isScrollable && node.windowId == targetRoots().firstOrNull()?.windowId) { "List changed. Observe again." }
        val bounds = Rect().also(node::getBoundsInScreen)
        check(bounds.contains((element.left + element.right) / 2, (element.top + element.bottom) / 2) &&
            node.viewIdResourceName?.substringAfterLast('/')?.takeIf(String::isNotBlank) == element.resourceId) {
            "List moved. Observe again."
        }
        val actions = when (direction) {
            "down" -> listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            "up" -> listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            "left" -> listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id)
            "right" -> listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id)
            else -> error("Unknown direction")
        }
        val id = actions.firstOrNull { action -> node.actionList.any { it.id == action } }
            ?: return@withContext PhoneActivation.UNSUPPORTED
        if (node.performAction(id)) PhoneActivation.ACCEPTED else PhoneActivation.UNCONFIRMED
    }

    override suspend fun setText(elementIndex: Int?, text: String): Boolean = withContext(Dispatchers.Default) {
        val target = if (elementIndex != null) nodes.getOrNull(elementIndex) else focusedInput()
        // 模型可能选中了输入框外面的容器
        val input = target?.let { if (it.isEditable) it else it.firstEditableDescendant() }
            ?: return@withContext false
        // 拿到输入焦点，之后按回车才会落在这个输入框上
        if (!input.refresh() || !input.isVisibleToUser || !input.isEnabled) return@withContext false
        if (input.windowId != targetRoots().firstOrNull()?.windowId) return@withContext false
        if (!input.isFocused) input.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        // 如果模型选的是外框，提交时也要对照实际写入的子控件，不能重新猜第一个输入框。
        if (elementIndex != null && target !== input) nodes = nodes.toMutableList().also { it[elementIndex] = input }
        input.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) },
        )
    }

    override suspend fun submitText(element: PhoneElement): Boolean = withContext(Dispatchers.Default) {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) { "Enter needs Android 11 or later." }
        val top = targetRoots().firstOrNull() ?: return@withContext false
        val focused = top.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return@withContext false
        val input = nodes.getOrNull(element.index) ?: return@withContext false
        if (focused != input || focused.windowId != element.windowId) return@withContext false
        focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    }

    private fun focusedInput(): AccessibilityNodeInfo? =
        targetRoots().firstNotNullOfOrNull { it.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }

    private fun AccessibilityNodeInfo.firstEditableDescendant(): AccessibilityNodeInfo? {
        for (i in 0 until childCount) {
            val child = getChild(i) ?: continue
            if (child.isEditable) return child
            child.firstEditableDescendant()?.let { return it }
        }
        return null
    }

    override suspend fun pressKey(key: PhoneKey): Boolean = when (key) {
        PhoneKey.BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
        PhoneKey.HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
        PhoneKey.RECENTS -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        PhoneKey.NOTIFICATIONS -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        PhoneKey.ENTER -> withContext(Dispatchers.Default) {
            check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                "Enter needs Android 11 or later. Tap the search or send button on screen instead."
            }
            focusedInput()?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) == true
        }
    }

    // ---- 应用 ----

    override fun listApps(): List<PhoneApp> {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(launcher, 0)
            .map { PhoneApp(it.activityInfo.packageName, it.loadLabel(packageManager).toString()) }
            .filter { it.packageName != packageName }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }

    // 开启了无障碍服务的应用可以从后台启动 Activity
    override fun openApp(packageName: String): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(packageName) ?: return false
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }
}
