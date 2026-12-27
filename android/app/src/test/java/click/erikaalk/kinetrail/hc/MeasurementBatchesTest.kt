package click.erikaalk.kinetrail.hc

import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MeasurementBatchesTest {
    @Test
    fun groupLimit() {
        val groups = List(401) { JSONObject().put("time_ms", it) }
        assertTrue(measurementBatches(emptyList()).none())
        assertEquals(listOf(200), measurementBatches(groups.take(200)).map { it.size }.toList())
        assertEquals(listOf(200, 1), measurementBatches(groups.take(201)).map { it.size }.toList())
        val batches = measurementBatches(groups).toList()
        assertEquals(listOf(200, 200, 1), batches.map { it.size })
        assertEquals(groups, batches.flatten())
    }

    @Test
    fun byteLimit() {
        val groups = List(201) { JSONObject().put("records", "测".repeat(200)) }
        val batches = measurementBatches(groups).toList()
        assertTrue(batches.size > 2)
        assertTrue(batches.all { batch -> batch.sumOf { it.toString().toByteArray().size + 1 } <= 48 * 1024 })
        assertEquals(groups, batches.flatten())
    }
}
