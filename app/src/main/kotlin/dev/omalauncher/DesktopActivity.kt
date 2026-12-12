package dev.omalauncher

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.KeyboardShortcutInfo
import android.view.Menu
import android.view.MotionEvent
import android.view.PointerIcon as AndroidPointerIcon
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager as AndroidWindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.omalauncher.system.AppLanguage
import dev.omalauncher.theme.Style
import dev.omalauncher.ui.BracketAction
import dev.omalauncher.ui.HardwareShortcutGuard
import dev.omalauncher.ui.ImagePicker
import dev.omalauncher.ui.KeyboardSink
import dev.omalauncher.ui.LauncherStyle
import dev.omalauncher.ui.LeftToRight
import dev.omalauncher.ui.Mono
import dev.omalauncher.ui.Palette
import dev.omalauncher.ui.TextSize
import dev.omalauncher.ui.applySystemBars
import dev.omalauncher.ui.dispatchWindowScroll
import dev.omalauncher.ui.linuxWindowInput
import dev.omalauncher.wayland.WindowRenderer
import dev.omalauncher.wayland.XdgToplevel

class DesktopActivity : ComponentActivity() {
    private val runtime get() = (application as App).runtime
    private var surfaceView: DesktopSurfaceView? = null
    private var keyboardSink: KeyboardSink? = null
    private val imagePicker = ImagePicker(this) { runtime }
    private val shortcuts =
        HardwareShortcutGuard(
            sink = { keyboardSink },
            onImagePicker = { runtime.keyboard.pickImages() },
            onAltSpace = { event ->
                runtime.keyboard.handle(event)
                true
            },
        )
    private val preImeHandler: (KeyEvent) -> Boolean = shortcuts::handle
    private val closeActivityHandler: () -> Unit = {
        if (!isFinishing && !isDestroyed) finishAndRemoveTask()
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        AppLanguage.applyTo(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (application !is App) {
            finish()
            return
        }
        window.addFlags(AndroidWindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applySystemBars(this, Palette.isLight)
        enterImmersive()
        hideSystemPointer()
        applyDisplayRefreshRate(runtime.desktop.activeModeId, runtime.desktop.activeRefreshRate)
        if (!runtime.desktop.running && !runtime.desktop.starting) {
            runtime.desktop.start(currentDisplayId(), launchWindow = false)
        }
        runtime.desktop.onCloseActivity = closeActivityHandler
        setContent {
            BackHandler(enabled = runtime.desktop.window != null) {}
            LeftToRight { DesktopContent() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!runtime.desktop.running && !runtime.desktop.starting) {
            runtime.desktop.start(currentDisplayId(), launchWindow = false)
        }
    }

    private fun enterImmersive() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun hideSystemPointer() {
        window.decorView.pointerIcon = AndroidPointerIcon.getSystemIcon(this, AndroidPointerIcon.TYPE_NULL)
    }

    private fun applyDisplayRefreshRate(
        modeId: Int,
        refreshRate: Float,
    ) {
        val attrs = window.attributes
        val changed = attrs.preferredDisplayModeId != modeId || attrs.preferredRefreshRate != refreshRate
        if (!changed) return
        attrs.preferredDisplayModeId = modeId
        attrs.preferredRefreshRate = refreshRate
        window.attributes = attrs
    }

    private fun claimKeyboardFocus() {
        runtime.keyboard.target = null
        runtime.desktop.window?.let(runtime.wm::focus)
    }

    private fun currentDisplayId(): Int =
        (if (Build.VERSION.SDK_INT >= 30) display else window.decorView.display)?.displayId ?: Display.DEFAULT_DISPLAY

    @Composable
    private fun DesktopContent() {
        val desktop = runtime.desktop
        val toplevel = desktop.window
        val error = desktop.lastError
        val displayId = currentDisplayId()
        val external = displayId != Display.DEFAULT_DISPLAY
        val modeId = desktop.activeModeId
        val refreshHz = desktop.activeRefreshRate
        LaunchedEffect(toplevel) {
            if (toplevel != null) claimKeyboardFocus()
        }
        LaunchedEffect(modeId, refreshHz) {
            applyDisplayRefreshRate(modeId, refreshHz)
        }
        Box(Modifier.fillMaxSize().background(Palette.background)) {
            if (toplevel != null) {
                DesktopSurface(toplevel, external, refreshHz)
            } else {
                Column(
                    Modifier.align(Alignment.Center).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    BasicText(
                        stringResource(if (error != null) R.string.linux_desktop_failed else R.string.linux_desktop_starting),
                        style = Mono.copy(color = if (error != null) Palette.red else Palette.foreground, fontSize = TextSize.Large),
                    )
                    if (error != null) {
                        Spacer(Modifier.height(8.dp))
                        BasicText(error, style = Mono.copy(color = Palette.muted, fontSize = TextSize.Small))
                        Spacer(Modifier.height(16.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            BracketAction(stringResource(R.string.linux_retry), Palette.accent) {
                                desktop.start(displayId)
                            }
                            BracketAction(stringResource(R.string.link_close), Palette.muted) {
                                finishAndRemoveTask()
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun DesktopSurface(
        toplevel: XdgToplevel,
        external: Boolean,
        refreshHz: Float,
    ) {
        val context = LocalContext.current
        var sink by remember { mutableStateOf<KeyboardSink?>(null) }
        val background = Palette.background.toArgb()
        val displayId = currentDisplayId()
        val hiddenPointer =
            remember(context) {
                PointerIcon(AndroidPointerIcon.getSystemIcon(context, AndroidPointerIcon.TYPE_NULL))
            }
        Box(Modifier.fillMaxSize().pointerHoverIcon(hiddenPointer, overrideDescendants = true)) {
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
            AndroidView(
                factory = { ctx -> DesktopSurfaceView(ctx, runtime, toplevel, displayId, refreshHz).also { surfaceView = it } },
                update = {
                    it.background = background
                    it.setRefreshRate(refreshHz)
                },
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerHoverIcon(hiddenPointer, overrideDescendants = true)
                    .linuxWindowInput(runtime.wm, toplevel) {
                        if (!external) sink?.takeUnless { it.showing }?.show()
                    },
            )
            if (!external && LauncherStyle.style[Style.KEYBOARD_BUTTON]) {
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(12.dp)
                        .size(40.dp)
                        .background(Palette.overlay, CircleShape)
                        .focusProperties { canFocus = false }
                        .clickable { sink?.toggle() },
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText("⌨", style = Mono.copy(color = Palette.foreground))
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        runtime.screenStarted()
    }

    override fun onResume() {
        super.onResume()
        isForeground = true
        runtime.desktop.registerForegroundHost(currentDisplayId(), this)
        enterImmersive()
        hideSystemPointer()
        applyDisplayRefreshRate(runtime.desktop.activeModeId, runtime.desktop.activeRefreshRate)
        runtime.keyboard.imagePicker = imagePicker
        runtime.keyboard.onPreImeKey = preImeHandler
        claimKeyboardFocus()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enterImmersive()
            hideSystemPointer()
            claimKeyboardFocus()
        }
    }

    override fun onPause() {
        super.onPause()
        isForeground = false
        shortcuts.reset()
        if (runtime.keyboard.onPreImeKey === preImeHandler) runtime.keyboard.onPreImeKey = { false }
        if (runtime.keyboard.imagePicker === imagePicker) runtime.keyboard.imagePicker = null
        runtime.desktop.unregisterForegroundHost(this)
        runtime.keyboard.releaseHeld()
    }

    override fun onStop() {
        super.onStop()
        runtime.screenStopped()
    }

    override fun onDestroy() {
        super.onDestroy()
        surfaceView = null
        keyboardSink = null
        if (runtime.desktop.onCloseActivity === closeActivityHandler) {
            runtime.desktop.onCloseActivity = null
        }
        if (isFinishing) {
            if (runtime.desktop.running) runtime.desktop.stop()
        }
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        val toplevel = runtime.desktop.window
        if (toplevel != null && dispatchWindowScroll(runtime.wm, toplevel, event, surfaceView)) return true
        return super.dispatchGenericMotionEvent(event)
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
                buildList {
                    add(KeyboardShortcutInfo(getString(R.string.shortcut_toggle_gboard), KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON))
                    add(KeyboardShortcutInfo(getString(R.string.shortcut_import_image), KeyEvent.KEYCODE_I, KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON))
                    add(KeyboardShortcutInfo(getString(R.string.shortcut_app_menu), KeyEvent.KEYCODE_SPACE, KeyEvent.META_ALT_ON))
                    add(KeyboardShortcutInfo(getString(R.string.shortcut_terminal), KeyEvent.KEYCODE_ENTER, KeyEvent.META_META_ON))
                    if (runtime.proot.ksuActive && runtime.style.style.effectiveUserMode() != "off") {
                        add(KeyboardShortcutInfo(getString(R.string.shortcut_root_terminal), KeyEvent.KEYCODE_ENTER, KeyEvent.META_META_ON or KeyEvent.META_SHIFT_ON))
                    }
                },
            ),
        )
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (shortcuts.handle(event)) return true
        val toplevel = runtime.desktop.window
        if (toplevel != null) {
            if (runtime.keyboard.target != null) runtime.keyboard.target = null
            if (runtime.wm.focused !== toplevel) runtime.wm.focus(toplevel)
            if (runtime.keyboard.handle(event)) return true
        }
        return super.dispatchKeyEvent(event)
    }

    companion object {
        @Volatile
        var isForeground = false
            private set
    }
}

private class DesktopSurfaceView(
    context: Context,
    private val runtime: Runtime,
    private val window: XdgToplevel,
    private val displayId: Int,
    initialRefreshHz: Float,
) : SurfaceView(context),
    SurfaceHolder.Callback {
    private val renderer = WindowRenderer(runtime.server, window).apply { maxRefreshHz = initialRefreshHz }
    private var attachedSurface: Surface? = null

    var background by renderer::background

    init {
        pointerIcon = AndroidPointerIcon.getSystemIcon(context, AndroidPointerIcon.TYPE_NULL)
        holder.addCallback(this)
    }

    fun setRefreshRate(hz: Float) {
        val clamped = hz.coerceIn(30f, 240f)
        renderer.maxRefreshHz = clamped
        val surface = attachedSurface ?: return
        if (Build.VERSION.SDK_INT >= 30 && surface.isValid) {
            runCatching { surface.setFrameRate(clamped, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE) }
        }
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
        attachedSurface = holder.surface
        renderer.visibleHeight = height
        renderer.attach(holder.surface, width, height)
        setRefreshRate(runtime.desktop.activeRefreshRate)
        val resolvedId = display?.displayId ?: displayId
        runtime.desktop.applySurfaceSize(width, height, resolvedId)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        attachedSurface = null
        renderer.detach()
    }
}
