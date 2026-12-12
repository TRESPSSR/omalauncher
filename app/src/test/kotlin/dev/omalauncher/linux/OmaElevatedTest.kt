package dev.omalauncher.linux

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class OmaElevatedTest {
    private val script = File("src/main/assets/user/oma-elevated")

    @Test fun pacmanAllowlistAndAbortConnAreEnforced() {
        val python = listOf("/usr/bin/python3", "/usr/local/bin/python3").firstOrNull { File(it).canExecute() }
        assumeTrue("needs python3", python != null)
        assumeTrue("script present", script.isFile)

        val scriptPath = script.canonicalPath.replace("\\", "\\\\").replace("\"", "\\\"")
        val pyTest = """
import importlib.machinery
import importlib.util
import os
import pwd
import selectors
import socket
import tempfile
import unittest

LOADER = importlib.machinery.SourceFileLoader("oma_elevated", "$scriptPath")
SPEC = importlib.util.spec_from_loader("oma_elevated", LOADER)
MOD = importlib.util.module_from_spec(SPEC)
LOADER.exec_module(MOD)


class TestOmaElevated(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.orig_prefix = MOD.BUILDER_HOME_PREFIX
        self.orig_which = MOD.shutil.which
        self.orig_exists = MOD.os.path.exists
        self.builder_dir = os.path.join(self.tmp.name, "home", "builder")
        os.makedirs(self.builder_dir, exist_ok=True)
        MOD.BUILDER_HOME_PREFIX = os.path.realpath(self.builder_dir) + os.sep

    def tearDown(self):
        MOD.BUILDER_HOME_PREFIX = self.orig_prefix
        MOD.shutil.which = self.orig_which
        MOD.os.path.exists = self.orig_exists
        self.tmp.cleanup()

    def test_01_valid_yay_and_makepkg_invocations_allowed(self):
        pkg = os.path.join(self.builder_dir, "foo-1.0-1-any.pkg.tar.zst")
        with open(pkg, "w", encoding="utf-8") as fh:
            fh.write("pkg")
        valid = [
            ["-S", "--needed", "--noconfirm", "git", "base-devel"],
            ["-Syu", "--noconfirm", "--color=always"],
            ["-S", "--asdeps", "--color", "auto", "python-foo"],
            ["-T", "git", "python>=3.10"],
            ["--deptest", "git"],
            ["-Qi", "pacman"],
            ["-Qq"],
            ["-D", "--asexplicit", "python-foo"],
            ["-Rns", "--noconfirm", "orphan"],
            ["-U", "--noconfirm", pkg],
            ["--upgrade", "--needed", "--", "foo-1.0-1-any.pkg.tar.zst"],
            ["--overwrite", "*", "--assume-installed", "foo=1", "--noprogressbar", "--ask=4", "-S", "bar"],
        ]
        for args in valid:
            self.assertIsNone(MOD.validate_builder_pacman_args(args, self.builder_dir), f"unexpected rejection: {args}")

    def test_02_abbreviations_and_forbidden_flags_rejected(self):
        pkg = os.path.join(self.tmp.name, "evil.pkg.tar.zst")
        with open(pkg, "w", encoding="utf-8") as fh:
            fh.write("evil")
        bad = [
            ["--hook=/tmp/h", "-S", "foo"],
            ["--hookdir", "/tmp/h", "-S", "foo"],
            ["--up", pkg],
            ["--upg", pkg],
            ["--sysr=/tmp/r", "-S", "foo"],
            ["--sysroot", "/tmp/r", "-S", "foo"],
            ["--conf=/tmp/c", "-S", "foo"],
            ["--config=/tmp/c", "-S", "foo"],
            ["--dbp=/tmp/db", "-S", "foo"],
            ["--cach=/tmp/c", "-S", "foo"],
            ["--gpgd=/tmp/g", "-S", "foo"],
            ["--logf=/tmp/l", "-S", "foo"],
            ["--roo=/tmp/r", "-S", "foo"],
            ["--arc=x86_64", "-S", "foo"],
            ["-r", "/tmp", "-S", "foo"],
            ["-b", "/tmp", "-S", "foo"],
            ["-Sr", "/tmp", "foo"],
            ["--color=bogus", "-S", "foo"],
            ["--color=", "-S", "foo"],
            ["--color"],
            ["--ask=abc", "-S", "foo"],
            ["--noconfirm=1", "-S", "foo"],
            ["--unknown-flag", "-S", "foo"],
            ["-Z", "foo"],
        ]
        for args in bad:
            self.assertIsNotNone(MOD.validate_builder_pacman_args(args, self.builder_dir), f"expected rejection: {args}")

    def test_03_upgrade_targets_strictly_confined(self):
        outside = os.path.join(self.tmp.name, "outside.pkg.tar.zst")
        sibling = os.path.join(self.tmp.name, "home", "builder2", "sib.pkg.tar.zst")
        os.makedirs(os.path.dirname(sibling), exist_ok=True)
        for p in (outside, sibling):
            with open(p, "w", encoding="utf-8") as fh:
                fh.write("x")
        escape_link = os.path.join(self.builder_dir, "escape.pkg.tar.zst")
        os.symlink(outside, escape_link)

        for args in (
            ["-U"],
            ["--upgrade"],
            ["-U", outside],
            ["-U", sibling],
            ["-U", escape_link],
            ["-U", "https://evil.example/foo.pkg.tar.zst"],
            ["-S", "--upgrade", outside],
        ):
            self.assertIsNotNone(MOD.validate_builder_pacman_args(args, self.builder_dir), f"expected confinement error: {args}")

    def test_04_builder_blocked_from_android_su_and_non_pacman(self):
        builder_pw = pwd.struct_passwd(("builder", "x", 962, 962, "", "/home/builder", "/bin/bash"))
        res, err = MOD.resolve_request(builder_pw, {"op": "android-su", "argv": ["id"]})
        self.assertIsNone(res)
        self.assertIn("not permitted", err)

        MOD.shutil.which = lambda prog, path=None: "/usr/bin/bash" if prog == "bash" else None
        MOD.os.path.exists = lambda p: p == "/usr/bin/bash"
        res2, err2 = MOD.resolve_request(builder_pw, {"op": "sudo", "user": "root", "argv": ["bash", "-c", "id"]})
        self.assertIsNone(res2)
        self.assertIn("not permitted", err2)

    def test_05_abort_conn_closes_socket_even_with_running_proc(self):
        a, b = socket.socketpair()
        sel = selectors.DefaultSelector()
        try:
            root_pw = pwd.getpwuid(0)
            session = MOD.ClientSession(a, root_pw)
            sel.register(a, selectors.EVENT_READ, data=("conn", session))

            class DummyProc:
                pid = 999999

                def send_signal(self, _sig):
                    pass

            session.proc = DummyProc()
            session.state = "RUNNING"
            session.use_tty = False
            session.in_buf.extend(b"D" + (4096).to_bytes(4, "little"))
            session._process_in_buf(sel)
            self.assertEqual(a.fileno(), -1)
            self.assertFalse(session.conn_open)
        finally:
            sel.close()
            try:
                a.close()
            except OSError:
                pass
            try:
                b.close()
            except OSError:
                pass


suite = unittest.defaultTestLoader.loadTestsFromTestCase(TestOmaElevated)
res = unittest.TextTestRunner(verbosity=2).run(suite)
if not res.wasSuccessful():
    raise SystemExit(1)
"""
        val tmp = File.createTempFile("oma-elevated-test-", ".py").apply { writeText(pyTest) }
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
