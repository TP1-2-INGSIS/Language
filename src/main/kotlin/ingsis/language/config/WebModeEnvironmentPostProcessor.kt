package ingsis.language.config

import org.springframework.boot.EnvironmentPostProcessor
import org.springframework.boot.SpringApplication
import org.springframework.core.Ordered
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment

/**
 * Web mode (`APP_MODE=web`) never touches Redis (only the worker does), so Redis is neither a health contributor
 * nor part of readiness there: a Redis outage must not take the HTTP/WebSocket API out of service.
 *
 * The defaults sit right after the OS environment: they override `application.properties`, but an operator can
 * still override them with environment variables (e.g. `MANAGEMENT_HEALTH_REDIS_ENABLED`).
 */
class WebModeEnvironmentPostProcessor :
    EnvironmentPostProcessor,
    Ordered {
    override fun postProcessEnvironment(
        environment: ConfigurableEnvironment,
        application: SpringApplication,
    ) {
        val appMode = environment.getProperty("ingsis.app.mode")
        if (!appMode.equals("web", ignoreCase = true)) return
        val defaults =
            MapPropertySource(
                PROPERTY_SOURCE_NAME,
                mapOf(
                    "management.health.redis.enabled" to false,
                    "management.endpoint.health.group.readiness.include" to "readinessState",
                ),
            )
        val sources = environment.propertySources
        if (sources.contains(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)) {
            sources.addAfter(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, defaults)
        } else {
            sources.addFirst(defaults)
        }
    }

    override fun getOrder(): Int = Ordered.LOWEST_PRECEDENCE

    companion object {
        const val PROPERTY_SOURCE_NAME = "webModeDefaults"
    }
}
