package click.erikaalk.backup

import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.generators.SCrypt
import org.bouncycastle.crypto.modes.GCMBlockCipher
import org.bouncycastle.crypto.modes.GCMModeCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer

/** 文件布局：标识、16 字节盐、12 字节 nonce、AES-256-GCM 密文与 16 字节认证标签。 */
object BackupCrypto {
    private val magic = "ACB2".toByteArray(Charsets.US_ASCII)
    private const val SALT_BYTES = 16
    private const val NONCE_BYTES = 12
    private const val TAG_BYTES = 16

    fun encryptedSize(plainSize: Long): Long = plainSize + magic.size + SALT_BYTES + NONCE_BYTES + TAG_BYTES

    private fun derive(password: String, salt: ByteArray): KeyParameter =
        KeyParameter(SCrypt.generate(Normalizer.normalize(password, Normalizer.Form.NFC).toByteArray(Charsets.UTF_8), salt, 32768, 8, 1, 32))

    private fun cipher(encrypt: Boolean, password: String, salt: ByteArray, nonce: ByteArray, appId: String, name: String) =
        GCMBlockCipher.newInstance(AESEngine.newInstance()).apply {
            init(encrypt, AEADParameters(derive(password, salt), TAG_BYTES * 8, nonce,
                "app-cloud-backup/v2/$appId/$name".toByteArray(Charsets.UTF_8)))
        }

    fun encrypt(input: File, output: File, password: String, appId: String, name: String) {
        val salt = ByteArray(SALT_BYTES).also(SecureRandom()::nextBytes)
        val nonce = ByteArray(NONCE_BYTES).also(SecureRandom()::nextBytes)
        input.inputStream().buffered().use { source ->
            output.outputStream().buffered().use { target ->
                target.write(magic)
                target.write(salt)
                target.write(nonce)
                process(cipher(true, password, salt, nonce, appId, name), source, target)
            }
        }
    }

    /** 认证标签在最后校验，返回之前不能使用 [output] 的内容。 */
    fun decrypt(input: File, output: File, password: String, appId: String, name: String) {
        input.inputStream().buffered().use { source ->
            val header = DataInputStream(source)
            require(ByteArray(magic.size).also(header::readFully).contentEquals(magic)) { "备份格式不受支持" }
            val salt = ByteArray(SALT_BYTES).also(header::readFully)
            val nonce = ByteArray(NONCE_BYTES).also(header::readFully)
            output.outputStream().buffered().use { process(cipher(false, password, salt, nonce, appId, name), source, it) }
        }
    }

    private fun process(cipher: GCMModeCipher, source: InputStream, target: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        val transformed = ByteArray(buffer.size + 32)
        var count = source.read(buffer)
        while (count != -1) {
            target.write(transformed, 0, cipher.processBytes(buffer, 0, count, transformed, 0))
            count = source.read(buffer)
        }
        target.write(transformed, 0, cipher.doFinal(transformed, 0))
    }

    fun sha256(file: File): String = file.inputStream().use { source ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var count = source.read(buffer)
        while (count != -1) { digest.update(buffer, 0, count); count = source.read(buffer) }
        digest.digest().joinToString("") { "%02x".format(it) }
    }
}
