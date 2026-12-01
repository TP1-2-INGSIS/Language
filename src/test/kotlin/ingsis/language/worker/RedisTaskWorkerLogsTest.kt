package ingsis.language.worker

import ingsis.language.logging.LogCapture
import ingsis.language.worker.events.TaskEvent
import ingsis.language.worker.events.TaskResultEvent
import ingsis.language.worker.events.TaskStatus
import ingsis.language.worker.events.TaskType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.slf4j.MDC
import org.springframework.data.redis.connection.stream.Consumer
import org.springframework.data.redis.connection.stream.PendingMessage
import org.springframework.data.redis.connection.stream.PendingMessages
import org.springframework.data.redis.connection.stream.RecordId
import org.springframework.data.redis.connection.stream.StreamRecords
import org.springframework.data.redis.core.StreamOperations
import org.springframework.data.redis.core.StringRedisTemplate
import tools.jackson.databind.json.JsonMapper
import java.time.Duration

class RedisTaskWorkerLogsTest {
    private val processor = Mockito.mock(TaskProcessor::class.java)
    private val mapper = JsonMapper.builder().findAndAddModules().build()
    private lateinit var capture: LogCapture
    private var deliveries = 1L
    private var mdcInside: Map<String, String>? = null

    @BeforeEach
    fun setUp() {
        MDC.clear()
        capture = LogCapture(RedisTaskWorker::class.java)
    }

    @AfterEach
    fun tearDown() {
        capture.close()
        MDC.clear()
    }

    private fun run(task: TaskEvent) {
        val ops = Mockito.mock(StreamOperations::class.java, answerFor(task))

        @Suppress("UNCHECKED_CAST")
        val typed = ops as StreamOperations<String, String, String>
        val template = Mockito.mock(StringRedisTemplate::class.java)
        Mockito.`when`(template.opsForStream<String, String>()).thenReturn(typed)
        RedisTaskWorker(template, processor, mapper, "worker", "tasks", "results", "g", "w", 3).recoverOwnPending()
    }

    private fun answerFor(task: TaskEvent) =
        org.mockito.stubbing.Answer<Any?> { inv ->
            when (inv.method.name) {
                "read" -> {
                    val record =
                        StreamRecords
                            .string(mapOf("data" to mapper.writeValueAsString(task)))
                            .withStreamKey("tasks")
                            .withId(RecordId.of("1-0"))
                    listOf(record)
                }
                "pending" ->
                    PendingMessages(
                        "g",
                        listOf(PendingMessage(RecordId.of("1-0"), Consumer.from("g", "w"), Duration.ZERO, deliveries)),
                    )
                else -> null
            }
        }

    private fun task(requestId: String? = "req-12345678") =
        TaskEvent(taskId = "t1", snippetId = "s1", type = TaskType.FORMAT, requestId = requestId)

    private fun stubResult() {
        Mockito
            .`when`(processor.process(Mockito.any(TaskEvent::class.java) ?: TaskEvent()))
            .thenAnswer {
                mdcInside = MDC.getCopyOfContextMap()
                TaskResultEvent("t1", "s1", TaskType.FORMAT, TaskStatus.OK)
            }
    }

    @Test
    fun `a processed task logs task_processed with its fields and sets then clears the MDC`() {
        stubResult()

        run(task())

        val line = capture.messages("task.processed").single()
        assertTrue(line.startsWith("task.processed taskId=t1 snippetId=s1 type=FORMAT status=OK durationMs="), line)
        assertTrue(line.endsWith(" attempt=1"), line)
        assertEquals(
            mapOf("requestId" to "req-12345678", "snippetId" to "s1", "taskId" to "t1", "taskType" to "FORMAT"),
            mdcInside,
        )
        assertTrue(MDC.getCopyOfContextMap().isNullOrEmpty())
    }

    @Test
    fun `a task without requestId has no requestId in the MDC`() {
        stubResult()

        run(task(requestId = null))

        assertEquals(setOf("snippetId", "taskId", "taskType"), mdcInside?.keys)
    }

    @Test
    fun `a failing attempt below the limit logs task_retry and clears the MDC`() {
        Mockito.`when`(processor.process(Mockito.any(TaskEvent::class.java) ?: TaskEvent())).thenThrow(IllegalStateException("boom"))

        run(task())

        assertEquals(
            listOf("task.retry taskId=t1 snippetId=s1 type=FORMAT attempt=1 maxAttempts=3 error=IllegalStateException"),
            capture.messages("task.retry"),
        )
        assertEquals(
            "WARN",
            capture.events
                .first { it.formattedMessage.startsWith("task.retry") }
                .level
                .toString(),
        )
        assertTrue(MDC.getCopyOfContextMap().isNullOrEmpty())
    }

    @Test
    fun `a task past the max deliveries is dead lettered with a WARN carrying the fields`() {
        deliveries = 4

        run(task())

        val event = capture.events.single { it.formattedMessage.startsWith("task.dead_lettered") }
        assertEquals("WARN", event.level.toString())
        assertTrue(
            event.formattedMessage.startsWith(
                "task.dead_lettered taskId=t1 snippetId=s1 type=FORMAT reason=max_attempts attempts=4",
            ),
            event.formattedMessage,
        )
        assertTrue(MDC.getCopyOfContextMap().isNullOrEmpty())
    }

    @Test
    fun `no log at INFO or above carries the exception message or stack, only its class`() {
        val secret = "println(\"secret-code\");"
        Mockito.`when`(processor.process(Mockito.any(TaskEvent::class.java) ?: TaskEvent())).thenThrow(IllegalStateException(secret))

        deliveries = 1
        run(task())
        deliveries = 3
        run(task())

        val loud = capture.events.filter { it.level.isGreaterOrEqual(ch.qos.logback.classic.Level.INFO) }
        assertTrue(loud.isNotEmpty())
        loud.forEach {
            assertTrue(!it.formattedMessage.contains("secret-code"), it.formattedMessage)
            assertEquals(null, it.throwableProxy)
        }
        val dead = loud.single { it.formattedMessage.startsWith("task.dead_lettered") }.formattedMessage
        assertTrue(dead.contains("reason=attempts_failed") && dead.endsWith("error=IllegalStateException"), dead)
    }
}
