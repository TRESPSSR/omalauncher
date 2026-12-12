package dev.omalauncher.ui.settings

import dev.omalauncher.ui.LocalPanelScrollEnd
import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.omalauncher.Runtime
import dev.omalauncher.R
import dev.omalauncher.system.ScreenLock
import dev.omalauncher.linux.KernelSu
import dev.omalauncher.linux.AGENTS
import dev.omalauncher.linux.DesktopManager
import dev.omalauncher.linux.JobState
import dev.omalauncher.linux.LinuxState
import dev.omalauncher.theme.Style
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import dev.omalauncher.system.hasPermission
import dev.omalauncher.ui.BracketAction
import dev.omalauncher.ui.JobLog
import dev.omalauncher.ui.Mono
import dev.omalauncher.ui.OverlayPanel
import dev.omalauncher.ui.Palette
import dev.omalauncher.ui.ReadingWidth
import dev.omalauncher.ui.TextSize
import dev.omalauncher.ui.card
import dev.omalauncher.ui.passesKeys
import dev.omalauncher.ui.takesPassedKeys

@Composable
fun LinuxScreen(
    runtime: Runtime,
    onDismiss: () -> Unit,
    onSnapshots: () -> Unit = {},
) {
    val state by runtime.bootstrap.state.collectAsState()
    OverlayPanel(stringResource(R.string.linux_title), onDismiss, contentWidth = ReadingWidth, scrollsUnderBars = true) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(LocalPanelScrollEnd.current).padding(horizontal = 4.dp)) {
            when (val s = state) {
                LinuxState.Checking -> BasicText(stringResource(R.string.settings_checking), style = Mono.copy(color = Palette.muted))
                LinuxState.NotInstalled -> InstallOffer(runtime)
                is LinuxState.Installing, is LinuxState.Failed -> LinuxProgress(s, runtime.bootstrap.chosenAgents, runtime::retryLinux, runtime::cancelLinux.takeIf { runtime.bootstrap.cancellable })
                LinuxState.Installed -> Installed(runtime, onSnapshots)
                LinuxState.Removing -> BasicText(stringResource(R.string.linux_removing), style = Mono.copy(color = Palette.accent))
            }
        }
    }
}

/**
 * Android 13+ asks to post notifications. Its answer may never come back: on the welcome screen, becoming the home app
 * moves home to a new task, away from the dialog.
 */
@Composable
fun rememberLinuxInstall(runtime: Runtime): (List<String>) -> Unit {
    val context = LocalContext.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    return { bins ->
        runtime.installLinux(AGENTS.filter { it.bin in bins })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !context.hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            ask.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@Composable
private fun InstallOffer(runtime: Runtime) {
    var picked by rememberSaveable { mutableStateOf(listOf(AGENTS.first().bin)) }
    val install = rememberLinuxInstall(runtime)
    BasicText(stringResource(R.string.linux_offer_title), style = Mono.copy(fontSize = TextSize.Large))
    Spacer(Modifier.height(8.dp))
    BasicText(
        stringResource(R.string.linux_offer_body),
        style = Mono.copy(color = Palette.muted, fontSize = TextSize.Small),
    )
    Spacer(Modifier.height(16.dp))
    PrimaryButton(if (picked.isEmpty()) stringResource(R.string.linux_install) else pluralStringResource(R.plurals.linux_install_with_agents, picked.size, picked.size), Modifier.takesPassedKeys().passesKeys()) {
        install(picked)
    }
    Spacer(Modifier.height(24.dp))
    AgentPicker(picked) { bin -> picked = if (bin in picked) picked - bin else picked + bin }
}

@Composable
private fun Installed(
    runtime: Runtime,
    onSnapshots: () -> Unit,
) {
    var size by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(Unit) { size = withContext(Dispatchers.IO) { diskUsage(runtime.proot.rootfs) } }
    var confirm by remember { mutableStateOf(false) }
    Row(
        Modifier.card(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            BasicText(stringResource(R.string.linux_arch), style = Mono.copy(fontSize = TextSize.Item))
            BasicText(
                stringResource(R.string.linux_installed_size, size?.let(::formatSize) ?: stringResource(R.string.linux_measuring)),
                style = Mono.copy(color = Palette.muted, fontSize = TextSize.Small),
            )
        }
    }
    Spacer(Modifier.height(8.dp))
    RunningRow(runtime)
    Spacer(Modifier.height(8.dp))
    SnapshotsRow(runtime, onSnapshots)
    if (runtime.gpu.supported && !runtime.linuxStopped) {
        Spacer(Modifier.height(8.dp))
        GpuRow(runtime)
    }
    if (!runtime.linuxStopped) {
        Spacer(Modifier.height(8.dp))
        DesktopRow(runtime)
    }
    Spacer(Modifier.height(8.dp))
    KsuChrootRow(runtime)
    Spacer(Modifier.height(8.dp))
    CpuPinningRow(runtime)
    Spacer(Modifier.height(16.dp))
    val ask = remember { FocusRequester() }
    val cancel = remember { FocusRequester() }
    if (!confirm) {
        BracketAction(stringResource(R.string.linux_remove), Palette.red, Modifier.focusRequester(ask).passesKeys(cancel)) { confirm = true }
    } else {
        Column(
            Modifier.card(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BasicText(stringResource(R.string.linux_remove_ask), style = Mono.copy(color = Palette.red))
            BasicText(
                stringResource(R.string.linux_remove_body),
                style = Mono.copy(color = Palette.muted, fontSize = TextSize.Small),
            )
            Row {
                BracketAction(stringResource(R.string.linux_remove_confirm), Palette.red, Modifier.passesKeys(), runtime::removeLinux)
                BracketAction(stringResource(R.string.linux_cancel), Palette.muted, Modifier.focusRequester(cancel).passesKeys(ask)) { confirm = false }
            }
        }
    }
}

@Composable
private fun RunningRow(runtime: Runtime) {
    val stopped = runtime.linuxStopped
    val running = runtime.linuxRunning
    val restarting = runtime.linuxRestarting
    var asked by remember { mutableStateOf(false) }
    val confirm = asked && running && !stopped && !restarting
    Column(Modifier.card(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                BasicText(stringResource(R.string.linux_session_title), style = Mono.copy(fontSize = TextSize.Item))
                val status =
                    when {
                        restarting -> R.string.linux_session_restarting
                        stopped -> R.string.linux_session_stopped
                        running -> R.string.linux_session_running
                        else -> R.string.linux_session_starting
                    }
                BasicText(
                    stringResource(status),
                    style = Mono.copy(color = if (running && !restarting) Palette.green else Palette.muted, fontSize = TextSize.Small),
                )
            }
            val passed = Modifier.takesPassedKeys().passesKeys()
            when {
                restarting -> {}
                stopped -> BracketAction(stringResource(R.string.linux_start), Palette.accent, passed, runtime::startLinux)
                running && !confirm -> {
                    BracketAction(stringResource(R.string.linux_restart), Palette.accent, passed, runtime::restartLinux)
                    BracketAction(stringResource(R.string.linux_stop), Palette.red, passed) { asked = true }
                }
            }
        }
        if (confirm) {
            BasicText(stringResource(R.string.linux_stop_ask), style = Mono.copy(color = Palette.red))
            BasicText(
                stringResource(R.string.linux_stop_body),
                style = Mono.copy(color = Palette.muted, fontSize = TextSize.Small),
            )
            Row {
                BracketAction(stringResource(R.string.linux_stop_confirm), Palette.red, Modifier.takesPassedKeys().passesKeys()) {
                    asked = false
                    runtime.stopLinux()
                }
                BracketAction(stringResource(R.string.linux_cancel), Palette.muted, Modifier.passesKeys()) { asked = false }
            }
        }
    }
}

@Composable
private fun GpuRow(runtime: Runtime) {
    val gpu = runtime.gpu
    val state = gpu.state
    val status =
        when {
            state is JobState.Working -> stringResource(R.string.linux_job_working, stringResource(state.action))
            gpu.active -> stringResource(R.string.linux_gpu_on, gpu.device ?: "GPU")
            gpu.wanted && state is JobState.Failed -> stringResource(R.string.linux_gpu_off_failed)
            gpu.wanted -> stringResource(R.string.linux_gpu_waiting)
            state is JobState.Failed -> stringResource(R.string.linux_gpu_failed)
            else -> stringResource(R.string.linux_gpu_offer, gpu.driverLabel)
        }
    Column(Modifier.card()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                BasicText(stringResource(R.string.linux_gpu_title), style = Mono.copy(fontSize = TextSize.Item))
                BasicText(
                    status,
                    style = Mono.copy(color = if (gpu.active) Palette.green else Palette.muted, fontSize = TextSize.Small),
                )
            }
            val passed = Modifier.takesPassedKeys().passesKeys()
            when {
                state is JobState.Working -> {}
                gpu.wanted -> {
                    if (state is JobState.Failed) BracketAction(stringResource(R.string.linux_retry), Palette.accent, passed) { runtime.setGpu(true) }
                    BracketAction(stringResource(R.string.linux_gpu_turn_off), Palette.red, passed) { runtime.setGpu(false) }
                }
                else -> BracketAction(stringResource(R.string.linux_gpu_turn_on), Palette.accent, passed) { runtime.setGpu(true) }
            }
        }
        JobLog(state)
    }
}

@Composable
private fun KsuChrootRow(runtime: Runtime) {
    val proot = runtime.proot
    val on = proot.ksuChroot
    var granted by remember { mutableStateOf(false) }
    LaunchedEffect(on) { granted = withContext(Dispatchers.IO) { KernelSu.chrootCapable(force = true) } }
    val statusRes =
        when {
            on && granted -> R.string.linux_ksu_active
            on -> R.string.linux_ksu_waiting
            else -> R.string.linux_ksu_off
        }
    val statusColor =
        when {
            on && granted -> Palette.green
            on -> Palette.accent
            else -> Palette.muted
        }
    Column(Modifier.card(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                BasicText(stringResource(R.string.linux_ksu_title), style = Mono.copy(fontSize = TextSize.Item))
                BasicText(stringResource(statusRes), style = Mono.copy(color = statusColor, fontSize = TextSize.Small))
            }
            val passed = Modifier.takesPassedKeys().passesKeys()
            if (on) {
                BracketAction(stringResource(R.string.linux_gpu_turn_off), Palette.red, passed) { proot.changeKsuChroot(false) }
            } else {
                BracketAction(stringResource(R.string.linux_gpu_turn_on), Palette.accent, passed) { proot.changeKsuChroot(true) }
            }
        }
        if (proot.ksuActive) {
            val userMode = runtime.style.style.effectiveUserMode()
            val nextUserMode =
                when (userMode) {
                    "off" -> "terminals"
                    "terminals" -> "all"
                    else -> "off"
                }
            val userModeLabel =
                when (userMode) {
                    "terminals" -> R.string.linux_user_mode_terminals
                    "all" -> R.string.linux_user_mode_all
                    else -> R.string.linux_user_mode_off
                }
            val userModeColor = if (userMode == "off") Palette.muted else Palette.green
            val bridgePolicy = runtime.style.style[Style.LINUX_HOST_BRIDGE_POLICY]
            val nextBridgePolicy =
                when (bridgePolicy) {
                    "confirm" -> "root-only"
                    "root-only" -> "open"
                    else -> "confirm"
                }
            val bridgePolicyLabel =
                when (bridgePolicy) {
                    "root-only" -> R.string.linux_host_bridge_root_only
                    "open" -> R.string.linux_host_bridge_open
                    else -> R.string.linux_host_bridge_confirm
                }
            val bridgePolicyColor =
                when (bridgePolicy) {
                    "open" -> Palette.red
                    "root-only" -> Palette.green
                    else -> Palette.accent
                }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                BracketAction(
                    stringResource(userModeLabel),
                    userModeColor,
                    Modifier.passesKeys(),
                ) {
                    runtime.style.update { it.with(Style.LINUX_USER_MODE, nextUserMode).with(Style.TERMINAL_USER_MODE, false) }
                }
                BracketAction(
                    stringResource(bridgePolicyLabel),
                    bridgePolicyColor,
                    Modifier.passesKeys(),
                ) {
                    runtime.style.update { it.with(Style.LINUX_HOST_BRIDGE_POLICY, nextBridgePolicy) }
                }
            }
        }
    }
}

@Composable
private fun CpuPinningRow(runtime: Runtime) {
    val proot = runtime.proot
    val on = proot.cpuPinning
    Row(Modifier.card(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            BasicText(stringResource(R.string.linux_cpu_pinning_title), style = Mono.copy(fontSize = TextSize.Item))
            BasicText(
                stringResource(if (on) R.string.linux_cpu_pinning_on else R.string.linux_cpu_pinning_off),
                style = Mono.copy(color = if (on) Palette.green else Palette.muted, fontSize = TextSize.Small),
            )
        }
        val passed = Modifier.takesPassedKeys().passesKeys()
        if (on) {
            BracketAction(stringResource(R.string.linux_gpu_turn_off), Palette.red, passed) { proot.changeCpuPinning(false) }
        } else {
            BracketAction(stringResource(R.string.linux_gpu_turn_on), Palette.accent, passed) { proot.changeCpuPinning(true) }
        }
    }
}

@Composable
private fun DesktopRow(runtime: Runtime) {
    val context = LocalContext.current
    val desktop = runtime.desktop
    var resumeTick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        resumeTick++
        onPauseOrDispose {}
    }
    LaunchedEffect(Unit) {
        desktop.refreshDisplays()
        withContext(Dispatchers.IO) { desktop.recheckInstalled() }
    }
    val ext = desktop.externalDisplays.firstOrNull()
    val installState = desktop.installState
    val active = desktop.running
    val installed = desktop.installed
    val shortcutOn = remember(resumeTick) { ScreenLock.on || ScreenLock.isEnabled(context) }
    val overlayOn = remember(resumeTick) { Settings.canDrawOverlays(context) }
    val autoStart = runtime.style.style[Style.DESKTOP_AUTO_START]
    val scalePref = runtime.style.style[Style.DESKTOP_SCALE]
    val effectiveHz =
        if (active) {
            desktop.activeRefreshRate.roundToInt()
        } else {
            ext?.let { DesktopManager.pickMode(it, 0)?.refreshRate?.roundToInt() ?: it.refreshRate.roundToInt() }
                ?: 60
        }
    val activeScaleText = DesktopManager.formatScale(desktop.activeEffectiveScale)
    val status =
        when {
            installState is JobState.Working -> stringResource(R.string.linux_job_working, stringResource(installState.action))
            active && ext != null && desktop.activeDisplayId == ext.id ->
                stringResource(R.string.linux_desktop_running_hdmi, ext.name, ext.width, ext.height, effectiveHz, activeScaleText)
            active -> stringResource(R.string.linux_desktop_running_phone, activeScaleText)
            !installed -> stringResource(R.string.linux_desktop_not_installed)
            desktop.lastError != null -> desktop.lastError.orEmpty()
            ext != null -> stringResource(R.string.linux_desktop_connected, ext.name, ext.width, ext.height, effectiveHz)
            else -> stringResource(R.string.linux_desktop_ready)
        }
    val statusColor =
        when {
            active -> Palette.green
            desktop.lastError != null || installState is JobState.Failed -> Palette.red
            ext != null && installed -> Palette.accent
            else -> Palette.muted
        }
    Column(Modifier.card(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                BasicText(stringResource(R.string.linux_desktop_title), style = Mono.copy(fontSize = TextSize.Item))
                BasicText(status, style = Mono.copy(color = statusColor, fontSize = TextSize.Small))
            }
            val passed = Modifier.takesPassedKeys().passesKeys()
            when {
                installState is JobState.Working -> {}
                !installed -> BracketAction(stringResource(R.string.linux_desktop_install), Palette.accent, passed, desktop::installPackages)
                active -> BracketAction(stringResource(R.string.linux_stop), Palette.red, passed, desktop::stop)
                else -> BracketAction(stringResource(R.string.linux_start), Palette.accent, passed) { desktop.start() }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            BracketAction(stringResource(R.string.linux_desktop_open_apps), Palette.accent, Modifier.passesKeys()) {
                runtime.openSpotlight()
            }
            BracketAction(
                stringResource(if (shortcutOn) R.string.linux_desktop_shortcut_on else R.string.linux_desktop_shortcut_off),
                if (shortcutOn) Palette.green else Palette.muted,
                Modifier.passesKeys(),
            ) {
                runCatching { context.startActivity(ScreenLock.settings()) }
            }
            BracketAction(
                stringResource(if (overlayOn) R.string.linux_desktop_overlay_on else R.string.linux_desktop_overlay_off),
                if (overlayOn) Palette.green else Palette.muted,
                Modifier.passesKeys(),
            ) {
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")),
                    )
                }.onFailure {
                    runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)) }
                }
            }
            if (installed) {
                BracketAction(
                    stringResource(if (autoStart) R.string.linux_desktop_auto_on else R.string.linux_desktop_auto_off),
                    if (autoStart) Palette.green else Palette.muted,
                    Modifier.passesKeys(),
                ) { runtime.style.update { it.with(Style.DESKTOP_AUTO_START, !autoStart) } }
                val scaleLabel =
                    if (scalePref <= 0.0) {
                        stringResource(R.string.linux_desktop_scale_auto)
                    } else {
                        stringResource(R.string.linux_desktop_scale_value, DesktopManager.formatScale(scalePref))
                    }
                BracketAction(scaleLabel, Palette.accent, Modifier.passesKeys()) {
                    val presets = DesktopManager.SCALE_PRESETS
                    val idx = presets.indexOfFirst { abs(it - scalePref) < 0.05 }
                    val next = presets[(idx + 1) % presets.size]
                    desktop.setScale(next)
                }
                if (KernelSu.available()) {
                    val maxTasks = runtime.style.style[Style.DESKTOP_MAX_TASKS]
                    val maxLabel =
                        if (maxTasks <= 0) {
                            stringResource(R.string.linux_desktop_max_tasks_auto)
                        } else {
                            stringResource(R.string.linux_desktop_max_tasks_value, maxTasks)
                        }
                    BracketAction(maxLabel, Palette.accent, Modifier.passesKeys()) {
                        val presets = DesktopManager.MAX_TASK_PRESETS
                        val idx = presets.indexOf(maxTasks).coerceAtLeast(0)
                        val next = presets[(idx + 1) % presets.size]
                        desktop.setMaxTasks(next)
                    }
                }
            }
        }
        BasicText(
            stringResource(R.string.linux_desktop_hint),
            style = Mono.copy(color = Palette.muted, fontSize = TextSize.Small),
        )
        JobLog(installState)
    }
}

/** The rootfs is full of absolute guest links. */
private fun diskUsage(dir: File): Long {
    var total = 0L
    runCatching {
        Files.walkFileTree(
            dir.toPath(),
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (attrs.isRegularFile) total += attrs.size()
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: Path,
                    exc: IOException,
                ) = FileVisitResult.CONTINUE
            },
        )
    }
    return total
}

private fun formatSize(bytes: Long): String =
    if (bytes >= 1L shl 30) "%.1f GB".format(bytes / (1L shl 30).toDouble()) else "${bytes shr 20} MB"
