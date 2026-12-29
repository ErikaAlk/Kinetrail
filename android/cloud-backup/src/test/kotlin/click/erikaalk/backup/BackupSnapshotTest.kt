package click.erikaalk.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class BackupSnapshotTest {
    private val time = Instant.parse("2026-12-29T10:00:00Z")
    private fun sizes(snapshot: BackupSnapshot) = snapshot.parts().associate { it.name to it.length }

    @Test
    fun `不超过分段大小的备份保存为一个同名文件`() {
        for (size in listOf(1L, BackupSnapshot.PART_SIZE)) {
            val snapshot = BackupSnapshot.create(time, size)
            assertEquals(mapOf(snapshot.name to size), sizes(snapshot))
            assertEquals(listOf(snapshot), BackupSnapshot.complete(sizes(snapshot)))
        }
    }

    @Test
    fun `较大的备份首尾相接地分段`() {
        val snapshot = BackupSnapshot.create(time, BackupSnapshot.PART_SIZE * 3 + 5)
        val parts = snapshot.parts()
        assertEquals(listOf("001", "002", "003", "004").map { "${snapshot.name}.$it" }, parts.map { it.name })
        assertEquals(snapshot.size, parts.fold(0L) { end, part ->
            assertEquals(end, part.offset)
            end + part.length
        })
        assertEquals(listOf(snapshot), BackupSnapshot.complete(sizes(snapshot)))
    }

    @Test
    fun `缺少分段或大小不符的备份不列出`() {
        val snapshot = BackupSnapshot.create(time, BackupSnapshot.PART_SIZE + 9)
        val whole = sizes(snapshot)
        for (name in whole.keys) {
            assertTrue(BackupSnapshot.complete(whole - name).isEmpty())
            assertTrue(BackupSnapshot.complete(whole + (name to 1L)).isEmpty())
        }
        assertTrue(BackupSnapshot.complete(mapOf("其他文件.txt" to 3L)).isEmpty())
    }
}
