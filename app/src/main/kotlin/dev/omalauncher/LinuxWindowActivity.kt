package dev.omalauncher

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.KeyboardShortcutInfo
import android.view.Menu
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.createBitmap
import dev.omalauncher.ui.ExtraKeys
import dev.omalauncher.ui.HardwareShortcutGuard
import dev.omalauncher.ui.ImagePicker
import dev.omalauncher.ui.KeyboardSink
import dev.omalauncher.linux.DesktopManager
import dev.omalauncher.theme.Style
import dev.omalauncher.ui.LauncherStyle
import dev.omalauncher.ui.LeftToRight
import dev.omalauncher.ui.WidgetAsks
import dev.omalauncher.ui.Mono
import dev.omalauncher.ui.Palette
import dev.omalauncher.ui.dispatchWindowScroll
import dev.omalauncher.ui.linuxWindowInput
import dev.omalauncher.ui.terminal.AsciiArt
import dev.omalauncher.ui.terminal.LaunchSplash
import dev.omalauncher.ui.terminal.NativeTerminalView
import dev.omalauncher.ui.terminal.ScreenText
import dev.omalauncher.ui.terminal.TerminalColors
import dev.omalauncher.ui.terminal.TerminalWindows
import dev.omalauncher.wayland.WindowRenderer
import dev.omalauncher.wayland.XdgToplevel
import kotlinx.coroutines.flow.first

class LinuxWindowActivity : InstantActivity() {
    private var window: XdgToplevel? = null
    private val imagePicker = ImagePicker(this) { runtime }
    private val asks = WidgetAsks(this)

    private var terminal: TerminalWindows.Window? = null
    private var terminalView: NativeTerminalView? = null
    private var windowSurfaceView: View? = null
    private var keyboardSink: KeyboardSink? = null
    private val shortcuts =
        HardwareShortcutGuard(
            sink = { keyboardSink },
            onImagePicker = { runtime.keyboard.pickImages() },
            onAltSpace = { event ->
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    runtime.openSpotlight(currentDisplayId())
                }
                true
            },
        )
    private val preImeHandler: (KeyEvent) -> Boolean = shortcuts::handle

    private var facesLoaded = false
    private val closeWhenEnded = { closeInstantly() }

    override fun create(savedInstanceState: Bundle?) {
        if (intent.data?.host == TerminalWindows.HOST) return createTerminal()
        val window = runtime.wm.windowByHandle(intent.data?.lastPathSegment)
        if (window == null) {
            finishAndRemoveTask()
            return
        }
        this.window = window
        setInstantContent {
            LeftToRight {
                AppWindow(
                    runtime,
                    window,
                    onSurfaceView = { windowSurfaceView = it },
                    onSink = {
                        keyboardSink = it
                        it?.onPreImeKey = preImeHandler
                    },
                )
            }
            BackHandler { backInstantly() }
            LaunchedEffect(window) {
                snapshotFlow { window in runtime.wm.appWindows }.first { !it }
                closeInstantly()
            }
            val label = runtime.displayName(window.appId, window.title)
            val appIcon = runtime.iconNamed(runtime.agentOf(window.appId, label)?.name ?: label)
            LaunchedEffect(label, appIcon, Palette.accent) { describeTask(label, appIcon?.asAndroidBitmap()) }
        }
    }

    private fun createTerminal() {
        val terminal = runtime.terminalWindows[intent.data?.lastPathSegment]
        if (terminal == null) {
            finishAndRemoveTask()
            return
        }
        this.terminal = terminal
        terminal.onEnd = closeWhenEnded
        val font = runtime.terminalFont
        setInstantContent {
            LeftToRight { TerminalWindow(terminal) }
            BackHandler { backInstantly() }
            val theme = runtime.themes.current
            val terminalText = LauncherStyle.style[Style.TERMINAL_TEXT]
            val desktopScale = LauncherStyle.style[Style.DESKTOP_SCALE]
            LaunchedEffect(theme) { terminalView?.colors = TerminalColors.from(theme?.colors.orEmpty()) }
            LaunchedEffect(font.size, terminalText, desktopScale) {
                terminalView?.let {
                    val (emPx, padPx) = resolveTerminalSizing()
                    it.emPx = emPx
                    it.padPx = padPx
                }
            }
            LaunchedEffect(font.family) {
                val faces = runtime.terminalWindows.faces(font.family)
                terminalView?.let {
                    it.faces = faces
                    facesLoaded = true
                    startTerminal(it)
                }
            }
            val appIcon = runtime.iconNamed(terminal.agent?.name ?: terminal.name)
            LaunchedEffect(appIcon, Palette.accent) { describeTask(terminal.name, appIcon?.asAndroidBitmap()) }
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun TerminalWindow(terminal: TerminalWindows.Window) {
        var sink by remember { mutableStateOf<KeyboardSink?>(null) }
        val splash =
            remember {
                if (terminal.command == null || terminal.session != null) return@remember null
                val picked = LauncherStyle.style[Style.TERMINAL_SPLASH]
                AsciiArt.ALL.filter { it.name in picked }.randomOrNull()
            }
        var landing by remember { mutableStateOf<ScreenText?>(null) }
        val density = LocalDensity.current
        val keyboard = (WindowInsets.imeAnimationTarget.getBottom(density) - WindowInsets.navigationBars.getBottom(density)).coerceAtLeast(0)
        Box(Modifier.fillMaxSize().background(Palette.background).systemBarsPadding()) {
            AndroidView(
                factory = {
                    KeyboardSink(it, runtime.keyboard).also { v ->
                        v.onPreImeKey = preImeHandler
                        sink = v
                        keyboardSink = v
                    }
                },
                modifier = Modifier.size(1.dp),
            )
            Column(Modifier.fillMaxSize().padding(bottom = with(density) { keyboard.toDp() })) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    AndroidView(
                        factory = { context ->
                            NativeTerminalView(context).also { v ->
                                terminalView = v
                                val (emPx, padPx) = resolveTerminalSizing()
                                v.emPx = emPx
                                v.padPx = padPx
                                v.colors = TerminalColors.from(runtime.themes.current?.colors.orEmpty())
                                v.onTap = { sink?.takeUnless { it.showing }?.show() }
                                v.onFirstContent = { landing = it }
                                v.onGrid = { _, _, _, _ -> startTerminal(v) }
                                terminal.session?.let { v.session = it }
                                if (hasWindowFocus()) takeKeyboard()
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (splash != null) LaunchSplash(terminal.name, landing, splash, Modifier.background(Palette.background))
                    if (LauncherStyle.style[Style.KEYBOARD_BUTTON]) KeyboardButton(Modifier.align(Alignment.BottomEnd)) { sink?.toggle() }
                }
                if (keyboard > 0) ExtraKeys(runtime, Modifier.background(Palette.background))
            }
        }
    }

    /** Claude Code doesn't draw its first frame again whole after a resize. */
    private fun startTerminal(v: NativeTerminalView) {
        val terminal = terminal ?: return
        if (terminal.session != null || !facesLoaded || v.columns == 0) return
        v.session =
            runCatching { runtime.terminalWindows.start(terminal, v.columns, v.rows, v.cellWidth, v.cellHeight) }.getOrElse {
                Log.w(TAG, "can't start the terminal", it)
                runtime.terminalWindows.close(terminal)
                closeInstantly()
                return
            }
    }

    private fun takeKeyboard() {
        val v = terminalView ?: return
        runtime.keyboard.target = v
        v.keyboardFocus = true
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        val v = terminalView ?: return
        if (hasFocus) {
            takeKeyboard()
        } else {
            if (runtime.keyboard.target === v) runtime.keyboard.target = null
            v.keyboardFocus = false
        }
    }

    private fun currentDisplayId(): Int =
        (if (Build.VERSION.SDK_INT >= 30) display else getWindow().decorView.display)?.displayId ?: Display.DEFAULT_DISPLAY

    private fun resolveTerminalSizing(): Pair<Float, Int> {
        val displayId = currentDisplayId()
        if (displayId != Display.DEFAULT_DISPLAY) {
            val ext = runtime.desktop.externalDisplays.firstOrNull { it.id == displayId }
            val dm = resources.displayMetrics
            val w = ext?.width ?: dm.widthPixels
            val h = ext?.height ?: dm.heightPixels
            val eff = runtime.desktop.effectiveScaleFor(w, h)
            val textDp = runtime.style.style[Style.TERMINAL_TEXT]
            return DesktopManager.externalTerminalEmPx(textDp, eff) to DesktopManager.externalTerminalPadPx(eff)
        }
        val font = runtime.terminalFont
        return font.emPx(terminal?.ownSize ?: font.size) to font.padPx
    }

    override fun onStart() {
        super.onStart()
        runtime.screenStarted()
    }

    override fun onResume() {
        super.onResume()
        runtime.desktop.registerForegroundHost(currentDisplayId(), this)
        window?.let(runtime.wm::focus)
        if (terminal != null) takeKeyboard()
        runtime.keyboard.imagePicker = imagePicker
        runtime.keyboard.onPreImeKey = preImeHandler
        asks.resumed(runtime)
    }

    override fun onStop() {
        super.onStop()
        runtime.screenStopped()
    }

    override fun onDestroy() {
        super.onDestroy()
        windowSurfaceView = null
        keyboardSink = null
        terminal?.let { t ->
            if (runtime.keyboard.target === terminalView) runtime.keyboard.target = null
            if (t.onEnd === closeWhenEnded) t.onEnd = null
            if (isFinishing) runtime.terminalWindows.close(t)
        }
        val w = window ?: return
        if (isFinishing && w in runtime.wm.appWindows) runtime.wm.close(w)
    }

    override fun onProvideKeyboardShortcuts(
        data: MutableList<KeyboardShortcutGroup>?,
        menu: Menu?,
        deviceId: Int,
    ) {
        super.onProvideKeyboardShortcuts(data, menu, deviceId)
        data?.add(
            KeyboardShortcutGroup(
                getString(R.string.shortcuts_group_omalauncher),
                listOf(
                    KeyboardShortcutInfo(getString(R.string.shortcut_spotlight), KeyEvent.KEYCODE_SPACE, KeyEvent.META_ALT_ON),
                    KeyboardShortcutInfo(getString(R.string.shortcut_toggle_gboard), KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON),
                    KeyboardShortcutInfo(getString(R.string.shortcut_import_image), KeyEvent.KEYCODE_I, KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON),
                ),
            ),
        )
    }

    // Lint flags super.dispatchKeyEvent: ComponentActivity marks its override @RestrictTo, but Activity's is public API.
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (shortcuts.handle(event)) return true
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE && event.isMetaPressed && event.action == KeyEvent.ACTION_DOWN) {
            if (event.repeatCount == 0) backInstantly()
            return true
        }
        if (terminal != null) {
            if (event.keyCode == KeyEvent.KEYCODE_W && event.isMetaPressed && event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount == 0) closeInstantly()
                return true
            }
            if (runtime.keyboard.target === terminalView && runtime.keyboard.handle(event)) return true
            return super.dispatchKeyEvent(event)
        }
        if (runtime.keyboard.handle(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        val tv = terminalView
        if (tv != null && tv.onGenericMotionEvent(event)) return true
        val w = window
        if (w != null && dispatchWindowScroll(runtime.wm, w, event, windowSurfaceView)) return true
        return super.dispatchGenericMotionEvent(event)
    }

    /** Android sends the lift of keys held as the window goes, like Super, elsewhere. */
    override fun onPause() {
        super.onPause()
        shortcuts.reset()
        if (runtime.keyboard.onPreImeKey === preImeHandler) runtime.keyboard.onPreImeKey = { false }
        runtime.desktop.unregisterForegroundHost(this)
        runtime.keyboard.releaseHeld()
        if (runtime.keyboard.imagePicker === imagePicker) runtime.keyboard.imagePicker = null
        asks.paused(runtime)
    }

    private companion object {
        const val TAG = "linux-window"
    }
}

/** Recents shows the manifest label, but it does use the task icon. */
internal fun taskIcon(
    name: String,
    background: Int,
    accent: Int,
): Bitmap {
    val size = 192
    val bmp = createBitmap(size, size)
    val canvas = Canvas(bmp)
    canvas.drawColor(background)
    val words = name.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }
    val initials =
        when {
            words.size >= 2 -> "${words[0][0]}${words[1][0]}".uppercase()
            words.isNotEmpty() -> words[0].take(2).replaceFirstChar(Char::uppercase)
            else -> "◆"
        }
    val paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accent
            textSize = size * 0.42f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
    val y = size / 2f - (paint.descent() + paint.ascent()) / 2
    canvas.drawText(initials, size / 2f, y, paint)
    return bmp
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppWindow(
    runtime: Runtime,
    window: XdgToplevel,
    onSurfaceView: (View?) -> Unit = {},
    onSink: (KeyboardSink?) -> Unit = {},
) {
    var sink by remember { mutableStateOf<KeyboardSink?>(null) }
    var surfaceView by remember { mutableStateOf<WindowSurfaceView?>(null) }
    val background = Palette.background.toArgb()
    val desktopScale = LauncherStyle.style[Style.DESKTOP_SCALE]
    LaunchedEffect(desktopScale) {
        surfaceView?.refreshScale()
    }
    val density = LocalDensity.current
    val keyboard = (WindowInsets.imeAnimationTarget.getBottom(density) - WindowInsets.navigationBars.getBottom(density)).coerceAtLeast(0)
    Box(
        Modifier
            .fillMaxSize()
            .background(Palette.background)
            .systemBarsPadding(),
    ) {
        AndroidView(
            factory = { KeyboardSink(it, runtime.keyboard).also { v -> sink = v; onSink(v) } },
            modifier = Modifier.size(1.dp),
        )
        // A SurfaceView that changes size shows its last frame stretched until the next one.
        AndroidView(
            factory = { context -> WindowSurfaceView(context, runtime, window).also { surfaceView = it; onSurfaceView(it) } },
            update = { it.background = background },
            modifier = Modifier.fillMaxSize(),
        )
        val keyboardHeight = with(density) { keyboard.toDp() }
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(keyboardHeight).background(Palette.background))
        Column(Modifier.fillMaxSize().padding(bottom = keyboardHeight)) {
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .onSizeChanged { surfaceView?.visibleHeight = it.height },
            ) {
                // Over the SurfaceView, which Compose's pointer input doesn't reach.
                Box(Modifier.fillMaxSize().linuxWindowInput(runtime.wm, window) { sink?.takeUnless { it.showing }?.show() })
                if (LauncherStyle.style[Style.KEYBOARD_BUTTON]) KeyboardButton(Modifier.align(Alignment.BottomEnd)) { sink?.toggle() }
            }
            // Only over a docked keyboard: a hardware keyboard's toolbar takes no height.
            if (keyboard > 0) ExtraKeys(runtime, Modifier.background(Palette.background))
        }
    }
}

/** Android gives a focused button the key that comes before the window has the keyboard, like the Enter that opened it. */
@Composable
private fun KeyboardButton(
    modifier: Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .padding(12.dp)
            .size(40.dp)
            .background(Palette.overlay, CircleShape)
            .focusProperties { canFocus = false }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        BasicText("⌨", style = Mono.copy(color = Palette.foreground))
    }
}

private class WindowSurfaceView(
    context: Context,
    private val runtime: Runtime,
    private val window: XdgToplevel,
) : SurfaceView(context),
    SurfaceHolder.Callback {
    private val renderer = WindowRenderer(runtime.server, window)

    var background by renderer::background

    private var surfaceWidth = 0
    private var surfaceHeight = 0

    var visibleHeight = 0
        set(value) {
            if (value == field) return
            field = value
            layoutWindow()
        }

    fun refreshScale() = layoutWindow()

    private fun layoutWindow() {
        if (surfaceWidth == 0) return
        val h = if (visibleHeight in 1..surfaceHeight) visibleHeight else surfaceHeight
        renderer.visibleHeight = h
        val displayId = display?.displayId ?: Display.DEFAULT_DISPLAY
        val external = displayId != Display.DEFAULT_DISPLAY
        val scale = if (external) runtime.desktop.scaleFor(surfaceWidth, h) else 0
        runtime.wm.applyAppLayout(window, surfaceWidth, h, scale, displayId)
    }

    init {
        holder.addCallback(this)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        window.renderer = renderer
    }

    override fun onDetachedFromWindow() {
        if (window.renderer === renderer) window.renderer = null
        renderer.release()
        super.onDetachedFromWindow()
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(
        holder: SurfaceHolder,
        format: Int,
        width: Int,
        height: Int,
    ) {
        surfaceWidth = width
        surfaceHeight = height
        renderer.attach(holder.surface, width, height)
        layoutWindow()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) = renderer.detach()
}
