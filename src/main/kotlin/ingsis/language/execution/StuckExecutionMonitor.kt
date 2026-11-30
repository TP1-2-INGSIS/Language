package ingsis.language.execution

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** An execution that was cancelled (timeout, stop) and may still be running on its thread. */
interface AbandonedExecution {
    /** Thread that ran it, if it ever started. */
    val thread: Thread?

    /** True while the code is still running (it ignored the interruption). */
    fun isRunning(): Boolean
}

/**
 * Tracks executions whose thread ignored the interruption after a timeout or a stop.
 *
 * JVM threads cannot be killed (`Thread.stop` is gone), so a thread stuck in a CPU loop that never checks
 * `Thread.interrupted()` keeps its pool slot and a CPU core. An execution still running [m_grace] after being
 * abandoned counts as stuck until it ends; while at least [threshold] are stuck, liveness is BROKEN so the
 * orchestrator restarts the container.
 */
@Component
class StuckExecutionMonitor(
    private val m_liveness: LivenessReporter,
    @Value("\${ingsis.execution.stuck-threshold:2}") stuckThreshold: Int,
    @Value("\${ingsis.execution.stuck-grace:5s}") private val m_grace: Duration,
) : DisposableBean {
    private val log = LoggerFactory.getLogger(StuckExecutionMonitor::class.java)
    private val threshold = stuckThreshold.coerceAtLeast(1)
    private val stuck = AtomicInteger()
    private val scheduler =
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "stuck-execution-monitor").apply { isDaemon = true }
        }

    /** Executions currently stuck. */
    fun stuckCount(): Int = stuck.get()

    /** Starts watching [execution], which was just cancelled and interrupted. */
    fun abandoned(execution: AbandonedExecution) {
        schedule { check(execution, counted = false) }
    }

    private fun check(
        execution: AbandonedExecution,
        counted: Boolean,
    ) {
        val running = execution.isRunning()
        when {
            running && !counted -> {
                val count = stuck.incrementAndGet()
                val thread = execution.thread
                log.warn(
                    "Execution thread '{}' ignored the interruption and is still running {} after being abandoned " +
                        "({} stuck, threshold {}). Top frames: {}",
                    thread?.name,
                    m_grace,
                    count,
                    threshold,
                    thread?.stackTrace?.take(TOP_FRAMES)?.joinToString(" <- "),
                )
                updateLiveness()
                schedule { check(execution, counted = true) }
            }
            running -> schedule { check(execution, counted = true) }
            counted -> {
                val count = stuck.decrementAndGet()
                log.info("Stuck execution thread '{}' finished ({} still stuck)", execution.thread?.name, count)
                updateLiveness()
            }
        }
    }

    private fun schedule(action: () -> Unit) {
        if (!scheduler.isShutdown) scheduler.schedule(action, m_grace.toNanos(), TimeUnit.NANOSECONDS)
    }

    private fun updateLiveness() = m_liveness.report(REASON, stuck.get() >= threshold)

    override fun destroy() {
        scheduler.shutdownNow()
    }

    private companion object {
        const val REASON = "stuck-execution-threads"
        const val TOP_FRAMES = 8
    }
}
