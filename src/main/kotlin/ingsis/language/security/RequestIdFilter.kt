package ingsis.language.security

import ingsis.language.logging.LogContext
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.filter.OncePerRequestFilter

/** Puts a valid `X-Request-ID` in the MDC (`requestId`) for the duration of the request. */
class RequestIdFilter : OncePerRequestFilter() {
    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val id = LogContext.validRequestId(request.getHeader(LogContext.REQUEST_ID_HEADER))
        LogContext.with(LogContext.REQUEST_ID to id) { filterChain.doFilter(request, response) }
    }
}
