package com.ai.assistance.operit.rescue.account

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** Invoked in a separate JVM, not another object in the Gradle test worker. */
object AccountFenceProcessProbe {
    @JvmStatic fun main(args: Array<String>) {
        File(args[2]).writeText("started")
        val fence = AccountInstallationFence(File(args[0]))
        fence.locked { state, _ ->
            // Same release condition used for cached grants and pending login epochs.
            val permitted = !state.restoring && state.epoch == args[1]
            File(args[3]).writeText(if (permitted) "allowed" else "revoked")
        }
    }
}

class AccountFenceProcessTest {
    @Test fun separateJvmWaitsForFileLockAndSeesRevocation() {
        val root = Files.createTempDirectory("account-process-lock").toFile()
        val file = File(root, "epoch")
        val started = File(root, "started")
        val result = File(root, "result")
        val fence = AccountInstallationFence(file)
        val old = fence.locked { state, _ -> state.epoch }
        val classpath = listOf(AccountFenceProcessProbe::class.java, AccountInstallationFence::class.java,
            kotlin.Unit::class.java).map { File(it.protectionDomain.codeSource.location.toURI()).path }
            .distinct().joinToString(File.pathSeparator)
        var child: Process? = null
        try {
            fence.locked { state, save ->
                child = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path,
                    "-cp", classpath, AccountFenceProcessProbe::class.java.name,
                    file.path, old, started.path, result.path)
                    .redirectErrorStream(true).redirectOutput(File(root, "child.log")).start()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (!started.exists() && System.nanoTime() < deadline) Thread.yield()
                assertTrue("Child JVM did not start", started.exists())
                assertFalse("Child bypassed held file lock", result.exists())
                save(state.copy(epoch = "revoked-for-restore", restoring = true))
            }
            assertTrue("Child JVM timed out", child!!.waitFor(10, TimeUnit.SECONDS))
            assertEquals(File(root, "child.log").readText(), 0, child!!.exitValue())
            assertEquals("revoked", result.readText())
            fence.endRestore()
            assertNotEquals(old, fence.locked { state, _ -> state.epoch })
        } finally {
            child?.let { if (it.isAlive) { it.destroyForcibly(); it.waitFor(5, TimeUnit.SECONDS) } }
        }
    }
}
