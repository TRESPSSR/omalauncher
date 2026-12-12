package dev.omalauncher.linux

import android.os.Looper
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

data class RootResult(
    val exitCode: Int,
    val output: String,
) {
    val ok: Boolean get() = exitCode == 0
}

data class WifiMetrics(
    val rssi: Int?,
    val linkSpeedMbps: Int?,
    val frequencyMhz: Int?,
    val ssid: String?,
)

data class CellMetrics(
    val dbm: Int?,
    val rsrq: Int?,
    val sinr: Int?,
    val type: String?,
)

object KernelSu {
    private const val CACHE_MS = 60_000L
    private const val PROBE_MS = 600_000L
    private const val PROBE_FAIL_MS = 10_000L

    private val suCandidates = listOf("/system/bin/su", "/debug_ramdisk/su", "/sbin/su")

    @Volatile private var cachedAvailable: Boolean? = null

    @Volatile private var cachedChrootCapable: Boolean = false

    @Volatile private var cachedCapEff: String = ""

    @Volatile private var probedAt = 0L

    @Volatile private var cachedTemps: Pair<Long, Map<String, Double>>? = null

    @Volatile private var cachedWifi: Pair<Long, WifiMetrics?>? = null

    @Volatile private var cachedCell: Pair<Long, CellMetrics?>? = null

    private val probing = AtomicBoolean(false)
    private val refreshingTemps = AtomicBoolean(false)
    private val refreshingWifi = AtomicBoolean(false)
    private val refreshingCell = AtomicBoolean(false)

    private fun isMainThread(): Boolean = runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)

    fun suBinary(): String = suCandidates.firstOrNull { File(it).canExecute() } ?: "/system/bin/su"

    fun suCommand(
        script: String,
        mountMaster: Boolean = false,
    ): List<String> =
        if (mountMaster) {
            listOf(suBinary(), "--mount-master", "-c", script)
        } else {
            listOf(suBinary(), "-c", script)
        }

    fun available(force: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        val cached = cachedAvailable
        val ttl = if (cached == true) PROBE_MS else PROBE_FAIL_MS
        if (!force && cached != null && now - probedAt < ttl) return cached
        if (!force && (isMainThread() || cached != null)) {
            if (probing.compareAndSet(false, true)) {
                thread(name = "ksu-probe", isDaemon = true) {
                    try {
                        probeNow(timeoutSeconds = 3L)
                    } finally {
                        probing.set(false)
                    }
                }
            }
            return cached ?: false
        }
        return probeNow(timeoutSeconds = if (force) 6L else 3L)
    }

    fun chrootCapable(force: Boolean = false): Boolean {
        if (!available(force = force)) return false
        return cachedChrootCapable
    }

    fun capEff(): String = cachedCapEff

    private fun probeNow(timeoutSeconds: Long = 3L): Boolean {
        val now = System.currentTimeMillis()
        val res = runCatching { exec("id -u; grep '^CapEff:' /proc/self/status 2>/dev/null || true", timeoutSeconds = timeoutSeconds) }.getOrNull()
        val parsed = res?.takeIf { it.ok }?.let { parseProbeOutput(it.output) }
        val ok = parsed?.first == true
        cachedAvailable = ok
        cachedChrootCapable = ok && (parsed?.second == true)
        cachedCapEff = parsed?.third.orEmpty()
        probedAt = now
        return ok
    }

    internal fun parseProbeOutput(text: String): Triple<Boolean, Boolean, String> {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val isRoot = lines.firstOrNull() == "0"
        val capHex =
            lines.firstOrNull { it.startsWith("CapEff:") }
                ?.substringAfter(':')
                ?.trim()
                .orEmpty()
        val hasCaps = isRoot && (capHex.isEmpty() || parseCapEffHasChroot(capHex))
        return Triple(isRoot, hasCaps, capHex)
    }

    internal fun parseCapEffHasChroot(capHex: String): Boolean {
        val bits = capHex.trim().removePrefix("0x").removePrefix("0X").toULongOrNull(16) ?: return false
        val required = (1UL shl 1) or (1UL shl 18) or (1UL shl 21)
        return (bits and required) == required
    }

    fun killTree(rootPid: Int): Boolean {
        if (rootPid <= 1 || !available()) return false
        val script =
            "pids=$rootPid; queue=$rootPid; " +
                "for _ in 1 2 3 4; do " +
                "[ -n \"\$queue\" ] || break; next=''; " +
                "for f in /proc/[0-9]*/stat; do " +
                "read -r line <\"\$f\" 2>/dev/null || continue; " +
                "rest=\${line##*) }; set -- \$rest; " +
                "case \" \$queue \" in *\" \$2 \"*) " +
                "c=\${f#/proc/}; c=\${c%/stat}; " +
                "case \" \$pids \" in *\" \$c \"*) ;; *) pids=\"\$c \$pids\"; next=\"\$next \$c\" ;; esac ;; " +
                "esac; done; queue=\$next; done; " +
                "kill -9 \$pids 2>/dev/null || true"
        return runCatching { exec(script, timeoutSeconds = 3).ok }.getOrDefault(false)
    }

    fun exec(
        script: String,
        timeoutSeconds: Long = 10,
        mountMaster: Boolean = false,
    ): RootResult {
        val process =
            try {
                ProcessBuilder(suCommand(script, mountMaster = mountMaster))
                    .redirectErrorStream(true)
                    .start()
            } catch (e: Exception) {
                return RootResult(127, e.message ?: e.javaClass.simpleName)
            }
        val out = StringBuilder()
        val reader =
            Thread {
                runCatching {
                    process.inputStream.bufferedReader().use { r ->
                        val buf = CharArray(4096)
                        while (true) {
                            val n = r.read(buf)
                            if (n < 0) break
                            if (out.length < 256_000) out.append(buf, 0, n)
                        }
                    }
                }
            }.apply { start() }
        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            reader.join(500)
            return RootResult(124, out.toString().trim())
        }
        reader.join(1_000)
        return RootResult(process.exitValue(), out.toString().trim())
    }

    internal fun grantAppPrivilegesScript(packageName: String): String {
        val pkg = shellQuote(packageName)
        return listOf(
            "appops set $pkg MANAGE_EXTERNAL_STORAGE allow 2>/dev/null || true",
            "appops set $pkg REQUEST_INSTALL_PACKAGES allow 2>/dev/null || true",
            "appops set $pkg SYSTEM_ALERT_WINDOW allow 2>/dev/null || true",
            "pm grant $pkg android.permission.READ_PHONE_STATE 2>/dev/null || true",
            "pm grant $pkg android.permission.ACCESS_COARSE_LOCATION 2>/dev/null || true",
            "appwidget grantbind --package $pkg --user 0 2>/dev/null || true",
            "settings put global settings_enable_monitor_phantom_procs false 2>/dev/null || true",
            "device_config put activity_manager max_phantom_processes 2147483647 2>/dev/null || true",
        ).joinToString("; ")
    }

    fun grantAppPrivileges(packageName: String): Boolean {
        if (!available() || !VALID_PKG.matches(packageName)) return false
        return exec(grantAppPrivilegesScript(packageName), timeoutSeconds = 10).ok
    }

    fun grantAppWidgetBind(packageName: String): Boolean {
        if (!available() || !VALID_PKG.matches(packageName)) return false
        return exec("appwidget grantbind --package ${shellQuote(packageName)} --user 0", timeoutSeconds = 5).ok
    }

    internal fun pmInstallScript(
        srcPath: String,
        dstPath: String,
        grantPermissions: Boolean,
    ): String {
        val src = shellQuote(srcPath)
        val dst = shellQuote(dstPath)
        val flags = if (grantPermissions) "-r -g" else "-r"
        return "cp $src $dst && chmod 644 $dst && pm install $flags $dst; rc=$?; rm -f $dst; exit \$rc"
    }

    fun pmInstall(
        hostApk: File,
        grantPermissions: Boolean = false,
    ): RootResult {
        if (!available()) return RootResult(1, "KernelSU root not granted")
        if (!hostApk.isFile) return RootResult(1, "APK not found: ${hostApk.path}")
        val tmp = "/data/local/tmp/omalauncher-install-${System.nanoTime()}.apk"
        return exec(pmInstallScript(hostApk.absolutePath, tmp, grantPermissions), timeoutSeconds = 120)
    }

    fun pmUninstall(packageName: String): RootResult {
        if (!available()) return RootResult(1, "KernelSU root not granted")
        if (!VALID_PKG.matches(packageName)) return RootResult(2, "invalid package name: $packageName")
        return exec("pm uninstall ${shellQuote(packageName)}", timeoutSeconds = 30)
    }

    fun expandStatusBar(quickSettings: Boolean): Boolean {
        if (!available()) return false
        val sub = if (quickSettings) "expand-settings" else "expand-notifications"
        return exec("cmd statusbar $sub", timeoutSeconds = 3).ok
    }

    fun sleepScreen(): Boolean = available() && exec("input keyevent 223", timeoutSeconds = 3).ok

    fun takeScreenshot(): Boolean = available() && exec("input keyevent 120", timeoutSeconds = 3).ok

    fun openPowerMenu(): Boolean = available() && exec("input keyevent --longpress 26", timeoutSeconds = 3).ok

    fun forceStop(packageName: String): RootResult {
        if (!available()) return RootResult(1, "KernelSU root not granted")
        if (!VALID_PKG.matches(packageName)) return RootResult(2, "invalid package name: $packageName")
        return exec("am force-stop ${shellQuote(packageName)}", timeoutSeconds = 10)
    }

    fun freezeApp(packageName: String): RootResult {
        if (!available()) return RootResult(1, "KernelSU root not granted")
        if (!VALID_PKG.matches(packageName)) return RootResult(2, "invalid package name: $packageName")
        return exec("pm disable-user --user 0 ${shellQuote(packageName)}", timeoutSeconds = 15)
    }

    fun unfreezeApp(packageName: String): RootResult {
        if (!available()) return RootResult(1, "KernelSU root not granted")
        if (!VALID_PKG.matches(packageName)) return RootResult(2, "invalid package name: $packageName")
        return exec("pm enable ${shellQuote(packageName)}", timeoutSeconds = 15)
    }

    fun toggleRadio(
        kind: String,
        enable: Boolean,
    ): RootResult {
        if (!available()) return RootResult(1, "KernelSU root not granted")
        val word = if (enable) "enable" else "disable"
        val bit = if (enable) "1" else "0"
        val cmd =
            when (kind) {
                "wifi" -> "svc wifi $word"
                "bluetooth" -> "svc bluetooth $word"
                "data" -> "svc data $word"
                "nfc" -> "svc nfc $word"
                "airplane" -> "cmd connectivity airplane-mode $word"
                "saver" -> "settings put global low_power $bit"
                else -> return RootResult(2, "unknown toggle: $kind")
            }
        return exec(cmd, timeoutSeconds = 5)
    }

    fun thermalTemps(): Map<String, Double> {
        val now = System.currentTimeMillis()
        cachedTemps?.takeIf { now - it.first < CACHE_MS }?.let { return it.second }
        val direct = readThermalDirect()
        if (direct.isNotEmpty()) {
            cachedTemps = now to direct
            return direct
        }
        if (!available()) return emptyMap()
        if (isMainThread() || cachedTemps != null) {
            if (refreshingTemps.compareAndSet(false, true)) {
                thread(name = "ksu-temps", isDaemon = true) {
                    try {
                        fetchThermalTemps()
                    } finally {
                        refreshingTemps.set(false)
                    }
                }
            }
            return cachedTemps?.second ?: emptyMap()
        }
        return fetchThermalTemps()
    }

    private fun readThermalDirect(): Map<String, Double> {
        val zones = File("/sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") } ?: return emptyMap()
        val sb = StringBuilder()
        for (z in zones) {
            val type = runCatching { File(z, "type").readText().trim() }.getOrNull() ?: continue
            val temp = runCatching { File(z, "temp").readText().trim() }.getOrNull() ?: continue
            sb.append(type).append('=').append(temp).append('\n')
        }
        if (sb.isEmpty()) return emptyMap()
        return parseThermalOutput(sb.toString())
    }

    private fun fetchThermalTemps(): Map<String, Double> {
        val now = System.currentTimeMillis()
        val res =
            runCatching {
                exec(
                    "for z in /sys/class/thermal/thermal_zone*; do " +
                        "[ -r \"\$z/type\" ] && [ -r \"\$z/temp\" ] && " +
                        "printf '%s=%s\\n' \"\$(cat \"\$z/type\")\" \"\$(cat \"\$z/temp\")\"; " +
                        "done",
                    timeoutSeconds = 4,
                )
            }.getOrNull() ?: return cachedTemps?.second ?: emptyMap()
        if (!res.ok) return cachedTemps?.second ?: emptyMap()
        val result = parseThermalOutput(res.output)
        cachedTemps = now to result
        return result
    }

    fun wifiStatus(): WifiMetrics? {
        if (!available()) return null
        val now = System.currentTimeMillis()
        cachedWifi?.takeIf { now - it.first < CACHE_MS }?.let { return it.second }
        if (isMainThread() || cachedWifi != null) {
            if (refreshingWifi.compareAndSet(false, true)) {
                thread(name = "ksu-wifi", isDaemon = true) {
                    try {
                        fetchWifiStatus()
                    } finally {
                        refreshingWifi.set(false)
                    }
                }
            }
            return cachedWifi?.second
        }
        return fetchWifiStatus()
    }

    private fun fetchWifiStatus(): WifiMetrics? {
        val now = System.currentTimeMillis()
        val res = runCatching { exec("cmd wifi status 2>/dev/null || dumpsys wifi 2>/dev/null | head -n 120", timeoutSeconds = 4) }.getOrNull()
        val metrics = res?.takeIf { it.ok }?.let { parseWifiOutput(it.output) }
        cachedWifi = now to metrics
        return metrics
    }

    fun telephonyMetrics(): CellMetrics? {
        if (!available()) return null
        val now = System.currentTimeMillis()
        cachedCell?.takeIf { now - it.first < CACHE_MS }?.let { return it.second }
        if (isMainThread() || cachedCell != null) {
            if (refreshingCell.compareAndSet(false, true)) {
                thread(name = "ksu-cell", isDaemon = true) {
                    try {
                        fetchTelephonyMetrics()
                    } finally {
                        refreshingCell.set(false)
                    }
                }
            }
            return cachedCell?.second
        }
        return fetchTelephonyMetrics()
    }

    private fun fetchTelephonyMetrics(): CellMetrics? {
        val now = System.currentTimeMillis()
        val res = runCatching { exec("dumpsys telephony.registry 2>/dev/null | grep -E 'mSignalStrength=|mServiceState=|mDataConnectionState=' | head -n 20", timeoutSeconds = 4) }.getOrNull()
        val metrics = res?.takeIf { it.ok }?.let { parseTelephonyOutput(it.output) }
        cachedCell = now to metrics
        return metrics
    }

    internal fun parseThermalOutput(text: String): Map<String, Double> {
        val raw = LinkedHashMap<String, Double>()
        for (line in text.lineSequence()) {
            val idx = line.indexOf('=')
            if (idx <= 0) continue
            val name = line.substring(0, idx).trim().lowercase()
            val v = line.substring(idx + 1).trim().toDoubleOrNull() ?: continue
            val c = if (kotlin.math.abs(v) > 200.0) v / 1000.0 else v
            if (c in -20.0..130.0) raw[name] = Math.round(c * 10.0) / 10.0
        }
        val cpu = raw.entries.filter { (k, _) -> k.contains("cpu") || k.startsWith("big") || k.startsWith("mid") || k.startsWith("little") || k.contains("tsens") }.maxOfOrNull { it.value }
        val gpu = raw.entries.filter { (k, _) -> k.contains("gpu") || k.contains("g3d") || k.contains("mali") || k.contains("adreno") }.maxOfOrNull { it.value }
        val soc = raw.entries.filter { (k, _) -> k.contains("soc") || k.contains("ap") || k.contains("tpu") }.maxOfOrNull { it.value }
        val skin = raw.entries.filter { (k, _) -> k.contains("skin") || k.contains("quiet") || k.contains("virtual-skin") }.maxOfOrNull { it.value }
        val bat = raw.entries.filter { (k, _) -> k.contains("battery") || k == "bms" }.maxOfOrNull { it.value }
        val out = LinkedHashMap<String, Double>()
        cpu?.let { out["cpu"] = it }
        gpu?.let { out["gpu"] = it }
        soc?.let { out["soc"] = it }
        skin?.let { out["skin"] = it }
        bat?.let { out["battery"] = it }
        return out
    }

    internal fun parseWifiOutput(text: String): WifiMetrics? {
        val rssi = Regex("""RSSI:\s*(-?\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in -127..-1 }
        val speed = Regex("""Link speed:\s*(\d+)\s*Mbps""").find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
        val freq = Regex("""Frequency:\s*(\d+)\s*MHz""").find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
        val ssid =
            Regex("""SSID:\s*"([^"]+)"""").find(text)?.groupValues?.get(1)
                ?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
        if (rssi == null && speed == null && freq == null && ssid == null) return null
        return WifiMetrics(rssi, speed, freq, ssid)
    }

    internal fun parseTelephonyOutput(text: String): CellMetrics? {
        val nrRsrp = Regex("""ssRsrp\s*=\s*(-\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in -150..-30 }
        val nrRsrq = Regex("""ssRsrq\s*=\s*(-\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in -40..0 }
        val nrSinr = Regex("""ssSinr\s*=\s*(-?\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in -30..50 }
        if (nrRsrp != null) return CellMetrics(nrRsrp, nrRsrq, nrSinr, "5G")

        val lteRsrp = Regex("""rsrp\s*=\s*(-\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in -150..-30 }
        val lteRsrq = Regex("""rsrq\s*=\s*(-\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in -40..0 }
        val lteSnr = Regex("""rssnr\s*=\s*(-?\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in -30..50 }
        if (lteRsrp != null) return CellMetrics(lteRsrp, lteRsrq, lteSnr, "LTE")

        val rssi = Regex("""rssi\s*=\s*(-\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in -140..-30 }
        if (rssi != null) return CellMetrics(rssi, null, null, null)
        return null
    }

    private val VALID_PKG = Regex("""^[a-zA-Z0-9._]+$""")
}
