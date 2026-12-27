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
        cache.invalidate(month)
        cache.write(month, old, json)
        assertNull(CalendarCache(directory).read(month, zone))
        assertFalse(cache.current(old))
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
