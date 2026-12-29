package click.erikaalk.backup

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object BackupArchive {
    fun pack(directory: File, archive: File, appId: String, appVersion: Long, preferences: JSONObject, secrets: JSONObject) {
        val files = directory.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(directory).invariantSeparatorsPath }.toList()
        val entries = JSONArray()
        ZipOutputStream(archive.outputStream().buffered()).use { zip ->
            for (file in files) {
                require(!Files.isSymbolicLink(file.toPath())) { "备份目录不能包含符号链接" }
                val name = file.relativeTo(directory).invariantSeparatorsPath
                entries.put(JSONObject().put("path", name).put("size", file.length()).put("sha256", BackupCrypto.sha256(file)))
                zip.putNextEntry(ZipEntry(name))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
            val manifest = JSONObject().put("format", 1).put("appId", appId).put("appVersion", appVersion)
                .put("files", entries).put("preferences", preferences).put("secrets", secrets)
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
    }

    fun unpack(archive: File, directory: File, appId: String, appVersion: Long): JSONObject {
        check(!directory.exists()) { "恢复准备目录已经存在" }
        check(directory.mkdirs())
        val seen = mutableSetOf<String>()
        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val name = entry.name
                require(name.isNotEmpty() && !name.contains('\\') && !name.startsWith('/') &&
                    name.split('/').none { it == ".." || it == "." || it.contains(':') } && seen.add(name)) { "备份文件路径不合法或重复" }
                require(!entry.isDirectory) { "备份格式不受支持" }
                val file = File(directory, name)
                require(file.canonicalPath.startsWith(directory.canonicalPath + File.separator)) { "备份路径超出恢复目录" }
                file.parentFile!!.mkdirs()
                file.outputStream().use { target ->
                    val buffer = ByteArray(64 * 1024)
                    var count = zip.read(buffer)
                    while (count != -1) {
                        check(directory.usableSpace > count + 16L * 1024 * 1024) { "手机剩余空间不足" }
                        target.write(buffer, 0, count)
                        count = zip.read(buffer)
                    }
                }
                entry = zip.nextEntry
            }
        }
        return validate(directory, appId, appVersion)
    }

    fun validate(directory: File, appId: String, appVersion: Long): JSONObject {
        require(directory.isDirectory) { "恢复数据目录不存在" }
        val seen = directory.walkTopDown().filter { it.isFile }.map { file ->
            require(!Files.isSymbolicLink(file.toPath())) { "恢复目录不能包含符号链接" }
            file.relativeTo(directory).invariantSeparatorsPath
        }.toSet()
        val manifest = JSONObject(File(directory, "manifest.json").readText())
        require(manifest.getInt("format") == 1 && manifest.getString("appId") == appId) { "该备份属于其他应用或格式不受支持" }
        require(manifest.getLong("appVersion") <= appVersion) { "请先更新应用，再恢复这个版本的备份" }
        val entries = manifest.getJSONArray("files")
        val declared = mutableSetOf("manifest.json")
        for (index in 0 until entries.length()) {
            val info = entries.getJSONObject(index)
            val name = info.getString("path")
            require(!name.contains('\\') && !name.startsWith('/') && name.split('/').none { it == ".." || it == "." || it.contains(':') }) { "备份文件路径不合法" }
            require(declared.add(name) && name in seen) { "备份文件清单不完整或重复" }
            val file = File(directory, name)
            require(file.length() == info.getLong("size") && BackupCrypto.sha256(file) == info.getString("sha256")) { "备份文件校验失败" }
        }
        require(declared == seen) { "备份包含清单之外的文件" }
        manifest.getJSONObject("preferences")
        manifest.getJSONObject("secrets")
        val roots = setOf("files", "databases", "app_flutter")
        require(directory.listFiles().orEmpty().all { it.name == "manifest.json" || it.isDirectory && it.name in roots }) { "备份包含不受支持的数据目录" }
        return manifest
    }
}
