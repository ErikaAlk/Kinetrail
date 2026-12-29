package click.erikaalk.backup

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.database.sqlite.SQLiteDatabase
import androidx.work.Configuration
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface BackupHooks {
    fun onBackupStarted(context: Context) {}
    fun includePreference(name: String, key: String): Boolean = true
    fun includeFile(path: String): Boolean = true
    fun includeDatabase(name: String): Boolean = true
    fun exportSecrets(context: Context): JSONObject = JSONObject()
    fun captureAdditionalFiles(context: Context, captureRoot: File) {}
    fun importSecrets(context: Context, secrets: JSONObject) {}
    fun afterFilesRestored(context: Context) {}
    fun afterRestoreCancelled(context: Context) {}
}

class CloudBackup private constructor(val context: Context, private val hooks: BackupHooks, private val http: OkHttpClient) {
    val workDir = File(context.noBackupFilesDir, "cloud-backup").apply { mkdirs() }
    private val configFile = File(workDir, "webdav.json")
    private val historyFile = File(workDir, "history.json")
    private val configurationLock = Any()
    private val ready = File(workDir, "restore-ready.json")
    private val cancelledNotice = File(workDir, "restore-cancelled")
    private var restoreLock: java.nio.channels.FileLock? = null
    var wasRestored: Boolean = false
        private set
    var wasCancelled: Boolean = cancelledNotice.isFile
        private set
    val appId: String get() = context.packageName
    private val processName: String = if (android.os.Build.VERSION.SDK_INT >= 28) {
        android.app.Application.getProcessName()
    } else {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        manager.runningAppProcesses.single { it.pid == android.os.Process.myPid() }.processName
    }
    val isRecoveryProcess: Boolean = processName == "$appId:cloud_backup_recovery"
    private val appVersion: Long get() = androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(appId, 0))

    init {
        check(processName == appId || isRecoveryProcess) { "辅助进程不能初始化云备份或应用恢复数据" }
        if (!isRecoveryProcess && ready.isFile) {
            acquireRestoreLock()
            if (ready.isFile) {
                if (JSONObject(ready.readText()).optString("mode") == "cancel") {
                    cancelPendingRestoreLocked()
                    releaseRestoreLock()
                } else applyPendingRestore()
            } else releaseRestoreLock()
        }
    }

    data class Config(val address: String, val username: String, val automatic: Boolean)
    private class OperationConfig(val store: WebDavStore, val encryptionPassword: String)

    fun configuration(): Config? = if (configFile.isFile) JSONObject(configFile.readText()).let {
        Config(it.getString("address"), it.getString("username"), it.getBoolean("automatic"))
    } else null

    private fun localKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (store.containsAlias("app_cloud_backup_key")) return (store.getEntry("app_cloud_backup_key", null) as KeyStore.SecretKeyEntry).secretKey
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("app_cloud_backup_key", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        }.generateKey()
    }

    /** 登录密码和加密密码留空时沿用已保存的内容。地址或用户名变化后必须重新填写登录密码，避免把密码发给其他服务器。 */
    fun configure(address: String, username: String, password: String, encryptionPassword: String, automatic: Boolean) {
        require(isAddress(address)) { "WebDAV 需要完整的 HTTPS 地址" }
        require(username.isNotBlank()) { "请填写用户名" }
        require(encryptionPassword.isEmpty() || encryptionPassword.length >= MIN_ENCRYPTION_PASSWORD) { "加密密码至少需要 $MIN_ENCRYPTION_PASSWORD 位" }
        val target = address.trimEnd('/') + "/"
        synchronized(configurationLock) {
            val previous = configuration()
            val sameAccount = previous?.address == target && previous.username == username
            require(password.isNotEmpty() || sameAccount) { "请填写登录密码" }
            require(encryptionPassword.isNotEmpty() || previous != null) { "请填写加密密码" }
            val secrets = if (previous != null) readSecrets(JSONObject(configFile.readText())) else JSONObject()
            if (password.isNotEmpty()) secrets.put("password", password)
            if (encryptionPassword.isNotEmpty()) secrets.put("encryptionPassword", encryptionPassword)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, localKey()) }
            val config = JSONObject().put("address", target).put("username", username).put("automatic", automatic)
                .put("iv", Base64.getEncoder().encodeToString(cipher.iv))
                .put("secrets", Base64.getEncoder().encodeToString(cipher.doFinal(secrets.toString().toByteArray(Charsets.UTF_8))))
            val staged = File(workDir, "webdav-next.json")
            staged.outputStream().use { it.write(config.toString().toByteArray(Charsets.UTF_8)); it.fd.sync() }
            java.nio.file.Files.move(staged.toPath(), configFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            syncPath(workDir)
            if (!sameAccount) check(historyFile.delete() || !historyFile.exists()) { "清理历史备份列表失败" }
        }
        schedule()
    }

    private fun readSecrets(config: JSONObject): JSONObject = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.DECRYPT_MODE, localKey(), GCMParameterSpec(128, Base64.getDecoder().decode(config.getString("iv"))))
        JSONObject(String(doFinal(Base64.getDecoder().decode(config.getString("secrets"))), Charsets.UTF_8))
    }

    private fun operationConfig(): OperationConfig {
        check(configFile.isFile) { "请先配置云端备份" }
        val config = JSONObject(configFile.readText())
        val secrets = readSecrets(config)
        return OperationConfig(
            WebDavStore(config.getString("address"), config.getString("username"), secrets.getString("password"), appId, http),
            secrets.getString("encryptionPassword"),
        )
    }

    fun start(configuration: Configuration = Configuration.Builder().build()) {
        check(!isRecoveryProcess) { "恢复管理进程不能启动业务任务" }
        // 本模块的 Manifest 移除了自动初始化，业务容器准备完毕后再启动后台任务。
        WorkManager.initialize(context, configuration)
        schedule()
    }

    fun schedule() {
        val manager = WorkManager.getInstance(context)
        if (configuration()?.automatic == true) {
            manager.enqueueUniquePeriodicWork("cloud-backup-periodic", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<CloudBackupWorker>(24, TimeUnit.HOURS)
                    .setInitialDelay(24, TimeUnit.HOURS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).setRequiresBatteryNotLow(true).build()).build())
        } else manager.cancelUniqueWork("cloud-backup-periodic")
    }

    fun enqueue(operation: String, snapshotName: String = ""): UUID {
        val request = OneTimeWorkRequestBuilder<CloudBackupWorker>()
            .setInputData(workDataOf("operation" to operation, "snapshotName" to snapshotName))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
        WorkManager.getInstance(context).enqueueUniqueWork("cloud-backup-manual", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        return request.id
    }

    private fun preferences(): JSONObject {
        val result = JSONObject()
        val directory = File(context.dataDir, "shared_prefs")
        for (file in directory.listFiles().orEmpty().filter { it.name.endsWith(".xml") }.sortedBy { it.name }) {
            val name = file.name.removeSuffix(".xml")
            if (name.startsWith("androidx.work.")) continue
            val values = JSONObject()
            context.getSharedPreferences(name, Context.MODE_PRIVATE).all.toSortedMap().forEach { (key, value) ->
                if (hooks.includePreference(name, key)) {
                    val entry = JSONObject()
                    when (value) {
                        is String -> entry.put("type", "string").put("value", value)
                        is Int -> entry.put("type", "int").put("value", value)
                        is Long -> entry.put("type", "long").put("value", value)
                        is Float -> entry.put("type", "float").put("value", value)
                        is Boolean -> entry.put("type", "boolean").put("value", value)
                        is Set<*> -> entry.put("type", "set").put("value", JSONArray(value.sortedBy { it.toString() }))
                        else -> error("应用设置中存在不受支持的数据类型")
                    }
                    values.put(key, entry)
                }
            }
            result.put(name, values)
        }
        return result
    }

    private fun businessFiles(): Map<String, File> = buildMap {
        for ((name, directory) in listOf("files" to context.filesDir, "app_flutter" to File(context.dataDir, "app_flutter"))) {
            if (directory.isDirectory) directory.walkTopDown().filter { it.isFile }.forEach { file ->
                val path = "$name/${file.relativeTo(directory).invariantSeparatorsPath}"
                if (hooks.includeFile(path)) put(path, file)
            }
        }
    }

    private fun checkDatabase(file: File) {
        SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { connection ->
            connection.rawQuery("PRAGMA integrity_check", null).use { cursor ->
                require(cursor.moveToFirst() && cursor.getString(0) == "ok" && !cursor.moveToNext()) { "数据库完整性校验失败" }
            }
            connection.rawQuery("PRAGMA foreign_key_check", null).use { require(!it.moveToFirst()) { "数据库关联校验失败" } }
        }
    }

    @Synchronized
    fun backup(): BackupSnapshot {
        check(!ready.exists()) { "恢复已经准备完成，请关闭并重新打开应用" }
        hooks.onBackupStarted(context)
        val config = operationConfig()
        val operation = File(workDir, "upload-" + UUID.randomUUID()).apply { check(mkdirs()) }
        try {
            val capture = File(operation, "capture").apply { mkdirs() }
            val beforePreferences = preferences()
            val files = businessFiles()
            val beforeHashes = files.mapValues { BackupCrypto.sha256(it.value) }
            for ((name, source) in files) {
                val target = File(capture, name)
                target.parentFile!!.mkdirs()
                source.copyTo(target)
                check(BackupCrypto.sha256(target) == beforeHashes.getValue(name)) { "备份期间文件发生变化，请重新备份" }
            }
            for (name in context.databaseList().filter { !it.endsWith("-wal") && !it.endsWith("-shm") && !it.endsWith("-journal") && !it.startsWith("androidx.work.") && hooks.includeDatabase(it) }) {
                val source = context.getDatabasePath(name)
                val target = File(capture, "databases/$name").also { it.parentFile!!.mkdirs() }
                SQLiteDatabase.openDatabase(source.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { connection ->
                    val version = connection.rawQuery("SELECT sqlite_version()", null).use { it.moveToFirst(); it.getString(0).split('.').map(String::toInt) }
                    require(version[0] > 3 || version[0] == 3 && version[1] >= 27) { "系统 SQLite 版本不支持一致性云备份，请升级系统" }
                    connection.execSQL("VACUUM INTO ?", arrayOf(target.absolutePath))
                }
                checkDatabase(target)
            }
            val secrets = hooks.exportSecrets(context)
            hooks.captureAdditionalFiles(context, capture)
            check(preferences().toString() == beforePreferences.toString()) { "备份期间设置发生变化，请重新备份" }
            check(businessFiles().mapValues { BackupCrypto.sha256(it.value) } == beforeHashes) { "备份期间文件发生变化，请重新备份" }
            check(hooks.exportSecrets(context).toString() == secrets.toString()) { "备份期间连接凭据发生变化，请重新备份" }
            val archive = File(operation, "archive.zip")
            BackupArchive.pack(capture, archive, appId, appVersion, beforePreferences, secrets)
            val snapshot = BackupSnapshot.create(Instant.now(), BackupCrypto.encryptedSize(archive.length()))
            val encrypted = File(operation, "encrypted.bin")
            BackupCrypto.encrypt(archive, encrypted, config.encryptionPassword, appId, snapshot.name)
            check(encrypted.length() == snapshot.size) { "加密后的备份文件大小不正确" }
            saveHistory(config.store.upload(encrypted, snapshot))
            return snapshot
        } finally {
            check(operation.deleteRecursively()) { "清理本机备份中间文件失败" }
        }
    }

    @Synchronized
    fun refresh() = saveHistory(operationConfig().store.list())

    private fun saveHistory(snapshots: List<BackupSnapshot>) = historyFile.writeText(JSONArray(snapshots.map { it.name }).toString())

    fun cachedSnapshots(): List<BackupSnapshot> = if (historyFile.isFile) JSONArray(historyFile.readText()).let { names ->
        (0 until names.length()).map { requireNotNull(BackupSnapshot.parse(names.getString(it))) }
    } else emptyList()

    @Synchronized
    fun prepareRestore(name: String) {
        check(!ready.exists()) { "恢复已经准备完成，请关闭并重新打开应用" }
        val config = operationConfig()
        val snapshot = requireNotNull(BackupSnapshot.parse(name)) { "备份文件名称不合法" }
        val operation = File(workDir, "restore-" + UUID.randomUUID()).apply { check(mkdirs()) }
        try {
        val encrypted = File(operation, "encrypted.bin")
        check(workDir.usableSpace > snapshot.size + 16L * 1024 * 1024) { "手机剩余空间不足以下载备份" }
        config.store.download(snapshot, encrypted)
        val archive = File(operation, "archive.zip")
        check(workDir.usableSpace > encrypted.length() + 16L * 1024 * 1024) { "手机剩余空间不足以验证备份" }
        BackupCrypto.decrypt(encrypted, archive, config.encryptionPassword, appId, name)
        val stage = File(operation, "stage")
        val manifest = BackupArchive.unpack(archive, stage, appId, appVersion)
        for (file in File(stage, "databases").walkTopDown().filter { it.isFile }) checkDatabase(file)
        validatePreferences(manifest.getJSONObject("preferences"))
        check(encrypted.delete() && archive.delete())
        requireRestoreSpace(stage, manifest)
        // 原始数据直到用户确认、完整认证和校验结束后才会在下一次启动时替换。
        val marker = JSONObject().put("directory", operation.name).put("snapshotName", name).put("manifest", manifest)
        stage.walkBottomUp().forEach(::syncPath)
        val temporary = File(workDir, "restore-ready-next.json")
        temporary.outputStream().use { output -> output.write(marker.toString().toByteArray()); output.fd.sync() }
        check(temporary.renameTo(ready))
        syncPath(workDir)
        } finally {
            if (!ready.isFile) check(operation.deleteRecursively()) { "清理未完成的恢复准备失败" }
        }
    }

    private fun validatePreferences(preferences: JSONObject) {
        preferences.keys().forEach { name ->
            require(name.matches(Regex("[A-Za-z0-9_.-]+"))) { "设置文件名称不合法" }
            val values = preferences.getJSONObject(name)
            values.keys().forEach { key ->
                val entry = values.getJSONObject(key)
                when (entry.getString("type")) {
                    "string" -> entry.getString("value")
                    "int" -> entry.getInt("value")
                    "long" -> entry.getLong("value")
                    "float" -> entry.getDouble("value")
                    "boolean" -> entry.getBoolean("value")
                    "set" -> (0 until entry.getJSONArray("value").length()).forEach { entry.getJSONArray("value").getString(it) }
                    else -> error("备份设置类型不受支持")
                }
            }
        }
    }

    internal fun applyPendingRestore() {
        if (restoreLock == null) acquireRestoreLock()
        val marker = JSONObject(ready.readText())
        check(marker.optString("mode") != "cancel") { "正在恢复原有数据，不能应用云端备份" }
        val directory = marker.getString("directory")
        require(directory.matches(Regex("restore-[a-f0-9-]+")))
        val operation = File(workDir, directory)
        val stage = File(operation, "stage")
        val manifest = BackupArchive.validate(stage, appId, appVersion)
        require(manifest.toString() == marker.getJSONObject("manifest").toString()) { "恢复清单发生变化" }
        for (file in File(stage, "databases").walkTopDown().filter { it.isFile }) checkDatabase(file)
        validatePreferences(manifest.getJSONObject("preferences"))
        requireRestoreSpace(stage, manifest)
        val previous = File(operation, "previous").apply { mkdirs() }
        for (name in listOf("files", "databases", "app_flutter", "shared_prefs")) {
            val target = when (name) {
                "files" -> context.filesDir
                "databases" -> context.getDatabasePath("placeholder").parentFile!!
                else -> File(context.dataDir, name)
            }
            val old = File(previous, name)
            val preserved = File(previous, "$name.saved")
            if (!preserved.exists()) {
                val originallyPresent = target.exists() || old.exists()
                if (target.exists() && !old.exists()) {
                    check(target.renameTo(old)) { "无法保留恢复前的数据" }
                    syncPath(target.parentFile!!)
                    syncPath(previous)
                }
                writeRestoreRecord(preserved, if (originallyPresent) "present" else "absent")
            }
            if (target.exists()) check(target.deleteRecursively())
            val source = File(stage, name)
            if (source.isDirectory) check(source.copyRecursively(target)) else check(target.mkdirs())
            target.walkBottomUp().forEach(::syncPath)
            syncPath(target.parentFile!!)
        }
        val preferences = manifest.getJSONObject("preferences")
        preferences.keys().forEach { name ->
            val editor = context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear()
            val values = preferences.getJSONObject(name)
            values.keys().forEach { key -> putPreference(editor, key, values.getJSONObject(key)) }
            check(editor.commit()) { "恢复应用设置失败" }
        }
        hooks.importSecrets(context, manifest.getJSONObject("secrets"))
        hooks.afterFilesRestored(context)
        wasRestored = true
    }

    fun finishRestore() {
        if (wasRestored) {
            val marker = JSONObject(ready.readText())
            check(ready.delete())
            syncPath(workDir)
            check(File(workDir, marker.getString("directory")).deleteRecursively())
            releaseRestoreLock()
            wasRestored = false
        }
        if (wasCancelled) {
            check(cancelledNotice.delete())
            syncPath(workDir)
            wasCancelled = false
        }
    }

    private fun requireRestoreSpace(stage: File, manifest: JSONObject) {
        val bytes = stage.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        // XML 转义、重新加密凭据和恢复记录均需额外空间。
        val metadataBytes = manifest.toString().toByteArray(Charsets.UTF_8).size.toLong() * 8
        check(workDir.usableSpace > bytes + metadataBytes + 16L * 1024 * 1024) { "手机剩余空间不足以安全恢复，请先释放空间" }
    }

    fun cancelPendingRestore() {
        check(isRecoveryProcess) { "请通过独立恢复管理入口取消恢复" }
        acquireRestoreLock()
        try {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            check(manager.runningAppProcesses.none { it.uid == android.os.Process.myUid() && it.pid != android.os.Process.myPid() }) { "请先停止应用主进程，再恢复原有数据" }
            cancelPendingRestoreLocked()
        } finally {
            releaseRestoreLock()
        }
    }

    private fun cancelPendingRestoreLocked() {
        if (!ready.isFile) return
        val marker = JSONObject(ready.readText())
        marker.put("mode", "cancel")
        val temporary = File(workDir, "restore-ready-next.json")
        temporary.outputStream().use { it.write(marker.toString().toByteArray()); it.fd.sync() }
        java.nio.file.Files.move(temporary.toPath(), ready.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        syncPath(workDir)
        val name = marker.getString("directory")
        require(name.matches(Regex("restore-[a-f0-9-]+")))
        val operation = File(workDir, name)
        val previous = File(operation, "previous")
        for (root in listOf("files", "databases", "app_flutter", "shared_prefs")) {
            val preserved = File(previous, "$root.saved")
            val cancelled = File(previous, "$root.cancelled")
            val old = File(previous, root)
            if (!preserved.isFile && old.isDirectory) {
                writeRestoreRecord(preserved, "present")
            }
            if (!preserved.isFile || cancelled.exists()) continue
            val target = when (root) {
                "files" -> context.filesDir
                "databases" -> context.getDatabasePath("placeholder").parentFile!!
                else -> File(context.dataDir, root)
            }
            val restoring = File(previous, "$root.restoring-original")
            when (preserved.readText()) {
                "present" -> {
                    if (!restoring.exists()) {
                        check(old.isDirectory) { "恢复前的数据目录不完整，请保留现场" }
                        restoring.outputStream().use { it.write("started".toByteArray()); it.fd.sync() }
                        syncPath(previous)
                    }
                    if (old.exists()) {
                        if (target.exists()) check(target.deleteRecursively())
                        check(old.renameTo(target)) { "无法恢复原有数据目录" }
                        syncPath(previous)
                        syncPath(target.parentFile!!)
                    } else check(target.isDirectory) { "恢复前的数据目录不完整，请保留现场" }
                }
                "absent" -> if (target.exists()) { check(target.deleteRecursively()); syncPath(target.parentFile!!) }
                else -> error("恢复记录格式不受支持")
            }
            cancelled.outputStream().use { it.write("completed".toByteArray()); it.fd.sync() }
            syncPath(previous)
        }
        hooks.afterRestoreCancelled(context)
        writeRestoreRecord(cancelledNotice, "completed")
        wasCancelled = true
        check(ready.delete())
        syncPath(workDir)
        check(operation.deleteRecursively())
    }

    private fun acquireRestoreLock() {
        check(restoreLock == null) { "恢复操作已经持有文件锁" }
        val channel = java.io.RandomAccessFile(File(workDir, "restore.lock"), "rw").channel
        val lock = channel.tryLock()
        if (lock == null) {
            channel.close()
            error("其他进程正在处理恢复，请先停止应用主进程")
        }
        restoreLock = lock
    }

    private fun writeRestoreRecord(file: File, value: String) {
        val temporary = File(file.parentFile, file.name + ".next")
        temporary.outputStream().use { it.write(value.toByteArray()); it.fd.sync() }
        java.nio.file.Files.move(temporary.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        syncPath(file.parentFile!!)
    }

    private fun releaseRestoreLock() {
        val lock = requireNotNull(restoreLock)
        lock.release()
        lock.channel().close()
        restoreLock = null
    }

    private fun putPreference(editor: SharedPreferences.Editor, key: String, entry: JSONObject) {
        when (entry.getString("type")) {
            "string" -> editor.putString(key, entry.getString("value"))
            "int" -> editor.putInt(key, entry.getInt("value"))
            "long" -> editor.putLong(key, entry.getLong("value"))
            "float" -> editor.putFloat(key, entry.getDouble("value").toFloat())
            "boolean" -> editor.putBoolean(key, entry.getBoolean("value"))
            "set" -> editor.putStringSet(key, entry.getJSONArray("value").let { array -> (0 until array.length()).map(array::getString).toSet() })
            else -> error("备份设置类型不受支持")
        }
    }

    private fun syncPath(file: File) {
        val descriptor = android.system.Os.open(file.absolutePath, android.system.OsConstants.O_RDONLY, 0)
        try { android.system.Os.fsync(descriptor) } finally { android.system.Os.close(descriptor) }
    }

    companion object {
        const val MIN_ENCRYPTION_PASSWORD = 8
        private lateinit var instance: CloudBackup

        fun isAddress(value: String): Boolean = value.toHttpUrlOrNull()?.let {
            it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null
        } ?: false

        fun newHttpClientBuilder(): OkHttpClient.Builder = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
            .readTimeout(120, TimeUnit.SECONDS).writeTimeout(120, TimeUnit.SECONDS)

        fun install(context: Context, hooks: BackupHooks = object : BackupHooks {},
            httpClient: OkHttpClient = newHttpClientBuilder().build()): CloudBackup {
            check(!::instance.isInitialized) { "云备份不能重复初始化" }
            return CloudBackup(context, hooks, httpClient).also { instance = it }
        }
        fun current(): CloudBackup = instance
        fun open(context: Context) { context.startActivity(Intent(context, CloudBackupActivity::class.java)) }
    }
}

class CloudBackupWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result {
        val backup = CloudBackup.current()
        when (inputData.getString("operation") ?: "backup") {
            "backup" -> backup.backup()
            "refresh" -> backup.refresh()
            "restore" -> backup.prepareRestore(requireNotNull(inputData.getString("snapshotName")))
            else -> error("云备份任务类型不受支持")
        }
        return Result.success()
    }
}
