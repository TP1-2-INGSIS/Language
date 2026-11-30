package ingsis.language.config

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression

/**
 * Active only when the app serves its API (`APP_MODE` web or all). In worker mode the embedded server still runs,
 * but it only exposes the actuator health endpoints (for the Swarm healthcheck); the app endpoints do not exist.
 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@ConditionalOnExpression("!'\${ingsis.app.mode:all}'.equalsIgnoreCase('worker')")
annotation class ConditionalOnWebApi
