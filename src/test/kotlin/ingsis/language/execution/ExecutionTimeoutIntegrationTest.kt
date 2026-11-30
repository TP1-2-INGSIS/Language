package ingsis.language.execution

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.web.socket.CloseStatus
import org.springframework.web.socket.TextMessage
import org.springframework.web.socket.WebSocketSession
import org.springframework.web.socket.client.standard.StandardWebSocketClient
import org.springframework.web.socket.handler.TextWebSocketHandler
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** End to end: execution timeout on HTTP and WebSocket, and liveness going DOWN while a thread is stuck. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "ingsis.execution.timeout=300ms",
        "ingsis.execution.stuck-grace=200ms",
        "ingsis.execution.stuck-threshold=1",
    ],
)
@ActiveProfiles("test")
@Import(ExecutionTimeoutIntegrationTest.SlowEngineConfig::class)
class ExecutionTimeoutIntegrationTest {
    @TestConfiguration
    class SlowEngineConfig {
        @Bean
        fun slowEngine(): SlowEngine = SlowEngine()
    }

    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var objectMapper: ObjectMapper

    @Autowired
    private lateinit var monitor: StuckExecutionMonitor

    private val client = HttpClient.newHttpClient()

    private fun post(
        path: String,
        body: String,
    ): HttpResponse<String> =
        client.send(
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port$path"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun liveness(): Int =
        client
            .send(
                HttpRequest.newBuilder(URI.create("http://localhost:$port/actuator/health/liveness")).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            ).statusCode()

    private fun eventually(
        timeoutMs: Long,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition not met in $timeoutMs ms" }
            Thread.sleep(POLL_MS)
        }
    }

    @Test
    fun `execute and test over the limit answer 422 EXECUTION_TIMEOUT with the configured seconds`() {
        val expected =
            objectMapper.readTree(
                """{"error":"EXECUTION_TIMEOUT","message":"Tiempo de ejecución agotado (0.3 s)","details":[],"diagnostics":[]}""",
            )

        val execute = post("/languages/slow/execute", """{"content":"sleep:5000","version":"1"}""")
        val test = post("/languages/slow/test", """{"content":"sleep:5000","version":"1","expectedOutputs":[]}""")

        assertEquals(422, execute.statusCode())
        assertEquals(expected, objectMapper.readTree(execute.body()))
        assertEquals(422, test.statusCode())
        assertEquals(expected, objectMapper.readTree(test.body()))
    }

    @Test
    fun `liveness goes DOWN while an engine thread ignores the interruption and comes back when it ends`() {
        assertEquals(200, liveness())

        val response = post("/languages/slow/execute", """{"content":"spin:2500","version":"1"}""")

        assertEquals(422, response.statusCode())
        eventually(2_000) { liveness() == 503 }
        assertEquals(1, monitor.stuckCount())
        eventually(5_000) { liveness() == 200 }
        assertEquals(0, monitor.stuckCount())
    }

    private class Probe : TextWebSocketHandler() {
        val messages = LinkedBlockingQueue<String>()
        val closed = LinkedBlockingQueue<CloseStatus>()

        override fun handleTextMessage(
            session: WebSocketSession,
            message: TextMessage,
        ) {
            messages.add(message.payload)
        }

        override fun afterConnectionClosed(
            session: WebSocketSession,
            status: CloseStatus,
        ) {
            closed.add(status)
        }
    }

    private fun start(
        probe: Probe,
        content: String,
    ): WebSocketSession =
        StandardWebSocketClient()
            .execute(probe, "ws://localhost:$port/languages/slow/run")
            .get(5, TimeUnit.SECONDS)
            .also { it.sendMessage(TextMessage("""{"type":"start","content":"$content","version":"1"}""")) }

    @Test
    fun `interactive engine time over the limit ends the session with the execution timeout`() {
        val probe = Probe()
        start(probe, "sleep:5000")

        val error = objectMapper.readTree(probe.messages.poll(5, TimeUnit.SECONDS))
        assertEquals("error", error["type"].asString())
        assertEquals("Tiempo de ejecución agotado (0.3 s)", error["message"].asString())
        assertEquals(CloseStatus.SERVER_ERROR.code, probe.closed.poll(5, TimeUnit.SECONDS)!!.code)
    }

    @Test
    fun `time spent waiting for an input does not count as engine time`() {
        val probe = Probe()
        val session = start(probe, "input")

        assertTrue(probe.messages.poll(5, TimeUnit.SECONDS)!!.contains("input-request"))
        Thread.sleep(800) // longer than the 300 ms engine budget
        session.sendMessage(TextMessage("""{"type":"input","value":"hola"}"""))

        assertEquals("hola", objectMapper.readTree(probe.messages.poll(5, TimeUnit.SECONDS))["value"].asString())
        assertEquals("finished", objectMapper.readTree(probe.messages.poll(5, TimeUnit.SECONDS))["type"].asString())
    }

    private companion object {
        const val POLL_MS = 50L
    }
}
