package ingsis.language.execution

import ingsis.language.domain.model.DomainError
import ingsis.language.domain.model.LanguageResult
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.availability.AvailabilityChangeEvent
import org.springframework.boot.availability.LivenessState
import org.springframework.context.ApplicationEventPublisher
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class EngineGuardTest {
    private val events = CopyOnWriteArrayList<Any>()
    private val liveness = LivenessReporter(ApplicationEventPublisher { events.add(it) })
    private val monitor = StuckExecutionMonitor(liveness, 1, Duration.ofMillis(100))
    private val guards = mutableListOf<EngineGuard>()

    private fun guard(
        timeout: Duration = Duration.ofMillis(300),
        poolSize: Int = 2,
        queueCapacity: Int = 2,
    ) = EngineGuard(timeout, poolSize, queueCapacity, monitor).also { guards += it }

    @AfterEach
    fun tearDown() {
        guards.forEach { it.destroy() }
        monitor.destroy()
    }

    private fun livenessStates() = events.filterIsInstance<AvailabilityChangeEvent<*>>().map { it.state }

    private fun eventually(
        timeoutMs: Long = 5_000,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition not met in $timeoutMs ms" }
            Thread.sleep(POLL_MS)
        }
    }

    @Test
    fun `a call that finishes in time returns its result`() {
        val result = guard().call { LanguageResult.Success(42) }

        assertEquals(LanguageResult.Success(42), result)
    }

    @Test
    fun `a call over the limit is cancelled and returns EXECUTION_TIMEOUT with the configured seconds`() {
        val interrupted = CountDownLatch(1)
        val started = System.nanoTime()

        val result =
            guard(timeout = Duration.ofMillis(300)).call<Unit> {
                try {
                    Thread.sleep(10_000)
                } catch (e: InterruptedException) {
                    interrupted.countDown()
                    throw e
                }
                LanguageResult.Success(Unit)
            }

        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        val error = (result as LanguageResult.Failure).error
        assertInstanceOf(DomainError.ExecutionTimeout::class.java, error)
        assertEquals("EXECUTION_TIMEOUT", error.code)
        assertEquals("Tiempo de ejecución agotado (0.3 s)", error.message)
        assertTrue(elapsedMs < 2_000, "the caller must not wait for the engine ($elapsedMs ms)")
        assertTrue(interrupted.await(2, TimeUnit.SECONDS), "the engine thread must be interrupted")
    }

    @Test
    fun `the default ten second timeout message matches the contract`() {
        assertEquals("Tiempo de ejecución agotado (10 s)", DomainError.ExecutionTimeout(Duration.ofSeconds(10)).message)
    }

    @Test
    fun `a thread that ignores the interruption is tracked as stuck, breaks liveness, and recovers when it ends`() {
        val release = AtomicBoolean(false)
        val guard = guard(timeout = Duration.ofMillis(200))

        val result =
            guard.call {
                while (!release.get()) Thread.onSpinWait() // ignores interruption
                LanguageResult.Success(Unit)
            }

        assertInstanceOf(DomainError.ExecutionTimeout::class.java, (result as LanguageResult.Failure).error)
        eventually { monitor.stuckCount() == 1 }
        eventually { livenessStates() == listOf(LivenessState.BROKEN) }
        assertTrue(liveness.isBroken())

        // The pool still serves other calls while one thread is stuck.
        assertEquals(LanguageResult.Success("ok"), guard.call { LanguageResult.Success("ok") })

        release.set(true)
        eventually { monitor.stuckCount() == 0 }
        eventually { livenessStates() == listOf(LivenessState.BROKEN, LivenessState.CORRECT) }
        assertFalse(liveness.isBroken())
    }

    @Test
    fun `a thread that honors the interruption is never counted as stuck`() {
        guard(timeout = Duration.ofMillis(100)).call<Unit> {
            Thread.sleep(10_000)
            LanguageResult.Success(Unit)
        }

        Thread.sleep(400) // > grace (100 ms)
        assertEquals(0, monitor.stuckCount())
        assertTrue(livenessStates().isEmpty())
    }

    @Test
    fun `a stack overflow in the engine becomes an invalid source instead of escaping`() {
        val result = guard().call<Unit> { throw StackOverflowError() }

        val error = (result as LanguageResult.Failure).error as DomainError.InvalidSource
        assertEquals(EngineGuard.TOO_DEEP_MESSAGE, error.message)
        assertEquals("parser", error.diagnostics.single().rule)
    }

    @Test
    fun `runtime exceptions propagate unchanged and other errors are wrapped`() {
        val boom = IllegalStateException("boom")
        assertSame(boom, assertThrows(IllegalStateException::class.java) { guard().call<Unit> { throw boom } })

        val wrapped = assertThrows(EngineFailureException::class.java) { guard().call<Unit> { throw OutOfMemoryError("test") } }
        assertInstanceOf(OutOfMemoryError::class.java, wrapped.cause)
    }

    @Test
    fun `a saturated pool rejects new calls as busy`() {
        val guard = guard(timeout = Duration.ofSeconds(5), poolSize = 1, queueCapacity = 1)
        val gate = CountDownLatch(1)
        val running = CountDownLatch(1)
        val callers = Executors.newFixedThreadPool(2)
        try {
            // One call runs, one waits in the queue; the next one is rejected.
            callers.submit {
                guard.call {
                    running.countDown()
                    gate.await()
                    LanguageResult.Success(Unit)
                }
            }
            assertTrue(running.await(2, TimeUnit.SECONDS))
            callers.submit { guard.call { LanguageResult.Success(Unit) } }
            Thread.sleep(300) // let the second call reach the queue

            assertThrows(EngineBusyException::class.java) { guard.call { LanguageResult.Success(Unit) } }
        } finally {
            gate.countDown()
            callers.shutdown()
        }
    }

    @Test
    fun `an interrupted caller stops waiting and keeps its interrupt flag`() {
        val guard = guard(timeout = Duration.ofSeconds(5))
        val caller = Thread.currentThread()
        val interrupter = Executors.newSingleThreadScheduledExecutor()
        try {
            interrupter.schedule({ caller.interrupt() }, 100, TimeUnit.MILLISECONDS)
            assertThrows(IllegalStateException::class.java) {
                guard.call<Unit> {
                    Thread.sleep(5_000)
                    LanguageResult.Success(Unit)
                }
            }
            assertTrue(Thread.interrupted())
        } finally {
            interrupter.shutdownNow()
        }
    }

    private companion object {
        const val POLL_MS = 20L
    }
}
