package ingsis.language

import ingsis.language.security.InternalTokenVerifier
import ingsis.language.services.LanguageRegistry
import ingsis.language.worker.RedisTaskWorker
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.ActiveProfiles
import org.springframework.web.socket.TextMessage
import org.springframework.web.socket.WebSocketHttpHeaders
import org.springframework.web.socket.WebSocketSession
import org.springframework.web.socket.client.standard.StandardWebSocketClient
import org.springframework.web.socket.handler.TextWebSocketHandler
import tools.jackson.databind.ObjectMapper
import java.io.File
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Full context with internal authentication ON (the test profile turns it off for the other tests). */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["internal-auth.enabled=true", "internal-auth.token=${LanguageApplicationIntegrationTest.TOKEN}"],
)
@ActiveProfiles("test")
class LanguageApplicationIntegrationTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var registry: LanguageRegistry

    @Autowired
    private lateinit var worker: RedisTaskWorker

    @Autowired
    private lateinit var objectMapper: ObjectMapper

    private val client = HttpClient.newHttpClient()

    @Test
    fun `spring context wires real printscript engine and disables redis worker in test profile`() {
        val languages = registry.getAllLanguages()
        assertEquals(1, languages.size)
        assertEquals("printscript", languages[0].name)
        assertEquals(listOf("1.0", "1.1"), languages[0].versions)
        assertFalse(worker.isRunning)
    }

    @Test
    fun `actuator health and languages endpoints respond over real HTTP`() {
        val healthRes = get("/actuator/health")
        assertEquals(200, healthRes.statusCode())
        assertTrue(healthRes.body().contains("\"UP\""))

        val languagesRes = get("/languages")
        assertEquals(200, languagesRes.statusCode())
        val languagesNode = objectMapper.readTree(languagesRes.body())
        assertEquals("printscript", languagesNode[0]["id"].asString())
        assertEquals(
            Regex("""cncVersion=(.+)""").find(File("gradle.properties").readText())!!.groupValues[1],
            languagesNode[0]["engineVersion"].asString(),
        )
    }

    @Test
    fun `all printscript operations work end to end without mocks`() {
        val validateRes = post("/languages/printscript/validate", """{"content":"let a: number = 1;","version":"1.1"}""")
        assertEquals(200, validateRes.statusCode())
        assertTrue(objectMapper.readTree(validateRes.body())["valid"].asBoolean())

        val formatRes = post("/languages/printscript/format", """{"content":"let a:number=1;","version":"1.1"}""")
        assertEquals(200, formatRes.statusCode())
        assertEquals("let a:number=1;", objectMapper.readTree(formatRes.body())["formatted"].asString())

        val lintRes = post("/languages/printscript/lint", """{"content":"let a: number = 1;","version":"1.1"}""")
        assertEquals(200, lintRes.statusCode())
        assertEquals(0, objectMapper.readTree(lintRes.body())["violations"].size())

        val executeRes = post("/languages/printscript/execute", """{"content":"println(1);","version":"1.1"}""")
        assertEquals(200, executeRes.statusCode())
        assertEquals("1", objectMapper.readTree(executeRes.body())["outputs"][0].asString())

        val testRes =
            post(
                "/languages/printscript/test",
                """{"content":"println(1);","version":"1.1","inputs":[],"expectedOutputs":["1"]}""",
            )
        assertEquals(200, testRes.statusCode())
        assertTrue(objectMapper.readTree(testRes.body())["passed"].asBoolean())
    }

    @Test
    fun `requests without the internal token or with a wrong one get 401 with the error body`() {
        val body = """{"content":"println(1);","version":"1.1"}"""
        for (token in listOf(null, "", "wrong-token", TOKEN.dropLast(1))) {
            val res = post("/languages/printscript/execute", body, token)
            assertEquals(401, res.statusCode(), "token=$token")
            val json = objectMapper.readTree(res.body())
            assertEquals(InternalTokenVerifier.UNAUTHORIZED_CODE, json["error"].asString())
            assertEquals(InternalTokenVerifier.UNAUTHORIZED_MESSAGE, json["message"].asString())
        }
        assertEquals(401, get("/languages", token = null).statusCode())
    }

    @Test
    fun `health endpoints are open without the token and only health is exposed`() {
        assertEquals(200, get("/actuator/health", token = null).statusCode())
        assertEquals(200, get("/actuator/health/liveness", token = null).statusCode())
        assertEquals(200, get("/actuator/health/readiness", token = null).statusCode())
        assertEquals("{\"status\":\"UP\"}", get("/actuator/health/liveness", token = null).body())
        assertEquals(404, get("/actuator/info").statusCode())
        assertEquals(401, get("/actuator/info", token = null).statusCode())
    }

    @Test
    fun `a dot-dot path through the health prefix is not exempt`() {
        Socket("localhost", port).use { socket ->
            socket.getOutputStream().write(
                "GET /actuator/health/../../languages HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
                    .toByteArray(StandardCharsets.US_ASCII),
            )
            val statusLine = socket.getInputStream().bufferedReader().readLine()
            assertTrue(statusLine.contains(" 401 ") || statusLine.contains(" 400 "), statusLine)
        }
    }

    @Test
    fun `the websocket handshake requires the internal token`() {
        val messages = LinkedBlockingQueue<String>()
        val probe =
            object : TextWebSocketHandler() {
                override fun handleTextMessage(
                    session: WebSocketSession,
                    message: TextMessage,
                ) {
                    messages.add(message.payload)
                }
            }
        val url = "ws://localhost:$port/languages/printscript/run"

        val rejected =
            runCatching { StandardWebSocketClient().execute(probe, url).get(5, TimeUnit.SECONDS) }.exceptionOrNull()
        assertTrue(rejected is ExecutionException, "handshake without token must fail, got $rejected")

        val headers = WebSocketHttpHeaders().apply { add(InternalTokenVerifier.HEADER, TOKEN) }
        val session = StandardWebSocketClient().execute(probe, headers, URI.create(url)).get(5, TimeUnit.SECONDS)
        session.sendMessage(TextMessage("""{"type":"start","content":"println(7);","version":"1.1"}"""))
        assertTrue(messages.poll(5, TimeUnit.SECONDS)!!.contains("\"7\""))
    }

    private fun get(
        path: String,
        token: String? = TOKEN,
    ): HttpResponse<String> {
        val request =
            HttpRequest
                .newBuilder()
                .uri(URI.create("http://localhost:$port$path"))
                .apply { token?.let { header(InternalTokenVerifier.HEADER, it) } }
                .GET()
                .build()
        return client.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun post(
        path: String,
        body: String,
        token: String? = TOKEN,
    ): HttpResponse<String> {
        val request =
            HttpRequest
                .newBuilder()
                .uri(URI.create("http://localhost:$port$path"))
                .header("Content-Type", "application/json")
                .apply { token?.let { header(InternalTokenVerifier.HEADER, it) } }
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        return client.send(request, HttpResponse.BodyHandlers.ofString())
    }

    companion object {
        const val TOKEN = "integration-test-token-0123456789abcdef"
    }
}
