package click.erikaalk.backup

import at.bitfire.dav4jvm.BasicDigestAuthHandler
import at.bitfire.dav4jvm.DavCollection
import at.bitfire.dav4jvm.DavResource
import at.bitfire.dav4jvm.Response.HrefRelation
import at.bitfire.dav4jvm.UrlUtils
import at.bitfire.dav4jvm.property.GetContentLength
import at.bitfire.dav4jvm.property.ResourceType
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okio.BufferedSink
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/** 云端的一份备份。文件名带有时间和完整大小，据此排除上传中断留下的残缺文件。 */
data class BackupSnapshot(val name: String, val createdAt: Instant, val size: Long) {
    internal class Part(val name: String, val offset: Long, val length: Long)

    /** 不超过 [PART_SIZE] 的备份是单个文件，更大的备份依次保存为 .001、.002 等分段。 */
    internal fun parts(): List<Part> =
        if (size <= PART_SIZE) listOf(Part(name, 0, size))
        else (0 until size step PART_SIZE).mapIndexed { index, offset ->
            Part("%s.%03d".format(Locale.ROOT, name, index + 1), offset, minOf(PART_SIZE, size - offset))
        }

    companion object {
        /** Cloudflare 单次上传上限为 100 MB。分段大小决定如何识别已有备份，不能更改。 */
        internal const val PART_SIZE = 64L * 1024 * 1024
        private val partSuffix = Regex("""\.\d{3}$""")

        private val pattern = Regex("""(\d{8}T\d{6}Z)-(\d+)-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\.backup""")
        private val time = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

        fun create(createdAt: Instant, size: Long): BackupSnapshot =
            parse("${time.format(createdAt)}-$size-${UUID.randomUUID()}.backup")!!

        /** 根据目录中的文件名和大小，列出每一段都完整的备份。 */
        internal fun complete(sizes: Map<String, Long>): List<BackupSnapshot> =
            sizes.keys.mapNotNull { parse(it.replace(partSuffix, "")) }.distinct()
                .filter { snapshot -> snapshot.parts().all { sizes[it.name] == it.length } }

        /** 目录里的其他文件返回 null。 */
        fun parse(name: String): BackupSnapshot? = pattern.matchEntire(name)?.let {
            BackupSnapshot(name, Instant.from(time.parse(it.groupValues[1])), it.groupValues[2].toLong())
        }
    }
}

/** 备份保存在用户填写的目录下，每个应用使用以包名命名的子目录。 */
class WebDavStore(address: String, username: String, password: String, private val appId: String, http: OkHttpClient) {
    private val root = address.toHttpUrl()
    private val folder = root.newBuilder().addPathSegment(appId).addPathSegment("").build()
    private val client = BasicDigestAuthHandler(UrlUtils.hostToDomain(root.host), username, password).let {
        http.newBuilder().authenticator(it).addNetworkInterceptor(it).build()
    }

    private fun resource(part: BackupSnapshot.Part) =
        DavResource(client, folder.newBuilder().addPathSegment(part.name).build())

    private class PartBody(private val file: File, private val part: BackupSnapshot.Part) : RequestBody() {
        override fun contentType() = "application/octet-stream".toMediaType()
        override fun contentLength() = part.length
        override fun writeTo(sink: BufferedSink) {
            FileSystem.SYSTEM.openReadOnly(file.toOkioPath()).use { handle ->
                handle.source(part.offset).use { sink.write(it, part.length) }
            }
        }
    }

    private fun ensureFolder() {
        var exists = false
        DavCollection(client, root).propfind(1, ResourceType.NAME) { response, relation ->
            if (relation != HrefRelation.SELF && response.hrefName() == appId) exists = true
        }
        if (!exists) DavCollection(client, folder).mkCol(null) {}
    }

    fun list(): List<BackupSnapshot> {
        ensureFolder()
        val sizes = mutableMapOf<String, Long>()
        DavCollection(client, folder).propfind(1, GetContentLength.NAME) { response, _ ->
            response[GetContentLength::class.java]?.let { sizes[response.hrefName()] = it.contentLength }
        }
        return BackupSnapshot.complete(sizes).sortedByDescending { it.createdAt }
    }

    /** 上传后重新读取目录，确认服务器上的文件大小完整，并返回最新列表。 */
    fun upload(file: File, snapshot: BackupSnapshot): List<BackupSnapshot> {
        ensureFolder()
        for (part in snapshot.parts()) resource(part).put(PartBody(file, part)) {}
        return list().also { check(snapshot in it) { "云端备份文件不完整，请重新备份" } }
    }

    fun download(snapshot: BackupSnapshot, target: File) {
        target.outputStream().use { output ->
            for (part in snapshot.parts()) {
                resource(part).get("*/*", Headers.headersOf("Accept-Encoding", "identity")) { response ->
                    requireNotNull(response.body).byteStream().use { it.copyTo(output) }
                }
            }
        }
        check(target.length() == snapshot.size) { "下载的备份文件不完整" }
    }
}
