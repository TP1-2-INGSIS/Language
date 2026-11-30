package ingsis.language.worker

import ingsis.language.execution.LivenessReporter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito
import org.springframework.boot.availability.AvailabilityChangeEvent
import org.springframework.boot.availability.LivenessState
import org.springframework.context.ApplicationEventPublisher
import org.springframework.data.redis.connection.stream.ReadOffset
import org.springframework.data.redis.core.StreamOperations
import org.springframework.data.redis.core.StringRedisTemplate
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class RedisTaskWorkerTest {
    private val redisTemplate = Mockito.mock(StringRedisTemplate::class.java)

    @Suppress("UNCHECKED_CAST")
    private val streamOps = Mockito.mock(StreamOperations::class.java) as StreamOperations<String, String, String>
    private val taskProcessor = Mockito.mock(TaskProcessor::class.java)
    private val objectMapper = JsonMapper.builder().findAndAddModules().build()

    @BeforeEach
    fun setUp() {
        Mockito.`when`(redisTemplate.opsForStream<String, String>()).thenReturn(streamOps)
    }

    @Test
    fun `start does nothing when appMode is web`() {
        val worker = createWorker(appMode = "web")

        worker.start()

        assertFalse(worker.isRunning)
    }

    @Test
    fun `initConsumerGroup calls createGroup with offset 0`() {
        val worker = createWorker(appMode = "worker")

        worker.initConsumerGroup()

        Mockito.verify(streamOps).createGroup(eq("tasks:test"), eq(ReadOffset.from("0")), eq("group-1"))
    }

    @Test
    fun `initConsumerGroup handles exception gracefully when group exists`() {
        Mockito
            .`when`(streamOps.createGroup(eq("tasks:test"), eq(ReadOffset.from("0")), eq("group-1")))
            .thenThrow(RuntimeException("BUSYGROUP Consumer Group name already exists"))

        val worker = createWorker(appMode = "worker")

        worker.initConsumerGroup()
    }

    @Test
    fun `startWorkerLoop and stopWorkerLoop control running state`() {
        val worker = createWorker(appMode = "worker")

        worker.startWorkerLoop()
        assertTrue(worker.isRunning)

        worker.stopWorkerLoop()
        assertFalse(worker.isRunning)
        worker.stop()
    }

    private fun createWorker(appMode: String): RedisTaskWorker =
        RedisTaskWorker(
            m_redisTemplate = redisTemplate,
            m_taskProcessor = taskProcessor,
            m_objectMapper = objectMapper,
            m_appMode = appMode,
            m_tasksStream = "tasks:test",
            m_resultsStream = "results:test",
            m_consumerGroup = "group-1",
            m_consumerName = "worker-1",
        )

    @Test
    fun `an Error that kills the consumer loop marks liveness BROKEN`() {
        val events = CopyOnWriteArrayList<Any>()
        val liveness = LivenessReporter(ApplicationEventPublisher { events.add(it) })
        // createGroup at start works, then the loop hits an Error.
        Mockito
            .`when`(redisTemplate.opsForStream<String, String>())
            .thenReturn(streamOps)
            .thenThrow(OutOfMemoryError("simulated"))
        val worker =
            RedisTaskWorker(redisTemplate, taskProcessor, objectMapper, "worker", "t", "r", "g", "w", m_liveness = liveness)

        worker.startWorkerLoop()

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!liveness.isBroken() && System.nanoTime() < deadline) Thread.sleep(POLL_MS)
        assertTrue(liveness.isBroken())
        assertEquals(listOf(LivenessState.BROKEN), events.filterIsInstance<AvailabilityChangeEvent<*>>().map { it.state })
        assertFalse(worker.isRunning)
    }

    @Test
    fun `consumer name defaults to the hostname when blank and honors the override`() {
        val blank = RedisTaskWorker(redisTemplate, taskProcessor, objectMapper, "worker", "t", "r", "g", "")
        val named = RedisTaskWorker(redisTemplate, taskProcessor, objectMapper, "worker", "t", "r", "g", "mine")

        assertTrue(blank.consumerName.isNotBlank())
        assertEquals("mine", named.consumerName)
    }

    private companion object {
        const val POLL_MS = 20L
    }
}
