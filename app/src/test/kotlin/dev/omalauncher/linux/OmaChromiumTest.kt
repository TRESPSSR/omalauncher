package dev.omalauncher.linux

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class OmaChromiumTest {
    private val script = File("src/main/assets/user/oma-chromium")

    @Test fun chromiumWrapperCoversAllCases() {
        val python = listOf("/usr/bin/python3", "/usr/local/bin/python3").firstOrNull { File(it).canExecute() }
        assumeTrue("needs python3", python != null)
        assumeTrue("script present", script.isFile)

        val scriptPath = script.canonicalPath.replace("\\", "\\\\").replace("\"", "\\\"")
        val pyTest = """
import importlib.machinery
import importlib.util
import os
import stat
import tempfile
import unittest

LOADER = importlib.machinery.SourceFileLoader("oma_chromium", "$scriptPath")
SPEC = importlib.util.spec_from_loader("oma_chromium", LOADER)
MOD = importlib.util.module_from_spec(SPEC)
LOADER.exec_module(MOD)


def make_exe(path, body="#!/bin/sh\nexit 0\n"):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as fh:
        fh.write(body)
    os.chmod(path, 0o755)
    return path


class TestOmaChromium(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = self.tmp.name
        self.cfg = os.path.join(self.root, "config")
        os.makedirs(self.cfg, exist_ok=True)
        self.orig_browsers = MOD.BROWSERS
        self.orig_which = MOD.shutil.which

    def tearDown(self):
        MOD.BROWSERS = self.orig_browsers
        MOD.shutil.which = self.orig_which
        self.tmp.cleanup()

    def make_fake_browsers(self, names):
        fake = {}
        for name, spec in self.orig_browsers.items():
            p = os.path.join(self.root, "bins", name)
            if name in names:
                make_exe(p)
            fake[name] = {**spec, "paths": [p]}
        MOD.BROWSERS = fake
        MOD.shutil.which = lambda _name: None
        return fake

    def base_env(self, **extra):
        env = {
            "HOME": self.root,
            "XDG_CONFIG_HOME": self.cfg,
            "OMALAUNCHER_ROOT": "ksu",
        }
        env.update(extra)
        return env

    def test_01_resolve_chromium_explicit(self):
        fake = self.make_fake_browsers({"chromium", "brave"})
        name, _spec, real, rem = MOD.resolve_browser(["chromium", "https://example.com"], self.base_env())
        self.assertEqual(name, "chromium")
        self.assertEqual(real, fake["chromium"]["paths"][0])
        self.assertEqual(rem, ["https://example.com"])

    def test_02_resolve_brave_explicit(self):
        fake = self.make_fake_browsers({"brave"})
        name, _spec, real, rem = MOD.resolve_browser(["brave", "--incognito"], self.base_env())
        self.assertEqual(name, "brave")
        self.assertEqual(real, fake["brave"]["paths"][0])
        self.assertEqual(rem, ["--incognito"])

    def test_03_resolve_brave_origin_nightly_explicit(self):
        fake = self.make_fake_browsers({"brave-origin-nightly"})
        name, spec, real, rem = MOD.resolve_browser(["brave-origin-nightly", "https://a.test"], self.base_env())
        self.assertEqual(name, "brave-origin-nightly")
        self.assertEqual(real, fake["brave-origin-nightly"]["paths"][0])
        self.assertEqual(spec["default_data_dir"], ("BraveSoftware", "Brave-Origin-Nightly"))
        self.assertEqual(rem, ["https://a.test"])

    def test_04_resolve_vivaldi_explicit(self):
        fake = self.make_fake_browsers({"vivaldi"})
        name, spec, real, _ = MOD.resolve_browser(["vivaldi"], self.base_env())
        self.assertEqual(name, "vivaldi")
        self.assertEqual(real, fake["vivaldi"]["paths"][0])
        self.assertEqual(spec["flags_file"], "vivaldi-flags.conf")

    def test_05_resolve_ungoogled_chromium_explicit(self):
        fake = self.make_fake_browsers({"ungoogled-chromium"})
        name, spec, real, _ = MOD.resolve_browser(["ungoogled-chromium"], self.base_env())
        self.assertEqual(name, "ungoogled-chromium")
        self.assertEqual(real, fake["ungoogled-chromium"]["paths"][0])
        self.assertEqual(spec["flags_file"], "ungoogled-chromium-flags.conf")

    def test_06_resolve_explicit_path_arg(self):
        self.make_fake_browsers(set())
        custom = make_exe(os.path.join(self.root, "opt", "custom-browser", "chrome-bin"))
        name, _spec, real, rem = MOD.resolve_browser([custom, "--new-window"], self.base_env())
        self.assertEqual(name, "chrome-bin")
        self.assertEqual(real, custom)
        self.assertEqual(rem, ["--new-window"])

    def test_07_resolve_oma_chromium_bin_env(self):
        self.make_fake_browsers(set())
        custom = make_exe(os.path.join(self.root, "custom", "brave"))
        name, spec, real, rem = MOD.resolve_browser(["https://b.test"], self.base_env(OMA_CHROMIUM_BIN=custom))
        self.assertEqual(name, "brave")
        self.assertEqual(spec["flags_file"], "brave-flags.conf")
        self.assertEqual(real, custom)
        self.assertEqual(rem, ["https://b.test"])

    def test_08_resolve_oma_chromium_browser_env(self):
        fake = self.make_fake_browsers({"chromium", "vivaldi"})
        name, _spec, real, _ = MOD.resolve_browser([], self.base_env(OMA_CHROMIUM_BROWSER="vivaldi"))
        self.assertEqual(name, "vivaldi")
        self.assertEqual(real, fake["vivaldi"]["paths"][0])

    def test_09_autodetect_skips_empty_chromium_lib_stub(self):
        bin_stub = make_exe(os.path.join(self.root, "usr", "bin", "chromium"))
        os.makedirs(os.path.join(self.root, "usr", "lib", "chromium"), exist_ok=True)
        self.assertFalse(MOD.is_runnable(bin_stub))
        fake = self.make_fake_browsers({"brave"})
        fake["chromium"] = {**self.orig_browsers["chromium"], "paths": [bin_stub]}
        name, _spec, real, _ = MOD.resolve_browser(["https://c.test"], self.base_env())
        self.assertEqual(name, "brave")
        self.assertEqual(real, fake["brave"]["paths"][0])

    def test_10_url_not_misread_as_browser_path(self):
        fake = self.make_fake_browsers({"chromium"})
        name, _spec, real, rem = MOD.resolve_browser(["https://example.com/a/b"], self.base_env())
        self.assertEqual(name, "chromium")
        self.assertEqual(real, fake["chromium"]["paths"][0])
        self.assertEqual(rem, ["https://example.com/a/b"])

    def test_11_missing_browser_raises(self):
        self.make_fake_browsers(set())
        with self.assertRaises(FileNotFoundError):
            MOD.resolve_browser(["https://missing.test"], self.base_env())

    def test_12_shlex_flags_files_and_envs(self):
        with open(os.path.join(self.cfg, "oma-chromium-flags.conf"), "w", encoding="utf-8") as fh:
            fh.write("# comment\n--force-device-scale-factor=1.5\n")
        with open(os.path.join(self.cfg, "brave-flags.conf"), "w", encoding="utf-8") as fh:
            fh.write('--proxy-server="socks5://127.0.0.1:1080"\n')
        env = self.base_env(OMA_CHROMIUM_FLAGS="--mute-audio", BRAVE_FLAGS="--start-maximized", FLAG="--incognito")
        argv, _ = MOD.build_launch_plan(self.orig_browsers["brave"], "/opt/brave/brave", [], env, suid_sandbox=True, dev_shm_ok=True)
        self.assertIn("--force-device-scale-factor=1.5", argv)
        self.assertIn("--proxy-server=socks5://127.0.0.1:1080", argv)
        self.assertIn("--mute-audio", argv)
        self.assertIn("--start-maximized", argv)
        self.assertIn("--incognito", argv)

    def test_13_unbalanced_quotes_raise_value_error(self):
        with open(os.path.join(self.cfg, "chromium-flags.conf"), "w", encoding="utf-8") as fh:
            fh.write('--broken="unclosed\n')
        with self.assertRaises(ValueError):
            MOD.build_launch_plan(self.orig_browsers["chromium"], "/usr/lib/chromium/chromium", [], self.base_env(), suid_sandbox=True, dev_shm_ok=True)

    def test_14_user_data_dir_preservation_and_defaults(self):
        argv_c, updates_c = MOD.build_launch_plan(self.orig_browsers["chromium"], "/usr/lib/chromium/chromium", [], self.base_env(), suid_sandbox=True, dev_shm_ok=True)
        self.assertNotIn("CHROME_USER_DATA_DIR", updates_c)
        self.assertEqual(argv_c[0], "/usr/lib/chromium/chromium")

        _, updates_bon = MOD.build_launch_plan(self.orig_browsers["brave-origin-nightly"], "/opt/brave/brave-origin", [], self.base_env(), suid_sandbox=True, dev_shm_ok=True)
        self.assertEqual(updates_bon["CHROME_USER_DATA_DIR"], os.path.join(self.cfg, "BraveSoftware", "Brave-Origin-Nightly"))

        custom_dir = os.path.join(self.root, "custom-prof")
        _, updates_env = MOD.build_launch_plan(self.orig_browsers["brave-origin-nightly"], "/opt/brave/brave-origin", [], self.base_env(CHROME_USER_DATA_DIR=custom_dir), suid_sandbox=True, dev_shm_ok=True)
        self.assertEqual(updates_env, {})

        argv_cli, updates_cli = MOD.build_launch_plan(self.orig_browsers["brave-origin-nightly"], "/opt/brave/brave-origin", [f"--user-data-dir={custom_dir}"], self.base_env(), suid_sandbox=True, dev_shm_ok=True)
        self.assertEqual(updates_cli, {})
        self.assertIn(f"--user-data-dir={custom_dir}", argv_cli)

    def test_15_suid_sandbox_conditions_and_vivaldi_sandbox(self):
        vdir = os.path.join(self.root, "vivaldi")
        os.makedirs(vdir, exist_ok=True)
        vbin = make_exe(os.path.join(vdir, "vivaldi"))
        vsb = make_exe(os.path.join(vdir, "vivaldi-sandbox"))
        orig_stat = MOD.os.stat
        orig_statvfs = MOD.os.statvfs
        orig_geteuid = MOD.os.geteuid

        class FakeStat:
            st_mode = stat.S_IFREG | 0o4755
            st_uid = 0

        class FakeVfs:
            f_flag = 0

        try:
            MOD.os.geteuid = lambda: 10611
            MOD.os.stat = lambda p: FakeStat() if p == vsb else orig_stat(p)
            MOD.os.statvfs = lambda p: FakeVfs() if p == vsb else orig_statvfs(p)
            self.assertTrue(MOD.can_use_suid_sandbox(vbin, {"OMALAUNCHER_ROOT": "ksu"}))
            self.assertFalse(MOD.can_use_suid_sandbox(vbin, {"OMALAUNCHER_ROOT": "proot"}))
            self.assertFalse(MOD.can_use_suid_sandbox(vbin, {"OMALAUNCHER_ROOT": "ksu", "OMA_CHROMIUM_NO_SANDBOX": "1"}))
            FakeVfs.f_flag = getattr(os, "ST_NOSUID", 2)
            self.assertFalse(MOD.can_use_suid_sandbox(vbin, {"OMALAUNCHER_ROOT": "ksu"}))
            FakeVfs.f_flag = 0
            FakeStat.st_mode = stat.S_IFREG | 0o0755
            self.assertFalse(MOD.can_use_suid_sandbox(vbin, {"OMALAUNCHER_ROOT": "ksu"}))
            FakeStat.st_mode = stat.S_IFREG | 0o4755
            MOD.os.geteuid = lambda: 0
            self.assertFalse(MOD.can_use_suid_sandbox(vbin, {"OMALAUNCHER_ROOT": "ksu"}))
        finally:
            MOD.os.stat = orig_stat
            MOD.os.statvfs = orig_statvfs
            MOD.os.geteuid = orig_geteuid

    def test_16_software_with_suid_sandbox_omits_no_sandbox_and_gpu_sandbox(self):
        argv, _ = MOD.build_launch_plan(self.orig_browsers["chromium"], "/usr/lib/chromium/chromium", [], self.base_env(), suid_sandbox=True, dev_shm_ok=True)
        self.assertNotIn("--no-sandbox", argv)
        self.assertNotIn("--disable-gpu-sandbox", argv)
        self.assertNotIn("--disable-dev-shm-usage", argv)
        self.assertIn("--disable-gpu", argv)

    def test_17_proot_fallback_adds_no_sandbox_and_gpu_sandbox(self):
        argv, _ = MOD.build_launch_plan(self.orig_browsers["chromium"], "/usr/lib/chromium/chromium", [], self.base_env(OMALAUNCHER_ROOT="proot"), suid_sandbox=False, dev_shm_ok=False)
        self.assertIn("--no-sandbox", argv)
        self.assertIn("--disable-gpu-sandbox", argv)
        self.assertIn("--disable-dev-shm-usage", argv)
        self.assertIn("--disable-gpu", argv)

    def test_18_dev_shm_threshold_logic(self):
        orig_isdir = MOD.os.path.isdir
        orig_access = MOD.os.access
        orig_statvfs = MOD.os.statvfs
        orig_is_tmpfs = MOD.is_tmpfs_mount

        class ShmVfs:
            f_frsize = 4096
            f_bsize = 4096
            f_blocks = (512 * 1024 * 1024) // 4096

        try:
            MOD.os.path.isdir = lambda p: True if p == "/dev/shm" else orig_isdir(p)
            MOD.os.access = lambda p, m: True if p == "/dev/shm" else orig_access(p, m)
            MOD.os.statvfs = lambda p: ShmVfs() if p == "/dev/shm" else orig_statvfs(p)
            MOD.is_tmpfs_mount = lambda p: p == "/dev/shm"
            self.assertTrue(MOD.has_usable_dev_shm())
            ShmVfs.f_blocks = (64 * 1024 * 1024) // 4096
            self.assertFalse(MOD.has_usable_dev_shm())
            ShmVfs.f_blocks = (512 * 1024 * 1024) // 4096
            MOD.is_tmpfs_mount = lambda _p: False
            self.assertFalse(MOD.has_usable_dev_shm())
        finally:
            MOD.os.path.isdir = orig_isdir
            MOD.os.access = orig_access
            MOD.os.statvfs = orig_statvfs
            MOD.is_tmpfs_mount = orig_is_tmpfs

    def test_19_gpu_mode_and_sandbox_env(self):
        argv, _ = MOD.build_launch_plan(self.orig_browsers["brave"], "/usr/bin/brave", ["--gpu"], self.base_env(), suid_sandbox=True, dev_shm_ok=True)
        self.assertNotIn("--disable-gpu", argv)
        self.assertIn("--use-gl=angle", argv)
        self.assertIn("--use-angle=vulkan", argv)
        self.assertIn("--disable-gpu-compositing", argv)
        self.assertIn("--disable-gpu-sandbox", argv)
        self.assertNotIn("--no-sandbox", argv)

        argv_env, _ = MOD.build_launch_plan(self.orig_browsers["brave"], "/usr/bin/brave", [], self.base_env(OMA_CHROMIUM_GPU="1", OMA_CHROMIUM_GPU_SANDBOX="1"), suid_sandbox=True, dev_shm_ok=True)
        self.assertIn("--use-angle=vulkan", argv_env)
        self.assertNotIn("--disable-gpu-sandbox", argv_env)

    def test_20_gpu_full_and_software_override(self):
        argv, _ = MOD.build_launch_plan(self.orig_browsers["chromium"], "/usr/lib/chromium/chromium", ["--gpu-full"], self.base_env(), suid_sandbox=True, dev_shm_ok=True)
        self.assertIn("--use-gl=angle", argv)
        self.assertIn("--use-angle=vulkan", argv)
        self.assertNotIn("--disable-gpu-compositing", argv)
        self.assertIn("--disable-gpu-sandbox", argv)

        argv_sw, _ = MOD.build_launch_plan(self.orig_browsers["chromium"], "/usr/lib/chromium/chromium", ["--software"], self.base_env(OMA_CHROMIUM_GPU="1"), suid_sandbox=True, dev_shm_ok=True)
        self.assertIn("--disable-gpu", argv_sw)
        self.assertNotIn("--use-angle=vulkan", argv_sw)

    def test_21_double_dash_stops_gpu_switch_stripping(self):
        argv, _ = MOD.build_launch_plan(self.orig_browsers["chromium"], "/usr/lib/chromium/chromium", ["--", "--gpu"], self.base_env(), suid_sandbox=True, dev_shm_ok=True)
        self.assertIn("--disable-gpu", argv)
        self.assertIn("--gpu", argv)
        self.assertNotIn("--use-angle=vulkan", argv)

    def test_22_no_duplicate_shm_or_no_sandbox_flags(self):
        argv, _ = MOD.build_launch_plan(
            self.orig_browsers["chromium"],
            "/usr/lib/chromium/chromium",
            ["--no-sandbox", "--disable-dev-shm-usage"],
            self.base_env(),
            suid_sandbox=False,
            dev_shm_ok=False,
        )
        self.assertEqual(argv.count("--no-sandbox"), 1)
        self.assertEqual(argv.count("--disable-dev-shm-usage"), 1)

    def test_23_prepare_alarm_runtime_acls_and_lchown(self):
        src_dir = os.path.join(self.root, "run", "user", "0")
        dst_dir = os.path.join(self.root, "run", "user", "961")
        pulse_dir = os.path.join(src_dir, "pulse")
        replies_dir = os.path.join(src_dir, "agent-status-replies")
        os.makedirs(pulse_dir, exist_ok=True)
        os.makedirs(replies_dir, exist_ok=True)

        created_socks = []
        import socket as pysock
        for rel in ("wayland-0", "phone.sock", os.path.join("pulse", "native")):
            p = os.path.join(src_dir, rel)
            s = pysock.socket(pysock.AF_UNIX, pysock.SOCK_STREAM)
            s.bind(p)
            created_socks.append(s)

        facl_calls = []
        chown_calls = []
        lchown_calls = []
        orig_run = MOD.subprocess.run
        orig_chown = MOD.os.chown
        orig_lchown = MOD.os.lchown
        orig_which = MOD.shutil.which
        orig_stat = MOD.os.stat
        try:
            MOD.shutil.which = lambda name: "/usr/bin/setfacl" if name == "setfacl" else orig_which(name)
            MOD.subprocess.run = lambda cmd, **kw: facl_calls.append(list(cmd)) or orig_run(["true"])
            MOD.os.chown = lambda p, u, g: chown_calls.append((p, u, g))
            MOD.os.lchown = lambda p, u, g: lchown_calls.append((p, u, g))
            MOD.os.stat = lambda p, *a, **kw: type("S", (), {"st_mode": orig_stat(p).st_mode, "st_uid": 10611})()

            out = MOD.prepare_alarm_runtime(961, 962, src_dir=src_dir, dst_dir=dst_dir)
            self.assertEqual(out, dst_dir)
            self.assertIn(["setfacl", "-m", "u:961:x", src_dir], facl_calls)
            self.assertIn(["setfacl", "-m", "u:961:x", pulse_dir], facl_calls)
            self.assertIn(["setfacl", "-m", "u:961:rx", replies_dir], facl_calls)
            self.assertIn(["setfacl", "-m", "u:961:rw", os.path.join(src_dir, "wayland-0")], facl_calls)
            self.assertIn(["setfacl", "-m", "u:961:rw", os.path.join(src_dir, "phone.sock")], facl_calls)
            self.assertIn(["setfacl", "-m", "u:961:rw", os.path.join(pulse_dir, "native")], facl_calls)
            self.assertTrue(os.path.islink(os.path.join(dst_dir, "phone.sock")))
            self.assertIn((os.path.join(dst_dir, "phone.sock"), 961, 962), lchown_calls)
            self.assertIn((dst_dir, 961, 962), chown_calls)
        finally:
            MOD.subprocess.run = orig_run
            MOD.os.chown = orig_chown
            MOD.os.lchown = orig_lchown
            MOD.shutil.which = orig_which
            MOD.os.stat = orig_stat
            for s in created_socks:
                s.close()


suite = unittest.defaultTestLoader.loadTestsFromTestCase(TestOmaChromium)
res = unittest.TextTestRunner(verbosity=2).run(suite)
if not res.wasSuccessful():
    raise SystemExit(1)
"""
        val tmp = File.createTempFile("oma-chromium-test-", ".py").apply { writeText(pyTest) }
        try {
            val proc = ProcessBuilder(python!!, tmp.absolutePath).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            assertEquals("Process timed out:\n$out", true, proc.waitFor(30, TimeUnit.SECONDS))
            assertEquals("Python unit tests failed:\n$out", 0, proc.exitValue())
        } finally {
            tmp.delete()
        }
    }
}
