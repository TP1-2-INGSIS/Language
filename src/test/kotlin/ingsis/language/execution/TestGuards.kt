package ingsis.language.execution

import org.springframework.context.ApplicationEventPublisher
import java.time.Duration

/** An [EngineGuard] for unit tests that do not care about liveness. */
fun testGuard(timeout: Duration = Duration.ofSeconds(10)): EngineGuard =
    EngineGuard(timeout, 2, 8, StuckExecutionMonitor(LivenessReporter(ApplicationEventPublisher { }), 2, Duration.ofSeconds(5)))
