package dev.omalauncher.linux

import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.window.SplashScreen
import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.omalauncher.DesktopActivity
import dev.omalauncher.R
import dev.omalauncher.theme.Style
import dev.omalauncher.theme.StyleStore
import dev.omalauncher.ui.WindowManager
import dev.omalauncher.upgrade.Managed
import dev.omalauncher.upgrade.Policy
import dev.omalauncher.wayland.OutputInfo
import dev.omalauncher.wayland.WaylandServer
import dev.omalauncher.wayland.XdgToplevel
import dev.omalauncher.widgets.lang.Lst
import dev.omalauncher.widgets.lang.Num
import dev.omalauncher.widgets.lang.Obj
import dev.omalauncher.widgets.lang.Str
import dev.omalauncher.widgets.lang.Value
import dev.omalauncher.widgets.lang.bool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.ref.WeakReference
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

data class DisplayModeInfo(
    val modeId: Int,
    val width: Int,
    val height: Int,
    val refreshRate: Float,
)

data class ExternalDisplay(
    val id: Int,
    val name: String,
    val width: Int,
    val height: Int,
    val refreshRate: Float,
    val supportedModes: List<DisplayModeInfo> = emptyList(),
)

class DesktopManager(
    private val context: Context,
    private val proot: Proot,
    private val pacman: Pacman,
    private val style: StyleStore,
    private val wm: WindowManager,
    private val server: WaylandServer,
    private val isLinuxRunning: () -> Boolean,
    private val ensureThemeRendered: () -> Unit,
    private val scope: CoroutineScope,
) {
    private val main = Handler(Looper.getMainLooper())
    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private var watching = false
    private var expectedSize = 1920 to 1080
    private var generation = 0
    private var freeformStagger = 0
    private var surfaceSyncedForWindow: XdgToplevel? = null

    fun externalFreeformBounds(
        displayId: Int,
        full: Boolean,
    ): Rect? {
        val ext = externalDisplays.firstOrNull { it.id == displayId } ?: return null
        if (full) return Rect(0, 0, ext.width, ext.height)
        val w = (ext.width * 0.78).roundToInt().coerceAtLeast(640)
        val h = (ext.height * 0.78).roundToInt().coerceAtLeast(480)
        val offset = (freeformStagger++ % 5) * 32
        val left = ((ext.width - w) / 2 + offset).coerceIn(0, (ext.width - w).coerceAtLeast(0))
        val top = ((ext.height - h) / 2 + offset).coerceIn(48, (ext.height - h).coerceAtLeast(48))
        return Rect(left, top, (left + w).coerceAtMost(ext.width), (top + h).coerceAtMost(ext.height))
    }

    fun hybridLauncherBounds(displayId: Int): Rect? {
        val ext = externalDisplays.firstOrNull { it.id == displayId } ?: return null
        val w = (ext.width * 0.42).roundToInt().coerceIn(520, 760).coerceAtMost(ext.width)
        val h = (ext.height * 0.56).roundToInt().coerceIn(420, 660).coerceAtMost(ext.height)
        val left = ((ext.width - w) / 2).coerceAtLeast(0)
        val top = ((ext.height - h) / 2).coerceAtLeast(48)
        return Rect(left, top, (left + w).coerceAtMost(ext.width), (top + h).coerceAtMost(ext.height))
    }

    var externalDisplays by mutableStateOf<List<ExternalDisplay>>(emptyList())
        private set

    var installed by mutableStateOf(false)
        private set

    var installState by mutableStateOf<JobState>(JobState.Idle)
        private set

    var running by mutableStateOf(false)
        private set

    var starting by mutableStateOf(false)
        private set

    var window by mutableStateOf<XdgToplevel?>(null)
        private set

    var activeDisplayId by mutableIntStateOf(Display.DEFAULT_DISPLAY)
        private set

    var activeScale by mutableIntStateOf(1)
        private set

    var activeEffectiveScale by mutableDoubleStateOf(1.25)
        private set

    var activeSwayScale by mutableDoubleStateOf(1.25)
        private set

    var activeModeId by mutableIntStateOf(0)
        private set

    var activeRefreshRate by mutableFloatStateOf(60f)
        private set

    var lastError by mutableStateOf<String?>(null)
        private set

    var onCloseActivity: (() -> Unit)? = null

    private var foregroundHost: Pair<Int, WeakReference<Activity>>? = null

    private val listener =
        object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {
                val previous = externalDisplays.map { it.id }.toSet()
                refreshDisplays()
                val added = externalDisplays.firstOrNull { it.id == displayId && it.id !in previous } ?: return
                Log.i(TAG, "external display connected: ${added.name} (${added.width}x${added.height} @ ${added.refreshRate}Hz)")
                val maxTasks = style.style[Style.DESKTOP_MAX_TASKS]
                if (maxTasks > 0) applyMaxTasksIfRoot(maxTasks)
                if (isLinuxRunning() && installed && style.style[Style.DESKTOP_AUTO_START] && !running) {
                    start(added.id)
                }
            }

            override fun onDisplayRemoved(displayId: Int) {
                refreshDisplays()
                if (running && activeDisplayId == displayId && displayId != Display.DEFAULT_DISPLAY) {
                    Log.i(TAG, "external display disconnected ($displayId), stopping desktop")
                    stop()
                }
            }

            override fun onDisplayChanged(displayId: Int) {
                refreshDisplays()
            }
        }

    fun startWatching() {
        if (watching) return
        watching = true
        refreshDisplays()
        recheckInstalled()
        val configuredMax = style.style[Style.DESKTOP_MAX_TASKS]
        if (configuredMax > 0) applyMaxTasksIfRoot(configuredMax)
        displayManager.registerDisplayListener(listener, main)
    }

    fun registerForegroundHost(
        displayId: Int,
        activity: Activity,
    ) {
        foregroundHost = displayId to WeakReference(activity)
    }

    fun unregisterForegroundHost(activity: Activity) {
        if (foregroundHost?.second?.get() === activity) foregroundHost = null
    }

    fun activeExternalHostDisplayId(): Int =
        foregroundHost
            ?.takeIf { (d, ref) ->
                d != Display.DEFAULT_DISPLAY &&
                    ref.get()?.let { !it.isFinishing && !it.isDestroyed } == true
            }?.first ?: Display.DEFAULT_DISPLAY

    fun setMaxTasks(limit: Int) {
        val clamped = limit.coerceIn(0, 20)
        style.update { it.with(Style.DESKTOP_MAX_TASKS, clamped) }
        applyMaxTasksIfRoot(clamped)
    }

    private fun applyMaxTasksIfRoot(limit: Int = style.style[Style.DESKTOP_MAX_TASKS]) {
        if (!KernelSu.available()) return
        val value = if (limit > 0) limit.toString() else "\"\""
        scope.launch(Dispatchers.IO) {
            runCatching {
                KernelSu.exec("setprop persist.wm.debug.desktop_max_task_limit $value", timeoutSeconds = 4)
            }
        }
    }

    fun refreshDisplays() {
        val displays =
            runCatching {
                displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
                    .filter { it.displayId != Display.DEFAULT_DISPLAY && it.state != Display.STATE_OFF }
                    .map { d ->
                        val mode = d.mode
                        val supported =
                            runCatching {
                                d.supportedModes.map { m ->
                                    DisplayModeInfo(
                                        modeId = m.modeId,
                                        width = m.physicalWidth,
                                        height = m.physicalHeight,
                                        refreshRate = m.refreshRate,
                                    )
                                }
                            }.getOrDefault(emptyList())
                        ExternalDisplay(
                            id = d.displayId,
                            name = d.name.orEmpty().ifBlank { "HDMI" },
                            width = mode.physicalWidth,
                            height = mode.physicalHeight,
                            refreshRate = mode.refreshRate,
                            supportedModes = supported,
                        )
                    }
            }.getOrDefault(emptyList())
        externalDisplays = displays
        displays.firstOrNull()?.let { d ->
            val hostScale = hostScaleFor(computeScale(style.style[Style.DESKTOP_SCALE], d.width, d.height))
            server.updateExternalOutput(
                OutputInfo(
                    widthPx = d.width,
                    heightPx = d.height,
                    scale = hostScale,
                    physicalWidthMm = (d.width / 3.2f).roundToInt().coerceAtLeast(100),
                    physicalHeightMm = (d.height / 3.2f).roundToInt().coerceAtLeast(100),
                    name = d.name,
                ),
            )
        }
    }

    fun recheckInstalled(): Boolean {
        val ok = File(proot.rootfs, "usr/bin/sway").isFile
        installed = ok
        return ok
    }

    fun scaleFor(
        widthPx: Int,
        heightPx: Int,
    ): Int = computeScale(style.style[Style.DESKTOP_SCALE], widthPx, heightPx).roundToInt().coerceIn(1, 3)

    fun effectiveScaleFor(
        widthPx: Int,
        heightPx: Int,
    ): Double = computeScale(style.style[Style.DESKTOP_SCALE], widthPx, heightPx)

    fun setScale(value: Double) {
        val clamped = if (value <= 0.0) 0.0 else value.coerceIn(0.5, 3.0)
        style.update { it.with(Style.DESKTOP_SCALE, clamped) }
        onStyleChanged()
    }

    private fun phoneDensityFor(displayId: Int): Float =
        if (displayId == Display.DEFAULT_DISPLAY) context.resources.displayMetrics.density else 0f

    private fun syncExternalOutput(
        displayId: Int,
        widthPx: Int,
        heightPx: Int,
        hostScale: Int,
    ) {
        if (displayId == Display.DEFAULT_DISPLAY || widthPx <= 0 || heightPx <= 0) return
        val name = externalDisplays.firstOrNull { it.id == displayId }?.name ?: "External"
        server.updateExternalOutput(
            OutputInfo(
                widthPx = widthPx,
                heightPx = heightPx,
                scale = hostScale.coerceIn(1, 3),
                physicalWidthMm = (widthPx / 3.2f).roundToInt().coerceAtLeast(100),
                physicalHeightMm = (heightPx / 3.2f).roundToInt().coerceAtLeast(100),
                name = name,
            ),
        )
    }

    fun onStyleChanged() {
        refreshDisplays()
        if (!running && !starting) return
        val (w, h) = expectedSize
        val eff = computeScale(style.style[Style.DESKTOP_SCALE], w, h, phoneDensityFor(activeDisplayId))
        val host = hostScaleFor(eff)
        val sway = swayScaleFor(eff)
        activeEffectiveScale = eff
        activeScale = host
        activeSwayScale = sway
        syncExternalOutput(activeDisplayId, w, h, host)
        window?.let { wm.applyAppLayout(it, w, h, host, activeDisplayId, force = true) }
        updateRefreshTarget(activeDisplayId)
        applySwayOutputLive(sway)
    }

    private fun updateRefreshTarget(displayId: Int) {
        val ext = externalDisplays.firstOrNull { it.id == displayId }
        if (ext != null) {
            val picked = pickMode(ext, 0)
            activeModeId = picked?.modeId ?: 0
            activeRefreshRate = picked?.refreshRate ?: ext.refreshRate.coerceAtLeast(60f)
        } else {
            activeModeId = 0
            activeRefreshRate = 60f
        }
    }

    private fun writeSwayOutputConfig(swayScale: Double) {
        val dir = File(proot.home, ".local/state/omarchy/current/theme")
        dir.mkdirs()
        File(dir, "sway.output").writeText("output * scale ${formatScale(swayScale)}\n")
    }

    private fun applySwayOutputLive(
        swayScale: Double,
        waitForSocket: Boolean = false,
    ) {
        if (!isLinuxRunning()) return
        val formatted = formatScale(swayScale)
        scope.launch(Dispatchers.IO) {
            runCatching { writeSwayOutputConfig(swayScale) }
            val cmd =
                if (waitForSocket) {
                    "i=0; while [ \"\$i\" -lt 25 ]; do " +
                        "applied=0; " +
                        "for s in /run/user/0/sway-ipc.*.sock; do " +
                        "if [ -S \"\$s\" ] && swaymsg -s \"\$s\" \"output * scale $formatted\" >/dev/null 2>&1; then applied=1; fi; " +
                        "done; " +
                        "[ \"\$applied\" -eq 1 ] && break; " +
                        "i=\$((i+1)); sleep 0.2; " +
                        "done; true"
                } else {
                    "for s in /run/user/0/sway-ipc.*.sock; do [ -S \"\$s\" ] && swaymsg -s \"\$s\" \"output * scale $formatted\" 2>/dev/null; done; true"
                }
            runCatching { proot.run(cmd) }
        }
    }

    fun start(
        displayId: Int? = null,
        launchWindow: Boolean = true,
    ): Boolean {
        if (!isLinuxRunning()) {
            lastError = context.getString(R.string.linux_desktop_needs_linux)
            return false
        }
        refreshDisplays()
        val chosen =
            when {
                displayId != null && displayId != Display.DEFAULT_DISPLAY ->
                    externalDisplays.firstOrNull { it.id == displayId }
                displayId == null -> externalDisplays.firstOrNull()
                else -> null
            }
        val targetId = chosen?.id ?: Display.DEFAULT_DISPLAY
        val targetW = chosen?.width ?: context.resources.displayMetrics.widthPixels.coerceAtLeast(1280)
        val targetH = chosen?.height ?: context.resources.displayMetrics.heightPixels.coerceAtLeast(720)
        val eff = computeScale(style.style[Style.DESKTOP_SCALE], targetW, targetH, phoneDensityFor(targetId))
        val hostScale = hostScaleFor(eff)
        val swayScale = swayScaleFor(eff)
        updateRefreshTarget(targetId)
        if (!recheckInstalled()) {
            lastError = context.getString(R.string.linux_desktop_not_installed)
            return false
        }
        if (running && window != null) {
            activeDisplayId = targetId
            activeEffectiveScale = eff
            activeScale = hostScale
            activeSwayScale = swayScale
            server.pendingDesktopExternal = (targetId != Display.DEFAULT_DISPLAY)
            syncExternalOutput(targetId, targetW, targetH, hostScale)
            if (launchWindow) launchActivity(targetId)
            applySwayOutputLive(swayScale)
            return true
        }
        val myGen = ++generation
        activeDisplayId = targetId
        activeEffectiveScale = eff
        activeScale = hostScale
        activeSwayScale = swayScale
        expectedSize = targetW to targetH
        server.pendingDesktopExternal = (targetId != Display.DEFAULT_DISPLAY)
        surfaceSyncedForWindow = null
        syncExternalOutput(targetId, targetW, targetH, hostScale)
        starting = true
        running = true
        lastError = null
        if (launchWindow) launchActivity(targetId)
        thread(name = "omarchy-desktop", isDaemon = true) {
            runCatching { syncUserMode(style.style.effectiveUserMode()) }
            runCatching { ensureThemeRendered() }
            runCatching { writeSwayOutputConfig(swayScale) }
            val tail = ArrayDeque<String>()
            val code =
                runCatching {
                    proot.run("exec /usr/local/bin/omarchy-desktop", keepChildren = true) { line ->
                        if (tail.size >= 8) tail.removeFirst()
                        tail.addLast(line)
                    }
                }.getOrElse { e ->
                    Log.w(TAG, "omarchy-desktop failed", e)
                    tail.addLast(e.message ?: e.javaClass.simpleName)
                    -1
                }
            main.post {
                if (myGen != generation) return@post
                if (code != 0 && window == null) {
                    lastError = tail.lastOrNull()?.take(160) ?: "sway exited ($code)"
                }
                window = null
                surfaceSyncedForWindow = null
                server.pendingDesktopExternal = false
                starting = false
                running = false
                onCloseActivity?.invoke()
            }
        }
        return true
    }

    fun stop() {
        generation++
        val w = window
        val wasRunning = running
        window = null
        surfaceSyncedForWindow = null
        server.pendingDesktopExternal = false
        starting = false
        running = false
        if (w != null) wm.close(w)
        onCloseActivity?.invoke()
        if ((wasRunning || w != null) && isLinuxRunning()) {
            scope.launch(Dispatchers.IO) {
                runCatching {
                    proot.run("for s in /run/user/0/sway-ipc.*.sock; do [ -S \"\$s\" ] && swaymsg -s \"\$s\" exit 2>/dev/null; done; pkill -f omarchy-desktop-bridge 2>/dev/null; pkill -x waybar 2>/dev/null; pkill -x mako 2>/dev/null; pkill -x sway 2>/dev/null; pkill -x awww-daemon 2>/dev/null; true")
                }
            }
        }
    }

    fun installPackages() {
        if (installState is JobState.Working || !isLinuxRunning()) return
        scope.launch {
            val (ok, _) =
                proot.trackedJob(
                    R.string.linux_job_installing,
                    pacmanInstall(PACKAGES),
                    pacman.lock,
                ) { installState = it }
            withContext(Dispatchers.IO) { recheckInstalled() }
            if (ok) {
                lastError = null
                installState = JobState.Idle
            }
        }
    }

    @MainThread
    fun claim(toplevel: XdgToplevel): Boolean {
        if (!starting && !running) return false
        if (window != null) return false
        if (toplevel.appId != "wlroots" && !toplevel.title.startsWith("wlroots")) return false
        window = toplevel
        starting = false
        val (w, h) = expectedSize
        syncExternalOutput(activeDisplayId, w, h, activeScale)
        wm.applyAppLayout(toplevel, w, h, activeScale, activeDisplayId, force = true)
        wm.focus(toplevel)
        applySwayOutputLive(activeSwayScale, waitForSocket = true)
        return true
    }

    @MainThread
    fun release(toplevel: XdgToplevel) {
        if (window !== toplevel) return
        window = null
        surfaceSyncedForWindow = null
        server.pendingDesktopExternal = false
        starting = false
        running = false
        onCloseActivity?.invoke()
    }

    fun applySurfaceSize(
        widthPx: Int,
        heightPx: Int,
        displayId: Int,
    ) {
        if (widthPx <= 0 || heightPx <= 0) return
        if (displayId != Display.DEFAULT_DISPLAY || activeDisplayId == Display.DEFAULT_DISPLAY) {
            activeDisplayId = displayId
        }
        val eff = computeScale(style.style[Style.DESKTOP_SCALE], widthPx, heightPx, phoneDensityFor(activeDisplayId))
        val host = hostScaleFor(eff)
        val sway = swayScaleFor(eff)
        val swayChanged = abs(sway - activeSwayScale) > 0.01
        val firstForWindow = window != null && surfaceSyncedForWindow !== window
        if (firstForWindow) surfaceSyncedForWindow = window
        activeEffectiveScale = eff
        activeScale = host
        activeSwayScale = sway
        expectedSize = widthPx to heightPx
        updateRefreshTarget(activeDisplayId)
        syncExternalOutput(activeDisplayId, widthPx, heightPx, host)
        window?.let { wm.applyAppLayout(it, widthPx, heightPx, host, activeDisplayId, force = firstForWindow || swayChanged) }
        if (swayChanged || firstForWindow) applySwayOutputLive(sway, waitForSocket = firstForWindow)
    }

    fun launchActivity(targetDisplayId: Int) {
        launchTargetActivity(DesktopActivity::class.java, targetDisplayId, null)
    }

    private fun launchTargetActivity(
        activityClass: Class<*>,
        targetDisplayId: Int,
        launchBounds: Rect? = null,
    ) {
        val intent =
            Intent(context, activityClass)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        if (targetDisplayId != Display.DEFAULT_DISPLAY) {
            val options =
                ActivityOptions.makeBasic().apply {
                    setLaunchDisplayId(targetDisplayId)
                    if (launchBounds != null) setLaunchBounds(launchBounds)
                }.toBundle()
            val host =
                foregroundHost
                    ?.takeIf { (hostDisplay, _) -> hostDisplay == targetDisplayId || hostDisplay != Display.DEFAULT_DISPLAY }
                    ?.second
                    ?.get()
                    ?.takeIf { !it.isFinishing && !it.isDestroyed }
            if (host != null && runCatching { host.startActivity(intent, options) }.isSuccess) return
            val am = context.getSystemService(ActivityManager::class.java)
            val allowed = runCatching { am.isActivityStartAllowedOnDisplay(context, targetDisplayId, intent) }.getOrDefault(false)
            if (allowed) {
                val ok = runCatching { context.startActivity(intent, options) }.isSuccess
                if (ok) return
            }
        }
        runCatching { context.startActivity(intent) }
    }

    fun preferredExternalDisplayId(): Int =
        activeDisplayId.takeIf { id -> id != Display.DEFAULT_DISPLAY && externalDisplays.any { it.id == id } }
            ?: externalDisplays.firstOrNull()?.id
            ?: Display.DEFAULT_DISPLAY

    fun startWindowActivity(
        intent: Intent,
        targetDisplayId: Int = Display.DEFAULT_DISPLAY,
        launchBounds: Rect? = null,
        caller: Context? = null,
    ) {
        val prepared = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        val needsSplash = Build.VERSION.SDK_INT >= 33
        val needsDisplay = targetDisplayId != Display.DEFAULT_DISPLAY
        val wantsFreeform = needsDisplay && launchBounds != null
        val options =
            if (needsSplash || needsDisplay || launchBounds != null) {
                ActivityOptions.makeBasic().apply {
                    if (needsSplash) setSplashScreenStyle(SplashScreen.SPLASH_SCREEN_STYLE_SOLID_COLOR)
                    if (needsDisplay) setLaunchDisplayId(targetDisplayId)
                    if (launchBounds != null) setLaunchBounds(launchBounds)
                }.toBundle()
            } else {
                null
            }
        val callerIsFullscreenActivity = caller is Activity && !caller.isInMultiWindowMode
        if (caller != null && (!wantsFreeform || !callerIsFullscreenActivity) && runCatching { caller.startActivity(prepared, options) }.isSuccess) return
        if (needsDisplay) {
            val host =
                foregroundHost
                    ?.takeIf { (hostDisplay, _) -> hostDisplay == targetDisplayId || hostDisplay != Display.DEFAULT_DISPLAY }
                    ?.second
                    ?.get()
                    ?.takeIf { !it.isFinishing && !it.isDestroyed }
            if (host != null && (!wantsFreeform || host.isInMultiWindowMode) && runCatching { host.startActivity(prepared, options) }.isSuccess) return
            val am = context.getSystemService(ActivityManager::class.java)
            val allowed = runCatching { am.isActivityStartAllowedOnDisplay(context, targetDisplayId, prepared) }.getOrDefault(false)
            if (allowed && runCatching { context.startActivity(prepared, options) }.isSuccess) return
            if (host != null && runCatching { host.startActivity(prepared, options) }.isSuccess) return
            val component = prepared.component
            if (component != null && KernelSu.available()) {
                val dataFlag = prepared.dataString?.let { " -d ${shellQuote(it)}" }.orEmpty()
                val cmd =
                    "am start --display $targetDisplayId -f 0x${Integer.toHexString(prepared.flags)}$dataFlag" +
                        " -n ${shellQuote(component.flattenToShortString())}"
                scope.launch(Dispatchers.IO) {
                    runCatching { KernelSu.exec(cmd, timeoutSeconds = 5) }
                }
                return
            }
        }
        val launched = runCatching { context.startActivity(prepared, options) }.isSuccess
        if (!launched && needsDisplay) runCatching { context.startActivity(prepared) }
    }

    fun launchPackageOnExternal(
        packageName: String,
        displayId: Int? = null,
    ): Boolean {
        refreshDisplays()
        val targetId = displayId ?: externalDisplays.firstOrNull()?.id ?: activeDisplayId
        val intent =
            context.packageManager.getLaunchIntentForPackage(packageName)
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                ?: return false
        val launchBounds =
            if (targetId != Display.DEFAULT_DISPLAY) {
                externalFreeformBounds(targetId, full = false)
            } else {
                null
            }
        val options =
            if (targetId != Display.DEFAULT_DISPLAY) {
                ActivityOptions.makeBasic().apply {
                    setLaunchDisplayId(targetId)
                    if (launchBounds != null) setLaunchBounds(launchBounds)
                }.toBundle()
            } else {
                null
            }
        val host =
            foregroundHost
                ?.takeIf { (hostDisplay, _) -> targetId == Display.DEFAULT_DISPLAY || hostDisplay == targetId || hostDisplay != Display.DEFAULT_DISPLAY }
                ?.second
                ?.get()
                ?.takeIf { !it.isFinishing && !it.isDestroyed }
        if (host != null && runCatching { host.startActivity(intent, options) }.isSuccess) return true
        val am = context.getSystemService(ActivityManager::class.java)
        val allowed =
            targetId == Display.DEFAULT_DISPLAY ||
                runCatching { am.isActivityStartAllowedOnDisplay(context, targetId, intent) }.getOrDefault(false)
        if (allowed && runCatching { context.startActivity(intent, options) }.isSuccess) return true
        val component = intent.component ?: return false
        if (!KernelSu.available()) return false
        val cmd =
            if (targetId != Display.DEFAULT_DISPLAY) {
                "am start --display $targetId -n ${shellQuote(component.flattenToShortString())}"
            } else {
                "am start -n ${shellQuote(component.flattenToShortString())}"
            }
        scope.launch(Dispatchers.IO) {
            runCatching { KernelSu.exec(cmd, timeoutSeconds = 5) }
        }
        return true
    }

    fun statusJson(): Value {
        refreshDisplays()
        recheckInstalled()
        return Obj(
            mapOf(
                "installed" to bool(installed),
                "running" to bool(running),
                "starting" to bool(starting),
                "maxTasks" to Num(style.style[Style.DESKTOP_MAX_TASKS].toDouble()),
                "linuxWindowCount" to Num(wm.appWindows.size.toDouble()),
                "parked" to bool(running && window != null && foregroundHost?.second?.get() == null),
                "activeDisplayId" to Num(activeDisplayId.toDouble()),
                "scale" to Num(activeEffectiveScale),
                "swayScale" to Num(activeSwayScale),
                "refreshRate" to Num(activeRefreshRate.toDouble()),
                "modeId" to Num(activeModeId.toDouble()),
                "autoStart" to bool(style.style[Style.DESKTOP_AUTO_START]),
                "displays" to
                    Lst(
                        externalDisplays.map { d ->
                            Obj(
                                mapOf(
                                    "id" to Num(d.id.toDouble()),
                                    "name" to Str(d.name),
                                    "width" to Num(d.width.toDouble()),
                                    "height" to Num(d.height.toDouble()),
                                    "refreshRate" to Num(d.refreshRate.toDouble()),
                                    "supportedModes" to
                                        Lst(
                                            d.supportedModes.map { m ->
                                                Obj(
                                                    mapOf(
                                                        "modeId" to Num(m.modeId.toDouble()),
                                                        "width" to Num(m.width.toDouble()),
                                                        "height" to Num(m.height.toDouble()),
                                                        "refreshRate" to Num(m.refreshRate.toDouble()),
                                                    ),
                                                )
                                            },
                                        ),
                                ),
                            )
                        },
                    ),
            ),
        )
    }

    fun syncUserMode(mode: String) {
        val active = proot.ksuActive && mode != "off"
        val effective = if (proot.ksuActive) mode else "off"
        runCatching {
            proot.runtimeDir.mkdirs()
            File(proot.runtimeDir, "linux-user-mode").writeText("$effective\n")
            File(proot.runtimeDir, "terminal-user-mode").writeText(if (active) "1\n" else "0\n")
        }
        if (active && isLinuxRunning()) {
            scope.launch(Dispatchers.IO) {
                runCatching { proot.run("/usr/local/bin/oma-term --ensure-user >/dev/null 2>&1 || true") }
            }
        }
    }

    fun managed(): List<Managed> =
        listOf(
            Managed.text(File(proot.rootfs, "usr/local/bin/omarchy-desktop"), Policy.Owned, executable = true) { LAUNCHER_SCRIPT },
            Managed.asset(context, "desktop/omarchy-desktop-bridge", File(proot.rootfs, "usr/local/bin/omarchy-desktop-bridge"), Policy.Owned, executable = true),
            Managed.text(File(proot.home, ".config/omarchy-desktop/sway.conf"), Policy.Seeded) { SWAY_CONF },
            Managed.text(File(proot.home, ".config/omarchy-desktop/waybar.jsonc"), Policy.Seeded) { WAYBAR_CONFIG },
        )

    companion object {
        private const val TAG = "desktop"

        val SCALE_PRESETS = listOf(0.0, 1.0, 1.25, 1.5, 1.75, 2.0, 2.5, 3.0)

        val MAX_TASK_PRESETS = listOf(0, 8, 12, 16, 20)

        val PACKAGES =
            listOf(
                "sway",
                "waybar",
                "fuzzel",
                "mako",
                "awww",
                "wl-clipboard",
                "python",
                "xorg-xwayland",
                "ttf-jetbrains-mono-nerd",
            )

        fun computeScale(
            configured: Double,
            widthPx: Int,
            heightPx: Int,
            phoneDensity: Float = 0f,
        ): Double {
            if (configured >= 0.5 && configured <= 3.0) return configured
            if (phoneDensity > 0f) {
                return when {
                    phoneDensity >= 2.5f -> 2.5
                    phoneDensity >= 1.75f -> 2.0
                    else -> 1.5
                }
            }
            val maxDim = maxOf(widthPx, heightPx)
            return when {
                maxDim >= 2880 -> 2.0
                maxDim >= 1920 -> 1.25
                else -> 1.0
            }
        }

        fun hostScaleFor(effectiveScale: Double): Int =
            if (effectiveScale >= 2.0 && abs(effectiveScale - floor(effectiveScale)) < 0.01) {
                effectiveScale.toInt().coerceIn(1, 3)
            } else {
                1
            }

        fun swayScaleFor(effectiveScale: Double): Double =
            if (hostScaleFor(effectiveScale) > 1) 1.0 else effectiveScale.coerceIn(0.5, 3.0)

        fun externalTerminalEmPx(
            terminalTextDp: Double,
            effectiveScale: Double,
        ): Float = (terminalTextDp * effectiveScale * (96.0 / 72.0)).toFloat().coerceIn(8f, 96f)

        fun externalTerminalPadPx(effectiveScale: Double): Int =
            (8.0 * effectiveScale).roundToInt().coerceAtLeast(4)

        fun formatScale(scale: Double): String {
            val rounded = (scale * 100.0).roundToInt() / 100.0
            return if (abs(rounded - rounded.toInt()) < 0.005) {
                rounded.toInt().toString()
            } else {
                String.format(Locale.US, "%.2f", rounded).trimEnd('0').trimEnd('.')
            }
        }

        fun pickMode(
            display: ExternalDisplay,
            preferredHz: Int,
        ): DisplayModeInfo? {
            if (display.supportedModes.isEmpty()) return null
            val sameRes = display.supportedModes.filter { it.width == display.width && it.height == display.height }
            val candidates = sameRes.ifEmpty { display.supportedModes }
            if (preferredHz <= 0) return candidates.maxByOrNull { it.refreshRate }
            val target = preferredHz.toFloat()
            return candidates.minByOrNull { abs(it.refreshRate - target) }
        }

        private val LAUNCHER_SCRIPT =
            """
            #!/bin/sh
            set -u
            export XDG_RUNTIME_DIR="${'$'}{XDG_RUNTIME_DIR:-/run/user/0}"
            export WAYLAND_DISPLAY="${'$'}{OMALAUNCHER_WAYLAND:-wayland-0}"
            export WLR_BACKENDS=wayland
            export WLR_RENDERER=pixman
            export WLR_NO_HARDWARE_CURSORS=1
            export XDG_CURRENT_DESKTOP=sway
            export XDG_SESSION_TYPE=wayland
            export GDK_BACKEND=wayland
            export QT_QPA_PLATFORM=wayland
            export MOZ_ENABLE_WAYLAND=1
            export SDL_VIDEODRIVER=wayland
            if ! command -v sway >/dev/null 2>&1; then
              echo "sway is not installed; install it in Settings > Linux > Omarchy Desktop" >&2
              exit 1
            fi
            exec sway -c "${'$'}HOME/.config/omarchy-desktop/sway.conf" "${'$'}@"
            """.trimIndent() + "\n"

        private val SWAY_CONF =
            """
            set ${'$'}mod Mod4
            set ${'$'}alt Mod1
            set ${'$'}term oma-term
            set ${'$'}root_term foot
            set ${'$'}menu fuzzel --config /root/.local/state/omarchy/current/theme/fuzzel.ini
            set ${'$'}browser sh -c 'if command -v oma-chromium >/dev/null 2>&1; then exec oma-chromium; elif command -v oma-firefox >/dev/null 2>&1; then exec oma-firefox; elif command -v chromium >/dev/null 2>&1; then exec chromium --no-sandbox --ozone-platform=wayland; elif command -v firefox >/dev/null 2>&1; then exec firefox; elif command -v falkon >/dev/null 2>&1; then exec falkon; elif command -v epiphany >/dev/null 2>&1; then exec epiphany; elif command -v qutebrowser >/dev/null 2>&1; then exec qutebrowser; elif command -v netsurf >/dev/null 2>&1; then exec netsurf; else exec xdg-open https://; fi'

            font pango:JetBrainsMono Nerd Font 11
            xwayland enable

            gaps inner 6
            gaps outer 6
            default_border pixel 2
            default_floating_border pixel 2
            smart_borders on
            floating_modifier ${'$'}mod normal

            include /root/.local/state/omarchy/current/theme/sway.colors
            include /root/.local/state/omarchy/current/theme/sway.output

            exec_always sh -c 'bg=/root/.local/state/omarchy/current/background; if [ -f "${'$'}bg" ] && command -v awww-daemon >/dev/null 2>&1; then mkdir -p /root/.cache/awww; pgrep -x awww-daemon >/dev/null || awww-daemon >/dev/null 2>&1 & sleep 0.3; awww img "${'$'}bg" --transition-type fade --transition-duration 0.4 >/dev/null 2>&1; fi'
            exec_always sh -c 'pkill -x waybar 2>/dev/null; sleep 0.1; waybar -c /root/.config/omarchy-desktop/waybar.jsonc -s /root/.local/state/omarchy/current/theme/waybar.css &'
            exec_always sh -c 'pkill -x mako 2>/dev/null; mako -c /root/.local/state/omarchy/current/theme/mako.ini &'
            exec_always sh -c 'command -v python3 >/dev/null 2>&1 && omarchy-desktop-bridge >/dev/null 2>&1 &'

            bindsym ${'$'}mod+Return exec ${'$'}term
            bindsym ${'$'}alt+Return exec ${'$'}term
            bindsym ${'$'}mod+Shift+Return exec ${'$'}root_term
            bindsym ${'$'}alt+Shift+Return exec ${'$'}root_term
            bindsym ${'$'}mod+space exec ${'$'}menu
            bindsym ${'$'}alt+space exec ${'$'}menu
            bindsym ${'$'}mod+d exec ${'$'}menu
            bindsym ${'$'}alt+d exec ${'$'}menu
            bindsym ${'$'}mod+w kill
            bindsym ${'$'}mod+q kill
            bindsym ${'$'}alt+q kill
            bindsym ${'$'}alt+w kill
            bindsym ${'$'}mod+b exec ${'$'}browser
            bindsym ${'$'}alt+b exec ${'$'}browser
            bindsym ${'$'}mod+t exec ${'$'}term -e btop
            bindsym ${'$'}alt+t exec ${'$'}term -e btop
            bindsym ${'$'}mod+f fullscreen toggle
            bindsym ${'$'}alt+f fullscreen toggle
            bindsym ${'$'}mod+v floating toggle
            bindsym ${'$'}mod+s layout toggle split
            bindsym ${'$'}alt+s layout toggle split
            bindsym ${'$'}mod+Shift+r reload
            bindsym ${'$'}alt+Shift+r reload
            bindsym ${'$'}mod+Shift+e exit
            bindsym ${'$'}alt+Shift+e exit

            bindsym ${'$'}mod+h focus left
            bindsym ${'$'}alt+h focus left
            bindsym ${'$'}mod+j focus down
            bindsym ${'$'}alt+j focus down
            bindsym ${'$'}mod+k focus up
            bindsym ${'$'}alt+k focus up
            bindsym ${'$'}mod+l focus right
            bindsym ${'$'}alt+l focus right
            bindsym ${'$'}mod+Left focus left
            bindsym ${'$'}alt+Left focus left
            bindsym ${'$'}mod+Down focus down
            bindsym ${'$'}alt+Down focus down
            bindsym ${'$'}mod+Up focus up
            bindsym ${'$'}alt+Up focus up
            bindsym ${'$'}mod+Right focus right
            bindsym ${'$'}alt+Right focus right

            bindsym ${'$'}mod+Shift+h move left
            bindsym ${'$'}alt+Shift+h move left
            bindsym ${'$'}mod+Shift+j move down
            bindsym ${'$'}alt+Shift+j move down
            bindsym ${'$'}mod+Shift+k move up
            bindsym ${'$'}alt+Shift+k move up
            bindsym ${'$'}mod+Shift+l move right
            bindsym ${'$'}alt+Shift+l move right
            bindsym ${'$'}mod+Shift+Left move left
            bindsym ${'$'}alt+Shift+Left move left
            bindsym ${'$'}mod+Shift+Down move down
            bindsym ${'$'}alt+Shift+Down move down
            bindsym ${'$'}mod+Shift+Up move up
            bindsym ${'$'}alt+Shift+Up move up
            bindsym ${'$'}mod+Shift+Right move right
            bindsym ${'$'}alt+Shift+Right move right

            bindsym ${'$'}mod+1 workspace number 1
            bindsym ${'$'}alt+1 workspace number 1
            bindsym ${'$'}mod+2 workspace number 2
            bindsym ${'$'}alt+2 workspace number 2
            bindsym ${'$'}mod+3 workspace number 3
            bindsym ${'$'}alt+3 workspace number 3
            bindsym ${'$'}mod+4 workspace number 4
            bindsym ${'$'}alt+4 workspace number 4
            bindsym ${'$'}mod+5 workspace number 5
            bindsym ${'$'}alt+5 workspace number 5
            bindsym ${'$'}mod+6 workspace number 6
            bindsym ${'$'}alt+6 workspace number 6
            bindsym ${'$'}mod+7 workspace number 7
            bindsym ${'$'}alt+7 workspace number 7
            bindsym ${'$'}mod+8 workspace number 8
            bindsym ${'$'}alt+8 workspace number 8
            bindsym ${'$'}mod+9 workspace number 9
            bindsym ${'$'}alt+9 workspace number 9

            bindsym ${'$'}mod+Shift+1 move container to workspace number 1
            bindsym ${'$'}alt+Shift+1 move container to workspace number 1
            bindsym ${'$'}mod+Shift+2 move container to workspace number 2
            bindsym ${'$'}alt+Shift+2 move container to workspace number 2
            bindsym ${'$'}mod+Shift+3 move container to workspace number 3
            bindsym ${'$'}alt+Shift+3 move container to workspace number 3
            bindsym ${'$'}mod+Shift+4 move container to workspace number 4
            bindsym ${'$'}alt+Shift+4 move container to workspace number 4
            bindsym ${'$'}mod+Shift+5 move container to workspace number 5
            bindsym ${'$'}alt+Shift+5 move container to workspace number 5
            bindsym ${'$'}mod+Shift+6 move container to workspace number 6
            bindsym ${'$'}alt+Shift+6 move container to workspace number 6
            bindsym ${'$'}mod+Shift+7 move container to workspace number 7
            bindsym ${'$'}alt+Shift+7 move container to workspace number 7
            bindsym ${'$'}mod+Shift+8 move container to workspace number 8
            bindsym ${'$'}alt+Shift+8 move container to workspace number 8
            bindsym ${'$'}mod+Shift+9 move container to workspace number 9
            bindsym ${'$'}alt+Shift+9 move container to workspace number 9

            mode "resize" {
                bindsym h resize shrink width 24px
                bindsym j resize grow height 24px
                bindsym k resize shrink height 24px
                bindsym l resize grow width 24px
                bindsym Left resize shrink width 24px
                bindsym Down resize grow height 24px
                bindsym Up resize shrink height 24px
                bindsym Right resize grow width 24px
                bindsym Return mode "default"
                bindsym Escape mode "default"
            }
            bindsym ${'$'}mod+r mode "resize"
            bindsym ${'$'}alt+r mode "resize"
            """.trimIndent() + "\n"

        private val WAYBAR_CONFIG =
            """
            {
              "layer": "top",
              "position": "top",
              "height": 30,
              "spacing": 8,
              "modules-left": ["custom/omarchy", "sway/workspaces", "sway/mode"],
              "modules-center": ["clock"],
              "modules-right": ["cpu", "memory", "battery", "custom/exit"],
              "custom/omarchy": {
                "format": "󰣇",
                "tooltip": false,
                "on-click": "fuzzel --config /root/.local/state/omarchy/current/theme/fuzzel.ini"
              },
              "sway/workspaces": {
                "disable-scroll": false,
                "all-outputs": true,
                "format": "{name}"
              },
              "sway/mode": {
                "format": "[{}]"
              },
              "clock": {
                "format": "{:%a %b %d  %H:%M}",
                "tooltip": false
              },
              "cpu": {
                "interval": 3,
                "format": "CPU {usage}%",
                "on-click": "foot -e btop"
              },
              "memory": {
                "interval": 5,
                "format": "MEM {used:0.1f}G",
                "tooltip-format": "RAM {used:0.1f}G / {total:0.1f}G ({percentage}%)\nAvail {avail:0.1f}G"
              },
              "battery": {
                "bat": "battery",
                "interval": 15,
                "format": "{capacity}% {icon}",
                "format-charging": "{capacity}% 󰂄",
                "format-icons": ["󰁺", "󰁼", "󰁾", "󰂀", "󰁹"]
              },
              "custom/exit": {
                "format": "⏻",
                "tooltip": false,
                "on-click": "swaymsg exit"
              }
            }
            """.trimIndent() + "\n"
    }
}
