package click.erikaalk.backup

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.generators.SCrypt
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class BackupCryptoTest {
    private fun directory(): File = Files.createTempDirectory(File("build/verification").apply { mkdirs() }.toPath(), "crypto-").toFile()

    @Test fun fileLargerThanHeapRoundTripsWithoutBufferingWholePayload() {
        val root = directory()
        try {
            val source = File(root, "source")
            source.outputStream().buffered().use { output ->
                val block = ByteArray(64 * 1024) { it.toByte() }
                repeat(4096) { output.write(block) }
            }
            assertTrue(source.length() > Runtime.getRuntime().maxMemory())
            val encrypted = File(root, "encrypted")
            val restored = File(root, "restored")
            BackupCrypto.encrypt(source, encrypted, "correct password", "test.backup.large", "large")
            BackupCrypto.decrypt(encrypted, restored, "correct password", "test.backup.large", "large")
            assertEquals(BackupCrypto.sha256(source), BackupCrypto.sha256(restored))
        } finally { check(root.deleteRecursively()) }
    }

    @Test fun rejectsWrongPasswordApplicationNameAndDamagedContent() {
        val root = directory()
        try {
            val source = File(root, "source").apply { writeBytes(ByteArray(100_000) { it.toByte() }) }
            val encrypted = File(root, "encrypted")
            val restored = File(root, "restored")
            BackupCrypto.encrypt(source, encrypted, "加密密码 1234", "test.backup.one", "snapshot")
            assertEquals(BackupCrypto.encryptedSize(source.length()), encrypted.length())
            BackupCrypto.decrypt(encrypted, restored, "加密密码 1234", "test.backup.one", "snapshot")
            assertArrayEquals(source.readBytes(), restored.readBytes())

            fun rejected(password: String, appId: String, name: String) = assertThrows(InvalidCipherTextException::class.java) {
                BackupCrypto.decrypt(encrypted, restored, password, appId, name)
            }
            rejected("加密密码 1235", "test.backup.one", "snapshot")
            rejected("加密密码 1234", "test.backup.two", "snapshot")
            rejected("加密密码 1234", "test.backup.one", "another")

            // 使用 JCE 独立解密，核对文件布局
            val encoded = encrypted.readBytes()
            val key = SCrypt.generate("加密密码 1234".toByteArray(), encoded.copyOfRange(4, 20), 32768, 8, 1, 32)
            val reference = Cipher.getInstance("AES/GCM/NoPadding")
            reference.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, encoded.copyOfRange(20, 32)))
            reference.updateAAD("app-cloud-backup/v2/test.backup.one/snapshot".toByteArray())
            assertArrayEquals(source.readBytes(), reference.doFinal(encoded.copyOfRange(32, encoded.size)))

            encrypted.writeBytes(encoded.also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() })
            rejected("加密密码 1234", "test.backup.one", "snapshot")
        } finally { check(root.deleteRecursively()) }
    }

    @Test fun snapshotNameCarriesTimeAndSize() {
        val snapshot = BackupSnapshot.create(Instant.parse("2026-12-29T06:30:15.678Z"), 4096)
        assertEquals(Instant.parse("2026-12-29T06:30:15Z"), snapshot.createdAt)
        assertEquals(4096L, snapshot.size)
        assertEquals(snapshot, BackupSnapshot.parse(snapshot.name))
        assertNull(BackupSnapshot.parse("照片.jpg"))
        assertNull(BackupSnapshot.parse("../" + snapshot.name))
    }
}
