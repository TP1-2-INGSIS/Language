package ingsis.language.websocket

import ingsis.language.config.ConditionalOnWebApi
import ingsis.language.security.InternalTokenHandshakeInterceptor
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.socket.config.annotation.EnableWebSocket
import org.springframework.web.socket.config.annotation.WebSocketConfigurer
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean

/** Interactive execution endpoint. Active whenever the web API is (APP_MODE web or all). */
@Configuration
@EnableWebSocket
@ConditionalOnWebApi
class ExecutionSocketConfig(
    private val m_handler: ExecutionWebSocketHandler,
    private val m_tokenInterceptor: InternalTokenHandshakeInterceptor,
) : WebSocketConfigurer {
    override fun registerWebSocketHandlers(registry: WebSocketHandlerRegistry) {
        registry
            .addHandler(m_handler, "/languages/{language}/run")
            .addInterceptors(m_tokenInterceptor)
            .setAllowedOriginPatterns("*")
    }

    @Bean
    fun webSocketContainer(): ServletServerContainerFactoryBean =
        ServletServerContainerFactoryBean().apply { setMaxTextMessageBufferSize(MAX_MESSAGE_BYTES) }

    private companion object {
        const val MAX_MESSAGE_BYTES = 1024 * 1024
    }
}
