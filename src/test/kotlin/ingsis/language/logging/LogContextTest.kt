package ingsis.language.logging

import ingsis.language.security.RequestIdFilter
import jakarta.servlet.FilterChain
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

class LogContextTest {
    @Test
    fun `request id validation accepts 8 to 64 safe chars only`() {
        assertEquals("abc-123_x.y", LogContext.validRequestId("abc-123_x.y"))
        assertNull(LogContext.validRequestId("short"))
        assertNull(LogContext.validRequestId("a".repeat(65)))
        assertNull(LogContext.validRequestId("has space 12345"))
        assertNull(LogContext.validRequestId("line\nbreak123"))
        assertNull(LogContext.validRequestId(null))
    }

    @Test
    fun `with sets blank-free entries and restores the MDC even on failure`() {
        MDC.clear()
        runCatching {
            LogContext.with(LogContext.TASK_ID to "t1", LogContext.REQUEST_ID to null) {
                assertEquals("t1", MDC.get(LogContext.TASK_ID))
                assertNull(MDC.get(LogContext.REQUEST_ID))
                error("boom")
            }
        }
        assertNull(MDC.get(LogContext.TASK_ID))
    }

    @Test
    fun `filter exposes a valid X-Request-ID during the request and clears it after`() {
        MDC.clear()
        var seen: String? = "unset"
        val filter = RequestIdFilter()
        val request = MockHttpServletRequest().apply { addHeader("X-Request-ID", "req-12345678") }
        filter.doFilter(request, MockHttpServletResponse(), capturing { seen = MDC.get(LogContext.REQUEST_ID) })
        assertEquals("req-12345678", seen)
        assertNull(MDC.get(LogContext.REQUEST_ID))

        val bad = MockHttpServletRequest().apply { addHeader("X-Request-ID", "bad id") }
        filter.doFilter(bad, MockHttpServletResponse(), capturing { seen = MDC.get(LogContext.REQUEST_ID) })
        assertNull(seen)
    }

    private fun capturing(block: () -> Unit) = FilterChain { _, _ -> block() }
}
