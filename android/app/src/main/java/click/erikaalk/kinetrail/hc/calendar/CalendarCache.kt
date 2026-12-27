package click.erikaalk.kinetrail.hc.calendar

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.YearMonth
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong

internal class CalendarCache(private val directory: File) {
    private val generation = AtomicLong()

    fun begin(): Long = generation.incrementAndGet()

    fun current(attempt: Long): Boolean = generation.get() == attempt

    private fun file(month: YearMonth) = File(directory, "calendar-$month.json")

    fun read(month: YearMonth, zone: ZoneId): CalendarRange? {
        val target = file(month)
        if (!target.exists()) return null
        return parseCalendar(target.readText(), zone)
    }

    // 主线程只更新请求编号。磁盘写入和失效操作在 IO 线程串行执行。
    @Synchronized
    fun write(month: YearMonth, attempt: Long, json: String) {
        if (!current(attempt)) return
        val temp = File(directory, "calendar-$month.json.tmp")
        try {
            temp.writeText(json)
            if (current(attempt)) {
                Files.move(temp.toPath(), file(month).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }

    @Synchronized
    fun invalidate(month: YearMonth, recordId: String) {
        generation.incrementAndGet()
        Files.deleteIfExists(file(month).toPath())
        Files.deleteIfExists(File(directory, "calendar-$month.json.tmp").toPath())
        // 同一瞬间在其他时区可能落在相邻月份。只清理含该记录的缓存。
        for (adjacent in listOf(month.minusMonths(1), month.plusMonths(1))) {
            Files.deleteIfExists(File(directory, "calendar-$adjacent.json.tmp").toPath())
            val target = file(adjacent)
            if (!target.exists()) continue
            val days = parseCalendar(target.readText()).days.values
            if (days.any { day -> day.measurements.any { it.recordId == recordId } }) {
                Files.deleteIfExists(target.toPath())
            }
        }
    }
}
