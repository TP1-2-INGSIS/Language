package ingsis.language.websocket

import ingsis.language.logging.LogCapture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.ActiveProfiles
import org.springframework.web.socket.TextMessage
import org.springframework.web.socket.WebSocketHttpHeaders
import org.springframework.web.socket.client.standard.StandardWebSocketClient
import org.springframework.web.socket.handler.TextWebSocketHandler
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class ExecutionWebSocketLogsTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var handler: ExecutionWebSocketHandler

    @Test
    fun `a session logs started and finished with language, version and outcome, and keeps the handshake requestId`() {
        LogCapture(ExecutionWebSocketHandler::class.java).use { capture ->
            val closed = CountDownLatch(1)
            val headers = WebSocketHttpHeaders().apply { add("X-Request-ID", "req-12345678") }
            val session =
                StandardWebSocketClient()
                    .execute(
                        object : TextWebSocketHandler() {
                            override fun afterConnectionClosed(
                                session: org.springframework.web.socket.WebSocketSession,
                                status: org.springframework.web.socket.CloseStatus,
                            ) = closed.countDown()
                        },
                        headers,
                        URI("ws://localhost:$port/languages/printscript/run"),
                    ).get(5, TimeUnit.SECONDS)
            session.sendMessage(TextMessage("""{"type":"start","version":"1.1","content":"println(\"a\");"}"""))
            assertTrue(closed.await(5, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (capture.messages("run.session.finished").isEmpty() && System.nanoTime() < deadline) Thread.sleep(20)

            assertEquals(listOf("run.session.started language=printscript version=1.1"), capture.messages("run.session.started"))
            val finished = capture.messages("run.session.finished").single()
            assertTrue(
                finished.startsWith("run.session.finished language=printscript version=1.1 outcome=finished durationMs="),
                finished,
            )
            assertTrue(finished.endsWith(" inputsRequested=0"), finished)
            val mdcs = capture.events.map { it.mdcPropertyMap["requestId"] }
            assertTrue(mdcs.all { it == "req-12345678" }, mdcs.toString())
        }
    }
}
