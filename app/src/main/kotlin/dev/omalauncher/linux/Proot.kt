package dev.omalauncher.linux

import android.content.Context
import android.os.Process
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import dev.omalauncher.storage.LauncherData
import dev.omalauncher.storage.PhoneStorage
import dev.omalauncher.upgrade.Managed
import dev.omalauncher.upgrade.Policy
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import kotlin.concurrent.thread

class Proot(
    private val context: Context,
) {
    private val nativeDir = File(context.applicationInfo.nativeLibraryDir)
    val filesDir: File = context.filesDir
    val rootfs = File(filesDir, "arch")
    val tmpDir = File(filesDir, "tmp")

    val runtimeDir = File(filesDir, "xdg")
    val chrootStateDir = File(filesDir, "chroot-state")
    val waylandSocket = File(runtimeDir, "wayland-0")
    val keymap = File(filesDir, "keymap.xkb")

    val home = File(rootfs, "root")
    val applications = File(home, ".local/share/applications")
    val launcherConfig = File(home, ".config/omalauncher")

    /**
     * A listable stand-in for /sys: apps may only read /sys/devices/system/cpu,
     * and tools like btop abort when they can't walk the directories above it.
     */
    private val sysDir = File(filesDir, "sys")

    /** Stand-ins for /proc files Android hides from apps. */
    val procShim = ProcShim(File(filesDir, "proc"))

    @Volatile var graphicsEnv: List<String> = SOFTWARE_ENV

    private val prefs = LauncherData.prefs(context)

    var cpuPinning by mutableStateOf(prefs.getBoolean(CPU_PINNING, true))
        private set

    fun changeCpuPinning(on: Boolean) {
        cpuPinning = on
        prefs.edit { putBoolean(CPU_PINNING, on) }
    }

    private val chrootScript = File(filesDir, "enter_chroot.sh")

    var ksuChroot by mutableStateOf(prefs.getBoolean(KSU_CHROOT, false))
        private set

    val ksuActive: Boolean get() = ksuChroot && chrootScript.isFile && KernelSu.chrootCapable()

    fun changeKsuChroot(on: Boolean) {
        ksuChroot = on
        prefs.edit().putBoolean(KSU_CHROOT, on).apply()
        if (on) {
            thread(name = "ksu-grant", isDaemon = true) {
                runCatching {
                    installChrootScript()
                    if (KernelSu.available(force = true)) KernelSu.grantAppPrivileges(context.packageName)
                }.onFailure { Log.w("proot", "ksu-grant", it) }
            }
        }
    }

    @Volatile var stopped = false

    private val fastLaneSource = File(nativeDir, "libfastpath.so")
    private val fastLane = File(rootfs, FAST_LANE.removePrefix("/"))

    /**
     * Where proot keeps the files behind hard links, which Android denies apps: each link is a symlink into here
     * (--link2symlink, PROOT_L2S_DIR). Without it they sit next to the link, and a program that links a directory
     * entry by entry (uv out of its cache) trips over them; links made before stay where they are and keep working
     * (patches/proot/0004). Inside the rootfs, so they are on its filesystem and go when it does.
     */
    private val linkStore = File(rootfs, "var/lib/proot/l2s")

    private val sharedConfigBinds =
        listOf(
            "$SHARED_CONFIG/widgets" to LauncherData.widgetsDir(context),
            "$SHARED_CONFIG/style" to LauncherData.styleDir(context),
            "$SHARED_CONFIG/home" to LauncherData.homeDir(context),
        )

    private val dataBinds =
        listOf(
            "$GUEST_HOME/.local/share/omarchy" to LauncherData.omarchyDir(context),
            "$GUEST_HOME/.config/omalauncher/widgets" to LauncherData.widgetsDir(context),
            "$GUEST_HOME/.config/omalauncher/style" to LauncherData.styleDir(context),
            "$GUEST_HOME/.config/omalauncher/home" to LauncherData.homeDir(context),
            "$GUEST_HOME/.config/omarchy/themes" to LauncherData.userThemesDir(context),
            "$GUEST_HOME/.config/omarchy/backgrounds" to LauncherData.userBackgroundsDir(context),
        )

    /**
     * Android's Chinese, Japanese and Korean font, which the guest has none of (Arch's is ~300 MB).
     * Absent on some devices; the guest then goes without, as before.
     */
    private val cjkFont = File("/system/fonts/NotoSansCJK-Regular.ttc")

    private val fixedBinds = listOf("/tmp" to tmpDir, "/dev/shm" to tmpDir, GUEST_RUNTIME_DIR to runtimeDir) + dataBinds

    private val storageBinds = if (PhoneStorage.supported()) listOf(PhoneStorage.GUEST to PhoneStorage.root) else emptyList()

    private val binds = fixedBinds + storageBinds

    /** Android's CJK font is the one file bound: the rootfs has only its empty stand-in, which the built-in terminal failed to read as a font. */
    fun hostFile(guestPath: String): File {
        if (guestPath == GUEST_CJK_FONT && cjkFont.isFile) return cjkFont
        for ((guest, host) in binds + sharedConfigBinds) {
            if (guestPath == guest || guestPath.startsWith("$guest/")) return File(host, guestPath.removePrefix(guest).removePrefix("/"))
        }
        return File(rootfs, guestPath.removePrefix("/"))
    }

    private val visible by lazy { (listOf(rootfs) + (binds + sharedConfigBinds).map { it.second }).map { it.canonicalFile } }

    fun guestVisible(real: File) = visible.any { real.startsWith(it) }

    private val storageMount get() = File(rootfs, PhoneStorage.GUEST.removePrefix("/"))

    val guestFs by lazy { GuestFs(::hostFile, ::guestVisible) }

    /**
     * Where a guest path that Linux or a widget names is on the Android side, as the guest sees it:
     * `..` stops at /, links are followed inside the guest. Null for a link in a loop or out of the
     * guest, so no path reaches the launcher's own files ([hostFile] is for paths of our own).
     */
    fun guestFile(guestPath: String): File? = runCatching { guestFs.host(guestPath) }.getOrNull()

    fun guestPath(host: File): String? {
        for ((guest, dir) in binds + sharedConfigBinds) {
            if (host.startsWith(dir)) return (guest + "/" + host.relativeTo(dir).path).trimEnd('/')
        }
        return if (host.startsWith(rootfs)) "/" + host.relativeTo(rootfs).path else null
    }

    /** Call once, before any guest runs. */
    fun prepare() {
        installChrootScript()
        chrootStateDir.mkdirs()
        runCatching { android.system.Os.chmod(chrootStateDir.path, "700".toInt(8)) }
        val useKsu = ksuChroot && KernelSu.chrootCapable(force = true)
        if (useKsu) {
            thread(name = "ksu-grant", isDaemon = true) {
                runCatching { KernelSu.grantAppPrivileges(context.packageName) }.onFailure { Log.w("proot", "ksu-grant", it) }
            }
            clearContentsRootSafe(tmpDir)
            clearContentsRootSafe(runtimeDir)
        } else {
            discardTmp()
            clearContents(runtimeDir)
            runtimeDir.mkdirs()
        }
        // proot skips a bind whose host directory is missing, and the guest would then write into the rootfs.
        // The empty mount points make the bound directories show up in listings of their parents.
        if (rootfs.isDirectory) migrateSharedConfig(rootfs)
        for ((guest, host) in dataBinds + sharedConfigBinds) {
            host.mkdirs()
            if (rootfs.isDirectory) File(rootfs, guest.removePrefix("/")).mkdirs()
        }
        // Its mount point, so / lists it; Android 10 has none (an empty one is all that's left there).
        if (rootfs.isDirectory) storageMount.let { if (PhoneStorage.supported()) it.mkdirs() else it.delete() }
        runCatching { releasePacman() }.onFailure { Log.w("proot", "releasePacman", it) }
        // An empty stand-in, so fontconfig lists the bound font when it reads the directory.
        if (rootfs.isDirectory) {
            runCatching {
                val stub = File(rootfs, GUEST_CJK_FONT.removePrefix("/"))
                if (cjkFont.isFile) {
                    stub.parentFile?.mkdirs()
                    if (!stub.exists()) stub.createNewFile()
                } else {
                    stub.delete()
                }
            }.onFailure { Log.w("proot", "cjk font stub", it) }
        }
        for (sub in listOf("devices/system/cpu", "class", "block", "bus", "dev", "fs", "kernel")) File(sysDir, sub).mkdirs()
        // The stand-in was bound over /usr/bin/bwrap, which left proot's empty mount point there; no package owned
        // it, so pacman refused to install bubblewrap and everything needing it (glycin, so GTK apps). A real
        // bwrap is never empty.
        File(rootfs, "usr/bin/bwrap").takeIf { it.isFile && it.length() == 0L }?.delete()
        File(filesDir, "bwrap-shim").delete()
    }

    private fun releasePacman() {
        File(rootfs, "var/lib/pacman/db.lck").delete()
        Pacman.dropUnfinished(File(rootfs, "var/lib/pacman/local")).takeIf { it.isNotEmpty() }?.let { Log.w("proot", "unfinished pacman entries dropped: $it") }
    }

    fun stop() {
        stopped = true
        killAll()
        releasePacman()
    }

    private val discardedTmp = File(filesDir, "tmp-discarded")

    private fun discardTmp() {
        discardedTmp.mkdirs()
        if (tmpDir.exists() && !tmpDir.renameTo(File(discardedTmp, System.nanoTime().toString()))) {
            runCatching { LauncherData.deleteTree(tmpDir) }
        }
        tmpDir.mkdirs()
        thread(name = "tmp-discard", isDaemon = true) {
            runCatching { LauncherData.deleteTree(discardedTmp) }.onFailure { Log.w("proot", "old /tmp", it) }
        }
    }

    /**
     * The bwrap stand-in (assets/bwrap-shim.sh): user namespaces are unavailable under proot, so the real one
     * fails. glycin and Codex look for bwrap on PATH, where /usr/local/bin precedes the package's /usr/bin.
     */
    fun managed(): List<Managed> =
        listOf(
            Managed.asset(context, "bwrap-shim.sh", File(rootfs, "usr/local/bin/bwrap"), Policy.Owned, executable = true),
            Managed.asset(context, "android-su.sh", File(rootfs, "usr/local/bin/android-su"), Policy.Owned, executable = true),
            Managed.asset(context, "user/oma-elevated", File(rootfs, "usr/local/lib/oma-user/oma-elevated"), Policy.Owned, executable = true),
            Managed.asset(context, "user/oma-sudo", File(rootfs, "usr/local/lib/oma-user/oma-sudo"), Policy.Owned, executable = true),
            Managed.asset(context, "user/oma-term", File(rootfs, "usr/local/bin/oma-term"), Policy.Owned, executable = true),
            Managed.asset(context, "user/oma-launch", File(rootfs, "usr/local/bin/oma-launch"), Policy.Owned, executable = true),
            Managed.asset(context, "user/oma-chromium", File(rootfs, "usr/local/bin/oma-chromium"), Policy.Owned, executable = true),
            Managed.asset(context, "user/90-oma-chrome-sandbox.hook", File(rootfs, "etc/pacman.d/hooks/90-oma-chrome-sandbox.hook"), Policy.Owned),
            Managed.asset(context, "user/sudo", File(rootfs, "usr/local/bin/sudo"), Policy.Owned, executable = true),
        ) +
            if (fastLaneSource.isFile) listOf(Managed(fastLane, Policy.Owned) { fastLaneSource.readBytes() }) else emptyList()

    internal fun ensureChrootScript() = installChrootScript()

    private fun installChrootScript() {
        runCatching {
            val bytes = context.assets.open("enter_chroot.sh").use { it.readBytes() }
            if (!chrootScript.isFile || !chrootScript.readBytes().contentEquals(bytes)) {
                chrootScript.writeBytes(bytes)
            }
            chrootScript.setExecutable(true, false)
        }.onFailure { Log.w("proot", "enter_chroot.sh", it) }
    }

    private fun clearContentsRootSafe(dir: File) {
        dir.mkdirs()
        val path = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
        val filesRoot = runCatching { filesDir.canonicalPath }.getOrDefault(filesDir.absolutePath)
        if (path.startsWith("$filesRoot/") && path != filesRoot && KernelSu.available()) {
            val q = shellQuote(path)
            KernelSu.exec("find $q -mindepth 1 -maxdepth 1 -exec rm -rf {} + 2>/dev/null || true", timeoutSeconds = 10)
        }
        clearContents(dir)
    }

    private fun clearContents(dir: File) {
        dir.mkdirs()
        dir.listFiles()?.forEach { child ->
            runCatching { LauncherData.deleteTree(child) }
        }
    }

    internal fun ksuCommand(
        script: String,
        dropUid: Boolean = false,
    ): List<String> {
        if (!chrootScript.isFile) installChrootScript()
        val rootPath = runCatching { rootfs.canonicalPath }.getOrDefault(rootfs.absolutePath)
        val tmpPath = runCatching { tmpDir.canonicalPath }.getOrDefault(tmpDir.absolutePath)
        val runPath = runCatching { runtimeDir.canonicalPath }.getOrDefault(runtimeDir.absolutePath)
        val statePath = runCatching { chrootStateDir.canonicalPath }.getOrDefault(chrootStateDir.absolutePath)
        val storagePath = if (PhoneStorage.supported()) PhoneStorage.root.absolutePath else ""
        val fontPath = if (cjkFont.isFile) cjkFont.absolutePath else ""
        val bindsArg =
            dataBinds.joinToString("\n") { (guest, host) ->
                val hostReal = runCatching { host.canonicalPath }.getOrDefault(host.absolutePath)
                "$hostReal:$guest"
            }
        val envPrefix =
            listOf(
                "OMALAUNCHER_TZ=${shellQuote(java.util.TimeZone.getDefault().id)}",
                "OMALAUNCHER_EDITOR=${shellQuote(EDIT_COMMAND)}",
                "OMALAUNCHER_DBUS=${shellQuote(SessionBus.ADDRESS)}",
                "OMALAUNCHER_WAYLAND=${shellQuote(waylandSocket.name)}",
                "OMALAUNCHER_GRAPHICS_ENV=${shellQuote(graphicsEnv.joinToString("\n"))}",
                "OMALAUNCHER_CHROOT_STATE_DIR=${shellQuote(statePath)}",
                "OMALAUNCHER_RUN_AS_ALARM=${if (dropUid) "1" else "0"}",
            ).joinToString(" ")
        val inner =
            "export $envPrefix; exec /system/bin/sh ${shellQuote(chrootScript.absolutePath)} " +
                listOf(
                    rootPath,
                    tmpPath,
                    runPath,
                    Process.myUid().toString(),
                    storagePath,
                    fontPath,
                    bindsArg,
                    script,
                ).joinToString(" ", transform = ::shellQuote)
        return KernelSu.suCommand(inner, mountMaster = true)
    }

    internal fun ksuUnmountAll() {
        unmountAllUnder(rootfs)
    }

    internal fun unmountAllUnder(target: File = rootfs): Boolean {
        if (!KernelSu.available() || !target.exists()) return true
        val rootCanonical = runCatching { target.canonicalPath }.getOrDefault(target.absolutePath).trimEnd('/')
        val rootAbsolute = target.absolutePath.trimEnd('/')
        if (rootCanonical.isEmpty() || rootAbsolute.isEmpty()) return false
        val q1 = shellQuote(rootCanonical)
        val q2 = shellQuote(rootAbsolute)
        val script =
            "r=$q1; r2=$q2; " +
                "list_pids() { " +
                "for p in /proc/[0-9]*; do " +
                "pid=\${p#/proc/}; [ \"\$pid\" = \"\$\$\" ] && continue; " +
                "pr=\$(readlink \"\$p/root\" 2>/dev/null); pc=\$(readlink \"\$p/cwd\" 2>/dev/null); " +
                "case \"\$pr\" in \"\$r\"|\"\$r\"/*|\"\$r2\"|\"\$r2\"/*) printf '%s ' \"\$pid\"; continue ;; esac; " +
                "case \"\$pc\" in \"\$r\"|\"\$r\"/*|\"\$r2\"|\"\$r2\"/*) printf '%s ' \"\$pid\" ;; esac; " +
                "done; }; " +
                "pids=\$(list_pids); " +
                "if [ -n \"\$pids\" ]; then " +
                "kill -TERM \$pids 2>/dev/null || true; " +
                "for _ in 1 2 3 4 5; do " +
                "pids=\$(list_pids); [ -z \"\$pids\" ] && break; sleep 0.2; " +
                "done; " +
                "[ -n \"\$pids\" ] && kill -9 \$pids 2>/dev/null || true; sleep 0.2; " +
                "fi; " +
                "sync 2>/dev/null || true; " +
                "unmount_pass() { " +
                "while read -r _i _p _d _rt m _rs; do " +
                "case \"\$m\" in \"\$r\"|\"\$r\"/*|\"\$r2\"|\"\$r2\"/*) printf '%06d %s\\n' \"\${#m}\" \"\$m\" ;; esac; " +
                "done < /proc/self/mountinfo | sort -r | " +
                "while read -r _len m; do umount \"\$m\" 2>/dev/null || true; done; }; " +
                "has_mounts() { " +
                "while read -r _i _p _d _rt m _rs; do " +
                "case \"\$m\" in \"\$r\"|\"\$r\"/*|\"\$r2\"|\"\$r2\"/*) return 0 ;; esac; " +
                "done < /proc/self/mountinfo; return 1; }; " +
                "unmount_pass; " +
                "if has_mounts; then sleep 0.2; unmount_pass; fi; " +
                "rem=0; while read -r _i _p _d _rt m _rs; do " +
                "case \"\$m\" in \"\$r\"|\"\$r\"/*|\"\$r2\"|\"\$r2\"/*) printf 'STILL_MOUNTED:%s\\n' \"\$m\"; rem=1 ;; esac; " +
                "done < /proc/self/mountinfo; " +
                "[ \"\$rem\" -eq 0 ]"
        val res = runCatching { KernelSu.exec(script, timeoutSeconds = 20, mountMaster = true) }.getOrNull()
        if (res == null || !res.ok) {
            Log.w("proot", "unmountAllUnder($rootCanonical) failed: ${res?.output?.takeLast(300)}")
            return false
        }
        return true
    }

    private fun command(
        script: String,
        keepChildren: Boolean,
        useKsu: Boolean,
        dropUid: Boolean,
    ): List<String> {
        if (useKsu) return ksuCommand(script, dropUid)
        return listOf(File(nativeDir, "libproot.so").path) +
            (if (keepChildren) emptyList() else listOf("--kill-on-exit")) +
            listOf("--link2symlink", "-0", "-r", rootfs.path) +
            procShim.binds.flatMap { (guest, host) -> listOf("-b", "${host.path}:$guest") } +
            listOf(
                "-b", "/dev",
                "-b", "/proc",
                "-b", "${sysDir.path}:/sys",
                "-b", "/sys/devices/system/cpu",
            ) + (if (cjkFont.isFile) listOf("-b", "${cjkFont.path}:$GUEST_CJK_FONT") else emptyList()) +
            binds.flatMap { (guest, host) -> listOf("-b", "${host.path}:$guest") } +
            listOf(
                "-w", GUEST_HOME,
                "/usr/bin/env", "-i",
                "HOME=$GUEST_HOME",
                "USER=root",
                "LANG=C.UTF-8",
                "TZ=${java.util.TimeZone.getDefault().id}",
                "TERM=xterm-256color",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/bin:/usr/sbin:/root/.local/bin:/root/.local/share/mise/shims",
                // mise's default npm installer hardlinks packages out of its store in ~/.cache/mise; under proot
                // (--link2symlink) those become symlinks into the store, and `mise cache clear` after installs and
                // updates then breaks them (Grok: "no platform binary installed"). npm copies the files.
                "MISE_NPM_PACKAGE_MANAGER=npm",
                "DISABLE_AUTOUPDATER=1",
                "OPENCODE_DISABLE_AUTOUPDATE=1",
                "GROK_DISABLE_AUTOUPDATER=1",
                "BROWSER=xdg-open",
                "EDITOR=$EDIT_COMMAND",
                "VISUAL=$EDIT_COMMAND",
                "XDG_RUNTIME_DIR=$GUEST_RUNTIME_DIR",
                "DBUS_SESSION_BUS_ADDRESS=${SessionBus.ADDRESS}",
                "WAYLAND_DISPLAY=${waylandSocket.name}",
                "XDG_SESSION_TYPE=wayland",
                "GDK_BACKEND=wayland",
                "QT_QPA_PLATFORM=wayland",
                "MOZ_ENABLE_WAYLAND=1",
                "SDL_VIDEODRIVER=wayland",
            ) + graphicsEnv +
            // Only once the library is there: the dynamic linker complains on every start about one it can't find.
            (if (cpuPinning && fastLane.isFile) listOf("LD_PRELOAD=$FAST_LANE") else emptyList()) +
            listOf("/bin/sh", "-c", script)
    }

    /**
     * Kills every proot we started and every guest process: before the rootfs
     * is deleted. A SIGKILLed proot doesn't take its tracees along
     * (--kill-on-exit needs a clean exit); they run on untraced and spin, so
     * they go too, found by their executable, proot's loader. Our own
     * processes are the only ones whose /proc entries we can read.
     */
    fun killAll() {
        val proot = File(nativeDir, "libproot.so").path
        val loader = File(nativeDir, "libproot-loader.so").path
        for (dir in File("/proc").listFiles().orEmpty()) {
            val pid = dir.name.toIntOrNull() ?: continue
            val argv0 = runCatching { File(dir, "cmdline").readBytes().takeWhile { it != 0.toByte() }.toByteArray().decodeToString() }.getOrNull()
            val exe = runCatching { android.system.Os.readlink(File(dir, "exe").path) }.getOrNull()
            if (argv0 == proot || exe == loader) runCatching { android.system.Os.kill(pid, android.system.OsConstants.SIGKILL) }
        }
        ksuUnmountAll()
    }

    /**
     * A guest `sh -c [script]`, stderr merged into stdout. Needs [prepare] to have run; fails while Linux is [stopped].
     *
     * What the script leaves running is killed when it exits (--kill-on-exit), so a widget's or an agent's command
     * can't pile up background processes. [keepChildren] is for launching an app: one whose launcher starts the real
     * program and exits (VS Code's `code`) lost its window a moment after it opened. proot then stays until the last
     * of them is gone, and exits with that one's status instead of the script's. [killAll] ends them like any other.
     */
    fun process(
        script: String,
        keepChildren: Boolean = false,
        forceProot: Boolean = false,
        dropUid: Boolean = false,
    ): ProcessBuilder {
        if (stopped) throw java.io.IOException("Linux is stopped")
        val useKsu = !forceProot && ksuActive && chrootScript.isFile
        return ProcessBuilder(command(script, keepChildren, useKsu, dropUid)).apply {
            environment().apply {
                clear()
                if (useKsu) {
                    put("PATH", "/system/bin:/debug_ramdisk:/sbin:/data/adb/ksu/bin")
                    put("ANDROID_ROOT", "/system")
                    put("ANDROID_DATA", "/data")
                } else {
                    put("PROOT_LOADER", File(nativeDir, "libproot-loader.so").path)
                    put("PROOT_TMP_DIR", tmpDir.path)
                    put("LD_LIBRARY_PATH", nativeDir.path)
                    // The real path: proot compares it with the ones it resolved, and /data/user/0 is a symlink.
                    if (rootfs.isDirectory && (linkStore.isDirectory || linkStore.mkdirs())) put("PROOT_L2S_DIR", linkStore.canonicalPath)
                    if (!cpuPinning) {
                        put("PROOT_HOME_CPU", "off")
                        put("PROOT_FASTPATH", "off")
                    }
                }
            }
            redirectErrorStream(true)
        }
    }

    fun ptyCommand(script: String): Pair<List<String>, List<String>> {
        val builder = process(script)
        return builder.command() to builder.environment().map { (name, value) -> "$name=$value" }
    }

    companion object {
        private const val CPU_PINNING = "proot_cpu_pinning"

        private const val KSU_CHROOT = "ksu_chroot"

        const val GUEST_HOME = "/root"

        const val GUEST_DOWNLOADS = "$GUEST_HOME/Downloads"

        const val GUEST_RUNTIME_DIR = "/run/user/0"

        const val SHARED_CONFIG = "/var/lib/omalauncher/config"

        private val SHARED_SUBDIRS = setOf("widgets", "style", "home")

        private const val FAST_LANE = "/usr/local/lib/libfastpath.so"

        private const val GUEST_CJK_FONT = "/usr/share/fonts/android/NotoSansCJK-Regular.ttc"

        internal fun migrateSharedConfig(rootfs: File) {
            val shared = File(rootfs, SHARED_CONFIG.removePrefix("/")).apply { mkdirs() }
            for (sub in SHARED_SUBDIRS) File(shared, sub).mkdirs()
            val rootCfg = File(rootfs, "root/.config/omalauncher")
            rootCfg.parentFile?.mkdirs()
            val rootPath = rootCfg.toPath()
            if (!Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS)) {
                runCatching { Files.createSymbolicLink(rootPath, Paths.get("../../var/lib/omalauncher/config")) }
            } else if (!Files.isSymbolicLink(rootPath) && rootCfg.isDirectory) {
                for (child in rootCfg.listFiles().orEmpty()) {
                    if (child.name in SHARED_SUBDIRS) {
                        child.delete()
                    } else {
                        moveMissingEntry(child, File(shared, child.name))
                    }
                }
                if (rootCfg.listFiles()?.isEmpty() == true && rootCfg.delete()) {
                    runCatching { Files.createSymbolicLink(rootPath, Paths.get("../../var/lib/omalauncher/config")) }
                }
            }
            val alarmHome = File(rootfs, "home/alarm")
            if (alarmHome.isDirectory) {
                val alarmCfg = File(alarmHome, ".config/omalauncher")
                alarmCfg.parentFile?.mkdirs()
                val alarmPath = alarmCfg.toPath()
                if (!Files.exists(alarmPath, LinkOption.NOFOLLOW_LINKS)) {
                    runCatching { Files.createSymbolicLink(alarmPath, Paths.get("../../../var/lib/omalauncher/config")) }
                }
            }
        }

        private fun moveMissingEntry(
            src: File,
            dst: File,
        ) {
            val srcPath = src.toPath()
            val dstPath = dst.toPath()
            when {
                Files.isSymbolicLink(srcPath) -> {
                    if (!Files.exists(dstPath, LinkOption.NOFOLLOW_LINKS)) {
                        runCatching { Files.createSymbolicLink(dstPath, Files.readSymbolicLink(srcPath)) }
                    }
                    if (Files.exists(dstPath, LinkOption.NOFOLLOW_LINKS)) src.delete()
                }
                src.isDirectory -> {
                    dst.mkdirs()
                    for (grand in src.listFiles().orEmpty()) {
                        moveMissingEntry(grand, File(dst, grand.name))
                    }
                    src.delete()
                }
                src.isFile -> {
                    if (!Files.exists(dstPath, LinkOption.NOFOLLOW_LINKS)) {
                        runCatching { Files.copy(srcPath, dstPath) }
                    }
                    if (Files.exists(dstPath, LinkOption.NOFOLLOW_LINKS)) src.delete()
                }
            }
        }
    }
}
