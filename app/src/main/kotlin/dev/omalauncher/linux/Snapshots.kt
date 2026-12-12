package dev.omalauncher.linux

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.omalauncher.R
import dev.omalauncher.storage.LauncherData
import dev.omalauncher.theme.Style
import dev.omalauncher.theme.StyleStore
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

private const val TAG = "snapshots"
private const val MIN_FREE_FOR_TAKE = 1_500_000_000L
private const val MIN_FREE_FOR_RESTORE = 500_000_000L
const val SNAPSHOT_LOW_SPACE = 3_000_000_000L

class Snapshots(
    private val context: Context,
    private val proot: Proot,
    private val style: StyleStore,
) {
    val dir = File(proot.filesDir, "snapshots")
    private val mutex = Mutex()
    private val scope =
        CoroutineScope(SupervisorJob() + Dispatchers.Main + CoroutineExceptionHandler { _, e -> Log.e(TAG, "snapshot job failed", e) })

    var list by mutableStateOf<List<SnapshotMeta>>(emptyList())
        private set

    var stored by mutableStateOf<Long?>(null)
        private set

    var job by mutableStateOf<JobState>(JobState.Idle)
        private set

    var skipped by mutableStateOf<String?>(null)
        private set

    val busy get() = job is JobState.Working

    suspend fun load() = withContext(Dispatchers.IO) { mutex.withLock { if (stored == null) refresh() } }

    fun forget() {
        runCatching {
            if (KernelSu.available()) {
                KernelSu.exec("rm -rf ${shellQuote(dir.absolutePath)}", timeoutSeconds = 30)
            } else {
                LauncherData.deleteTree(dir)
            }
        }
        list = emptyList()
        stored = 0L
        skipped = null
        job = JobState.Idle
    }

    fun takeNow() {
        if (busy) return
        scope.launch {
            mutex.withLock {
                take(SnapshotReason.Manual) { job = it }
            }
        }
    }

    fun delete(id: String) {
        if (busy || !SnapshotPlan.isValidId(id)) return
        scope.launch {
            mutex.withLock {
                withContext(Dispatchers.IO) {
                    val target = File(dir, id)
                    if (KernelSu.available()) {
                        KernelSu.exec("rm -rf ${shellQuote(target.absolutePath)}", timeoutSeconds = 20)
                    } else {
                        LauncherData.deleteTree(target)
                    }
                    refresh()
                }
            }
        }
    }

    suspend fun beforeUpdate(publish: (JobState) -> Unit) {
        if (!style.style[Style.SNAPSHOT_BEFORE_UPDATE]) return
        mutex.withLock {
            take(SnapshotReason.Update, publish)
        }
    }

    suspend fun restoreNow(
        id: String,
        restoreHome: Boolean,
    ): Boolean =
        mutex.withLock {
            if (!SnapshotPlan.isValidId(id)) return@withLock false
            val meta = list.firstOrNull { it.id == id } ?: return@withLock false
            val archive = File(File(dir, id), meta.archive)
            if (!archive.isFile) {
                job = JobState.Failed(listOf("snapshot archive missing"))
                return@withLock false
            }
            if (proot.filesDir.usableSpace < MIN_FREE_FOR_RESTORE) {
                job = JobState.Failed(listOf(context.getString(R.string.snapshots_no_space)))
                return@withLock false
            }
            job = JobState.Working(R.string.snapshots_job_restoring, emptyList())
            val ok =
                withContext(Dispatchers.IO) {
                    if (KernelSu.available()) restoreWithRoot(archive, restoreHome && meta.home) else restoreWithProot(archive, restoreHome && meta.home)
                }
            job =
                if (ok) {
                    JobState.Idle
                } else {
                    JobState.Failed(listOf(context.getString(R.string.snapshots_restore_failed)))
                }
            ok
        }

    private suspend fun take(
        reason: SnapshotReason,
        publish: (JobState) -> Unit,
    ): Boolean {
        if (proot.filesDir.usableSpace < MIN_FREE_FOR_TAKE) {
            val msg = context.getString(R.string.snapshots_no_space)
            if (reason == SnapshotReason.Update) {
                skipped = msg
            } else {
                publish(JobState.Failed(listOf(msg)))
            }
            return false
        }
        skipped = null
        publish(JobState.Working(R.string.snapshots_job_taking, emptyList()))
        val includeHome = style.style[Style.SNAPSHOT_HOME]
        val keep = style.style[Style.SNAPSHOT_KEEP]
        val ok =
            withContext(Dispatchers.IO) {
                dir.mkdirs()
                val existing = dir.listFiles()?.map { it.name }.orEmpty()
                val now = System.currentTimeMillis()
                val id = SnapshotMeta.idAt(now, existing)
                val snapDir = File(dir, id).apply { mkdirs() }
                val root = KernelSu.available()
                val useZstd =
                    root &&
                        File(proot.rootfs, "usr/bin/zstd").exists() &&
                        File(proot.rootfs, "usr/lib/ld-linux-aarch64.so.1").exists()
                val archiveName = if (useZstd) "rootfs.tar.zst" else "rootfs.tar.gz"
                val archive = File(snapDir, archiveName)
                val created =
                    if (root) {
                        createWithRoot(archive, useZstd, includeHome)
                    } else {
                        createWithProot(archive, includeHome)
                    }
                if (!created || !archive.isFile || archive.length() == 0L) {
                    if (root) {
                        KernelSu.exec("rm -rf ${shellQuote(snapDir.absolutePath)}", timeoutSeconds = 20)
                    } else {
                        LauncherData.deleteTree(snapDir)
                    }
                    return@withContext false
                }
                val meta =
                    SnapshotMeta(
                        id = id,
                        createdAt = now,
                        reason = reason,
                        home = includeHome,
                        archive = archiveName,
                        bytes = archive.length(),
                        rootNative = root,
                    )
                File(snapDir, META_FILE).writeText(meta.toJson().toString(2))
                refresh()
                if (reason == SnapshotReason.Update) {
                    for (old in SnapshotPlan.pruneAuto(list, keep)) {
                        if (!SnapshotPlan.isValidId(old.id)) continue
                        val target = File(dir, old.id)
                        if (root) {
                            KernelSu.exec("rm -rf ${shellQuote(target.absolutePath)}", timeoutSeconds = 20)
                        } else {
                            LauncherData.deleteTree(target)
                        }
                    }
                    refresh()
                }
                true
            }
        publish(
            if (ok) {
                JobState.Idle
            } else {
                JobState.Failed(listOf(context.getString(R.string.snapshots_take_failed)))
            },
        )
        return ok
    }

    private fun createWithRoot(
        archive: File,
        useZstd: Boolean,
        includeHome: Boolean,
    ): Boolean {
        val parentDir = archive.parentFile ?: return false
        val rootfs = shellQuote(proot.rootfs.absolutePath)
        val dst = shellQuote(archive.absolutePath)
        val excludes = SnapshotPlan.excludes(includeHome).joinToString(" ") { "--exclude=${shellQuote(it)}" }
        val ldBin = shellQuote(File(proot.rootfs, "usr/lib/ld-linux-aarch64.so.1").absolutePath)
        val libDir = shellQuote(File(proot.rootfs, "usr/lib").absolutePath)
        val tarBin = shellQuote(File(proot.rootfs, "usr/bin/tar").absolutePath)
        val zstdBin = shellQuote(File(proot.rootfs, "usr/bin/zstd").absolutePath)
        val tarRcFile = shellQuote(File(parentDir, ".tar.rc").absolutePath)
        val body =
            if (useZstd) {
                "[ -x \"\$ld_bin\" ] && [ -x \"\$tar_bin\" ] && [ -x \"\$zstd_bin\" ] || exit 1; " +
                    "rm -f $tarRcFile; " +
                    "( \"\$ld_bin\" --library-path \"\$lib_dir\" \"\$tar_bin\" --numeric-owner --one-file-system $excludes -C $rootfs -cf - .; " +
                    "printf '%s\\n' \"\$?\" > $tarRcFile ) | \"\$ld_bin\" --library-path \"\$lib_dir\" \"\$zstd_bin\" -T0 -3 -q -o $dst; " +
                    "zstd_rc=\$?; tar_rc=\$(cat $tarRcFile 2>/dev/null || echo 1); rm -f $tarRcFile; " +
                    "[ \"\$tar_rc\" -eq 0 ] && [ \"\$zstd_rc\" -eq 0 ] && chmod 644 $dst"
            } else {
                "if [ -x \"\$ld_bin\" ] && [ -x \"\$tar_bin\" ]; then " +
                    "\"\$ld_bin\" --library-path \"\$lib_dir\" \"\$tar_bin\" --numeric-owner --one-file-system $excludes -C $rootfs -czf $dst .; " +
                    "else /system/bin/tar -czf $dst -C $rootfs .; fi && chmod 644 $dst"
            }
        val script =
            "unset LD_PRELOAD LD_LIBRARY_PATH; " +
                "ld_bin=$ldBin; lib_dir=$libDir; tar_bin=$tarBin; zstd_bin=$zstdBin; " +
                "mkdir -p ${shellQuote(parentDir.absolutePath)} || exit 1; $body"
        val res = KernelSu.exec(script, timeoutSeconds = 300)
        if (!res.ok) Log.w(TAG, "root snapshot failed (${res.exitCode}): ${res.output.takeLast(300)}")
        return res.ok
    }

    private fun createWithProot(
        archive: File,
        includeHome: Boolean,
    ): Boolean {
        val tmp = "/tmp/omalauncher-snap-${System.nanoTime()}.tar.gz"
        val excludes = SnapshotPlan.excludes(includeHome).joinToString(" ") { "--exclude=${shellQuote("./$it")}" }
        val code = runCatching { proot.run("tar --one-file-system $excludes -C / -czf ${shellQuote(tmp)} .") {} }.getOrElse { -1 }
        val hostTmp = proot.hostFile(tmp)
        if (code != 0 || !hostTmp.isFile) {
            hostTmp.delete()
            return false
        }
        return hostTmp.renameTo(archive) || runCatching {
            hostTmp.copyTo(archive, overwrite = true)
            hostTmp.delete()
            true
        }.getOrDefault(false)
    }

    private fun restoreWithRoot(
        archive: File,
        restoreHome: Boolean,
    ): Boolean {
        val stagingDir = File(proot.filesDir, "arch.restore")
        val backupDir = File(proot.filesDir, "arch.old")
        if (!proot.unmountAllUnder(proot.rootfs) || !proot.unmountAllUnder(stagingDir) || !proot.unmountAllUnder(backupDir)) {
            Log.w(TAG, "aborting root restore: active mounts remain under rootfs")
            return false
        }
        val filesCanonical = runCatching { proot.filesDir.canonicalFile }.getOrDefault(proot.filesDir)
        val rootfsCanonical = runCatching { proot.rootfs.canonicalPath }.getOrDefault(proot.rootfs.absolutePath).trimEnd('/')
        val rootfsAbsolute = proot.rootfs.absolutePath.trimEnd('/')
        val stagingAbsolute = stagingDir.absolutePath.trimEnd('/')
        val stagingCanonical = File(filesCanonical, "arch.restore").path.trimEnd('/')
        val backupAbsolute = backupDir.absolutePath.trimEnd('/')
        val backupCanonical = File(filesCanonical, "arch.old").path.trimEnd('/')
        val rootfs = shellQuote(rootfsAbsolute)
        val rootfsCanon = shellQuote(rootfsCanonical)
        val staging = shellQuote(stagingAbsolute)
        val stagingCanon = shellQuote(stagingCanonical)
        val backup = shellQuote(backupAbsolute)
        val backupCanon = shellQuote(backupCanonical)
        val src = shellQuote(archive.absolutePath)
        val isZstd = archive.name.endsWith(".zst")
        val ldBin = shellQuote(File(proot.rootfs, "usr/lib/ld-linux-aarch64.so.1").absolutePath)
        val libDir = shellQuote(File(proot.rootfs, "usr/lib").absolutePath)
        val tarBin = shellQuote(File(proot.rootfs, "usr/bin/tar").absolutePath)
        val zstdBin = shellQuote(File(proot.rootfs, "usr/bin/zstd").absolutePath)
        val zstdRcFile = shellQuote(File(proot.filesDir, "arch.restore.zstd.rc").absolutePath)
        val mountCheckFn =
            "has_mounts_under() { " +
                "while read -r _i _p _d _rt m _rs; do " +
                "case \"\$m\" in " +
                "$rootfs|$rootfs/*|$rootfsCanon|$rootfsCanon/*|" +
                "$staging|$staging/*|$stagingCanon|$stagingCanon/*|" +
                "$backup|$backup/*|$backupCanon|$backupCanon/*) return 0 ;; " +
                "esac; done < /proc/self/mountinfo; return 1; }; "
        val keepHome =
            if (restoreHome) {
                ""
            } else {
                "for d in root home; do if [ -d $rootfs/\"\$d\" ]; then rm -rf $staging/\"\$d\" && cp -a $rootfs/\"\$d\" $staging/\"\$d\"; fi; done && "
            }
        val extract =
            if (isZstd) {
                "[ -x \"\$ld_bin\" ] && [ -x \"\$tar_bin\" ] && [ -x \"\$zstd_bin\" ] && " +
                    "( rm -f $zstdRcFile; " +
                    "( \"\$ld_bin\" --library-path \"\$lib_dir\" \"\$zstd_bin\" -d -q -c $src; printf '%s\\n' \"\$?\" > $zstdRcFile ) | " +
                    "\"\$ld_bin\" --library-path \"\$lib_dir\" \"\$tar_bin\" --numeric-owner -C $staging -xf -; " +
                    "tar_rc=\$?; zstd_rc=\$(cat $zstdRcFile 2>/dev/null || echo 1); rm -f $zstdRcFile; " +
                    "[ \"\$zstd_rc\" -eq 0 ] && [ \"\$tar_rc\" -eq 0 ] )"
            } else {
                "(if [ -x \"\$ld_bin\" ] && [ -x \"\$tar_bin\" ]; then " +
                    "\"\$ld_bin\" --library-path \"\$lib_dir\" \"\$tar_bin\" --numeric-owner -C $staging -xzf $src; " +
                    "else /system/bin/tar -xzf $src -C $staging; fi)"
            }
        val filesDir = shellQuote(proot.filesDir.absolutePath)
        val script =
            "unset LD_PRELOAD LD_LIBRARY_PATH; " +
                "ld_bin=$ldBin; lib_dir=$libDir; tar_bin=$tarBin; zstd_bin=$zstdBin; " +
                mountCheckFn +
                "if has_mounts_under; then echo 'mounts remain under rootfs' >&2; exit 1; fi; " +
                "rm -rf $staging $backup && mkdir -p $staging && " +
                "$extract && " +
                keepHome +
                "mkdir -p $staging/proc $staging/sys $staging/dev $staging/tmp $staging/run/user/0 $staging/sdcard && " +
                "app_ctx=\$(stat -c %C $filesDir 2>/dev/null || true); " +
                "case \"\$app_ctx\" in u:object_r:app_data_file:s0:c*) chcon -Rh \"\$app_ctx\" $staging 2>/dev/null || true ;; esac; " +
                "rm -f $staging/var/lib/omalauncher-mcs || exit 1; " +
                "if has_mounts_under; then echo 'mounts reappeared before swap' >&2; exit 1; fi; " +
                "mv $rootfs $backup && mv $staging $rootfs && rm -rf $backup"
        val res = KernelSu.exec(script, timeoutSeconds = 300, mountMaster = true)
        if (!res.ok) {
            Log.w(TAG, "root restore failed (${res.exitCode}): ${res.output.takeLast(300)}")
            val cleanup =
                mountCheckFn +
                    "rm -f $zstdRcFile; " +
                    "if [ ! -d $rootfs ] && [ -d $backup ]; then mv $backup $rootfs; fi; " +
                    "if ! has_mounts_under; then rm -rf $staging; fi"
            KernelSu.exec(cleanup, timeoutSeconds = 30, mountMaster = true)
        }
        return res.ok
    }

    private fun restoreWithProot(
        archive: File,
        restoreHome: Boolean,
    ): Boolean {
        val staging = File(proot.filesDir, "arch.restore")
        val backup = File(proot.filesDir, "arch.old")
        LauncherData.deleteTree(staging)
        LauncherData.deleteTree(backup)
        staging.mkdirs()
        val res = runCatching { ProcessBuilder("tar", "-xzf", archive.absolutePath, "-C", staging.absolutePath).start().waitFor() }.getOrElse { -1 }
        if (res != 0) {
            LauncherData.deleteTree(staging)
            return false
        }
        for (sub in listOf("proc", "sys", "dev", "tmp", "run/user/0", "sdcard")) File(staging, sub).mkdirs()
        if (!proot.rootfs.renameTo(backup)) {
            LauncherData.deleteTree(staging)
            return false
        }
        val moved = mutableListOf<String>()
        var moveOk = true
        if (!restoreHome) {
            for (d in listOf("root", "home")) {
                val cur = File(backup, d)
                val dst = File(staging, d)
                if (cur.isDirectory) {
                    LauncherData.deleteTree(dst)
                    if (cur.renameTo(dst)) {
                        moved += d
                    } else {
                        moveOk = false
                        break
                    }
                }
            }
        }
        if (!moveOk || !staging.renameTo(proot.rootfs)) {
            var allRestored = true
            for (d in moved) {
                val staged = File(staging, d)
                val orig = File(backup, d)
                if (staged.exists() && !orig.exists() && !staged.renameTo(orig)) {
                    allRestored = false
                }
            }
            val backRestored = !proot.rootfs.exists() && backup.renameTo(proot.rootfs)
            if (allRestored && backRestored) {
                LauncherData.deleteTree(staging)
            }
            return false
        }
        LauncherData.deleteTree(backup)
        return true
    }

    private fun refresh() {
        if (!dir.isDirectory) {
            list = emptyList()
            stored = 0L
            return
        }
        val items =
            dir.listFiles()
                ?.filter { it.isDirectory }
                ?.mapNotNull { sub ->
                    val metaFile = File(sub, META_FILE)
                    if (!metaFile.isFile) return@mapNotNull null
                    runCatching { SnapshotMeta.fromJson(JSONObject(metaFile.readText())) }.getOrNull()
                }?.sortedByDescending { it.createdAt }
                .orEmpty()
        list = items
        stored = items.sumOf { it.bytes }
    }

    companion object {
        private const val META_FILE = "meta.json"
    }
}
