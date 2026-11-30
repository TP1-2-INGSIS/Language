package ingsis.language.security

import ingsis.language.resources.dtos.ErrorResponse
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.server.ServerHttpRequest
import org.springframework.http.server.ServerHttpResponse
import org.springframework.web.socket.WebSocketHandler
import org.springframework.web.socket.server.HandshakeInterceptor
import tools.jackson.databind.ObjectMapper

/**
 * Checks `X-Internal-Token` on the WebSocket handshake. [InternalTokenFilter] already guards the upgrade request;
 * this keeps the endpoint protected even if the filter chain changes.
 */
class InternalTokenHandshakeInterceptor(
    private val m_verifier: InternalTokenVerifier,
    private val m_mapper: ObjectMapper,
) : HandshakeInterceptor {
    override fun beforeHandshake(
        request: ServerHttpRequest,
        response: ServerHttpResponse,
        wsHandler: WebSocketHandler,
        attributes: MutableMap<String, Any>,
    ): Boolean {
        if (m_verifier.isAuthorized(request.headers.getFirst(InternalTokenVerifier.HEADER))) return true
        response.setStatusCode(HttpStatus.UNAUTHORIZED)
        response.headers.contentType = MediaType.APPLICATION_JSON
        response.body.write(
            m_mapper.writeValueAsBytes(
                ErrorResponse(error = InternalTokenVerifier.UNAUTHORIZED_CODE, message = InternalTokenVerifier.UNAUTHORIZED_MESSAGE),
            ),
        )
        return false
    }

    override fun afterHandshake(
        request: ServerHttpRequest,
        response: ServerHttpResponse,
        wsHandler: WebSocketHandler,
        exception: Exception?,
    ) = Unit
}
