package click.erikaalk.kinetrail.hc

import org.json.JSONObject

// 服务端请求体上限 64 KiB，给请求外层字段留出余量。
private const val MAX_REQUEST_BYTES = 48 * 1024
private const val MAX_GROUPS = 200

internal fun measurementBatches(groups: List<JSONObject>): Sequence<List<JSONObject>> = sequence {
    var chunk = mutableListOf<JSONObject>()
    var bytes = 0
    for (group in groups) {
        val size = group.toString().toByteArray().size + 1
        require(size <= MAX_REQUEST_BYTES) { "单次测量超过推送大小限制" }
        if (chunk.size == MAX_GROUPS || bytes + size > MAX_REQUEST_BYTES) {
            yield(chunk)
            chunk = mutableListOf()
            bytes = 0
        }
        chunk += group
        bytes += size
    }
    if (chunk.isNotEmpty()) yield(chunk)
}
