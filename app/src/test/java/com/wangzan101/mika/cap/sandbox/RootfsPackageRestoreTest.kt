package com.wangzan101.mika.cap.sandbox

import com.wangzan101.mika.core.cap.sandbox.SandboxStatus
import com.wangzan101.mika.core.workspace.SandboxTree
import com.wangzan101.mika.i18n.ChineseTexts
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 就绪的运行环境补装升级时没装完的包:网络不通留着清单,索引下到了每个包都有定论,清单一定会清掉。 */
class RootfsPackageRestoreTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val texts = ChineseTexts()

    private lateinit var dirs: SandboxDirs
    private lateinit var state: SandboxState
    private lateinit var pending: File
    private val bundle = RuntimeBundle("v1", "", 0, 0) { error("ready rootfs must not be extracted again") }

    private fun ready(packages: String) {
        dirs = SandboxDirs(tmp.newFolder("sandbox"), tmp.newFolder("cache"), tmp.newFolder("lib"), JVM_GATE, SandboxTree())
        state = SandboxState(dirs, File(tmp.root, "sandbox-settings.json")) { listOf("arm64-v8a") }
        File(dirs.rootfs, "bin/sh").apply { parentFile?.mkdirs(); writeText("shell") }
        state.markStep(InstallStep.Done, "v1")
        pending = File(dirs.root, "apk-restore").apply { writeText(packages) }
    }

    @Test
    fun waitsForNetworkAndKeepsListWhileIndexIsUnreachable() = runBlocking {
        ready("ffmpeg\n")
        val asked = mutableListOf<List<String>>()
        var online = false
        val installer = RootfsInstaller(dirs, state, bundle, runApk = { args ->
            asked += args
            // 补装期间不显示就绪:要用沙箱的等它,不会在「就绪」下卡在锁上
            assertTrue(state.status.value is SandboxStatus.Installing)
            if (online) 0 to "" else 1 to "network error"
        })

        state.networkAllowed = false
        installer.install { _, _ -> }
        assertTrue(asked.isEmpty())
        assertTrue(pending.exists())

        state.networkAllowed = true
        installer.install { _, _ -> }
        assertEquals(listOf(listOf("update", "-q")), asked)
        assertTrue(pending.exists())
        assertEquals(SandboxStatus.Ready(network = true), state.status.value)

        online = true
        installer.install { _, _ -> }
        assertFalse(pending.exists())
        asked.clear()
        installer.install { _, _ -> }
        assertTrue(asked.isEmpty())
    }

    @Test
    fun packageThatCannotBeInstalledDoesNotBlockOthersAndIsDropped() = runBlocking {
        ready("ffmpeg\ngone-in-new-alpine\ngit\n")
        val installed = mutableListOf<String>()
        val installer = RootfsInstaller(dirs, state, bundle, runApk = { args ->
            when {
                args.first() == "update" -> 0 to ""
                // apk add 全有或全无:清单里有一个装不上,整批都失败
                "gone-in-new-alpine" in args -> 1 to "ERROR: unable to select packages:\n  gone-in-new-alpine (no such package)"
                else -> { installed += args.drop(2); 0 to "" }
            }
        })

        installer.install { _, _ -> }
        assertEquals(listOf("ffmpeg", "git"), installed)
        assertFalse("the list converges instead of retrying forever", pending.exists())
        assertEquals(SandboxStatus.Ready(network = true), state.status.value)
    }
}
