package ingsis.language.security

import ingsis.language.resources.dtos.ErrorResponse
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.filter.OncePerRequestFilter
import tools.jackson.databind.ObjectMapper

/**
 * Rejects with 401 every HTTP request (WebSocket handshakes included) without a valid `X-Internal-Token`,
 * except the health endpoints.
 */
class InternalTokenFilter(
    private val m_verifier: InternalTokenVerifier,
    private val m_mapper: ObjectMapper,
) : OncePerRequestFilter() {
    // servletPath + pathInfo is decoded and normalized by the container, so `/actuator/health/../languages` is not exempt.
    override fun shouldNotFilter(request: HttpServletRequest): Boolean =
        !m_verifier.enabled || InternalTokenVerifier.isExempt(request.servletPath + request.pathInfo.orEmpty())

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        if (m_verifier.isAuthorized(request.getHeader(InternalTokenVerifier.HEADER))) {
            filterChain.doFilter(request, response)
            return
        }
        response.status = HttpStatus.UNAUTHORIZED.value()
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.characterEncoding = Charsets.UTF_8.name()
        m_mapper.writeValue(
            response.outputStream,
            ErrorResponse(error = InternalTokenVerifier.UNAUTHORIZED_CODE, message = InternalTokenVerifier.UNAUTHORIZED_MESSAGE),
        )
    }
}
