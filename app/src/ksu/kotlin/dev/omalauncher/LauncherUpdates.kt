package dev.omalauncher

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import dev.omalauncher.linux.KernelSu
import dev.omalauncher.linux.shellQuote
import dev.omalauncher.net.httpGet
import dev.omalauncher.net.openHttp
import dev.omalauncher.system.openUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File

internal data class ReleaseUpdate(
    val version: String,
    val pageUrl: String,
    val apkUrl: String?,
)

class LauncherUpdates(
    private val context: Context,
) {
    private val scope = MainScope()
    private var checkedAt = 0L
    private var release: ReleaseUpdate? = null

    var available by mutableStateOf(false)
        private set

    var checking by mutableStateOf(false)
        private set

    var updating by mutableStateOf(false)
        private set

    var failed by mutableStateOf(false)
        private set

    var version by mutableStateOf<String?>(null)
        private set

    fun check(force: Boolean = false) {
        if (checking || updating) return
        if (!force && System.currentTimeMillis() - checkedAt < CHECK_EVERY) return
        checking = true
        failed = false
        scope.launch {
            try {
                val json = withContext(Dispatchers.IO) { String(httpGet(RELEASES)) }
                val newer = newerRelease(json, BuildConfig.VERSION_NAME)
                release = newer
                version = newer?.version
                available = newer != null
                checkedAt = System.currentTimeMillis()
            } catch (e: Exception) {
                Log.w(TAG, "checking GitHub for a release failed", e)
            } finally {
                checking = false
            }
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun start(launcher: ActivityResultLauncher<IntentSenderRequest>) {
        val target = release ?: return
        val apkUrl = target.apkUrl
        if (apkUrl.isNullOrBlank()) {
            if (!context.openUrl(target.pageUrl)) Log.w(TAG, "no app opens ${target.pageUrl}")
            return
        }
        if (updating) return
        updating = true
        failed = false
        scope.launch {
            try {
                val apk = withContext(Dispatchers.IO) { downloadApk(apkUrl) }
                if (apk == null) {
                    failed = true
                    return@launch
                }
                val installedViaRoot = withContext(Dispatchers.IO) { installSelfWithRoot(apk) }
                if (!installedViaRoot) openInstaller(apk)
            } catch (e: Exception) {
                Log.w(TAG, "launcher update failed", e)
                failed = true
            } finally {
                updating = false
            }
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun onResult(resultCode: Int) {}

    private fun downloadApk(url: String): File? {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val tmp = File(dir, "omalauncher-extended.apk.tmp")
        val dest = File(dir, "omalauncher-extended.apk")
        val conn = openHttp(url, connectTimeout = 15_000, readTimeout = 60_000)
        try {
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "omalauncher-extended")
            if (conn.responseCode !in 200..299) return null
            if (conn.contentLengthLong > MAX_APK_BYTES) return null
            var total = 0L
            conn.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_APK_BYTES) {
                            tmp.delete()
                            return null
                        }
                        output.write(buf, 0, n)
                    }
                }
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        } finally {
            conn.disconnect()
        }
        if (tmp.length() < MIN_APK_BYTES || tmp.length() > MAX_APK_BYTES || !isZip(tmp)) {
            tmp.delete()
            return null
        }
        if (dest.exists()) dest.delete()
        return if (tmp.renameTo(dest)) dest else tmp
    }

    private fun isZip(file: File): Boolean =
        runCatching {
            file.inputStream().use { s ->
                val b = ByteArray(4)
                s.read(b) == 4 && b[0] == 0x50.toByte() && b[1] == 0x4b.toByte() && b[2] == 0x03.toByte() && b[3] == 0x04.toByte()
            }
        }.getOrDefault(false)

    private fun installSelfWithRoot(apk: File): Boolean {
        if (!KernelSu.available() || !VALID_PKG.matches(context.packageName)) return false
        val tmp = "/data/local/tmp/omalauncher-ota-${System.currentTimeMillis()}.apk"
        return KernelSu.exec(installSelfScript(apk.absolutePath, tmp, context.packageName), timeoutSeconds = 15).ok
    }

    private fun openInstaller(apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", apk)
        val intent =
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(intent)
    }

    internal companion object {
        const val TAG = "LauncherUpdates"
        const val RELEASES = "https://api.github.com/repos/TRESPSSR/omalauncher-extended/releases?per_page=15"
        const val CHECK_EVERY = 60 * 60_000L
        private const val MIN_APK_BYTES = 1_000_000L
        private const val MAX_APK_BYTES = 256L * 1024 * 1024
        private val VALID_PKG = Regex("^[A-Za-z0-9._]+$")
        private val TAG_VERSION = Regex("""(?:ksu-)?v(\d+(?:\.\d+)*)(?:-ext\.(\d+))?(?:-.*)?""")

        internal fun installSelfScript(
            apkPath: String,
            tmpPath: String,
            packageName: String,
        ): String {
            val src = shellQuote(apkPath)
            val dst = shellQuote(tmpPath)
            val pkg = shellQuote(packageName)
            return "cp $src $dst && chmod 644 $dst && " +
                "nohup /system/bin/sh -c 'sleep 1; pm install -r \"\$1\" && am start -n \"\$2/.MainActivity\"; rm -f \"\$1\"' _ $dst $pkg </dev/null >/dev/null 2>&1 &"
        }

        private val VERSION_PATTERN = Regex("""(?:ksu-)?v?(\d+(?:\.\d+)*)(?:-ext\.(\d+))?(?:-.*)?""")

        fun newerRelease(
            json: String,
            current: String,
        ): ReleaseUpdate? {
            val releases = JSONArray(json)
            val requireExt = "-ext." in current
            val candidates =
                (0 until releases.length()).mapNotNull { i ->
                    val r = releases.getJSONObject(i)
                    if (r.optBoolean("draft") || r.optBoolean("prerelease")) return@mapNotNull null
                    val match = TAG_VERSION.matchEntire(r.optString("tag_name")) ?: return@mapNotNull null
                    val base = match.groupValues[1]
                    val ext = match.groupValues[2]
                    if (requireExt && ext.isEmpty()) return@mapNotNull null
                    val version = if (ext.isNotEmpty()) "$base-ext.$ext" else base
                    val assets = r.optJSONArray("assets")
                    var preferredApk: String? = null
                    var anyApk: String? = null
                    if (assets != null) {
                        for (j in 0 until assets.length()) {
                            val a = assets.getJSONObject(j)
                            val name = a.optString("name").lowercase()
                            val url = a.optString("browser_download_url").takeIf { it.startsWith("https://") } ?: continue
                            if (name.endsWith(".apk")) {
                                if (anyApk == null) anyApk = url
                                if ("extended" in name) {
                                    preferredApk = url
                                } else if ("ksu" in name && preferredApk == null) {
                                    preferredApk = url
                                }
                            }
                        }
                    }
                    ReleaseUpdate(version, r.optString("html_url"), preferredApk ?: anyApk)
                }
            return candidates
                .filter { compareVersions(it.version, current) > 0 }
                .maxWithOrNull { a, b -> compareVersions(a.version, b.version) }
        }

        fun compareVersions(
            a: String,
            b: String,
        ): Int {
            val ma = VERSION_PATTERN.matchEntire(a.trim())
            val mb = VERSION_PATTERN.matchEntire(b.trim())
            val x = (ma?.groupValues?.get(1) ?: a).split('.').map { it.toIntOrNull() ?: 0 }
            val y = (mb?.groupValues?.get(1) ?: b).split('.').map { it.toIntOrNull() ?: 0 }
            for (i in 0 until maxOf(x.size, y.size)) {
                val c = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
                if (c != 0) return c
            }
            val extA = ma?.groupValues?.get(2)?.toIntOrNull() ?: 0
            val extB = mb?.groupValues?.get(2)?.toIntOrNull() ?: 0
            return extA.compareTo(extB)
        }
    }
}
