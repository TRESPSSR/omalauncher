package dev.omalauncher

import android.app.ActivityManager
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.edit
import androidx.core.net.toUri
import dev.omalauncher.linux.AGENTS
import dev.omalauncher.linux.Agent
import dev.omalauncher.linux.AgentStore
import dev.omalauncher.linux.AudioBridge
import dev.omalauncher.linux.Bootstrap
import dev.omalauncher.linux.EDIT_COMMAND
import dev.omalauncher.linux.FILES_COMMAND
import dev.omalauncher.linux.TERMINAL_COMMAND
import dev.omalauncher.linux.VOICE_COMMAND
import dev.omalauncher.linux.Gpu
import dev.omalauncher.linux.ImeBridge
import dev.omalauncher.linux.LinuxApp
import dev.omalauncher.linux.LinuxDns
import dev.omalauncher.linux.LinuxState
import dev.omalauncher.linux.OpenBridge
import dev.omalauncher.linux.PhoneBridge
import dev.omalauncher.linux.ComputerLink
import dev.omalauncher.linux.DeviceSync
import dev.omalauncher.linux.Pacman
import dev.omalauncher.linux.Proot
import dev.omalauncher.linux.SessionBus
import dev.omalauncher.linux.SystemUpdates
import dev.omalauncher.linux.LauncherFont
import dev.omalauncher.linux.TerminalFont
import dev.omalauncher.linux.bundledIcons
import dev.omalauncher.linux.defaultApps
import dev.omalauncher.linux.rootFlags
import dev.omalauncher.linux.matches
import dev.omalauncher.linux.run
import dev.omalauncher.linux.shellQuote
import dev.omalauncher.theme.Style
import dev.omalauncher.theme.StyleStore
import dev.omalauncher.theme.ThemeStore
import dev.omalauncher.ui.home.Gestures
import dev.omalauncher.ui.KeyboardBridge
import dev.omalauncher.ui.settings.SettingsPage
import dev.omalauncher.voice.Speaker
import dev.omalauncher.voice.VoiceSession
import dev.omalauncher.ui.home.TerminalTiles
import dev.omalauncher.ui.terminal.TerminalWindows
import dev.omalauncher.terminal.TerminalLibrary
import dev.omalauncher.ui.WindowManager
import dev.omalauncher.ui.bitmapMask
import dev.omalauncher.ui.Palette
import dev.omalauncher.ui.decodeImageIcon
import dev.omalauncher.ui.decodeSvgIcon
import dev.omalauncher.upgrade.Provisioner
import dev.omalauncher.wayland.AndroidClipboard
import dev.omalauncher.wayland.GuestImages
import dev.omalauncher.wayland.OutputInfo
import dev.omalauncher.wayland.WaylandServer
import dev.omalauncher.wayland.XdgToplevel
import dev.omalauncher.widgets.Shortcut
import dev.omalauncher.widgets.WidgetEngine
import dev.omalauncher.widgets.WidgetSpec
import dev.omalauncher.widgets.app
import dev.omalauncher.widgets.lang.Program
import dev.omalauncher.widgets.runtime.Dictation
import dev.omalauncher.widgets.runtime.PhoneLocation
import dev.omalauncher.widgets.runtime.PhoneCalendar
import dev.omalauncher.widgets.runtime.NotificationDots
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import dev.omalauncher.apps.AndroidAppCatalog
import dev.omalauncher.apps.AppUsage
import dev.omalauncher.apps.androidAppKey
import dev.omalauncher.apps.androidShortcutKey
import dev.omalauncher.linux.LinuxAppCatalog
import dev.omalauncher.storage.LauncherData
import dev.omalauncher.storage.PhoneFolders

class Runtime(
    private val context: Context,
) {
    val proot = Proot(context)
    val wm = WindowManager()
    val server = WaylandServer(proot.waylandSocket.path, wm).also { wm.server = it }
    private val guestImages = GuestImages(context, File(proot.tmpDir, "clipboard"), proot::guestPath)
    val keyboard = KeyboardBridge(wm, guestImages)
    val terminals = TerminalTiles(this)
    val style = StyleStore(context)
    val terminalFont = TerminalFont(proot, style)
    val launcherFont = LauncherFont(proot, style, context.resources).also { it.restore() }
    val gestures = Gestures(context, style)
    val linuxApps = LinuxAppCatalog(context, proot)
    val androidApps = AndroidAppCatalog(context)
    val appWidgets = AppWidgetCatalog(context)
    val usage = AppUsage(context)
    val themes = ThemeStore(context, proot, style, isLinux = { linux }, onConfigChanged = ::syncGuest)
    private val audio = AudioBridge(proot)
    private val sessionBus = SessionBus(proot)
    private val mcpBridge by lazy { dev.omalauncher.mcp.McpBridge(context, proot, this) }
    private val openBridge = OpenBridge(context, proot, onOpenFiles = ::openFiles, onOpenVoice = ::openVoice, onEdit = ::edit, onMcp = { mcpBridge.accept(it) })
    private val imeBridge = ImeBridge(proot)
    val agents = AgentStore(proot, text = { id, arg -> context.getString(id, arg) }, onChanged = ::syncGuest)
    val pacman = Pacman(context, proot)
    val widgets = WidgetEngine(context, proot, this)

    val dictation = Dictation(context)

    val location = PhoneLocation(context)

    val calendar = PhoneCalendar(context)

    val phoneFolders = PhoneFolders(context)

    /** `omalauncher` in the guest; `phone` is its old name. */
    private val phoneBridge by lazy { PhoneBridge(context, proot, style, location, calendar, { widgets.airpods }, phoneFolders, { computerLink }, { deviceSync }, { desktop }, scope, openSpotlight = { openSpotlight() }) }

    /** Computers linked through the Omarchy plugin, over SSH to the guest. */
    val computerLink: ComputerLink by lazy { ComputerLink(context, proot, widgets, themes, scope, { deviceSync.devices.isNotEmpty() }).also { it.onPauseChanged = { deviceSync.pauseChanged() } } }

    val deviceSync: DeviceSync by lazy { DeviceSync(context, proot, { computerLink.phoneId }, { computerLink.paused }, scope) }

    val speaker = Speaker(context)

    private val voiceSession = lazy { VoiceSession(context, proot, agents, speaker) }
    val voice by voiceSession

    init {
        agents.release = { agent -> voiceSession.isInitialized() && voice.release(agent.bin) }
    }
    val snapshots = dev.omalauncher.linux.Snapshots(context, proot, style)
    val updates = SystemUpdates(proot, pacman, agents, snapshots::beforeUpdate)

    val launcherUpdates = LauncherUpdates(context)

    val announcements = dev.omalauncher.net.Announcements(context)
    val gitHubStars = dev.omalauncher.net.GitHubStars(context)
    val hallOfFame = dev.omalauncher.ui.settings.HallOfFamePosts(context)
    val gpu = Gpu(context, proot, pacman)

    val desktop: dev.omalauncher.linux.DesktopManager by lazy {
        dev.omalauncher.linux.DesktopManager(
            context = context,
            proot = proot,
            pacman = pacman,
            style = style,
            wm = wm,
            server = server,
            isLinuxRunning = { linux },
            ensureThemeRendered = themes::ensureDesktopTheme,
            scope = scope,
        )
    }

    private val dns = LinuxDns(context, proot.rootfs)

    private val launcherFiles = Provisioner(proot.filesDir, LauncherData.LAUNCHER_MANIFEST, listOf(widgets::managed, style::managed))

    val agentStatus: AgentStatus by lazy {
        AgentStatus(context, proot, style, scope) { bin -> focusAgentWindow(bin) }
    }

    private val provisioner: Provisioner =
        Provisioner(
            proot.filesDir,
            LauncherData.GUEST_MANIFEST,
            listOf(
                { defaultApps(proot.applications) },
                { rootFlags(proot.home) },
                { bundledIcons(context, proot.home) },
                openBridge::managed,
                { phoneBridge.managed() },
                { computerLink.managed() },
                { deviceSync.managed() },
                { agentStatus.managed() },
                { mcpBridge.managed() },
                { desktop.managed() },
                proot::managed,
                pacman::managed,
                agents::managed,
                themes::managed,
                widgets::guestManaged,
            ),
        )
    val bootstrap = Bootstrap(context, proot, agents, pacman, provisioner)

    private val scope =
        CoroutineScope(SupervisorJob() + Dispatchers.Main + CoroutineExceptionHandler { _, e -> Log.e(TAG, "background job failed", e) })

    val terminalWindows = TerminalWindows(proot, scope)
    private var started = false
    private var prepared = false

    private val prefs = LauncherData.prefs(context)

    /** Installs from before Linux was optional count as done. */
    var launcherReady by mutableStateOf(prefs.getBoolean(SETUP_DONE, false) || bootstrap.wanted)
        private set

    private var linux by mutableStateOf(false)

    val linuxRunning get() = linux

    private var linuxJob: Job? = null

    var linuxStopped by mutableStateOf(prefs.getBoolean(LINUX_STOPPED, false))
        private set

    var linuxRestarting by mutableStateOf(false)
        private set

    @Volatile
    private var pendingAppDisplayId: Int = Display.DEFAULT_DISPLAY

    @Volatile
    private var pendingAppDisplayAt: Long = 0L

    private fun noteLaunchDisplay(displayId: Int) {
        pendingAppDisplayId = displayId
        pendingAppDisplayAt = SystemClock.uptimeMillis()
    }

    private fun resolveAppDisplayId(): Int {
        val fresh = SystemClock.uptimeMillis() - pendingAppDisplayAt <= 10_000L
        if (fresh) return pendingAppDisplayId
        return desktop.activeExternalHostDisplayId()
    }

    private fun saveStopped(stopped: Boolean) {
        linuxStopped = stopped
        prefs.edit { putBoolean(LINUX_STOPPED, stopped) }
    }

    init {
        proot.stopped = linuxStopped
        // Saved, so removing Linux later doesn't bring the first-run screen back.
        if (launcherReady) prefs.edit { putBoolean(SETUP_DONE, true) }
        // Android's share sheet lists Linux only while it's installed; ShareInActivity's alias starts off
        scope.launch {
            bootstrap.state.collect { state ->
                when (state) {
                    LinuxState.Installed -> ShareInActivity.listedInShareSheet(context, true)
                    LinuxState.NotInstalled, LinuxState.Removing -> ShareInActivity.listedInShareSheet(context, false)
                    else -> Unit
                }
            }
        }
        themes.loadPalette()
        style.onExternalChange = { old, new ->
            val changed = new.changed(old)
            if (Style.THEME.key in changed || Style.BACKGROUND.key in changed) scope.launch { themes.followStyle() }
        }
        scope.launch {
            snapshotFlow { style.style[Style.TERMINAL_FONT] to style.style[Style.TERMINAL_TEXT] }.drop(1).collect { terminalFont.write() }
        }
        scope.launch {
            snapshotFlow { style.style[Style.FONT] }.drop(1).collect { launcherFont.apply() }
        }
        scope.launch {
            snapshotFlow { style.style[Style.AGENT_STATUS] }.drop(1).collect { agentStatus.styleChanged() }
        }
        scope.launch {
            snapshotFlow { style.style[Style.DESKTOP_SCALE] }.drop(1).collect { desktop.onStyleChanged() }
        }
        scope.launch {
            snapshotFlow { style.style.effectiveUserMode() }.drop(1).collect { desktop.syncUserMode(it) }
        }
        keyboard.imeBridge = imeBridge
        keyboard.isDesktopFocused = { desktop.window != null && wm.focused === desktop.window }
        androidApps.iconsFirst = {
            usage.recent.take(20).filter { it.startsWith("a:") }.mapTo(HashSet()) { it.substringAfter(':') } + widgets.shortcuts.items.mapNotNull(::androidKeyOf)
        }
        androidApps.iconLook = dev.omalauncher.ui.IconLook.of(style.style, dev.omalauncher.ui.Palette.current)
        scope.launch {
            snapshotFlow { dev.omalauncher.ui.IconLook.of(style.style, dev.omalauncher.ui.Palette.current) }.drop(1).collect { androidApps.iconLook = it }
        }
        androidApps.start()
        keyboard.onShortcut = { code ->
            if (wm.focused != null && wm.focused === desktop.window) {
                false
            } else {
                when (code) {
                    KeyEvent.KEYCODE_ENTER -> true.also { terminal(null, "Terminal", displayId = desktop.activeExternalHostDisplayId()) }
                    KeyEvent.KEYCODE_W -> wm.focused?.let { wm.close(it) } != null
                    else -> false
                }
            }
        }
        wm.claimDesktop = { desktop.claim(it) }
        wm.releaseDesktop = { desktop.release(it) }
        wm.created = { window -> if (followsTerminalFont(window.appId)) terminalFont.track(window) }
        wm.focusGained = { window -> wm.zoom(window, terminalFont.catchUp(window)) }
        wm.openAppWindow = { handle ->
            // Recents shows the activity's manifest label, not the task description's: hence the aliases in the manifest.
            val window = wm.windowByHandle(handle)
            val name = window?.let { displayName(it.appId, it.title) }
            val targetDisplay = resolveAppDisplayId()
            openWindowTask(name, agentOf(window?.appId.orEmpty(), name), "omarchy://window/$handle", targetDisplay)
        }
    }

    private fun openWindowTask(
        name: String?,
        agent: Agent?,
        uri: String,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ) {
        val activity =
            when (name) {
                "Terminal" -> "TerminalWindow"
                "btop" -> "BtopWindow"
                else -> agent?.windowAlias ?: "LinuxWindowActivity"
            }
        val bounds =
            if (displayId != Display.DEFAULT_DISPLAY) {
                desktop.externalFreeformBounds(displayId, full = false)
            } else {
                null
            }
        desktop.startWindowActivity(
            Intent()
                .setClassName(context, "dev.omalauncher.$activity")
                .setData(uri.toUri())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
            displayId,
            bounds,
        )
    }

    fun start() {
        if (started) return
        started = true
        scope.launch {
            withContext(Dispatchers.IO) {
                launcherFiles.sync()
                agents.load()
            }
            if (bootstrap.wanted) scope.launch { linuxApps.refresh() } else linuxApps.listed = true
            widgets.start()
            themes.load()
            style.start()
            if (launcherReady) scope.launch { themes.ensureRelease() }
            when {
                !bootstrap.wanted -> bootstrap.run()
                linuxStopped && bootstrap.installedWhileStopped() -> Unit
                else -> {
                    if (linuxStopped) {
                        saveStopped(false)
                        proot.stopped = false
                    }
                    runLinux { bootstrap.run() }
                }
            }
        }
    }

    fun finishWelcome() {
        prefs.edit { putBoolean(SETUP_DONE, true) }
        launcherReady = true
        scope.launch { themes.ensureRelease() }
    }

    fun installLinux(agents: List<Agent>) = runLinux { bootstrap.install(agents) }

    fun retryLinux() = if (linuxStopped) startLinux() else runLinux { bootstrap.run() }

    fun cancelLinux() {
        val install = linuxJob
        if (!bootstrap.cancel()) return
        linuxJob =
            scope.launch {
                install?.cancel()
                withContext(Dispatchers.IO) { proot.killAll() }
                install?.join()
                bootstrap.remove()
                setService(false)
            }
    }

    private fun runLinux(work: suspend () -> Unit) {
        if (linuxJob?.isActive == true) return
        linuxJob = scope.launch { withService(work) }
    }

    private suspend fun withService(work: suspend () -> Unit) {
        setService(true)
        withContext(Dispatchers.IO) {
            if (!prepared) {
                runCatching { proot.prepare() }
                    .onSuccess { prepared = true }
                    .onFailure { Log.e(TAG, "proot.prepare failed", it) }
            }
        }
        work()
        if (bootstrap.isInstalled) onLinuxReady() else setService(false)
    }

    private suspend fun shutdownLinuxServices() {
        linux = false
        desktop.stop()
        terminalWindows.closeAll()
        widgets.linuxChanged(false)
        agentStatus.linuxChanged(false)
        audio.stop()
        sessionBus.stop()
        computerLink.linuxChanged(false)
        deviceSync.linuxChanged(false)
        withContext(Dispatchers.IO) { proot.stop() }
        setService(false)
    }

    fun stopLinux() {
        if (linuxStopped || !bootstrap.isInstalled) return
        saveStopped(true)
        val before = linuxJob
        linuxJob =
            scope.launch {
                before?.join()
                pacman.lock.withLock {
                    shutdownLinuxServices()
                }
            }
    }

    fun startLinux() {
        if (!linuxStopped) return
        saveStopped(false)
        val before = linuxJob
        linuxJob =
            scope.launch {
                before?.join()
                withContext(Dispatchers.IO) { proot.ensureChrootScript() }
                proot.stopped = false
                withService { bootstrap.run() }
            }
    }

    fun restartLinux() {
        if (!bootstrap.isInstalled || linuxRestarting) return
        linuxRestarting = true
        saveStopped(false)
        val before = linuxJob
        linuxJob =
            scope.launch {
                try {
                    before?.join()
                    pacman.lock.withLock {
                        shutdownLinuxServices()
                    }
                    withContext(Dispatchers.IO) { proot.ensureChrootScript() }
                    proot.stopped = false
                    withService { bootstrap.run() }
                } finally {
                    linuxRestarting = false
                }
            }
    }

    fun restoreSnapshot(
        id: String,
        includeHome: Boolean,
    ) {
        if (!bootstrap.isInstalled || snapshots.busy || linuxRestarting) return
        val wasRunning = !linuxStopped
        linuxRestarting = true
        val before = linuxJob
        linuxJob =
            scope.launch {
                try {
                    before?.join()
                    pacman.lock.withLock {
                        if (linux) shutdownLinuxServices() else withContext(Dispatchers.IO) { proot.stop() }
                        val ok = snapshots.restoreNow(id, includeHome)
                        if (ok) {
                            withContext(Dispatchers.IO) {
                                updates.forget()
                                agents.load()
                            }
                        }
                    }
                    if (wasRunning) {
                        withContext(Dispatchers.IO) { proot.ensureChrootScript() }
                        proot.stopped = false
                        withService { bootstrap.run() }
                    }
                } finally {
                    linuxRestarting = false
                }
            }
    }

    fun removeLinux() {
        if (!bootstrap.isInstalled || linuxJob?.isActive == true) return
        linuxJob =
            scope.launch {
                linux = false
                desktop.stop()
                launcherFont.forget()
                widgets.linuxChanged(false)
                agentStatus.linuxChanged(false)
                audio.stop()
                sessionBus.stop()
                computerLink.linuxChanged(false)
                deviceSync.linuxChanged(false)
                val unmounted =
                    withContext(Dispatchers.IO) {
                        proot.killAll()
                        proot.unmountAllUnder(proot.rootfs)
                    }
                if (!unmounted) {
                    Log.e(TAG, "refusing to remove rootfs while mounts remain active")
                    return@launch
                }
                bootstrap.remove()
                withContext(Dispatchers.IO) {
                    updates.forget()
                    snapshots.forget()
                    agents.load()
                }
                gpu.turnOff()
                linuxApps.clear()
                setService(false)
                saveStopped(false)
                proot.stopped = false
            }
    }

    private fun setService(on: Boolean) {
        // Android 12+ refuses a foreground service started from the background; the work then goes on without it.
        runCatching { LinuxService.set(context, on) }.onFailure { Log.w(TAG, "cannot start the service", it) }
    }

    private fun syncGuest() {
        if (linux) provisioner.sync()
    }

    private var servicesStarted = false

    private suspend fun onLinuxReady() {
        if (linux) return
        if (!servicesStarted) {
            servicesStarted = true
            updateOutput()
            val clipboard = AndroidClipboard(context, guestImages, server::clipboardChanged)
            synchronized(server) { server.selection.system = clipboard }
            context.registerComponentCallbacks(
                object : ComponentCallbacks {
                    override fun onConfigurationChanged(newConfig: Configuration) = updateOutput()

                    @Deprecated("Deprecated in Java")
                    override fun onLowMemory() = Unit
                },
            )
            withContext(Dispatchers.IO) {
                server.start()
                proot.procShim.start()
                openBridge.start()
                imeBridge.start()
                phoneBridge.start()
                dns.start()
            }
        } else {
            terminalFont.write()
        }
        linux = true
        scope.launch { launcherFont.apply() }
        scope.launch { refreshApps() }
        themes.renderGuest()
        withContext(Dispatchers.IO) {
            provisioner.sync()
            desktop.syncUserMode(style.style.effectiveUserMode())
            mcpBridge.registerAgents()
            audio.start()
            sessionBus.start()
            synchronized(server) { server.input.setKeymap(proot.keymap.path) }
            agents.load()
        }
        widgets.linuxChanged(true)
        agentStatus.linuxChanged(true)
        computerLink.linuxChanged(true)
        deviceSync.linuxChanged(true)
        refreshApps()
        withContext(Dispatchers.IO) { updates.load() }
        scope.launch {
            bootstrap.runBacklog()
            updates.check()
        }
        scope.launch { gpu.recheck() }
        desktop.startWatching()
    }

    fun setGpu(on: Boolean) {
        if (!linux) return
        if (on) scope.launch { gpu.turnOn() } else gpu.turnOff()
    }

    fun checkUpdates() {
        if (linux) scope.launch { updates.check(force = true) }
        launcherUpdates.check(force = true)
    }

    fun updateSystem() {
        scope.launch {
            updates.updateAll()
            refreshApps()
        }
    }

    private fun updateOutput() {
        val metrics = context.resources.displayMetrics
        val mmPerPx = 25.4f / metrics.xdpi
        val scale = outputScale()
        server.updateOutput(
            OutputInfo(
                metrics.widthPixels,
                metrics.heightPixels,
                scale,
                (metrics.widthPixels * mmPerPx).toInt(),
                (metrics.heightPixels * mmPerPx).toInt(),
            ),
        )
        terminalFont.update(metrics.density, context.resources.configuration.fontScale, scale, metrics.widthPixels)
    }

    /** wl_output scales are integers. */
    private fun outputScale() =
        context.resources.displayMetrics.density
            .toInt()
            .coerceIn(1, 4)

    fun retryUpdates() {
        if (linux) scope.launch { bootstrap.runBacklog() }
    }

    private var screens = 0

    fun screenStarted() {
        if (screens++ == 0) proot.procShim.setActive(true)
        if (linux) scope.launch { updates.check() }
    }

    fun screenStopped() {
        screens = (screens - 1).coerceAtLeast(0)
        if (screens == 0) proot.procShim.setActive(false)
    }

    val appsListed get() = androidApps.listed && linuxApps.listed && widgets.allLoaded

    suspend fun refreshApps() {
        if (linux) linuxApps.refresh()
    }

    fun shortcutIcon(
        shortcut: Shortcut,
        mono: Boolean,
    ): ImageBitmap? {
        androidKeyOf(shortcut)?.let { return if (mono) androidApps.masks[it] else androidApps.icons[it] }
        shortcut.owl?.let { file -> return widgets.specs.app(file)?.let { owlIcon(it, mono) } }
        val id = shortcut.linux?.id ?: return null
        return if (mono) linuxApps.masks[id] else linuxApps.icons[id]
    }

    private val owlIcons = mutableStateMapOf<Pair<String, Int>, Pair<ImageBitmap, ImageBitmap>>()

    private val owlIconsAsked = ConcurrentHashMap.newKeySet<Pair<String, Int>>()

    fun owlIcon(
        spec: WidgetSpec,
        mono: Boolean,
    ): ImageBitmap? {
        val program = spec.program ?: return null
        val key = program.iconKey ?: return null
        val accent = Palette.accent.toArgb()
        val drawn =
            owlIcons[key to accent] ?: run {
                if (owlIconsAsked.add(key to accent)) {
                    scope.launch {
                        val icon = withContext(Dispatchers.Default) { drawOwlIcon(program, accent) } ?: return@launch
                        owlIcons[key to accent] = icon
                        owlIcons.keys.removeAll { it.first == key && it.second != accent }
                        owlIconsAsked.removeAll { it.first == key && it.second != accent }
                    }
                }
                owlIcons.entries.firstOrNull { it.key.first == key }?.value
            }
        return if (mono) drawn?.second else drawn?.first
    }

    suspend fun drawOwlIcons(specs: List<WidgetSpec>) {
        val accent = Palette.accent.toArgb()
        val programs = specs.mapNotNull { it.program }.filter { p -> p.iconKey.let { it != null && owlIconsAsked.add(it to accent) } }
        val drawn = withContext(Dispatchers.Default) { programs.map { p -> async { p.iconKey!! to drawOwlIcon(p, accent) } }.awaitAll() }
        for ((key, icon) in drawn) if (icon != null) owlIcons[key to accent] = icon
    }

    private fun drawOwlIcon(
        program: Program,
        accent: Int,
    ): Pair<ImageBitmap, ImageBitmap>? {
        val size = (52 * context.resources.displayMetrics.density).toInt()
        val image = program.iconImage
        val bmp = if (image != null) decodeImageIcon(image, size) else decodeSvgIcon(program.icon!!, size, accent)
        return bmp?.let { it.asImageBitmap() to bitmapMask(it).asImageBitmap() }
    }

    fun shortcutLabel(shortcut: Shortcut) =
        androidKeyOf(shortcut)?.let { androidApps.labels[it] }
            ?: shortcut.owl?.let { widgets.specs.app(it)?.name }
            ?: shortcut.label

    fun hasDot(shortcut: Shortcut) =
        shortcut.component?.let { NotificationDots.has(it.packageName, shortcut.profile) }
            ?: shortcut.androidShortcut?.let { NotificationDots.has(it.packageName, shortcut.profile, it.id) }
            ?: false

    private fun androidKeyOf(shortcut: Shortcut) =
        shortcut.component?.let { androidApps.pinned(it, shortcut.profile)?.key ?: androidAppKey(it, shortcut.profile) }
            ?: shortcut.androidShortcut?.let { androidShortcutKey(it, shortcut.profile) }

    private val launchedNames = ConcurrentHashMap<String, String>()

    private val launchedAgents = ConcurrentHashMap<String, Agent>()

    private fun followsTerminalFont(appId: String) =
        when {
            appId == "foot" -> true
            launchedNames.containsKey(appId) -> !terminalFont.hasOwnSize(appId)
            appId.startsWith(TerminalTiles.APP_ID_PREFIX) -> !terminals.hasOwnFont(appId)
            else -> false
        }

    fun terminal(
        command: String?,
        name: String,
        agent: Agent? = null,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ) {
        if (!linux) {
            openSettings(SettingsPage.Linux)
            return
        }
        val runs = agent ?: AGENTS.firstOrNull { it.name == name }
        val userMode = command == null && runs == null && style.style.effectiveUserMode() != "off" && proot.ksuActive
        if (builtInTerminal) {
            val window = terminalWindows.add(command, name, runs, terminalFont.sizeOf(command), userMode)
            openWindowTask(name, runs, "omarchy://${TerminalWindows.HOST}/${window.id}", displayId)
            return
        }
        noteLaunchDisplay(displayId)
        val slug = if (agent == null || agent.name == name) name else "${agent.bin} $name"
        val appId = "omarchy." + slug.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        launchedNames[appId] = name
        if (agent != null) launchedAgents[appId] = agent
        val args = command?.let { " -e bash -c " + shellQuote(it) }.orEmpty()
        val cmd =
            if (userMode) {
                "oma-term --user --app-id=$appId${terminalFont.optionFor(appId, command)}"
            } else {
                "foot --app-id=$appId${terminalFont.optionFor(appId, command)}$args"
            }
        launch(cmd)
    }

    private val builtInTerminal get() = style.style[Style.TERMINAL_BUILT_IN] && TerminalLibrary.available

    fun open(shortcut: Shortcut) {
        shortcut.linux?.let { pinned -> launch(linuxApps.apps.firstOrNull { it.id == pinned.id } ?: pinned) }
        shortcut.component?.let { c -> androidApps.pinned(c, shortcut.profile)?.let(androidApps::open) ?: androidApps.open(c, shortcut.profile) }
        shortcut.androidShortcut?.let { androidApps.open(it, shortcut.profile) }
        shortcut.owl?.let(::openOwlApp)
    }

    fun launch(
        app: LinuxApp,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ) {
        if (app.exec == FILES_COMMAND) return openFiles(displayId = displayId)
        if (app.exec == EDIT_COMMAND) return edit(displayId = displayId)
        if (app.exec == VOICE_COMMAND) return openVoice(displayId = displayId)
        if (app.terminal) return terminal(app.exec, app.name, displayId = displayId)
        if (app.exec == TERMINAL_COMMAND && builtInTerminal) return terminal(null, app.name, displayId = displayId)
        noteLaunchDisplay(displayId)
        // Single-instance apps exit on a second launch, showing nothing. Quickshell apps (App Finder) all share the
        // app_id org.quickshell; their window title is their name.
        wm.appWindows
            .firstOrNull { (it.appId.isNotEmpty() && app.matches(it.appId)) || it.title.equals(app.name, ignoreCase = true) }
            ?.let { if (bringToFront(it)) return }
        if (app.exec == TERMINAL_COMMAND) return terminal(null, app.name, displayId = displayId)
        launchApp(app.exec, displayId)
    }

    fun showWindow(handle: String): Boolean =
        wm.windowByHandle(handle)?.let(::bringToFront)
            ?: terminalWindows[handle]?.let { bringTaskToFront(it.id) }
            ?: false

    private fun focusAgentWindow(bin: String): Boolean {
        terminalWindows.windows.lastOrNull { it.agent?.bin == bin }?.let { if (bringTaskToFront(it.id)) return true }
        val agent = AGENTS.firstOrNull { it.bin == bin }
        wm.appWindows.lastOrNull { w ->
            w.appId.contains(bin, ignoreCase = true) || (agent != null && w.title.contains(agent.name, ignoreCase = true))
        }?.let { if (bringToFront(it)) return true }
        return false
    }

    fun appOfWindow(window: XdgToplevel): LinuxApp? {
        val label = displayName(window.appId, window.title)
        val name = agentOf(window.appId, label)?.name ?: label
        return linuxApps.apps.firstOrNull { it.name == name }
    }

    fun appOfTerminal(window: TerminalWindows.Window): LinuxApp? {
        val name = window.agent?.name ?: window.name
        return linuxApps.apps.firstOrNull { it.name == name }
            ?: linuxApps.apps.firstOrNull { it.name == "Terminal" }
    }

    private fun bringToFront(window: XdgToplevel): Boolean {
        val handle = wm.handleOf(window) ?: return false
        return bringTaskToFront(handle)
    }

    private fun bringTaskToFront(handle: String): Boolean {
        val task =
            context.getSystemService(ActivityManager::class.java).appTasks.firstOrNull {
                runCatching { it.taskInfo?.baseIntent?.data?.lastPathSegment }.getOrNull() == handle
            } ?: return false
        return runCatching { task.moveToFront() }.isSuccess
    }

    fun displayName(
        appId: String,
        title: String,
    ): String {
        launchedNames[appId]?.let { return it }
        linuxApps.apps.firstOrNull { it.matches(appId) }?.let { return it.name }
        return title.ifEmpty { appId.ifEmpty { context.getString(R.string.home_linux_window) } }
    }

    fun agentOf(
        appId: String,
        name: String?,
    ): Agent? = launchedAgents[appId] ?: AGENTS.firstOrNull { it.name == name }

    fun iconNamed(name: String): ImageBitmap? = linuxApps.apps.firstOrNull { it.name == name }?.let { linuxApps.icons[it.id] }

    fun openSpotlight(
        displayId: Int = desktop.preferredExternalDisplayId(),
        caller: Context? = null,
    ) {
        if (SpotlightOverlay.isShowing) {
            SpotlightOverlay.dismiss()
            return
        }
        if (android.provider.Settings.canDrawOverlays(context) && SpotlightOverlay.show(context, this, displayId)) {
            return
        }
        val intent =
            Intent(context, SpotlightActivity::class.java)
                .setAction(SpotlightActivity.ACTION)
                .putExtra(SpotlightActivity.EXTRA_DISPLAY_ID, displayId)
        val bounds = if (displayId != Display.DEFAULT_DISPLAY) desktop.hybridLauncherBounds(displayId) else null
        desktop.startWindowActivity(intent, displayId, bounds, caller)
    }

    private fun startFeatureWindow(
        intent: Intent,
        displayId: Int,
    ) {
        if (displayId != Display.DEFAULT_DISPLAY) {
            desktop.startWindowActivity(intent, displayId, desktop.externalFreeformBounds(displayId, full = false))
        } else {
            InstantActivity.startInstantly(context, intent)
        }
    }

    fun openSettings(
        page: SettingsPage = SettingsPage.Settings,
        homePage: Int? = null,
    ) {
        InstantActivity.startInstantly(context, SettingsActivity.intent(context, page, homePage))
    }

    fun openOwlApp(
        name: String,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ) {
        if (widgets.isApp(name)) startFeatureWindow(OwlAppActivity.intent(context, name), displayId)
    }

    fun openVoice(displayId: Int = Display.DEFAULT_DISPLAY) {
        startFeatureWindow(Intent(context, VoiceActivity::class.java), displayId)
    }

    fun editByVoice(spec: WidgetSpec) {
        InstantActivity.startInstantly(context, VoiceActivity.edit(context, spec.file.name))
    }

    fun openFiles(
        path: String? = null,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ) {
        startFeatureWindow(Intent(context, FilesActivity::class.java).putExtra(FilesActivity.EXTRA_PATH, path), displayId)
    }

    fun edit(
        path: String? = null,
        done: String? = null,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ) {
        startFeatureWindow(EditorActivity.intent(context, path, done), displayId)
    }

    fun launch(
        command: String,
        onExit: () -> Unit = {},
    ) = start(command, keepChildren = false, forceProot = false, dropUid = false, onExit = onExit)

    /** Some apps' commands only start the app and exit. */
    fun launchApp(
        command: String,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ) {
        noteLaunchDisplay(displayId)
        start(command, keepChildren = true, forceProot = false, dropUid = style.style.effectiveUserMode() == "all") {}
    }

    private fun start(
        command: String,
        keepChildren: Boolean,
        forceProot: Boolean,
        dropUid: Boolean,
        onExit: () -> Unit,
    ) {
        if (!linux) {
            openSettings(SettingsPage.Linux)
            onExit()
            return
        }
        val name = LogText.command(command)
        Log.i(TAG, "launch: $name")
        thread(name = "guest-launch", isDaemon = true) {
            var lines = 0
            val tail = ArrayDeque<String>()
            val code =
                runCatching {
                    proot.run("exec $command", keepChildren, forceProot = forceProot, dropUid = dropUid) {
                        lines++
                        if (tail.size >= 40) tail.removeFirst()
                        tail.addLast(it)
                        if (BuildConfig.DEBUG) Log.i(TAG, "[${command.take(24)}] $it")
                    }
                }.getOrElse {
                    tail.addLast(it.toString())
                    -1
                }
            Log.i(TAG, "exited $code: $name, $lines lines of output")
            if (code != 0) {
                for (line in tail) Log.w(TAG, "[${command.take(24)}] $line")
                runCatching {
                    java.io.File(proot.tmpDir, "last-launch-err.log").writeText(
                        "cmd: $command\nexit: $code\n" + tail.joinToString("\n") + "\n",
                    )
                }
            }
            onExit()
        }
    }

    companion object {
        private const val TAG = "runtime"
        private const val SETUP_DONE = "setup_done"
        private const val LINUX_STOPPED = "linux_stopped"
    }
}
