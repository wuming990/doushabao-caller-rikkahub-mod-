package me.rerere.rikkahub.data.ai.tools.local

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.phoneuse.PhoneActivation
import me.rerere.rikkahub.phoneuse.PhoneApp
import me.rerere.rikkahub.phoneuse.PhoneController
import me.rerere.rikkahub.phoneuse.PhoneElement
import me.rerere.rikkahub.phoneuse.GestureGate
import me.rerere.rikkahub.phoneuse.PhoneKey
import me.rerere.rikkahub.phoneuse.PhoneScreen
import me.rerere.rikkahub.phoneuse.PhoneScreenshotIntervalException
import me.rerere.rikkahub.phoneuse.PhoneUseManager

const val PHONE_USE_TOOL_NAME = "phone_use"

// 坐标统一用 0-1000 的网格：截图发给模型前会被缩放，像素坐标对不上
private const val GRID = 1000

// 悬浮窗收到通知后要过一帧才真正从屏幕上消失
private const val OVERLAY_HIDE_MS = 120L

// v1081：界面稳定由 awaitPhoneScreen 判定，不再每步都硬等 800/1500ms。
private const val TAP_MS = 60L
private const val LONG_PRESS_MS = 700L
private const val SWIPE_MS = 350L
private const val SCREENSHOT_MAX_SIDE = 1568

// 应用刚被拉起时系统还在绑定无障碍服务，稍等一下再判定服务没在运行
private const val SERVICE_CONNECT_WAIT_MS = 2000L

/**
 * 不允许 AI 操作的应用：支付和银行类
 * 不能打开，从别的应用跳转进去后也不能读屏和操作，只能返回或回到桌面
 */
internal val PHONE_USE_BLOCKED_APPS = setOf(
    "com.eg.android.AlipayGphone", // 支付宝
    "com.unionpay", // 云闪付
    "com.paypal.android.p2pmobile", // PayPal
    "com.google.android.apps.walletnfcrel", // Google Wallet
    "com.google.android.apps.nbu.paisa.user", // Google Pay
    "com.icbc", // 工商银行
    "com.chinamworld.main", // 建设银行
    "com.android.bankabc", // 农业银行
    "com.chinamworld.bocmbci", // 中国银行
    "com.bankcomm.Bankcomm", // 交通银行
    "cmb.pb", // 招商银行
    "com.yitong.mbank.psbc", // 邮储银行
)

private val ACTIONS = listOf(
    "observe", "screenshot", "tap", "long_press", "swipe", "scroll", "type", "press", "open_app", "list_apps", "wait", "batch",
)

private fun phoneActions(textOnly: Boolean) = if (textOnly) ACTIONS - "screenshot" + "find" else ACTIONS

/** 悬浮窗和通知里显示当前在做哪个动作；参数还在流式输出时解析不出来，返回 null */
fun phoneUseActionOf(input: String): String? = runCatching {
    Json.parseToJsonElement(input).jsonObject["action"]?.jsonPrimitive?.contentOrNull
}.getOrNull()

/**
 * [saveScreenshot] 把 JPEG 存成聊天文件并返回地址；[isSelfInForeground] 判断本应用是否在前台，单测里替换。
 * [isCheckedInSystem] 是系统无障碍设置里有没有勾选，用来区分「没开」和「开了但被系统停掉」。
 */
@JvmOverloads
internal fun buildPhoneUseTool(
    ownPackageName: String,
    manager: PhoneUseManager,
    saveScreenshot: (ByteArray) -> String,
    isFloatingWindowOn: () -> Boolean,
    isCheckedInSystem: () -> Boolean,
    isSelfInForeground: suspend () -> Boolean = ::isAppInForeground,
    textOnly: Boolean = false,
): Tool {
    val session = PhoneUseSession(
        ownPackageName,
        manager,
        saveScreenshot,
        isFloatingWindowOn,
        isCheckedInSystem,
        isSelfInForeground,
        textOnly,
    )
    val actions = phoneActions(textOnly)
    val guide = if (textOnly) {
        "Text only. Use observe for labelled actions and group paths; tap by element index or target + within. " +
            "Use find with query to scroll to offscreen text without pressing it. No image access."
    } else "observe reads all. Use screenshot for visual targets."
    return Tool(
        name = PHONE_USE_TOOL_NAME,
        description = """
            Operate the user's Android phone.
            Prefer ONE batch call for predictable steps. Example: {"action":"batch","steps":[{"action":"open_app","app":"Demo"},{"action":"tap","target":"Search"},{"action":"type","target":"@input","text":"books","submit":true}]}.
            Each batch target is found on the new page. On interruption inspect the result; never replay completed steps.
            Use single actions for uncertain steps, indexes or coordinates ($GRID x $GRID grid from top left). Results are full lists or changes; keep unchanged indexes. $guide
            Leave this app via open_app or press home; it cannot be operated. Payment/banking apps cannot be opened, read or operated; go back/home and ask the user to finish.
            Ask before irreversible steps (payment, sending messages, deleting data) unless the user already explicitly requested them.
        """.trimIndent().replace("\n", " "),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("action", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { actions.forEach { add(it) } })
                        put(
                            "description",
                            (if (textOnly) "observe: structured controls; find: scroll until query matches, never click. "
                            else "observe: list on-screen elements. screenshot: capture the screen as an image. ") +
                                "tap / long_press: on 'element' or at 'x','y'. " +
                                "swipe: drag from 'x','y' to 'to_x','to_y'. " +
                                "scroll: scroll the content in 'direction', optionally inside 'element'. " +
                                "type: replace the text of an input field ('element', or the focused field) with 'text'. " +
                                "press: press 'key'. open_app: launch an app by 'app' (name or package). " +
                                "list_apps: list installed apps. wait: wait 'seconds' for loading."
                        )
                    })
                    put("steps", phoneStepsSchema(textOnly))
                    if (textOnly) {
                        put("query", buildJsonObject { put("type", "string"); put("description", "For observe or find: text fragment or #resource-id. Required for find.") })
                        put("within", phoneWithinSchema())
                        put("interactive", buildJsonObject { put("type", "boolean"); put("description", "Only show interactive controls in observe/find.") })
                        put("start", buildJsonObject { put("type", "integer"); put("description", "observe: next offset shown in More. Keep the same filters.") })
                        put("pages", buildJsonObject { put("type", "integer"); put("description", "find: number of scrolls to try, default 6. Optional element picks a list.") })
                    }
                    put("target", buildJsonObject {
                        put("type", "string")
                        put("description", "For tap, long_press, scroll or type. $PHONE_TARGET_HELP")
                    })
                    put("full", buildJsonObject {
                        put("type", "boolean")
                        put("description", "Return full screen instead of changes")
                    })
                    put("element", buildJsonObject {
                        put("type", "integer")
                        put("description", "Element index from the latest element list")
                    })
                    put("x", buildJsonObject { put("type", "number"); put("description", "0-$GRID") })
                    put("y", buildJsonObject { put("type", "number"); put("description", "0-$GRID") })
                    put("to_x", buildJsonObject { put("type", "number"); put("description", "0-$GRID, swipe end") })
                    put("to_y", buildJsonObject { put("type", "number"); put("description", "0-$GRID, swipe end") })
                    put("direction", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { listOf("up", "down", "left", "right").forEach { add(it) } })
                        put("description", "For scroll: 'down' reveals content further down the page")
                    })
                    put("text", buildJsonObject { put("type", "string"); put("description", "Text for type") })
                    put("submit", buildJsonObject {
                        put("type", "boolean")
                        put("description", "For type: press enter afterwards (search, send)")
                    })
                    put("key", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { PhoneKey.entries.forEach { add(it.name.lowercase()) } })
                    })
                    put("app", buildJsonObject {
                        put("type", "string")
                        put("description", "App name or package name for open_app")
                    })
                    put("seconds", buildJsonObject { put("type", "number"); put("description", "For wait, up to 10") })
                },
                required = listOf("action"),
            )
        },
        execute = { session.execute(it.jsonObject) },
    )
}

private suspend fun isAppInForeground(): Boolean = withContext(Dispatchers.Main) {
    ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
}

private class PhoneUseSession(
    private val ownPackageName: String,
    private val manager: PhoneUseManager,
    private val saveScreenshot: (ByteArray) -> String,
    private val isFloatingWindowOn: () -> Boolean,
    private val isCheckedInSystem: () -> Boolean,
    private val isSelfInForeground: suspend () -> Boolean,
    private val textOnly: Boolean,
) {
    // v1081：只与当前任务确实返回给模型的屏幕做差；截图和错误不能作为差分基准。
    private var lastScreen: PhoneScreen? = null
    // 上一次截图只更新坐标参考，绝不暗中改写模型已经收到的编号表。
    private var picture: PhoneScreen? = null
    private var reported: PhoneScreen? = null
    // 源树用于按文字寻找，编号只能沿用确实已展示、仍是同一项的记录。
    private var shown = emptyMap<Int, PhoneElement>()
    private var connection: Any? = null

    private suspend fun awaitController(): PhoneController {
        check(isCheckedInSystem()) {
            "Phone Use is not enabled. Ask the user to turn on \"RikkaHub Phone Use\" in the system accessibility settings."
        }
        return withTimeoutOrNull(SERVICE_CONNECT_WAIT_MS) { manager.controller.filterNotNull().first() } ?: error(
            "\"RikkaHub Phone Use\" is on in the system accessibility settings, but the system has stopped the service " +
                "(some phones do this when the app is swiped away from recent apps) and will not restart it by itself. " +
                "Ask the user to turn it off and on again in the accessibility settings. To keep it from happening again, " +
                "they can lock RikkaHub in recent apps and allow it to auto-start."
        )
    }

    suspend fun execute(params: JsonObject): List<UIMessagePart> = manager.actionMutex.withLock {
        manager.operatorJob.value = currentCoroutineContext()[kotlinx.coroutines.Job]
        try {
            executeLocked(params)
        } finally {
            manager.operatorJob.value = null
        }
    }

    private suspend fun executeLocked(params: JsonObject): List<UIMessagePart> {
        // 开启工具时已经要求过，这里防的是之后又把悬浮窗或它的权限关掉
        check(isFloatingWindowOn()) {
            "The background floating window is turned off, so the user cannot watch or stop you. " +
                "Ask them to turn it on in Settings > Notifications (and grant the overlay permission) first."
        }
        val controller = manager.controller.value ?: awaitController()
        val action = params.string("action") ?: error("action is required")
        if (connection !== manager.connection) {
            val stale = connection != null && (lastScreen != null || picture != null)
            connection = manager.connection
            reported = null
            if (stale && action !in setOf("open_app", "observe", "screenshot", "wait", "list_apps")) {
                val steps = if (action == "batch") parsePhoneSteps(params, textOnly) else emptyList()
                val escape = action == "press" && params.string("key")?.lowercase() in setOf("home", "back")
                if (!escape && steps.firstOrNull()?.action != "open_app") {
                    val progress = if (steps.isNotEmpty()) "0/${steps.size} done. " else ""
                    return text(progress + "Phone service changed. Observe the screen again.")
                }
            }
        }
        checkLive(controller)
        val base = reported.takeUnless { params.boolean("full") == true }
        reported = null
        if (action == "batch") return batch(controller, parsePhoneSteps(params, textOnly), base)
        require(params["steps"] == null) { "steps requires action=batch" }
        val within = if (textOnly && "within" in params) PhoneQuery.from(params).within else null
        val target = params.string("target")
        require(within == null || target != null || action == "observe" || action == "find") { "Use within with target." }
        if (target != null) {
            require(target.isNotBlank()) { "target cannot be empty" }
            require(action in setOf("tap", "long_press", "scroll", "type")) { "Unexpected target" }
            require(params["element"] == null && params["x"] == null && params["y"] == null) { "Use target alone" }
        }
        val selector = target?.let { PhoneStep(action, it, within = within) }
        return when (action) {
            "list_apps" -> text(
                controller.listApps()
                    .filterNot { it.packageName in PHONE_USE_BLOCKED_APPS }
                    .joinToString("\n") { "${it.label} (${it.packageName})" }
            )

            "open_app" -> {
                val app = resolveApp(controller, params.string("app") ?: error("app is required"))
                open(controller, app)
                val result = settle(controller, opening = app.packageName)
                val confirmed = result.settled && result.screen.packageName == app.packageName
                val status = if (confirmed) "Opened ${app.label}." else "Launch requested; page not confirmed."
                text("$status\n" + report(result.screen, null))
            }

            "wait" -> {
                delay(((params.number("seconds") ?: 2.0).coerceIn(0.5, 10.0) * 1000).toLong())
                text(report(capture(controller), null))
            }

            "press" -> {
                val key = params.string("key")?.let { name -> PhoneKey.entries.find { it.name.equals(name, true) } }
                    ?: error("key must be one of ${PhoneKey.entries.joinToString { it.name.lowercase() }}")
                when (key) {
                    // 回到桌面是离开本应用和被禁应用的办法
                    PhoneKey.HOME -> {}
                    // 返回也能离开被禁的应用，但本应用在前台时会落在本应用上
                    PhoneKey.BACK -> ensureNotSelf()
                    else -> ensureOperable(controller)
                }
                val enter = if (key == PhoneKey.ENTER) picture ?: lastScreen ?: capture(controller) else null
                act(controller, "press ${key.name.lowercase()}", base) {
                    when (key) {
                        PhoneKey.HOME -> checkLive(controller)
                        PhoneKey.BACK -> { checkLive(controller); ensureNotSelf() }
                        else -> ensureOperable(controller)
                    }
                    if (enter != null) controller.submitText(checkedFocus(controller, enter)) else controller.pressKey(key)
                }
            }

            "observe" -> {
                ensureOperable(controller)
                val filter = if (textOnly) PhoneQuery.from(params) else PhoneQuery()
                text(report(capture(controller), null, filter))
            }

            "find" -> {
                require(textOnly) { "Unknown action: find" }
                findOnPhone(controller, params)
            }

            "screenshot" -> {
                // v1092：旧工具调用、历史重放和手填参数都不能绕过本轮纯文字选择。
                if (textOnly) return text("Text only. Use observe for controls or find with query.")
                ensureOperable(controller)
                val screen = capture(controller)
                suspend fun takeFrame() = hidingOverlays {
                    val atCapture = checkedSurface(controller, screen)
                    val image = controller.screenshot(SCREENSHOT_MAX_SIDE)
                    checkedSurface(controller, atCapture)
                    atCapture to image
                }
                val (atCapture, bytes) = try {
                    takeFrame()
                } catch (_: PhoneScreenshotIntervalException) {
                    delay(1000L)
                    takeFrame()
                }
                checkLive(controller)
                picture = atCapture
                listOf(
                    UIMessagePart.Image(url = saveScreenshot(bytes)),
                    UIMessagePart.Text(
                        "Screenshot of ${screen.appName()}. Locate points on a $GRID x $GRID grid: " +
                            "x = horizontal position / image width * $GRID, y = vertical position / image height * $GRID."
                    ),
                )
            }

            "tap", "long_press" -> {
                ensureOperable(controller)
                if (selector != null || params["element"] != null) {
                    val screen = actionScreen(controller, params)
                    act(controller, action, base) {
                        val element = checkedElement(controller, screen, params.int("element"), selector)
                        activate(controller, screen, element, action == "long_press", selector)
                    }
                } else {
                    val screen = actionScreen(controller, params)
                    val (x, y) = targetPoint(screen, params)
                    val duration = if (action == "tap") TAP_MS else LONG_PRESS_MS
                    act(controller, action, base) {
                        withSpace(controller, x, y) {
                            checkPoint(screen, checkedSurface(controller, screen), x, y)
                            if (textOnly) {
                                val hit = screen.elements.lastOrNull { it.windowId == screen.windowId &&
                                    x >= it.left && x < it.right && y >= it.top && y < it.bottom }
                                check(hit != null && screen.availableForInput(hit) && shown[hit.index] == hit) {
                                    "No enabled, observed target here. Use observe."
                                }
                            }
                            controller.gesture(x, y, x, y, duration)
                        }
                    }
                }
            }

            "swipe" -> {
                ensureOperable(controller)
                val screen = actionScreen(controller, params)
                val (fromX, fromY) = targetPoint(screen, params)
                val toX = screen.gridToX(params.number("to_x") ?: error("to_x is required"))
                val toY = screen.gridToY(params.number("to_y") ?: error("to_y is required"))
                act(controller, action, base) {
                    withSpace(controller, fromX, fromY) {
                        if (params["element"] != null) checkedElement(controller, screen, params.int("element"), null, fromX to fromY)
                        else checkPoint(screen, checkedSurface(controller, screen), fromX, fromY)
                        dispatchSwipe(controller, fromX, fromY, toX, toY)
                    }
                }
            }

            "scroll" -> {
                ensureOperable(controller)
                val screen = actionScreen(controller, params)
                act(controller, action, base) {
                    ensureOperable(controller)
                    val area = if (selector != null || params["element"] != null) {
                        checkedElement(controller, screen, params.int("element"), selector)
                    } else {
                        checkedSurface(controller, screen)
                        null
                    }
                    scroll(controller, screen, area, params.string("direction") ?: "down")
                }
            }

            "type" -> {
                ensureOperable(controller)
                val input = params.string("text") ?: error("text is required")
                val screen = actionScreen(controller, params)
                act(controller, action, base) {
                    val element = if (selector != null || params["element"] != null) {
                        checkedElement(controller, screen, params.int("element"), selector)
                    } else {
                        checkedFocus(controller, screen)
                    }
                    type(controller, screen, element, input, params.boolean("submit") == true)
                }
            }

            else -> error("unknown action: $action, must be one of ${phoneActions(textOnly)}")
        }
    }

    private suspend fun actionScreen(controller: PhoneController, params: JsonObject): PhoneScreen {
        val frame = picture
        if (textOnly && "element" in params) {
            val index = params.int("element") ?: error("Invalid element index")
            requireShown(index)
        }
        if (frame != null && params["element"] != null) {
            val table = lastScreen ?: error("Screenshot has no indexes. Observe the screen first.")
            val index = params.int("element") ?: error("Invalid element index")
            check(table.sameSurface(frame) && table.element(index) == frame.element(index)) {
                "Element changed since the last list. Observe the screen again."
            }
        }
        return frame ?: lastScreen ?: capture(controller)
    }

    // 只核实实际触点，不因别处的计时或横幅刷新而废弃坐标；无可读控件的画布仍可用。
    private fun requireShown(index: Int) {
        val old = shown[index]
        check(old != null && lastScreen?.elements?.getOrNull(index) == old) { "This number changed or was not shown. Observe again." }
    }

    private fun checkPoint(before: PhoneScreen, now: PhoneScreen, x: Float, y: Float) {
        fun hits(screen: PhoneScreen) = screen.elements.filter {
            x >= it.left && x < it.right && y >= it.top && y < it.bottom
        }.map { it.copy(index = 0) }
        fun extras(screen: PhoneScreen) = screen.extraTouches.filter {
            x >= it.left && x < it.right && y >= it.top && y < it.bottom
        }
        check(hits(before) == hits(now) && extras(before) == extras(now)) {
            if (textOnly) "Target changed. Observe again." else "Target changed. Observe or take a fresh screenshot."
        }
    }

    // v1084：让位可能跨帧。先撤下冲突的停止/展开按钮，最后再查连接、窗口和落点。
    private suspend fun withSpace(controller: PhoneController, x: Float, y: Float, send: suspend () -> Boolean): Boolean {
        if (textOnly) delay(OVERLAY_HIDE_MS)
        return if (controller is GestureGate) controller.withGestureSpace(x, y, send) else send()
    }

    // 直接滑、按列表滑和 find 都走同一出口。系统原生滚动不发触摸，不受可见高度影响。
    private suspend fun dispatchSwipe(controller: PhoneController, fromX: Float, fromY: Float, toX: Float, toY: Float): Boolean {
        if (textOnly) {
            // 手机按实际像素分辨点击或滑动，不以小数坐标是否恰好相等判定。
            require(kotlin.math.hypot(fromX - toX, fromY - toY) > controller.touchSlopPixels.coerceAtLeast(1) + 1f) {
                "Gesture within tap distance. Use tap on an observed control or a longer swipe."
            }
        }
        return controller.gesture(fromX, fromY, toX, toY, SWIPE_MS)
    }

    private suspend fun scroll(controller: PhoneController, screen: PhoneScreen, area: PhoneElement?, direction: String): Boolean {
        if (textOnly && area != null && area.scrollable) {
            when (controller.scrollNode(area, direction)) {
                PhoneActivation.ACCEPTED -> return true
                PhoneActivation.UNCONFIRMED -> error("Scroll sent but unconfirmed. Observe before continuing.")
                PhoneActivation.UNSUPPORTED -> Unit
            }
        }
        val left = area?.left ?: 0
        val top = area?.top ?: 0
        val width = area?.let { it.right - it.left } ?: screen.width
        val height = area?.let { it.bottom - it.top } ?: screen.height
        val centerX = left + width / 2f
        val centerY = top + height / 2f
        // 手指移动方向和内容滚动方向相反；只滑中间一段，避开屏幕边缘的系统手势
        val dx = width * 0.3f
        val dy = height * 0.3f
        val (fromX, fromY, toX, toY) = when (direction) {
            "down" -> listOf(centerX, centerY + dy, centerX, centerY - dy)
            "up" -> listOf(centerX, centerY - dy, centerX, centerY + dy)
            "right" -> listOf(centerX + dx, centerY, centerX - dx, centerY)
            "left" -> listOf(centerX - dx, centerY, centerX + dx, centerY)
            else -> error("direction must be one of up, down, left, right")
        }
        return withSpace(controller, fromX, fromY) {
            if (controller is GestureGate) {
                if (area == null) checkPoint(screen, checkedSurface(controller, screen), fromX, fromY)
                else check(checkedElement(controller, screen, area.index, null, fromX to fromY) == area)
            }
            dispatchSwipe(controller, fromX, fromY, toX, toY)
        }
    }

    // v1092：整段寻找只需一次工具调用。只翻目标列表，不替模型点击结果，不回退已执行动作。
    private suspend fun findOnPhone(controller: PhoneController, params: JsonObject): List<UIMessagePart> {
        val filter = PhoneQuery.from(params)
        require(filter.query != null && filter.start == 0) { "find needs query; use observe for paging." }
        val direction = params.string("direction") ?: "down"
        require(direction in setOf("down", "up", "left", "right")) { "Invalid direction" }
        val pages = params["pages"]?.let { (it as? JsonPrimitive)?.intOrNull ?: error("Invalid pages") } ?: 6
        require(pages > 0) { "pages must be positive" }
        val explicit = if ("element" in params) params.int("element") ?: error("Invalid list") else null
        if (explicit != null) requireShown(explicit)
        val older = lastScreen
        ensureOperable(controller)
        var page = capture(controller)
        val origin = page
        var scrolled = 0
        val visited = ScrollHistory()
        suspend fun result(reason: String, query: PhoneQuery = PhoneQuery()) =
            text("$reason ($scrolled scrolls).\n" + report(page, null, query))
        if (older != null && !older.sameSurface(page)) return result("Window changed; inspect first")
        var previousList: PhoneElement? = null
        while (true) {
            checkLive(controller)
            if (!origin.sameSurface(page) || page.packages.blocked() != null || page.packageName == null) {
                return result("Window changed; stopped")
            }
            if (page.elements.any { it.windowId == page.windowId && filter.matches(it) }) return result("Found", filter)
            if (scrolled >= pages) return result("Not found yet; continue find if needed")
            val lists = page.elements.filter { it.scrollable && it.windowId == page.windowId }
            val area = if (scrolled == 0 && explicit != null) {
                val expected = older?.elements?.getOrNull(explicit) ?: return result("Observe a list first")
                lists.singleOrNull { it == expected } ?: return result("List changed; stopped")
            } else {
                val old = previousList
                if (old != null) {
                    lists.singleOrNull { it.copy(index = old.index) == old } ?: return result("List changed; stopped")
                } else {
                    if (lists.size > 1) return result("Several lists; pass the intended list element")
                    lists.singleOrNull()
                }
            }
            if (area == null) return result("No exposed scrolling list; inspect or use scroll")
            if (!area.enabled) return result("List disabled")
            val visible = page.elements.filter { e -> e.windowId == area.windowId && e.left < area.right &&
                e.right > area.left && e.top < area.bottom && e.bottom > area.top }
            if (!visited.advance(visible)) return result("No progress; stopped")
            val ok = hidingOverlays {
                val fresh = checkedElement(controller, page, area.index, null)
                scroll(controller, page, fresh, direction)
            }
            if (!ok) return result("System rejected scrolling")
            scrolled++
            previousList = area
            val settled = awaitPhoneScreen(before = page, stayOn = origin, read = { capture(controller) })
            page = settled.screen
            if (!settled.settled) return result("Page not confirmed; stopped")
        }
    }

    private suspend fun open(controller: PhoneController, app: PhoneApp) {
        checkLive(controller)
        check(app.packageName != ownPackageName) { "This app itself cannot be operated." }
        check(app.packageName !in PHONE_USE_BLOCKED_APPS) {
            "${app.label} is blocked for safety. Tell the user to do this step themselves."
        }
        check(controller.openApp(app.packageName)) { "Failed to open ${app.label}" }
    }

    // 让位动画、网络和并行对话期间界面都可能已换。编号必须仍是原控件，名称则在新树上重新定位。
    private suspend fun checkedSurface(controller: PhoneController, before: PhoneScreen): PhoneScreen {
        ensureOperable(controller)
        val current = capture(controller)
        current.packages.blocked()?.let { error(blockedMessage(it)) }
        check(before.sameSurface(current)) { "Window changed. Observe the screen again." }
        ensureOperable(controller)
        return current
    }

    private suspend fun checkedElement(
        controller: PhoneController,
        before: PhoneScreen,
        index: Int?,
        selector: PhoneStep?,
        touch: Pair<Float, Float>? = null,
    ): PhoneElement {
        val current = checkedSurface(controller, before)
        if (touch != null) checkPoint(before, current, touch.first, touch.second)
        val expected = selector?.locate(before, textOnly) ?: before.element(index ?: error("element is required"))
        val element = selector?.locate(current, textOnly) ?: expected
        check(sameControl(selector, expected, element)) { "Target changed. Observe again." }
        check(current.elements.getOrNull(element.index) == element) { "Element changed. Observe the screen again." }
        check(current.availableForInput(element)) { "Control is disabled. Observe again." }
        check(element.windowId == current.windowId) { "Target is behind a window. Observe the screen again." }
        return element
    }

    // v1085：确认同键区和触点后只允许编号变化，系统动作需要使用新编号。
    private fun sameControl(selector: PhoneStep?, expected: PhoneElement, actual: PhoneElement) =
        actual == expected || selector?.keypad != null && actual.copy(index = expected.index) == expected

    private suspend fun checkedFocus(controller: PhoneController, screen: PhoneScreen): PhoneElement {
        val focused = screen.elements.singleOrNull { it.editable && it.focused && it.windowId == screen.windowId }
            ?: error("Focused input not found. Observe the screen again.")
        return checkedElement(controller, screen, focused.index, null)
    }

    private suspend fun activate(
        controller: PhoneController,
        screen: PhoneScreen,
        element: PhoneElement,
        longPress: Boolean,
        selector: PhoneStep?,
    ): Boolean {
        if (element.windowId == screen.windowId && (element.clickable || longPress)) {
            when (controller.activate(element, longPress)) {
                PhoneActivation.ACCEPTED -> return true
                PhoneActivation.UNCONFIRMED -> error("Native action sent but unconfirmed. Inspect before acting again.")
                PhoneActivation.UNSUPPORTED -> Unit
            }
            // 只有系统明确未接受才允许退回原手势，且不能在另一个页面补点。
            check(sameControl(selector, element, checkedElement(controller, screen, element.index, selector))) {
                "Target moved before gesture. Observe the screen again."
            }
        }
        val x = (element.left + element.right) / 2f
        val y = (element.top + element.bottom) / 2f
        return withSpace(controller, x, y) {
            if (controller is GestureGate) {
                check(sameControl(selector, element, checkedElement(controller, screen, element.index, selector, x to y)))
            }
            controller.gesture(x, y, x, y, if (longPress) LONG_PRESS_MS else TAP_MS)
        }
    }

    private suspend fun type(
        controller: PhoneController,
        screen: PhoneScreen,
        element: PhoneElement,
        input: String,
        submit: Boolean,
    ): Boolean {
        ensureOperable(controller)
        if (!controller.setText(element.index, input)) return false
        if (submit) {
            ensureOperable(controller)
            check(screen.packageName in controller.visiblePackages()) { "Text set; app changed before enter." }
            check(controller.submitText(element)) { "Text set; enter failed. Inspect the screen before continuing." }
        }
        return true
    }

    /** 执行一个会改变界面的动作，返回执行后的新界面 */
    private suspend fun act(
        controller: PhoneController,
        name: String,
        base: PhoneScreen?,
        block: suspend () -> Boolean,
    ): List<UIMessagePart> {
        val done = hidingOverlays { block() }
        if (!done) {
            return text("$name failed: the system rejected it. Observe the screen and try another way.")
        }
        val result = settle(controller)
        val status = if (result.settled) "$name done." else "$name sent; page not confirmed."
        return text("$status\n" + report(result.screen, base))
    }

    private suspend fun <T> hidingOverlays(block: suspend () -> T): T {
        manager.setActing(true)
        try {
            manager.beforePhoneAction?.invoke()
            // v1092：纯文字下系统对控件直接发命令，不受覆盖层影响。只有实际手势才等让位。
            if (!textOnly) delay(OVERLAY_HIDE_MS)
            return block()
        } finally {
            manager.setActing(false)
        }
    }

    private suspend fun checkLive(controller: PhoneController) {
        currentCoroutineContext().ensureActive()
        check(manager.controller.value === controller && connection === manager.connection) { "Phone service changed. Observe the screen again." }
        check(isFloatingWindowOn()) { "The background floating window is turned off." }
    }

    private suspend fun capture(controller: PhoneController): PhoneScreen {
        checkLive(controller)
        return (if (textOnly) controller.captureTextScreen() else controller.captureScreen()).also { checkLive(controller) }
    }

    private suspend fun settle(
        controller: PhoneController,
        opening: String? = null,
        next: PhoneStep? = null,
        before: PhoneScreen? = lastScreen,
        performed: PhoneStep? = null,
    ) = awaitPhoneScreen(
        before = before,
        performed = performed,
        opening = opening,
        next = next,
        leavingSelf = { opening != null && isSelfInForeground() },
        stayOn = null, // 普通开应用与批量步骤仍允许按预期跳到新页面。
        read = { capture(controller) },
    )

    // 本应用在前台时不操作：模型不能替用户点自己的工具审批，也不该改动应用设置
    private suspend fun ensureNotSelf() {
        check(!isSelfInForeground()) {
            "This app is in the foreground and cannot be operated. Use open_app or press home first."
        }
    }

    // 每次操作前都看一眼屏幕上有谁：被禁的应用可能是从别的应用跳转进来的（比如购物应用拉起支付）。
    // 要看所有可见窗口：分屏或下拉通知栏时最上层是别的应用，被禁应用的界面照样会被读到、点到、截进图里
    private suspend fun ensureOperable(controller: PhoneController) {
        checkLive(controller)
        ensureNotSelf()
        controller.visiblePackages().blocked()?.let { error(blockedMessage(it)) }
    }

    private suspend fun report(screen: PhoneScreen, base: PhoneScreen?, filter: PhoneQuery = PhoneQuery()): String {
        picture = null
        val controller = manager.controller.value
        if (connection !== manager.connection || controller == null || !isFloatingWindowOn() ||
            ownPackageName in screen.packages || isSelfInForeground()
        ) {
            lastScreen = null
            reported = null
            return "Screen unavailable. Check the foreground and observe again."
        }
        (screen.packages.blocked() ?: controller.visiblePackages().blocked())?.let {
            lastScreen = null
            reported = null
            return blockedMessage(it)
        }
        val previous = lastScreen
        lastScreen = screen
        if (textOnly) {
            val delivered = mutableMapOf<Int, PhoneElement>()
            if (previous != null && previous.sameSurface(screen)) {
                for ((index, item) in shown) if (screen.elements.getOrNull(index) == item) delivered[index] = item
            }
            val reply = phoneTextFeedback(base, screen, filter) { delivered[it.index] = it }
            shown = delivered
            reported = screen.takeIf { reply.complete }
            return reply.text
        }
        reported = screen
        return phoneScreenFeedback(base, screen)
    }

    // v1081：单次工具调用，逐步串行。中断给出已执行的数量和当前画面，不自动重放前面的操作。
    private suspend fun batch(controller: PhoneController, steps: List<PhoneStep>, base: PhoneScreen?): List<UIMessagePart> {
        var done = 0
        var seen = picture ?: lastScreen
        val total = steps.size
        suspend fun stopped(reason: String, screen: PhoneScreen? = null) = text(
            "$done/$total done. Stopped: $reason Do not replay completed steps. Inspect before continuing." +
                (screen?.let { "\n" + report(it, null) } ?: ""),
        )
        try {
            var planned = steps.first()
            for (i in steps.indices) {
                val step = planned
                checkLive(controller)
                val packageName: String
                if (step.action == "open_app") {
                    val apps = controller.listApps()
                    val app = apps.singleOrNull { it.packageName == step.target }
                        ?: apps.singleOrNull { it.label.equals(step.target, ignoreCase = true) }
                        ?: return stopped("App not found or ambiguous. Use list_apps.")
                    open(controller, app)
                    packageName = app.packageName
                } else {
                    ensureOperable(controller)
                    val screen = if (i == 0) capture(controller) else checkNotNull(seen)
                    screen.packages.blocked()?.let { lastScreen = null; return stopped(blockedMessage(it)) }
                    if (i == 0 && seen != null && (!seen.sameSurface(screen) || step.matching(seen) != step.matching(screen))) {
                        return stopped("Window or target changed.", screen)
                    }
                    if (screen.truncated) return stopped(if (textOnly) "Partial list; use observe." else "Partial list; use a visible index or screenshot.", screen)
                    seen = screen
                    packageName = screen.packageName ?: return stopped("No active app.")
                    val matches = step.matching(screen)
                    if (matches.size != 1) {
                        return stopped(if (matches.isEmpty()) "Target not found." else "Ambiguous target.", screen)
                    }
                    val accepted = hidingOverlays {
                        val element = checkedElement(controller, screen, null, step)
                        when (step.action) {
                            "tap", "long_press" -> activate(controller, screen, element, step.action == "long_press", step)
                            "type" -> type(controller, screen, element, checkNotNull(step.text), step.submit)
                            "scroll" -> scroll(controller, screen, element, step.direction)
                            else -> error("Invalid step")
                        }
                    }
                    if (!accepted) return stopped("System rejected step ${i + 1}.", capture(controller))
                }
                done++
                val next = steps.getOrNull(i + 1)?.let { upcoming ->
                    val pad = seen?.let { KeypadPair.from(it, step, upcoming) }
                    if (pad == null) upcoming else upcoming.copy(keypad = pad)
                }
                val result = settle(controller, packageName.takeIf { step.action == "open_app" }, next, seen, step)
                val screen = result.screen
                seen = screen
                screen.packages.blocked()?.let { lastScreen = null; return stopped(blockedMessage(it)) }
                if (screen.packageName != packageName) return stopped("Unexpected app.", screen)
                if (!result.settled) return stopped("Page or next target not ready.", screen)
                if (next == null) return text("$done/$total done.\n" + report(screen, base))
                planned = next
            }
            error("Missing batch step")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            // 失败只重读一次现场，绝不补点。用户取消、服务断开、禁用窗口或回到本应用时不能越过边界。
            val current = try {
                ensureOperable(controller)
                capture(controller)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                lastScreen = null
                null
            }
            return stopped(error.message ?: "Operation interrupted.", current)
        }
    }

    private fun Set<String>.blocked(): String? = firstOrNull { it in PHONE_USE_BLOCKED_APPS }

    private fun blockedMessage(packageName: String) =
        "$packageName is now on screen and is blocked for safety: you cannot read or operate anything " +
            "while it is visible. Press back or home, and tell the user to finish this step themselves."

    private fun targetPoint(screen: PhoneScreen, params: JsonObject): Pair<Float, Float> {
        params.int("element")?.let { index ->
            val element = screen.element(index)
            return (element.left + element.right) / 2f to (element.top + element.bottom) / 2f
        }
        val x = params.number("x") ?: error("element or x,y is required")
        val y = params.number("y") ?: error("element or x,y is required")
        return screen.gridToX(x) to screen.gridToY(y)
    }

    private fun resolveApp(controller: PhoneController, query: String) = controller.listApps().let { apps ->
        apps.find { it.packageName == query }
            ?: apps.find { it.label.equals(query, ignoreCase = true) }
            ?: apps.find { it.label.contains(query, ignoreCase = true) }
            ?: error("App not found: $query. Use list_apps to see installed apps.")
    }
}

private fun text(text: String) = listOf(UIMessagePart.Text(text))

private fun PhoneScreen.element(index: Int): PhoneElement =
    elements.getOrNull(index) ?: error("Element $index is not in the latest element list. Observe the screen again.")

private fun PhoneScreen.gridToX(value: Double) = (value.coerceIn(0.0, GRID.toDouble()) / GRID * width).toFloat()

private fun PhoneScreen.gridToY(value: Double) = (value.coerceIn(0.0, GRID.toDouble()) / GRID * height).toFloat()

internal fun PhoneScreen.appName() = when {
    packageName == null -> "unknown app"
    appLabel != null -> "$appLabel ($packageName)"
    else -> packageName
}

internal fun describe(screen: PhoneScreen): String = buildString {
    appendLine("App: ${screen.appName()}")
    if (screen.keyboardVisible) appendLine("Keyboard: visible")
    if (screen.elements.isEmpty()) {
        append("No elements found. The screen may still be loading (wait), or needs a screenshot.")
        return@buildString
    }
    appendLine("Elements as [index] type \"label\" (or #resource-id when unlabeled) flags @(x,y):")
    screen.elements.forEach { element -> appendElement(screen, element) }
    if (screen.truncated) append("More elements were omitted; scroll or take a screenshot to see the rest.")
}.trimEnd()

internal fun StringBuilder.appendElement(screen: PhoneScreen, element: PhoneElement) {
    append("[${element.index}] ${element.className}")
    if (element.label.isNotEmpty()) {
        append(" \"${element.label}\"")
    } else {
        // 没有文字的图标按钮只剩资源 ID 能说明用途；有文字时不带，省些篇幅
        element.resourceId?.let { append(" #$it") }
    }
    if (element.clickable) append(" clickable")
    if (element.editable) append(" editable")
    if (element.scrollable) append(" scrollable")
    element.checked?.let { append(if (it) " checked" else " unchecked") }
    if (element.focused) append(" focused")
    val x = (element.left + element.right) / 2 * GRID / screen.width.coerceAtLeast(1)
    val y = (element.top + element.bottom) / 2 * GRID / screen.height.coerceAtLeast(1)
    appendLine(" @($x,$y)")
}

// 模型有时把数字写成字符串，按内容解析
private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.number(key: String) = string(key)?.toDoubleOrNull()

private fun JsonObject.int(key: String) = number(key)?.toInt()

private fun JsonObject.boolean(key: String) = string(key)?.toBooleanStrictOrNull()
