package com.ai.assistance.operit.rescue.account

import com.ai.assistance.operit.data.backup.RawSnapshotBackupManager
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class AccountSnapshotZipTest {
    private fun extract(zip: File, destination: File) {
        val method = RawSnapshotBackupManager::class.java.getDeclaredMethod(
            "extractZipToWorkDir", File::class.java, File::class.java, String::class.java)
        method.isAccessible = true
        try { method.invoke(RawSnapshotBackupManager, zip, destination, "fixture.package") }
        catch (failure: java.lang.reflect.InvocationTargetException) { throw failure.targetException }
    }

    private fun archive(file: File, entries: Map<String, String>) {
        ZipOutputStream(file.outputStream()).use { output ->
            val all = mapOf("manifest.json" to """{"formatVersion":1,"packageName":"fixture.package","createdAt":0,"includes":[]}""") + entries
            for ((name, content) in all) {
                output.putNextEntry(ZipEntry(name)); output.write(content.toByteArray()); output.closeEntry()
            }
        }
    }

    @Test fun exportExcludesCredentialsAndBackupFilesButPreservesOrdinaryPreferences() {
        val root = Files.createTempDirectory("snapshot-export").toFile()
        val prefs = File(root, "prefs").apply { mkdirs() }
        listOf("rescue_deepseek_account_secure.xml", "rescue_deepseek_account_secure.xml.bak", "rescue_model_route.xml", "ordinary.xml")
            .forEach { File(prefs, it).writeText("fixture") }
        val zip = File(root, "export.zip")
        val method = RawSnapshotBackupManager::class.java.getDeclaredMethod("addDirToZip", ZipOutputStream::class.java,
            File::class.java, String::class.java, Set::class.java, Int::class.javaPrimitiveType, kotlin.jvm.functions.Function1::class.java)
        method.isAccessible = true
        ZipOutputStream(zip.outputStream()).use { output ->
            method.invoke(RawSnapshotBackupManager, output, prefs, "payload/shared_prefs/", emptySet<String>(), 0, null)
        }
        ZipFile(zip).use { input ->
            assertEquals(listOf("payload/shared_prefs/ordinary.xml"), input.entries().asSequence().map { it.name }.toList())
            assertEquals("fixture", input.getInputStream(input.getEntry("payload/shared_prefs/ordinary.xml")).reader().readText())
        }
    }

    @Test fun oldSnapshotCannotExtractCredentialsIncludingNormalizedAliases() {
        val root = Files.createTempDirectory("snapshot-import").toFile()
        val zip = File(root, "old.zip")
        archive(zip, mapOf(
            "payload/shared_prefs/rescue_deepseek_account_secure.xml" to "old grant",
            "payload/shared_prefs/rescue_deepseek_account_secure.xml.bak" to "old backup",
            "payload/files/../shared_prefs/rescue_deepseek_account_secure.xml" to "alias grant",
            "payload/shared_prefs/ordinary.xml" to "ordinary data"))
        val destination = File(root, "work")
        extract(zip, destination)
        assertFalse(File(destination, "payload/shared_prefs/rescue_deepseek_account_secure.xml").exists())
        assertFalse(File(destination, "payload/shared_prefs/rescue_deepseek_account_secure.xml.bak").exists())
        assertEquals("ordinary data", File(destination, "payload/shared_prefs/ordinary.xml").readText())
    }

    @Test fun traversalCannotWriteOutsidePayload() {
        val root = Files.createTempDirectory("snapshot-traversal").toFile()
        val zip = File(root, "bad.zip")
        archive(zip, mapOf("payload/../../outside.txt" to "bad"))
        try { extract(zip, File(root, "work")); fail("Traversal accepted") }
        catch (_: IllegalArgumentException) { assertFalse(File(root, "outside.txt").exists()) }
    }
}
