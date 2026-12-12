package dev.omalauncher.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory

class KernelSuTest {
    @Test
    fun suBinaryIsAbsoluteAndMountMasterIsOptIn() {
        assertTrue(KernelSu.suBinary().startsWith("/"))
        val plain = KernelSu.suCommand("id -u")
        assertFalse(plain.contains("--mount-master"))
        assertEquals(listOf(KernelSu.suBinary(), "-c", "id -u"), plain)
        val master = KernelSu.suCommand("sh enter_chroot.sh", mountMaster = true)
        assertEquals(listOf(KernelSu.suBinary(), "--mount-master", "-c", "sh enter_chroot.sh"), master)
    }

    @Test
    fun parsesProbeOutputAndChrootCapabilities() {
        val full = KernelSu.parseProbeOutput("0\nCapEff:\t000001ffffffffff\n")
        assertTrue(full.first)
        assertTrue(full.second)
        assertEquals("000001ffffffffff", full.third)

        val emptyCaps = KernelSu.parseProbeOutput("0\nCapEff:\t0000000000000000\n")
        assertTrue(emptyCaps.first)
        assertFalse(emptyCaps.second)
        assertEquals("0000000000000000", emptyCaps.third)

        val minimal = KernelSu.parseProbeOutput("0\nCapEff:\t0000000000240002\n")
        assertTrue(minimal.first)
        assertTrue(minimal.second)

        assertFalse(KernelSu.parseCapEffHasChroot("0000000000200002"))
        assertFalse(KernelSu.parseCapEffHasChroot("0000000000040002"))
        assertFalse(KernelSu.parseCapEffHasChroot("0000000000240000"))
        assertFalse(KernelSu.parseCapEffHasChroot("not-hex"))

        val nonRoot = KernelSu.parseProbeOutput("10609\nCapEff:\t000001ffffffffff\n")
        assertFalse(nonRoot.first)
        assertFalse(nonRoot.second)

        val empty = KernelSu.parseProbeOutput("")
        assertFalse(empty.first)
        assertFalse(empty.second)
    }

    @Test
    fun shellScriptsPassSyntaxAndAndroidSuCliChecks() {
        for (rel in listOf("src/main/assets/enter_chroot.sh", "src/main/assets/android-su.sh")) {
            val script = File(rel)
            assertTrue("missing $rel", script.isFile)
            val check = ProcessBuilder("/bin/sh", "-n", script.absolutePath).redirectErrorStream(true).start()
            assertTrue(check.waitFor(10, TimeUnit.SECONDS))
            assertEquals(check.inputStream.bufferedReader().readText(), 0, check.exitValue())
        }

        val enterChroot = File("src/main/assets/enter_chroot.sh").readText()
        assertTrue(enterChroot.contains("ensure_wayland_sepolicy"))
        assertTrue(enterChroot.contains("allow untrusted_app tmpfs file"))
        assertTrue(enterChroot.contains(".local/share/pki"))

        val androidSu = File("src/main/assets/android-su.sh")
        assertTrue(androidSu.readText().contains("FIX_NULL_FDS"))
        val help = ProcessBuilder("/bin/sh", androidSu.absolutePath, "--help").redirectErrorStream(true).start()
        assertTrue(help.waitFor(10, TimeUnit.SECONDS))
        assertEquals(0, help.exitValue())
        assertTrue(help.inputStream.bufferedReader().readText().contains("usage: android-su"))

        val missing =
            ProcessBuilder("/bin/sh", androidSu.absolutePath, "id")
                .apply { environment()["ANDROID_SU_ROOT"] = "/nonexistent-android-host-root" }
                .redirectErrorStream(true)
                .start()
        assertTrue(missing.waitFor(10, TimeUnit.SECONDS))
        assertEquals(1, missing.exitValue())
        assertTrue(missing.inputStream.bufferedReader().readText().contains("KernelSU root chroot"))

        val fakeRoot = createTempDirectory("fake-android-root").toFile()
        try {
            val bin = File(fakeRoot, "system/bin").apply { mkdirs() }
            File(bin, "sh").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
            File(bin, "env").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
            val missingCmd =
                ProcessBuilder("/bin/sh", androidSu.absolutePath, "-c")
                    .apply { environment()["ANDROID_SU_ROOT"] = fakeRoot.absolutePath }
                    .redirectErrorStream(true)
                    .start()
            assertTrue(missingCmd.waitFor(10, TimeUnit.SECONDS))
            assertEquals(2, missingCmd.exitValue())
        } finally {
            fakeRoot.deleteRecursively()
        }
    }

    @Test
    fun parsesThermalZones() {
        val sample =
            """
            BIG=44100
            MID=41200
            G3D=39500
            battery=34800
            virtual-skin=35100
            invalid=abc
            """.trimIndent()
        val temps = KernelSu.parseThermalOutput(sample)
        assertEquals(44.1, temps["cpu"]!!, 0.01)
        assertEquals(39.5, temps["gpu"]!!, 0.01)
        assertEquals(35.1, temps["skin"]!!, 0.01)
        assertEquals(34.8, temps["battery"]!!, 0.01)
    }

    @Test
    fun parsesWifiStatus() {
        val sample =
            """
            Wifi is enabled
            Wifi is connected to "Home5G"
            SSID: "Home5G", BSSID: aa:bb:cc:dd:ee:ff, RSSI: -54, Link speed: 866Mbps, Frequency: 5180MHz
            """.trimIndent()
        val wifi = KernelSu.parseWifiOutput(sample)
        assertNotNull(wifi)
        assertEquals(-54, wifi?.rssi)
        assertEquals(866, wifi?.linkSpeedMbps)
        assertEquals(5180, wifi?.frequencyMhz)
        assertEquals("Home5G", wifi?.ssid)
    }

    @Test
    fun parsesTelephonySignal() {
        val lteSample = "mSignalStrength=SignalStrength:{mLte=CellSignalStrengthLte: rssi=-65 rsrp=-93 rsrq=-9 rssnr=14}"
        val lte = KernelSu.parseTelephonyOutput(lteSample)
        assertEquals(-93, lte?.dbm)
        assertEquals(-9, lte?.rsrq)
        assertEquals(14, lte?.sinr)
        assertEquals("LTE", lte?.type)

        val nrSample = "mSignalStrength=SignalStrength:{mNr=CellSignalStrengthNr:{ ssRsrp = -87 ssRsrq = -11 ssSinr = 18 }}"
        val nr = KernelSu.parseTelephonyOutput(nrSample)
        assertEquals(-87, nr?.dbm)
        assertEquals(-11, nr?.rsrq)
        assertEquals(18, nr?.sinr)
        assertEquals("5G", nr?.type)
    }

    @Test
    fun execReturnsResultWithoutThrowingWhenSuMissing() {
        val res = KernelSu.exec("true", timeoutSeconds = 1)
        assertTrue(res.exitCode >= 0)
    }

    @Test
    fun grantAppPrivilegesScriptDisablesPhantomProcessKillerNonFatally() {
        val script = KernelSu.grantAppPrivilegesScript("dev.omalauncher")
        assertTrue(script.contains("appops set 'dev.omalauncher' MANAGE_EXTERNAL_STORAGE allow 2>/dev/null || true"))
        assertTrue(script.contains("settings put global settings_enable_monitor_phantom_procs false 2>/dev/null || true"))
        assertTrue(script.contains("device_config put activity_manager max_phantom_processes 2147483647 2>/dev/null || true"))
        val commands = script.split("; ")
        assertEquals(8, commands.size)
        assertTrue(commands.all { it.endsWith("2>/dev/null || true") })
        val syntax = ProcessBuilder("/bin/sh", "-n", "-c", script).redirectErrorStream(true).start()
        assertTrue(syntax.waitFor(10, TimeUnit.SECONDS))
        assertEquals(syntax.inputStream.bufferedReader().readText(), 0, syntax.exitValue())
    }

    @Test
    fun sessionBusLocalConfigAllowsAllUsers() {
        assertTrue(SessionBus.LOCAL_CONFIG.contains("<allow user=\"*\"/>"))
    }

    @Test
    fun pmInstallDefaultsWithoutAutoGrantAndSupportsExplicitGrant() {
        val defScript = KernelSu.pmInstallScript("/tmp/app.apk", "/data/local/tmp/out.apk", grantPermissions = false)
        assertTrue(defScript.contains("pm install -r '/data/local/tmp/out.apk'"))
        assertFalse(defScript.contains(" -g "))

        val grantScript = KernelSu.pmInstallScript("/tmp/app.apk", "/data/local/tmp/out.apk", grantPermissions = true)
        assertTrue(grantScript.contains("pm install -r -g '/data/local/tmp/out.apk'"))
    }
}
