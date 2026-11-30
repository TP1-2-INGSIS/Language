package ingsis.language.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.springframework.boot.SpringApplication
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment

class WebModeEnvironmentPostProcessorTest {
    private fun environment(
        mode: String,
        env: Map<String, Any> = emptyMap(),
    ) = StandardEnvironment().apply {
        propertySources.replace(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            MapPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, env),
        )
        propertySources.addLast(
            MapPropertySource(
                "application",
                mapOf(
                    "ingsis.app.mode" to mode,
                    "management.endpoint.health.group.readiness.include" to "readinessState,redis",
                ),
            ),
        )
        WebModeEnvironmentPostProcessor().postProcessEnvironment(this, SpringApplication())
    }

    @Test
    fun `web mode drops redis from health and readiness`() {
        val env = environment("web")

        assertEquals("false", env.getProperty("management.health.redis.enabled"))
        assertEquals("readinessState", env.getProperty("management.endpoint.health.group.readiness.include"))
    }

    @Test
    fun `environment variables still override the web defaults`() {
        val env = environment("WEB", mapOf("management.health.redis.enabled" to "true"))

        assertEquals("true", env.getProperty("management.health.redis.enabled"))
    }

    @Test
    fun `worker mode keeps redis in readiness`() {
        val env = environment("worker")

        assertNull(env.propertySources.get(WebModeEnvironmentPostProcessor.PROPERTY_SOURCE_NAME))
        assertEquals("readinessState,redis", env.getProperty("management.endpoint.health.group.readiness.include"))
    }
}
