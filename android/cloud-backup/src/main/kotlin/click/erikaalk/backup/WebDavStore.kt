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
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

/** 云端的一份备份。文件名带有时间和完整大小，据此排除上传中断留下的残缺文件。 */
data class BackupSnapshot(val name: String, val createdAt: Instant, val size: Long) {
    companion object {
        private val pattern = Regex("""(\d{8}T\d{6}Z)-(\d+)-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\.backup""")
        private val time = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

        fun create(createdAt: Instant, size: Long): BackupSnapshot =
            parse("${time.format(createdAt)}-$size-${UUID.randomUUID()}.backup")!!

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

    private fun resource(snapshot: BackupSnapshot) =
        DavResource(client, folder.newBuilder().addPathSegment(snapshot.name).build())

    private fun ensureFolder() {
        var exists = false
        DavCollection(client, root).propfind(1, ResourceType.NAME) { response, relation ->
            if (relation != HrefRelation.SELF && response.hrefName() == appId) exists = true
        }
        if (!exists) DavCollection(client, folder).mkCol(null) {}
    }

    fun list(): List<BackupSnapshot> {
        ensureFolder()
        val snapshots = mutableListOf<BackupSnapshot>()
        DavCollection(client, folder).propfind(1, GetContentLength.NAME) { response, _ ->
            val snapshot = BackupSnapshot.parse(response.hrefName())
            if (snapshot != null && response[GetContentLength::class.java]?.contentLength == snapshot.size) snapshots += snapshot
        }
        return snapshots.sortedByDescending { it.createdAt }
    }

    /** 上传后重新读取目录，确认服务器上的文件大小完整，并返回最新列表。 */
    fun upload(file: File, snapshot: BackupSnapshot): List<BackupSnapshot> {
        ensureFolder()
        resource(snapshot).put(file.asRequestBody("application/octet-stream".toMediaType())) {}
        return list().also { check(snapshot in it) { "云端备份文件不完整，请重新备份" } }
    }

    fun download(snapshot: BackupSnapshot, target: File) {
        resource(snapshot).get("*/*", Headers.headersOf("Accept-Encoding", "identity")) { response ->
            target.outputStream().use { output -> requireNotNull(response.body).byteStream().use { it.copyTo(output) } }
        }
        check(target.length() == snapshot.size) { "下载的备份文件不完整" }
    }
}
