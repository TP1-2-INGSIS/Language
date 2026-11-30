package ingsis.language

import ingsis.language.resources.LanguageResource
import ingsis.language.security.InternalTokenVerifier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.test.context.ActiveProfiles
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/**
 * APP_MODE=worker: the embedded server only serves the actuator health endpoints (Swarm healthcheck), without the
 * internal token, and liveness does not depend on Redis (unreachable here) while readiness does.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "ingsis.app.mode=worker",
        "internal-auth.enabled=true",
        "spring.data.redis.url=redis://localhost:1",
        "spring.data.redis.timeout=500ms",
    ],
)
@ActiveProfiles("test")
class WorkerModeHealthTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var context: ApplicationContext

    private val client = HttpClient.newHttpClient()

    private fun get(path: String): HttpResponse<String> =
        client.send(
            HttpRequest.newBuilder(URI.create("http://localhost:$port$path")).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    @Test
    fun `worker mode exposes only health, needs no token and keeps liveness independent of redis`() {
        assertEquals(200, get("/actuator/health/liveness").statusCode())
        assertEquals(503, get("/actuator/health/readiness").statusCode())
        assertEquals(404, get("/languages").statusCode())

        assertTrue(context.getBeansOfType(LanguageResource::class.java).isEmpty())
        assertTrue(context.getBeansOfType(InternalTokenVerifier::class.java).isEmpty())
    }
}
