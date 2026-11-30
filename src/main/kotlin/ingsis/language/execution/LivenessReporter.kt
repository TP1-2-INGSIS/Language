package ingsis.language.execution

import org.slf4j.LoggerFactory
import org.springframework.boot.availability.AvailabilityChangeEvent
import org.springframework.boot.availability.LivenessState
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Component

/**
 * Single owner of the application's [LivenessState]. Several independent problems (stuck engine threads, a dead
 * worker loop) can each mark the process as broken; liveness is `BROKEN` while at least one of them is active, so
 * one component recovering never hides another one's failure. `/actuator/health/liveness` follows this state, and
 * the orchestrator (Swarm healthcheck) restarts the container when it stays DOWN.
 */
@Component
class LivenessReporter(
    private val m_publisher: ApplicationEventPublisher,
) {
    private val log = LoggerFactory.getLogger(LivenessReporter::class.java)
    private val reasons = mutableSetOf<String>()

    /** Marks [reason] as active ([broken] = true) or resolved, publishing a liveness change when the overall state flips. */
    @Synchronized
    fun report(
        reason: String,
        broken: Boolean,
    ) {
        val wasBroken = reasons.isNotEmpty()
        if (broken) reasons.add(reason) else reasons.remove(reason)
        val isBroken = reasons.isNotEmpty()
        if (isBroken == wasBroken) return
        if (isBroken) {
            log.error("Liveness is now BROKEN ({}): the container should be restarted", reasons.joinToString())
        } else {
            log.info("Liveness is CORRECT again")
        }
        AvailabilityChangeEvent.publish(m_publisher, this, if (isBroken) LivenessState.BROKEN else LivenessState.CORRECT)
    }

    @Synchronized
    fun isBroken(): Boolean = reasons.isNotEmpty()
}
