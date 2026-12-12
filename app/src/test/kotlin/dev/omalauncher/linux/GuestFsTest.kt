package dev.omalauncher.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class GuestFsTest {
    @get:Rule val dir = TemporaryFolder()

    private val root by lazy { dir.newFolder("arch") }

    private val tmp by lazy { dir.newFolder("tmp") }

    private val own by lazy { dir.newFolder("widget-state").also { File(it, "x.owl.json").writeText("{\"token\":\"t\"}") } }

    private fun hostOf(path: String) = if (path == "/tmp" || path.startsWith("/tmp/")) File(tmp, path.removePrefix("/tmp")) else File(root, path.removePrefix("/"))

    private val fs by lazy {
        own
        val visible = listOf(root, tmp).map { it.canonicalFile }
        GuestFs(::hostOf) { real -> visible.any { real.startsWith(it) } }
    }

    private fun file(
        path: String,
        text: String,
    ) = File(root, path.removePrefix("/")).also {
        it.parentFile!!.mkdirs()
        it.writeText(text)
    }

    private fun link(
        path: String,
        target: String,
    ) {
        val at = File(root, path.removePrefix("/"))
        at.parentFile!!.mkdirs()
        Files.createSymbolicLink(at.toPath(), File(target).toPath())
    }

    private fun read(path: String) = runCatching { fs.host(path).readText() }.getOrNull()

    @Test fun readsWhatTheGuestSees() {
        file("/usr/share/backgrounds/a.png", "png")
        file("/root/notes.txt", "notes")
        file("/usr/share/zoneinfo/Europe/Berlin", "tz")
        link("/etc/localtime", "/usr/share/zoneinfo/Europe/Berlin")
        link("/root/pics", "../usr/share/backgrounds")
        File(tmp, "out.json").writeText("{}")
        assertEquals("png", read("/usr/share/backgrounds/a.png"))
        assertEquals("notes", read("/root/notes.txt"))
        assertEquals("tz", read("/etc/localtime"))
        assertEquals("png", read("/root/pics/a.png"))
        assertEquals("{}", read("/tmp/out.json"))
        assertEquals("notes", read("/root/../root/./notes.txt"))
    }

    @Test fun neverLeavesTheGuest() {
        assertEquals(null, read("/../widget-state/x.owl.json"))
        assertEquals(null, read("/../../../widget-state/x.owl.json"))
        link("/root/esc", "../../../widget-state")
        assertEquals(null, read("/root/esc/x.owl.json"))
        link("/root/abs", own.path)
        assertEquals(null, read("/root/abs/x.owl.json"))
        val leaky = GuestFs({ File(own, "x.owl.json") }) { real -> real.startsWith(root.canonicalFile) }
        assertTrue(runCatching { leaky.host("/x") }.exceptionOrNull() is IOException)
    }

    @Test fun loopsFail() {
        link("/a", "/b")
        link("/b", "/a")
        assertTrue(runCatching { fs.host("/a/x") }.exceptionOrNull() is IOException)
        val a = fs.list("/", showHidden = true).single { it.name == "a" }
        assertTrue(a.isLink)
        assertFalse(a.isDir)
    }

    @Test fun linksThemselvesStayUsable() {
        link("/root/abs", own.path)
        fs.delete("/root/abs")
        assertFalse(Files.exists(File(root, "root/abs").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(File(own, "x.owl.json").isFile)
    }

    @Test fun failedCutAndPasteKeepsOriginalFile() {
        val src = file("/root/keep.txt", "precious")
        val destDir = File(root, "locked").apply { mkdirs() }
        assertTrue(destDir.setWritable(false))
        try {
            val failed = runCatching { fs.paste(listOf("/root/keep.txt"), "/locked", move = true) }
            assertTrue(failed.isFailure)
            assertTrue(src.isFile)
            assertEquals("precious", src.readText())
            assertTrue(destDir.list().orEmpty().none { it.startsWith(".copy-") && it.endsWith(".part") })
        } finally {
            destDir.setWritable(true)
        }

        val srcDir = File(root, "ro-src").apply { mkdirs() }
        val guarded = file("/ro-src/guarded.txt", "stay")
        val openDest = File(root, "open-dest").apply { mkdirs() }
        assertTrue(srcDir.setWritable(false))
        try {
            val failed = runCatching { fs.paste(listOf("/ro-src/guarded.txt"), "/open-dest", move = true) }
            assertTrue(failed.isFailure)
            assertTrue(guarded.isFile)
            assertEquals("stay", guarded.readText())
            assertEquals(0, openDest.list()!!.size)
        } finally {
            srcDir.setWritable(true)
        }
    }

    @Test fun copyAndMoveLeaveNoTempFiles() {
        file("/root/sub/item.txt", "hello")
        val dst = File(root, "dst").apply { mkdirs() }
        fs.paste(listOf("/root/sub"), "/dst", move = false)
        assertEquals("hello", File(root, "root/sub/item.txt").readText())
        assertEquals("hello", File(root, "dst/sub/item.txt").readText())
        assertTrue(File(root, "dst/sub").list()!!.none { it.startsWith(".copy-") && it.endsWith(".part") })

        fs.paste(listOf("/root/sub"), "/dst", move = true)
        assertFalse(File(root, "root/sub").exists())
        assertEquals("hello", File(root, "dst/sub (copy)/item.txt").readText())
        assertTrue(dst.list()!!.none { it.startsWith(".copy-") && it.endsWith(".part") })
    }

    @Test fun migrateSharedConfigResolvesRelativeSymlinksAndPreservesUserFiles() {
        val freshRoot = dir.newFolder("fresh-arch")
        File(freshRoot, "home/alarm").mkdirs()
        Proot.migrateSharedConfig(freshRoot)

        val shared = File(freshRoot, "var/lib/omalauncher/config")
        assertTrue(File(shared, "widgets").isDirectory)
        assertTrue(File(shared, "style").isDirectory)
        assertTrue(File(shared, "home").isDirectory)

        val rootCfg = File(freshRoot, "root/.config/omalauncher")
        val alarmCfg = File(freshRoot, "home/alarm/.config/omalauncher")
        assertTrue(Files.isSymbolicLink(rootCfg.toPath()))
        assertTrue(Files.isSymbolicLink(alarmCfg.toPath()))

        File(rootCfg, "AGENTS.md").writeText("guide")
        assertEquals("guide", File(shared, "AGENTS.md").readText())
        assertEquals("guide", File(alarmCfg, "AGENTS.md").readText())

        val widgetsDir = dir.newFolder("host-widgets").apply { File(this, "clock.owl").writeText("widget {}") }
        val freshFs =
            GuestFs({ p ->
                if (p == "/var/lib/omalauncher/config/widgets" || p.startsWith("/var/lib/omalauncher/config/widgets/")) {
                    File(widgetsDir, p.removePrefix("/var/lib/omalauncher/config/widgets").removePrefix("/"))
                } else {
                    File(freshRoot, p.removePrefix("/"))
                }
            }) { real ->
                listOf(freshRoot, widgetsDir).map { it.canonicalFile }.any { real.startsWith(it) }
            }
        assertEquals("/var/lib/omalauncher/config/widgets/clock.owl", freshFs.resolve("/root/.config/omalauncher/widgets/clock.owl"))
        assertEquals("/var/lib/omalauncher/config/widgets/clock.owl", freshFs.resolve("/home/alarm/.config/omalauncher/widgets/clock.owl"))
        assertEquals("widget {}", freshFs.host("/home/alarm/.config/omalauncher/widgets/clock.owl").readText())

        val upgradeRoot = dir.newFolder("upgrade-arch")
        File(upgradeRoot, "root/.config/omalauncher/widgets").mkdirs()
        File(upgradeRoot, "root/.config/omalauncher/widgets/custom.owl").writeText("keep me")
        File(upgradeRoot, "root/.config/omalauncher/AGENTS.md").writeText("old guide")
        File(upgradeRoot, "root/.config/omalauncher/agent").writeText("claude")
        Proot.migrateSharedConfig(upgradeRoot)

        assertEquals("old guide", File(upgradeRoot, "var/lib/omalauncher/config/AGENTS.md").readText())
        assertEquals("claude", File(upgradeRoot, "var/lib/omalauncher/config/agent").readText())
        assertEquals("keep me", File(upgradeRoot, "root/.config/omalauncher/widgets/custom.owl").readText())
        assertFalse(Files.isSymbolicLink(File(upgradeRoot, "root/.config/omalauncher").toPath()))

        File(upgradeRoot, "root/.config/omalauncher/widgets/custom.owl").delete()
        Proot.migrateSharedConfig(upgradeRoot)
        assertTrue(Files.isSymbolicLink(File(upgradeRoot, "root/.config/omalauncher").toPath()))
    }
}
