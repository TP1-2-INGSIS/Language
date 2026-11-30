package ingsis.language.execution

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.availability.AvailabilityChangeEvent
import org.springframework.boot.availability.LivenessState
import org.springframework.context.ApplicationEventPublisher

class LivenessReporterTest {
    private val events = mutableListOf<Any>()
    private val reporter = LivenessReporter(ApplicationEventPublisher { events.add(it) })

    private fun states() = events.filterIsInstance<AvailabilityChangeEvent<*>>().map { it.state }

    @Test
    fun `liveness stays broken while any reason is active and publishes only on changes`() {
        reporter.report("a", broken = true)
        reporter.report("b", broken = true)
        reporter.report("a", broken = false)
        assertTrue(reporter.isBroken())
        assertEquals(listOf(LivenessState.BROKEN), states())

        reporter.report("b", broken = false)
        reporter.report("b", broken = false)

        assertFalse(reporter.isBroken())
        assertEquals(listOf(LivenessState.BROKEN, LivenessState.CORRECT), states())
    }
}
