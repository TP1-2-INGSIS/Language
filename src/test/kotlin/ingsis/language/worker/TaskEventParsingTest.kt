package ingsis.language.worker

import ingsis.language.worker.events.TaskEvent
import ingsis.language.worker.events.TaskType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

class TaskEventParsingTest {
    private val mapper = JsonMapper.builder().findAndAddModules().build()

    @Test
    fun `a payload without requestId and with unknown fields still parses`() {
        val task =
            mapper.readValue(
                """{"taskId":"t1","snippetId":"s1","type":"FORMAT","content":"x","somethingNew":{"a":1}}""",
                TaskEvent::class.java,
            )

        assertEquals("t1", task.taskId)
        assertEquals(TaskType.FORMAT, task.type)
        assertNull(task.requestId)
    }

    @Test
    fun `a payload with requestId exposes it`() {
        val task = mapper.readValue("""{"taskId":"t1","requestId":"req-12345678"}""", TaskEvent::class.java)

        assertEquals("req-12345678", task.requestId)
    }
}
