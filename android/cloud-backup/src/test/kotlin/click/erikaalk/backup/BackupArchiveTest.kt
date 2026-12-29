package click.erikaalk.backup

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BackupArchiveTest {
    private fun root(): File = Files.createTempDirectory(File("build/verification").apply { mkdirs() }.toPath(), "archive-").toFile()

    @Test fun realFilesRoundTripAndStartupRevalidation() {
        val root = root()
        val source = File(root, "source").apply { mkdirs() }
        File(source, "files/photos/original.jpg").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(5000) { it.toByte() }) }
        val archive = File(root, "archive.zip")
        BackupArchive.pack(source, archive, "test.backup.one", 10, JSONObject(), JSONObject().put("secret", "test-credential"))
        val restored = File(root, "restored")
        BackupArchive.unpack(archive, restored, "test.backup.one", 10)
        assertArrayEquals(File(source, "files/photos/original.jpg").readBytes(), File(restored, "files/photos/original.jpg").readBytes())
        assertEquals("test-credential", BackupArchive.validate(restored, "test.backup.one", 10).getJSONObject("secrets").getString("secret"))
        File(restored, "files/photos/original.jpg").writeText("changed")
        assertThrows(IllegalArgumentException::class.java) { BackupArchive.validate(restored, "test.backup.one", 10) }
    }

    @Test fun rejectsTraversalAndWrongApplicationBeforeRestore() {
        val root = root()
        val archive = File(root, "archive.zip")
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("../outside")); zip.write(byteArrayOf(1)); zip.closeEntry()
        }
        assertThrows(IllegalArgumentException::class.java) { BackupArchive.unpack(archive, File(root, "restored"), "test.backup.one", 10) }
        assertFalse(File(root, "outside").exists())
        val source = File(root, "source").apply { mkdirs() }
        BackupArchive.pack(source, archive, "test.backup.two", 11, JSONObject(), JSONObject())
        assertThrows(IllegalArgumentException::class.java) { BackupArchive.unpack(archive, File(root, "other"), "test.backup.one", 10) }
    }
}
