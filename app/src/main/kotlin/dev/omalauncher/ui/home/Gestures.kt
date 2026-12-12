package dev.omalauncher.ui.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.content.Context
import android.os.Build
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import dev.omalauncher.ui.settings.SettingsPage
import kotlin.math.abs
import kotlin.math.hypot
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.core.content.edit
import dev.omalauncher.storage.LauncherData
import dev.omalauncher.system.ScreenLock
import dev.omalauncher.ui.RestrictedSettings
import dev.omalauncher.R
import dev.omalauncher.Runtime
import dev.omalauncher.linux.KernelSu
import dev.omalauncher.theme.Style
import dev.omalauncher.theme.StyleStore
import kotlin.concurrent.thread
import dev.omalauncher.widgets.WidgetEngine
import dev.omalauncher.widgets.WidgetSpec
import dev.omalauncher.widgets.editWidgetCommand
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Velocity
import dev.omalauncher.ui.BelowAnchorEnd
import dev.omalauncher.ui.BracketAction
import dev.omalauncher.ui.ChoicePopup
import dev.omalauncher.ui.Glyph
import dev.omalauncher.ui.LauncherStyle
import dev.omalauncher.ui.Mono
import dev.omalauncher.ui.OverlayPanel
import dev.omalauncher.ui.Palette
import dev.omalauncher.ui.ReadingWidth
import dev.omalauncher.ui.Symbol
import dev.omalauncher.ui.TextSize
import dev.omalauncher.ui.card

/** Kept in style.toml, so agents can set them too. */
class Gestures(
    internal val context: Context,
    private val style: StyleStore,
) {
    var swipeUp: String
        get() = LauncherStyle.style[Style.SWIPE_UP]
        set(choice) = style.update { it.with(Style.SWIPE_UP, choice) }

    var swipeDown: String
        get() = LauncherStyle.style[Style.SWIPE_DOWN]
        set(choice) = style.update { it.with(Style.SWIPE_DOWN, choice) }

    var doubleTap: String
        get() = LauncherStyle.style[Style.DOUBLE_TAP]
        set(choice) = style.update { it.with(Style.DOUBLE_TAP, choice) }

    var twoFingerUp: String
        get() = LauncherStyle.style[Style.TWO_FINGER_UP]
        set(choice) = style.update { it.with(Style.TWO_FINGER_UP, choice) }

    var twoFingerDown: String
        get() = LauncherStyle.style[Style.TWO_FINGER_DOWN]
        set(choice) = style.update { it.with(Style.TWO_FINGER_DOWN, choice) }

    var pinchIn: String
        get() = LauncherStyle.style[Style.PINCH_IN]
        set(choice) = style.update { it.with(Style.PINCH_IN, choice) }

    var pinchOut: String
        get() = LauncherStyle.style[Style.PINCH_OUT]
        set(choice) = style.update { it.with(Style.PINCH_OUT, choice) }

    val canLock: Boolean get() = ScreenLock.declared(context)

    fun forget(panel: String) {
        if (swipeUp == panel) swipeUp = Style.SWIPE_UP.default
        if (swipeDown == panel) swipeDown = Style.SWIPE_DOWN.default
        if (doubleTap == panel) doubleTap = Style.DOUBLE_TAP.default
        if (twoFingerUp == panel) twoFingerUp = Style.TWO_FINGER_UP.default
        if (twoFingerDown == panel) twoFingerDown = Style.TWO_FINGER_DOWN.default
        if (pinchIn == panel) pinchIn = Style.PINCH_IN.default
        if (pinchOut == panel) pinchOut = Style.PINCH_OUT.default
    }

    init {
        // Launchers before style.toml kept swipe up in preferences; moved over once, and left there for a downgrade.
        val prefs = LauncherData.prefs(context)
        if (!prefs.getBoolean(MOVED, false)) {
            if (prefs.getString(OLD_SWIPE_UP, null) == NONE) swipeUp = NONE
            prefs.edit { putBoolean(MOVED, true) }
        }
    }

    companion object {
        const val NONE = "none"
        const val LOCK = "lock"
        const val QUICK_SETTINGS = "quick-settings"
        const val NOTIFICATIONS = "notifications"
        const val SEARCH = "search"
        const val SLEEP = "sleep"
        const val SCREENSHOT = "screenshot"
        const val POWER_MENU = "power-menu"
        const val PAGES = "pages"
        const val SETTINGS = "settings"
        private const val OLD_SWIPE_UP = "gesture_swipe_up"
        private const val MOVED = "gestures_in_style"

        fun isSystemShade(choice: String): Boolean =
            choice == LOCK || choice == QUICK_SETTINGS || choice == NOTIFICATIONS || choice == SEARCH || choice == SLEEP || choice == SCREENSHOT || choice == POWER_MENU || choice == PAGES || choice == SETTINGS
    }
}

internal fun Runtime.panelOf(choice: String) = choice.takeIf { it != Gestures.NONE && !Gestures.isSystemShade(it) }?.takeIf { widgets.panelInstance(it) != null }

internal fun Runtime.expandShade(
    choice: String,
    onSearch: () -> Unit = {},
    onPage: (SettingsPage) -> Unit = {},
    onLockOff: () -> Unit = {},
): Boolean {
    if (!Gestures.isSystemShade(choice)) return false
    when (choice) {
        Gestures.LOCK -> {
            if (gestures.canLock && !ScreenLock.lock()) onLockOff()
            return true
        }
        Gestures.SEARCH -> {
            onSearch()
            return true
        }
        Gestures.PAGES -> {
            onPage(SettingsPage.Pages)
            return true
        }
        Gestures.SETTINGS -> {
            onPage(SettingsPage.Settings)
            return true
        }
    }
    val ctx = gestures.context
    thread(name = "ksu-gesture", isDaemon = true) {
        when (choice) {
            Gestures.SLEEP -> KernelSu.sleepScreen()
            Gestures.SCREENSHOT -> KernelSu.takeScreenshot()
            Gestures.POWER_MENU -> KernelSu.openPowerMenu()
            Gestures.QUICK_SETTINGS, Gestures.NOTIFICATIONS -> {
                val quick = choice == Gestures.QUICK_SETTINGS
                if (!KernelSu.expandStatusBar(quick)) {
                    runCatching {
                        val service = ctx.getSystemService("statusbar") ?: return@runCatching
                        val cls = Class.forName("android.app.StatusBarManager")
                        val method = if (quick) "expandSettingsPanel" else "expandNotificationsPanel"
                        cls.getMethod(method).invoke(service)
                    }
                }
            }
        }
    }
    return true
}

internal fun Runtime.gestureLabel(choice: String) =
    when {
        choice == Gestures.NONE -> gestures.context.getString(R.string.gestures_nothing)
        choice == Gestures.LOCK && gestures.canLock -> gestures.context.getString(R.string.gestures_lock)
        choice == Gestures.QUICK_SETTINGS -> gestures.context.getString(R.string.gestures_quick_settings)
        choice == Gestures.NOTIFICATIONS -> gestures.context.getString(R.string.gestures_notifications)
        choice == Gestures.SEARCH -> gestures.context.getString(R.string.gestures_search)
        choice == Gestures.SLEEP -> gestures.context.getString(R.string.gestures_sleep)
        choice == Gestures.SCREENSHOT -> gestures.context.getString(R.string.gestures_screenshot)
        choice == Gestures.POWER_MENU -> gestures.context.getString(R.string.gestures_power_menu)
        choice == Gestures.PAGES -> gestures.context.getString(R.string.gestures_pages)
        choice == Gestures.SETTINGS -> gestures.context.getString(R.string.gestures_settings)
        else -> widgets.panels().firstOrNull { it.file.name == choice }?.let(::panelName) ?: choice.removeSuffix(".owl")
    }

internal fun Runtime.panelName(spec: WidgetSpec) =
    if (spec.file.name == WidgetEngine.DRAWER && spec.name == widgets.specs.firstOrNull { it.file.name == WidgetEngine.STOCK_DRAWER }?.name) {
        gestures.context.getString(R.string.gestures_app_drawer)
    } else {
        spec.name
    }

internal fun Runtime.doubleTapAction(
    state: LauncherState,
    onLockOff: () -> Unit,
): (() -> Unit)? {
    val choice = gestures.doubleTap
    return when {
        choice == Gestures.NONE -> null
        choice == Gestures.LOCK -> if (gestures.canLock) ({ if (!ScreenLock.lock()) onLockOff() }) else null
        Gestures.isSystemShade(choice) -> ({ expandShade(choice, onSearch = { state.promptRequest = PromptRequest.Type }, onPage = state::show, onLockOff = onLockOff) })
        else -> ({ panelOf(choice)?.let(state::openPull) })
    }
}

internal fun Runtime.gestureProblems(): List<Pair<String, List<String>>> {
    val context = gestures.context
    val drawer =
        widgets.drawerPanel()?.let { if (it == WidgetEngine.STOCK_DRAWER) context.getString(R.string.gestures_stock_drawer) else gestureLabel(it) }
            ?: context.getString(R.string.gestures_nothing)
    val drawerShows = context.getString(R.string.gestures_drawer_shows, drawer)
    val meanwhile =
        linkedMapOf(gestures.swipeUp to drawerShows, WidgetEngine.DRAWER to drawerShows) +
            (gestures.swipeDown to context.getString(R.string.gestures_swipe_down_nothing)) +
            (gestures.doubleTap to context.getString(R.string.gestures_double_tap_nothing))
    val panels =
        meanwhile.mapNotNull { (choice, what) ->
            val spec = widgets.panels().firstOrNull { it.file.name == choice && it.error != null } ?: return@mapNotNull null
            spec.file.name to listOf(context.getString(R.string.gestures_until_fixed, what, spec.error!!.lineSequence().first()))
        }
    val keys = widgets.specs.firstOrNull { it.file.name == WidgetEngine.KEYBAR && it.error != null }?.let { it.file.name to listOf(context.getString(R.string.gestures_keybar_until_fixed, it.error!!.lineSequence().first())) }
    val strip =
        widgets.specs.firstOrNull { it.file.name == WidgetEngine.STRIP && it.error != null && LauncherStyle.recentApps }
            ?.let { it.file.name to listOf(context.getString(R.string.gestures_strip_until_fixed, it.error!!.lineSequence().first())) }
    return panels + listOfNotNull(keys, strip)
}

@Composable
internal fun Modifier.drawerSwipe(
    state: LauncherState,
    enabled: Boolean = true,
): Modifier {
    val screenHeight = with(LocalDensity.current) { LocalConfiguration.current.screenHeightDp.dp.toPx() }
    return draggable(
        orientation = Orientation.Vertical,
        enabled = enabled,
        state = rememberDraggableState { dy -> state.dragBy(-dy / screenHeight) },
        onDragStopped = { velocity -> state.settle(velocity) },
    )
}

private enum class HomeDrag { Undecided, Drawer, Pull, Shade, Ignored }

private class DragTrack {
    var kind = HomeDrag.Undecided
    var distance = 0f
    var triggered = false
}

@Composable
internal fun Modifier.homeSwipe(
    runtime: Runtime,
    state: LauncherState,
    enabled: Boolean = true,
): Modifier {
    val gestures = runtime.gestures
    val drawerShown by remember(state) { derivedStateOf { state.drawer.value > 0f } }
    // Box is inline in Compose: reading whether the drawer shows here would recompose all of home each time it opens or closes.
    val drags = gestures.swipeUp != Gestures.NONE || gestures.swipeDown != Gestures.NONE || drawerShown
    val density = LocalDensity.current
    val screenHeight = with(density) { LocalConfiguration.current.screenHeightDp.dp.toPx() }
    val shadeThreshold = with(density) { 48.dp.toPx() }
    val drag = remember { DragTrack() }
    // Compose drops a drag under way when its handler is replaced.
    return draggable(
        orientation = Orientation.Vertical,
        enabled = enabled && drags,
        state =
            rememberDraggableState { dy ->
                if (drag.kind == HomeDrag.Undecided && dy != 0f) {
                    drag.kind =
                        when {
                            state.drawer.value > 0f -> HomeDrag.Drawer
                            dy < 0f && gestures.swipeUp != Gestures.NONE -> HomeDrag.Drawer
                            dy > 0f && Gestures.isSystemShade(gestures.swipeDown) -> HomeDrag.Shade
                            dy > 0f -> runtime.panelOf(gestures.swipeDown)?.let { name -> state.pulled = name; HomeDrag.Pull } ?: HomeDrag.Ignored
                            else -> HomeDrag.Ignored
                        }
                }
                when (drag.kind) {
                    HomeDrag.Drawer -> state.dragBy(-dy / screenHeight)
                    HomeDrag.Pull -> state.pullBy(dy / screenHeight)
                    HomeDrag.Shade -> {
                        drag.distance += dy
                        if (!drag.triggered && drag.distance >= shadeThreshold) {
                            drag.triggered = true
                            runtime.expandShade(gestures.swipeDown, onSearch = { state.promptRequest = PromptRequest.Type }, onPage = state::show, onLockOff = { state.show(SettingsPage.Gestures) })
                        }
                    }
                    else -> {}
                }
            },
        onDragStarted = {
            drag.kind = HomeDrag.Undecided
            drag.distance = 0f
            drag.triggered = false
            state.startPull()
        },
        onDragStopped = { velocity ->
            when (drag.kind) {
                HomeDrag.Drawer -> state.settle(velocity)
                HomeDrag.Pull -> state.settlePull(velocity)
                HomeDrag.Shade -> if (!drag.triggered && velocity > 400f) runtime.expandShade(gestures.swipeDown, onSearch = { state.promptRequest = PromptRequest.Type }, onPage = state::show, onLockOff = { state.show(SettingsPage.Gestures) })
                else -> {}
            }
            drag.kind = HomeDrag.Undecided
            drag.distance = 0f
            drag.triggered = false
        },
    )
}

internal enum class TwoFingerMove { Up, Down, PinchIn, PinchOut, Sideways }

internal fun twoFingerMove(
    ax0: Float,
    ay0: Float,
    bx0: Float,
    by0: Float,
    ax: Float,
    ay: Float,
    bx: Float,
    by: Float,
    distance: Float,
): TwoFingerMove? {
    val dx = ((ax - ax0) + (bx - bx0)) / 2f
    val dy = ((ay - ay0) + (by - by0)) / 2f
    val pinch = hypot(bx - ax, by - ay) - hypot(bx0 - ax0, by0 - ay0)
    val moved = hypot(dx, dy)
    if (abs(pinch) < distance && moved < distance) return null
    return when {
        abs(pinch) >= moved -> if (pinch < 0f) TwoFingerMove.PinchIn else TwoFingerMove.PinchOut
        abs(dy) >= abs(dx) -> if (dy < 0f) TwoFingerMove.Up else TwoFingerMove.Down
        else -> TwoFingerMove.Sideways
    }
}

private fun runGestureChoice(
    runtime: Runtime,
    state: LauncherState,
    choice: String,
) {
    if (choice == Gestures.NONE) return
    if (runtime.expandShade(choice, onSearch = { state.promptRequest = PromptRequest.Type }, onPage = state::show, onLockOff = { state.show(SettingsPage.Gestures) })) return
    runtime.panelOf(choice)?.let { panel -> state.openPull(panel) }
}

private const val TWO_FINGER_TOGETHER_MS = 250L

@Composable
internal fun Modifier.homeMultiTouch(
    runtime: Runtime,
    state: LauncherState,
    enabled: Boolean = true,
): Modifier {
    val g = runtime.gestures
    val active =
        enabled && (
            g.twoFingerUp != Gestures.NONE ||
                g.twoFingerDown != Gestures.NONE ||
                g.pinchIn != Gestures.NONE ||
                g.pinchOut != Gestures.NONE
        )
    if (!active) return this
    val distance = with(LocalDensity.current) { 48.dp.toPx() }
    return pointerInput(runtime, state, distance) {
        awaitEachGesture {
            val first = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var second = first
            while (second === first) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val a = event.changes.firstOrNull { it.id == first.id }
                if (a == null || !a.pressed || a.uptimeMillis - first.uptimeMillis > TWO_FINGER_TOGETHER_MS || (a.position - first.position).getDistance() > viewConfiguration.touchSlop) return@awaitEachGesture
                val b = event.changes.firstOrNull { it.id != first.id && it.pressed && !it.previousPressed } ?: continue
                if (b.uptimeMillis - first.uptimeMillis > TWO_FINGER_TOGETHER_MS) return@awaitEachGesture
                event.changes.forEach { it.consume() }
                second = b
            }
            val a0 = first.position
            val b0 = second.position
            var decided = false
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
                if (event.changes.none { it.pressed }) break
                if (decided) continue
                val a = event.changes.firstOrNull { it.id == first.id }?.takeIf { it.pressed }?.position
                val b = event.changes.firstOrNull { it.id == second.id }?.takeIf { it.pressed }?.position
                if (a == null || b == null) {
                    decided = true
                    continue
                }
                val move = twoFingerMove(a0.x, a0.y, b0.x, b0.y, a.x, a.y, b.x, b.y, distance) ?: continue
                decided = true
                val choice =
                    when (move) {
                        TwoFingerMove.Up -> g.twoFingerUp
                        TwoFingerMove.Down -> g.twoFingerDown
                        TwoFingerMove.PinchIn -> g.pinchIn
                        TwoFingerMove.PinchOut -> g.pinchOut
                        TwoFingerMove.Sideways -> Gestures.NONE
                    }
                runGestureChoice(runtime, state, choice)
            }
        }
    }
}

@Composable
internal fun Modifier.pullSwipe(state: LauncherState): Modifier {
    val screenHeight = with(LocalDensity.current) { LocalConfiguration.current.screenHeightDp.dp.toPx() }
    val pushToClose =
        remember(state, screenHeight) {
            object : NestedScrollConnection {
                override fun onPreScroll(
                    available: Offset,
                    source: NestedScrollSource,
                ): Offset {
                    if (source != NestedScrollSource.UserInput || available.y <= 0f || state.pull.value >= 1f) return Offset.Zero
                    state.pullBy(available.y / screenHeight)
                    return Offset(0f, available.y)
                }

                override fun onPostScroll(
                    consumed: Offset,
                    available: Offset,
                    source: NestedScrollSource,
                ): Offset {
                    if (source != NestedScrollSource.UserInput || available.y >= 0f) return Offset.Zero
                    if (state.pull.value >= 1f) state.startPull()
                    state.pullBy(available.y / screenHeight)
                    return Offset(0f, available.y)
                }

                override suspend fun onPreFling(available: Velocity): Velocity {
                    if (state.pull.value >= 1f) return Velocity.Zero
                    state.settlePull(available.y)
                    return available
                }
            }
        }
    return nestedScroll(pushToClose).draggable(
        orientation = Orientation.Vertical,
        state = rememberDraggableState { dy -> state.pullBy(dy / screenHeight) },
        onDragStarted = { state.startPull() },
        onDragStopped = { velocity -> state.settlePull(velocity) },
    )
}

@Composable
fun GesturesScreen(
    runtime: Runtime,
    onDismiss: () -> Unit,
    onAgent: (title: String, command: (bin: String) -> String) -> Unit,
    onStore: () -> Unit,
    onShare: (WidgetSpec) -> Unit,
) {
    val gestures = runtime.gestures
    val panels = runtime.widgets.panels().map { it.file.name to runtime.panelName(it).let { name -> if (it.program == null) stringResource(R.string.gestures_has_errors, name) else name } }
    val nothing = Gestures.NONE to stringResource(R.string.gestures_nothing)
    val lock = if (gestures.canLock) listOf(Gestures.LOCK to stringResource(R.string.gestures_lock)) else emptyList()
    val systemShades =
        listOf(
            Gestures.QUICK_SETTINGS to stringResource(R.string.gestures_quick_settings),
            Gestures.NOTIFICATIONS to stringResource(R.string.gestures_notifications),
            Gestures.SEARCH to stringResource(R.string.gestures_search),
            Gestures.SLEEP to stringResource(R.string.gestures_sleep),
            Gestures.SCREENSHOT to stringResource(R.string.gestures_screenshot),
            Gestures.POWER_MENU to stringResource(R.string.gestures_power_menu),
            Gestures.PAGES to stringResource(R.string.gestures_pages),
            Gestures.SETTINGS to stringResource(R.string.gestures_settings),
        )
    val allActions = listOf(nothing) + lock + systemShades + panels
    val usesLock = listOf(gestures.doubleTap, gestures.swipeDown, gestures.twoFingerUp, gestures.twoFingerDown, gestures.pinchIn, gestures.pinchOut).any { it == Gestures.LOCK }
    OverlayPanel(stringResource(R.string.gestures_title), onDismiss, contentWidth = ReadingWidth) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            GestureRow(stringResource(R.string.gestures_swipe_up), panels + listOf(nothing), gestures.swipeUp) { gestures.swipeUp = it }
            EditPanel(runtime, gestures.swipeUp, onAgent, onShare)
            Spacer(Modifier.height(8.dp))
            GestureRow(stringResource(R.string.gestures_swipe_down), allActions, gestures.swipeDown) { gestures.swipeDown = it }
            EditPanel(runtime, gestures.swipeDown, onAgent, onShare)
            Spacer(Modifier.height(8.dp))
            GestureRow(stringResource(R.string.gestures_double_tap), allActions, gestures.doubleTap) { gestures.doubleTap = it }
            EditPanel(runtime, gestures.doubleTap, onAgent, onShare)
            Spacer(Modifier.height(8.dp))
            GestureRow(stringResource(R.string.gestures_two_finger_up), allActions, gestures.twoFingerUp) { gestures.twoFingerUp = it }
            Spacer(Modifier.height(8.dp))
            GestureRow(stringResource(R.string.gestures_two_finger_down), allActions, gestures.twoFingerDown) { gestures.twoFingerDown = it }
            Spacer(Modifier.height(8.dp))
            GestureRow(stringResource(R.string.gestures_pinch_in), allActions, gestures.pinchIn) { gestures.pinchIn = it }
            Spacer(Modifier.height(8.dp))
            GestureRow(stringResource(R.string.gestures_pinch_out), allActions, gestures.pinchOut) { gestures.pinchOut = it }
            if (usesLock && gestures.canLock) ScreenLockRow(gestures.context)
            Spacer(Modifier.height(8.dp))
            BracketAction(stringResource(R.string.gestures_store), Palette.accent, Modifier.padding(start = 6.dp), onStore)
            BasicText(
                stringResource(R.string.gestures_hint),
                Modifier.padding(top = 12.dp, start = 14.dp, end = 14.dp),
                style = Mono.copy(color = Palette.muted, fontSize = TextSize.Small),
            )
        }
    }
}

@Composable
private fun ScreenLockRow(context: Context) {
    val on = ScreenLock.on
    val restricted = !on && RestrictedSettings.blocksAccessibility(Build.VERSION.SDK_INT, RestrictedSettings.source(context))
    Column(Modifier.padding(start = 6.dp, top = 2.dp).fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { runCatching { context.startActivity(ScreenLock.settings()) } }
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                "[ ${stringResource(if (on) R.string.gestures_lock_settings else R.string.gestures_lock_allow)} ]",
                Modifier.padding(end = 8.dp),
                style = Mono.copy(color = if (on) Palette.muted else Palette.accent),
            )
            BasicText(
                stringResource(if (on) R.string.gestures_lock_on else R.string.gestures_lock_off),
                style = Mono.copy(color = if (on) Palette.green else Palette.muted, fontSize = TextSize.Small),
            )
        }
        if (!on) {
            val notes = listOf(R.string.gestures_lock_why) + if (restricted) listOf(R.string.gestures_lock_restricted) else emptyList()
            for (note in notes) {
                BasicText(
                    stringResource(note),
                    Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    style = Mono.copy(color = Palette.muted, fontSize = TextSize.Small),
                )
            }
        }
    }
}

@Composable
private fun EditPanel(
    runtime: Runtime,
    choice: String,
    onAgent: (title: String, command: (bin: String) -> String) -> Unit,
    onShare: (WidgetSpec) -> Unit,
) {
    val spec = runtime.widgets.panels().firstOrNull { it.file.name == choice } ?: return
    Row(
        Modifier.padding(start = 6.dp, top = 2.dp).fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PanelAction(stringResource(R.string.gestures_edit)) { onAgent("Edit ${spec.name}") { editWidgetCommand(it, spec) } }
        PanelAction(stringResource(R.string.gestures_share)) { onShare(spec) }
        BasicText(spec.file.name, Modifier.padding(start = 8.dp), style = Mono.copy(color = Palette.muted, fontSize = TextSize.Small))
    }
}

@Composable
private fun PanelAction(
    label: String,
    onClick: () -> Unit,
) {
    BasicText(
        "[ $label ]",
        Modifier.clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 6.dp),
        style = Mono.copy(color = Palette.accent),
    )
}

@Composable
private fun GestureRow(
    label: String,
    choices: List<Pair<String, String>>,
    current: String,
    onPick: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val picked = choices.firstOrNull { it.first == current } ?: (current to stringResource(R.string.gestures_missing, current))
    Row(
        Modifier.card(onClick = { open = !open }),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(label, Modifier.weight(1f), style = Mono.copy(fontSize = TextSize.Item))
        Box {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(picked.second, style = Mono.copy(color = Palette.accent, fontSize = TextSize.Item))
                Symbol(if (open) Glyph.ChevronUp else Glyph.ChevronDown, Palette.muted, Modifier.padding(start = 4.dp))
            }
            if (open) {
                ChoicePopup(choices, picked, BelowAnchorEnd, onDismiss = { open = false }, onPick = { onPick(it.first) }, label = { it.second })
            }
        }
    }
}

