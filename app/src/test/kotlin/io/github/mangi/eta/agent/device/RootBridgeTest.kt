package io.github.mangi.eta.agent.device

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RootBridgeTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        RootBridgeClient.setConfigFileForTest(null)
    }

    @Test
    fun bridgeStreamsStdinStdoutStderrAndExitCodeAccurately() {
        val cfg = File(tempFolder.root, ".eta_root_bridge.json")
        val server = RootBridgeDaemonMain.startInBackgroundForTest(cfg)
        try {
            RootBridgeClient.setConfigFileForTest(cfg)
            assertTrue(RootBridgeClient.isConfigured())

            val proc = RootBridgeClient.startRootCommand(
                "cat; echo err_line >&2; exit 7",
                mergeStderr = false,
            )
            proc.outputStream.use { it.write("hello_from_stdin\n".toByteArray()) }

            val stdout = proc.inputStream.bufferedReader().readText()
            val stderr = proc.errorStream.bufferedReader().readText()
            assertTrue(proc.waitFor(5, TimeUnit.SECONDS))
            assertEquals(7, proc.exitValue())
            assertEquals("hello_from_stdin\n", stdout)
            assertEquals("err_line\n", stderr)
            assertFalse(proc.isAlive)
        } finally {
            server.close()
        }
    }

    @Test
    fun bridgeSupportsMergeStderrAndDestroyForcibly() {
        val cfg = File(tempFolder.root, ".eta_root_bridge.json")
        val server = RootBridgeDaemonMain.startInBackgroundForTest(cfg)
        try {
            RootBridgeClient.setConfigFileForTest(cfg)

            val merged = RootBridgeClient.startRootCommand(
                "echo out1; echo err1 >&2",
                mergeStderr = true,
            )
            merged.outputStream.close()
            val out = merged.inputStream.bufferedReader().readText()
            assertTrue(merged.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, merged.exitValue())
            assertTrue(out.contains("out1"))
            assertTrue(out.contains("err1"))

            val sleeper = RootBridgeClient.startRootCommand("sleep 30", mergeStderr = true)
            assertTrue(sleeper.isAlive)
            sleeper.destroyForcibly()
            assertTrue(sleeper.waitFor(5, TimeUnit.SECONDS))
            assertFalse(sleeper.isAlive)
        } finally {
            server.close()
        }
    }
}
