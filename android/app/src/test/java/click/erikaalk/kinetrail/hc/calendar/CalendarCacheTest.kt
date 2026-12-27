package click.erikaalk.kinetrail.hc.calendar

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.YearMonth
import java.time.ZoneId

class CalendarCacheTest {
    private val month = YearMonth.of(2026, 9)
    private val zone = ZoneId.of("Asia/Shanghai")
    private val json = File("../../tests/fixtures/calendar-response.json").readText()
    private lateinit var directory: File
    private lateinit var cache: CalendarCache

    @Before
    fun prepare() {
        val root = File("../../.local").toPath()
        Files.createDirectories(root)
        directory = Files.createTempDirectory(root, "calendar-").toFile()
        cache = CalendarCache(directory)
    }

    @After
    fun clean() {
        directory.listFiles().orEmpty().forEach { Files.delete(it.toPath()) }
        Files.delete(directory.toPath())
    }

    @Test
    fun `删除后晚到的响应不能恢复本机记录`() {
        val old = cache.begin()
        cache.write(month, old, json)
        assertEquals(parseCalendar(json), cache.read(month, zone))
        cache.invalidate(month, "00000000-0000-4000-8000-000000000001")
        cache.write(month, old, json)
        assertNull(CalendarCache(directory).read(month, zone))
        assertFalse(cache.current(old))
    }

    @Test
    fun `跨时区删除使同一记录所在的相邻月失效并保留其他月份`() {
        val october = month.plusMonths(1)
        val august = month.minusMonths(1)
        val septemberJson = """{"timezone":"UTC","days":[{"date":"2026-09-30","measurements":[
            {"record_id":"one","measured_at":"2026-09-30T16:30:00Z","metrics":{}}
        ]}]}"""
        val octoberJson = """{"timezone":"Asia/Shanghai","days":[{"date":"2026-10-01","measurements":[
            {"record_id":"one","measured_at":"2026-10-01T00:30:00+08:00","metrics":{}}
        ]}]}"""
        val augustJson = """{"timezone":"Asia/Shanghai","days":[]}"""
        cache.write(august, cache.begin(), augustJson)
        cache.write(october, cache.begin(), octoberJson)
        cache.write(month, cache.begin(), septemberJson)
        cache.invalidate(month, "one")
        assertNull(cache.read(october, zone))
        assertNull(cache.read(month, ZoneId.of("UTC")))
        assertEquals(parseCalendar(augustJson), cache.read(august, zone))
    }

    @Test
    fun `前一个月缓存残缺时仍能清理后一个月的记录`() {
        File(directory, "calendar-2026-08.json").writeText("{")
        val october = month.plusMonths(1)
        val content = """{"timezone":"Asia/Shanghai","days":[{"date":"2026-10-01","measurements":[
            {"record_id":"one","measured_at":"2026-10-01T00:30:00+08:00","metrics":{}}
        ]}]}"""
        cache.write(october, cache.begin(), content)
        cache.invalidate(month, "one")
        assertNull(cache.read(october, zone))
        assertFalse(File(directory, "calendar-2026-08.json").exists())
    }

    @Test
    fun `同月旧请求不能覆盖新响应`() {
        val old = cache.begin()
        val latest = cache.begin()
        val empty = """{"timezone":"Asia/Shanghai","days":[]}"""
        cache.write(month, latest, empty)
        cache.write(month, old, json)
        assertEquals(parseCalendar(empty), cache.read(month, zone))
        assertEquals(listOf("calendar-2026-09.json"), directory.list()!!.toList())
    }
}
