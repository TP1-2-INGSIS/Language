package ingsis.language.execution

import ingsis.language.domain.model.Diagnostic
import ingsis.language.domain.model.DomainError
import ingsis.language.domain.model.LanguageResult
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** Every engine thread is busy and the waiting queue is full. Transient: HTTP answers 503, the worker retries. */
class EngineBusyException(
    cause: Throwable,
) : RuntimeException("Servicio ocupado: demasiadas ejecuciones en curso", cause)

/** The engine failed with an [Error] other than a stack overflow (e.g. out of memory), wrapped so callers can handle it. */
class EngineFailureException(
    cause: Throwable,
) : RuntimeException("El motor falló: ${cause.javaClass.simpleName}", cause)

/**
 * Wall-clock limit for every engine call that parses or runs user code (validate, lint, format, execute, test),
 * shared by the HTTP API and the Redis worker.
 *
 * Calls run on a bounded dedicated pool and the caller waits at most [m_timeout] (queue time included, so the caller
 * always gets an answer before its own read timeout). On timeout the call is cancelled and its thread interrupted,
 * the result is [DomainError.ExecutionTimeout], and the thread is handed to [StuckExecutionMonitor] in case it
 * ignores the interruption. Errors thrown by the engine stay on the engine thread: a [StackOverflowError] (deeply
 * nested code) becomes an [DomainError.InvalidSource]; any other [Error] is rethrown as [EngineFailureException].
 */
@Component
class EngineGuard(
    @Value("\${ingsis.execution.timeout:10s}") private val m_timeout: Duration,
    @Value("\${ingsis.execution.pool-size:8}") poolSize: Int,
    @Value("\${ingsis.execution.queue-capacity:64}") queueCapacity: Int,
    private val m_monitor: StuckExecutionMonitor,
) : DisposableBean {
    private val log = LoggerFactory.getLogger(EngineGuard::class.java)
    private val threadIds = AtomicInteger()
    private val pool =
        ThreadPoolExecutor(
            poolSize,
            poolSize,
            IDLE_SECONDS,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(queueCapacity),
        ) { task -> Thread(task, "engine-${threadIds.incrementAndGet()}").apply { isDaemon = true } }
            .apply { allowCoreThreadTimeOut(true) }

    /** Runs [block] under the time limit. */
    fun <T> call(block: () -> LanguageResult<T>): LanguageResult<T> {
        val call = GuardedCall(block)
        val future =
            try {
                pool.submit(call)
            } catch (e: RejectedExecutionException) {
                log.warn("Engine pool saturated ({} running, {} queued)", pool.activeCount, pool.queue.size)
                throw EngineBusyException(e)
            }
        return try {
            future.get(m_timeout.toNanos(), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            log.warn("Engine call exceeded {} and was cancelled (thread {})", m_timeout, call.thread?.name ?: "not started")
            m_monitor.abandoned(call)
            LanguageResult.Failure(DomainError.ExecutionTimeout(m_timeout))
        } catch (e: ExecutionException) {
            failureOf(e.cause ?: e)
        } catch (e: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw IllegalStateException("Interrupted while waiting for the engine", e)
        }
    }

    private fun <T> failureOf(cause: Throwable): LanguageResult<T> =
        when (cause) {
            is StackOverflowError -> {
                log.warn("Engine stack overflow: the source is nested too deeply for the engine")
                LanguageResult.Failure(DomainError.InvalidSource(TOO_DEEP_MESSAGE, listOf(Diagnostic("parser", TOO_DEEP_MESSAGE, 1, 1))))
            }
            is RuntimeException -> throw cause
            else -> throw EngineFailureException(cause)
        }

    override fun destroy() {
        pool.shutdownNow()
    }

    private class GuardedCall<T>(
        private val block: () -> LanguageResult<T>,
    ) : Callable<LanguageResult<T>>,
        AbandonedExecution {
        @Volatile override var thread: Thread? = null

        @Volatile private var started = false

        @Volatile private var finished = false

        override fun call(): LanguageResult<T> {
            thread = Thread.currentThread()
            started = true
            try {
                return block()
            } finally {
                finished = true
            }
        }

        override fun isRunning(): Boolean = started && !finished
    }

    companion object {
        /** Message for a [StackOverflowError] in the engine (CNC recurses over the AST). */
        const val TOO_DEEP_MESSAGE = "El código excede la profundidad que soporta el motor (expresión o anidamiento demasiado largo)"
        private const val IDLE_SECONDS = 60L
    }
}
