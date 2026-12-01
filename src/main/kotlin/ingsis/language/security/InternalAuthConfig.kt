package ingsis.language.security

import ingsis.language.config.ConditionalOnWebApi
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import tools.jackson.databind.ObjectMapper

/**
 * Internal service authentication, only where the API is served (web / all). Worker mode exposes nothing but
 * the health endpoints, so it neither needs nor requires `INTERNAL_API_TOKEN`.
 */
@Configuration
@ConditionalOnWebApi
class InternalAuthConfig {
    @Bean
    fun internalTokenVerifier(
        @Value("\${internal-auth.enabled:true}") enabled: String,
        @Value("\${internal-auth.token:}") token: String,
    ): InternalTokenVerifier = InternalTokenVerifier(InternalTokenVerifier.parseEnabled(enabled), token)

    @Bean
    fun internalTokenFilter(
        verifier: InternalTokenVerifier,
        mapper: ObjectMapper,
    ): FilterRegistrationBean<InternalTokenFilter> =
        FilterRegistrationBean(InternalTokenFilter(verifier, mapper)).apply {
            order = Ordered.HIGHEST_PRECEDENCE + FILTER_ORDER_OFFSET
            addUrlPatterns("/*")
        }

    /** Runs before the token filter so that even a rejected request is logged with its `requestId`. */
    @Bean
    fun requestIdFilter(): FilterRegistrationBean<RequestIdFilter> =
        FilterRegistrationBean(RequestIdFilter()).apply {
            order = Ordered.HIGHEST_PRECEDENCE + FILTER_ORDER_OFFSET - 1
            addUrlPatterns("/*")
        }

    @Bean
    fun internalTokenHandshakeInterceptor(
        verifier: InternalTokenVerifier,
        mapper: ObjectMapper,
    ): InternalTokenHandshakeInterceptor = InternalTokenHandshakeInterceptor(verifier, mapper)

    private companion object {
        const val FILTER_ORDER_OFFSET = 10
    }
}
