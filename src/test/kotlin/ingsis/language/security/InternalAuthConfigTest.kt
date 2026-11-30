package ingsis.language.security

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.http.server.ServletServerHttpRequest
import org.springframework.http.server.ServletServerHttpResponse
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.socket.handler.TextWebSocketHandler
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper

class InternalAuthConfigTest {
    private val runner =
        ApplicationContextRunner()
            .withUserConfiguration(InternalAuthConfig::class.java)
            .withBean(ObjectMapper::class.java, { JsonMapper.builder().build() })

    @Test
    fun `web mode refuses to start when the token is blank and auth is enabled`() {
        runner.withPropertyValues("ingsis.app.mode=web", "internal-auth.enabled=true", "internal-auth.token= ").run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).rootCause().hasMessageContaining("INTERNAL_API_TOKEN")
        }
    }

    @Test
    fun `an enabled flag that is not exactly true or false fails the startup`() {
        for (value in listOf("0", "no", "off", "ture")) {
            runner.withPropertyValues("ingsis.app.mode=web", "internal-auth.enabled=$value", "internal-auth.token=t").run { context ->
                assertThat(context).hasFailed()
                assertThat(context.startupFailure).rootCause().hasMessageContaining("INTERNAL_AUTH_ENABLED")
            }
        }
        assertTrue(InternalTokenVerifier.parseEnabled(" TRUE "))
        assertFalse(InternalTokenVerifier.parseEnabled("False"))
    }

    @Test
    fun `auth can be disabled explicitly without a token`() {
        runner.withPropertyValues("ingsis.app.mode=web", "internal-auth.enabled=false").run { context ->
            assertThat(context).hasNotFailed()
            assertFalse(context.getBean(InternalTokenVerifier::class.java).enabled)
        }
    }

    @Test
    fun `worker mode does not load internal auth and does not need the token`() {
        runner.withPropertyValues("ingsis.app.mode=worker", "internal-auth.enabled=true").run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).doesNotHaveBean(InternalTokenVerifier::class.java)
        }
    }

    @Test
    fun `the verifier compares the exact token and exempts only the health endpoints`() {
        val verifier = InternalTokenVerifier(true, "s3cret-token")

        assertTrue(verifier.isAuthorized("s3cret-token"))
        assertFalse(verifier.isAuthorized("s3cret-tokeN"))
        assertFalse(verifier.isAuthorized("s3cret-token "))
        assertFalse(verifier.isAuthorized(null))
        assertTrue(InternalTokenVerifier(false, "").isAuthorized(null))

        assertTrue(InternalTokenVerifier.isExempt("/actuator/health"))
        assertTrue(InternalTokenVerifier.isExempt("/actuator/health/liveness"))
        assertFalse(InternalTokenVerifier.isExempt("/actuator/healthz"))
        assertFalse(InternalTokenVerifier.isExempt("/actuator/info"))
        assertFalse(InternalTokenVerifier.isExempt("/languages"))
    }

    @Test
    fun `the handshake interceptor answers 401 without the token and lets a valid one through`() {
        val interceptor = InternalTokenHandshakeInterceptor(InternalTokenVerifier(true, "s3cret-token"), JsonMapper.builder().build())
        val handler = TextWebSocketHandler()
        val denied = MockHttpServletResponse()
        val allowedRequest = MockHttpServletRequest().apply { addHeader(InternalTokenVerifier.HEADER, "s3cret-token") }

        val deniedResult =
            interceptor.beforeHandshake(
                ServletServerHttpRequest(MockHttpServletRequest()),
                ServletServerHttpResponse(denied),
                handler,
                mutableMapOf(),
            )
        val allowedResult =
            interceptor.beforeHandshake(
                ServletServerHttpRequest(allowedRequest),
                ServletServerHttpResponse(MockHttpServletResponse()),
                handler,
                mutableMapOf(),
            )

        assertFalse(deniedResult)
        assertEquals(401, denied.status)
        assertTrue(allowedResult)
    }
}
