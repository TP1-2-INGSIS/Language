package ingsis.language.websocket

import ingsis.language.config.ConditionalOnWebApi
import ingsis.language.domain.engine.InteractiveExecutor
import ingsis.language.domain.model.Diagnostic
import ingsis.language.domain.model.DomainError
import ingsis.language.domain.model.ExecutionIO
import ingsis.language.domain.model.LanguageResult
import ingsis.language.execution.AbandonedExecution
import ingsis.language.execution.EngineGuard
import ingsis.language.execution.StuckExecutionMonitor
import ingsis.language.logging.LogContext
import ingsis.language.services.LanguageRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.web.socket.CloseStatus
import org.springframework.web.socket.TextMessage
import org.springframework.web.socket.WebSocketSession
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator
import org.springframework.web.socket.handler.TextWebSocketHandler
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Interactive execution over WebSocket (`/languages/{language}/run`).
 *
 * Protocol: the client sends `start`, then optionally `input` / `stop`; the server sends `output`,
 * `input-request`, `finished` and `error`. Each session runs on its own thread; at most `max-sessions` run at a time.
 *
 * Limits: [m_startTimeoutSeconds] to receive `start`, [m_inputTimeoutSeconds] per `readInput`, [m_maxDurationSeconds]
 * for the whole session, and [m_computeTimeout] (`ingsis.execution.timeout`) of engine time: validation and
 * execution count, time blocked waiting for an input does not.
 */
@Suppress("TooGenericExceptionCaught") // session boundary: any failure must reach the client as an error message
@Component
@ConditionalOnWebApi
class ExecutionWebSocketHandler(
    private val m_registry: LanguageRegistry,
    private val m_mapper: ObjectMapper,
    @Value("\${ingsis.execution.input-timeout-seconds:60}") private val m_inputTimeoutSeconds: Long,
    @Value("\${ingsis.execution.max-duration-seconds:300}") private val m_maxDurationSeconds: Long,
    @Value("\${ingsis.execution.max-sessions:8}") private val m_maxSessions: Int,
    @Value("\${ingsis.execution.start-timeout-seconds:10}") private val m_startTimeoutSeconds: Long,
    @Value("\${ingsis.execution.timeout:10s}") private val m_computeTimeout: Duration,
    private val m_monitor: StuckExecutionMonitor,
) : TextWebSocketHandler() {
    private val log = LoggerFactory.getLogger(ExecutionWebSocketHandler::class.java)
    private val sessions = ConcurrentHashMap<String, RunSession>()

    // One permit per session whose code is running (or stuck ignoring an interruption). It is released when the
    // execution thread leaves the session, so a slot freed by one session is immediately available to the next.
    private val slots = Semaphore(m_maxSessions)

    // Not bounded on purpose: [slots] caps the concurrency. A pool bounded to max-sessions over a SynchronousQueue
    // rejected a new session whose slot was already free while the previous thread had not yet gone back to the pool.
    private val pool =
        ThreadPoolExecutor(0, Int.MAX_VALUE, IDLE_SECONDS, TimeUnit.SECONDS, SynchronousQueue()) { task ->
            Thread(task, "ws-execution").apply { isDaemon = true }
        }
    private val watchdog =
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "ws-execution-watchdog").apply { isDaemon = true }
        }

    /** Number of sessions holding an execution slot (their code is running, waiting for an input, or stuck). */
    fun activeExecutions(): Int = m_maxSessions - slots.availablePermits()

    override fun afterConnectionEstablished(session: WebSocketSession) {
        val decorated = ConcurrentWebSocketSessionDecorator(session, SEND_TIME_LIMIT_MS, SEND_BUFFER_LIMIT)
        LogContext.validRequestId(session.handshakeHeaders.getFirst(LogContext.REQUEST_ID_HEADER))?.let {
            session.attributes[LogContext.REQUEST_ID] = it
        }
        val run =
            RunSession(
                decorated,
                session.attributes[LogContext.REQUEST_ID] as? String,
                session.uri
                    ?.path
                    ?.let(::languageOf)
                    .orEmpty(),
            )
        sessions[session.id] = run
        watchdog.schedule(
            { if (!run.started.get()) run.fail("No se recibió start a tiempo", status = CloseStatus.POLICY_VIOLATION) },
            m_startTimeoutSeconds,
            TimeUnit.SECONDS,
        )
    }

    override fun handleTextMessage(
        session: WebSocketSession,
        message: TextMessage,
    ) {
        val run = sessions[session.id] ?: return
        val node =
            try {
                m_mapper.readTree(message.payload)
            } catch (_: Exception) {
                return run.fail("Mensaje inválido: se esperaba JSON", status = CloseStatus.POLICY_VIOLATION)
            }
        when (node.path("type").asString("")) {
            "start" -> start(run, node)
            "input" -> if (run.awaitingInput) run.inputs.offer(node.path("value").asString(""))
            "stop" -> run.finish(null)
            else -> run.fail("Tipo de mensaje no soportado", status = CloseStatus.POLICY_VIOLATION)
        }
    }

    override fun afterConnectionClosed(
        session: WebSocketSession,
        status: CloseStatus,
    ) {
        sessions.remove(session.id)?.finish(null)
    }

    override fun handleTransportError(
        session: WebSocketSession,
        exception: Throwable,
    ) {
        sessions.remove(session.id)?.finish(null)
    }

    private fun start(
        run: RunSession,
        node: JsonNode,
    ) {
        if (!run.started.compareAndSet(false, true)) return run.fail("La sesión ya fue iniciada", status = CloseStatus.POLICY_VIOLATION)
        val content = node.path("content").asString("")
        val version = node.path("version").asString("")
        val env = node.path("env").properties().associate { it.key to it.value.asString("") }
        val executor =
            when (val found = m_registry.getInteractiveExecutor(run.language, version)) {
                is LanguageResult.Success -> found.value
                is LanguageResult.Failure -> return run.fail(found.error.message)
            }
        run.version = version
        run.announceStart()
        launch(run) { execute(run, executor, content, version, env) }
    }

    /** Runs [block] on an execution thread bound to [run] if a slot is free; otherwise the session fails as busy. */
    private fun launch(
        run: RunSession,
        block: () -> Unit,
    ) {
        if (!slots.tryAcquire()) return run.fail("busy", status = CloseStatus.SERVER_ERROR, outcome = OUTCOME_BUSY)
        try {
            pool.execute {
                try {
                    if (run.attach()) LogContext.with(LogContext.REQUEST_ID to run.requestId, block = block)
                } finally {
                    run.detach()
                    slots.release()
                }
            }
        } catch (_: RejectedExecutionException) {
            slots.release()
            run.fail("busy", status = CloseStatus.SERVER_ERROR, outcome = OUTCOME_BUSY)
        }
    }

    /** Runs the session on the current (attached) thread. */
    private fun execute(
        run: RunSession,
        executor: InteractiveExecutor,
        content: String,
        version: String,
        env: Map<String, String>,
    ) {
        val watchdog =
            watchdog.schedule(
                {
                    run.fail(
                        "Tiempo máximo de ejecución excedido ($m_maxDurationSeconds s)",
                        status = CloseStatus.SERVER_ERROR,
                        outcome = OUTCOME_TIMEOUT,
                    )
                },
                m_maxDurationSeconds,
                TimeUnit.SECONDS,
            )
        run.resumeCompute()
        try {
            val syntaxError = executor.firstSourceError(content, version)
            if (syntaxError != null) return run.fail(syntaxError)
            val io =
                ExecutionIO(
                    input = { prompt -> requestInput(run, prompt) },
                    env = env::get,
                    output = { value -> run.send(mapOf("type" to "output", "value" to value)) },
                )
            val error = executor.run(content, version, io)
            if (error != null) run.fail(error) else run.finish(mapOf("type" to "finished"))
        } catch (_: StackOverflowError) {
            run.fail(EngineGuard.TOO_DEEP_MESSAGE)
        } catch (e: Exception) {
            log.warn("Interactive execution failed: {}", e.javaClass.name)
            log.debug("Interactive execution failure detail", e)
            run.fail("Error interno de ejecución", status = CloseStatus.SERVER_ERROR)
        } finally {
            watchdog.cancel(false)
            run.pauseCompute()
        }
    }

    private fun requestInput(
        run: RunSession,
        prompt: String,
    ): String {
        run.inputs.clear()
        run.inputsRequested.incrementAndGet()
        run.awaitingInput = true
        run.pauseCompute()
        val value =
            try {
                run.send(mapOf("type" to "input-request", "prompt" to prompt))
                run.inputs.poll(m_inputTimeoutSeconds, TimeUnit.SECONDS)
            } finally {
                run.awaitingInput = false
            }
        if (value == null) {
            run.fail("Tiempo de espera de input agotado ($m_inputTimeoutSeconds s)", outcome = OUTCOME_TIMEOUT)
            error("Tiempo de espera de input agotado")
        }
        run.resumeCompute()
        return value
    }

    private fun languageOf(path: String): String = path.removeSuffix("/").removeSuffix("/run").substringAfterLast('/')

    /** State of one connected client. Terminal messages are sent exactly once. */
    @Suppress("TooManyFunctions") // one session's lifecycle (timers, sending, logging, finishing)
    private inner class RunSession(
        private val socket: WebSocketSession,
        val requestId: String?,
        val language: String,
    ) : AbandonedExecution {
        val inputs = LinkedBlockingQueue<String>()
        val started = AtomicBoolean(false)
        val inputsRequested = AtomicInteger(0)

        @Volatile var version = ""
        private val startedAtNanos = AtomicLong(0)
        private val done = AtomicBoolean(false)

        // Guards [thread] so that an interruption sent by this session can never reach the pooled thread once it
        // has left the session (it may already be running the next one).
        private val threadLock = Any()

        // Orders the execution thread's messages with the terminal message and the close. Without it, a terminal
        // message sent from another thread while the execution thread is writing gets queued by the decorator for that
        // thread to write, and closing right after drops it. Fair, so a program that keeps printing cannot starve it.
        private val sendLock = ReentrantLock(true)

        @Volatile override var thread: Thread? = null

        @Volatile var awaitingInput = false

        @Volatile private var computeTimer: ScheduledFuture<*>? = null

        // Only touched by the execution thread.
        private var computeLeftNanos = m_computeTimeout.toNanos()
        private var computeResumedAt = 0L

        override fun isRunning(): Boolean = thread != null

        /**
         * Binds the session to the current thread. Returns false if the session already finished (client gone, stop,
         * start timeout) and there is nothing to run. Pairs with [finish]: either this sees the session done, or
         * [finish] sees the thread and interrupts it.
         */
        fun attach(): Boolean {
            synchronized(threadLock) { thread = Thread.currentThread() }
            return !isDone()
        }

        /** Unbinds the thread and clears any interruption this session sent it, before it goes back to the pool. */
        fun detach() {
            synchronized(threadLock) { thread = null }
            Thread.interrupted()
        }

        /** Interrupts the execution thread, unless it is the caller: the session is finishing from its own thread. */
        private fun interruptExecution(): Boolean =
            synchronized(threadLock) {
                val running = thread?.takeIf { it !== Thread.currentThread() } ?: return false
                running.interrupt()
                true
            }

        /** Starts or resumes the engine-time budget; when it runs out the session fails with the execution timeout. */
        fun resumeCompute() {
            computeResumedAt = System.nanoTime()
            computeTimer =
                watchdog.schedule(
                    {
                        fail(
                            DomainError.ExecutionTimeout(m_computeTimeout).message,
                            status = CloseStatus.SERVER_ERROR,
                            outcome = OUTCOME_TIMEOUT,
                        )
                    },
                    computeLeftNanos,
                    TimeUnit.NANOSECONDS,
                )
        }

        /** Stops counting engine time (waiting for an input, or the execution ended). */
        fun pauseCompute() {
            val timer = computeTimer ?: return
            timer.cancel(false)
            computeTimer = null
            computeLeftNanos -= System.nanoTime() - computeResumedAt
        }

        fun send(payload: Map<String, Any?>) = sendLock.withLock { write(payload) }

        private fun write(payload: Map<String, Any?>) {
            if (socket.isOpen) socket.sendMessage(TextMessage(m_mapper.writeValueAsString(payload)))
        }

        fun isDone(): Boolean = done.get()

        /** Logs `run.session.started` (once the client sent `start` and the language/version resolved). */
        fun announceStart() {
            startedAtNanos.set(System.nanoTime())
            inContext { log.info("run.session.started language={} version={}", language, version) }
        }

        private fun announceFinish(outcome: String) {
            val startedAt = startedAtNanos.get()
            if (startedAt == 0L) return
            val durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            inContext {
                log.info(
                    "run.session.finished language={} version={} outcome={} durationMs={} inputsRequested={}",
                    language,
                    version,
                    outcome,
                    durationMs,
                    inputsRequested.get(),
                )
            }
        }

        private fun <T> inContext(block: () -> T): T = LogContext.with(LogContext.REQUEST_ID to requestId, block = block)

        fun fail(diagnostic: Diagnostic) = fail(diagnostic.message, diagnostic.line, diagnostic.column)

        fun fail(
            message: String,
            line: Int? = null,
            column: Int? = null,
            status: CloseStatus = CloseStatus.NORMAL,
            outcome: String = OUTCOME_ERROR,
        ) = finish(
            buildMap {
                put("type", "error")
                put("message", message)
                line?.let { put("line", it) }
                column?.let { put("column", it) }
            },
            status,
            outcome,
        )

        /**
         * Sends the terminal [message] (if any) after any message being written, closes the socket and, when called
         * from another thread (stop, disconnect, a second start, timeouts), interrupts the execution thread. Idempotent.
         *
         * The execution thread is never interrupted when it finishes the session itself: it is still sending the
         * terminal message and the close frame, and Tomcat aborts a blocking send on an interrupted thread (the client
         * would get no message, or the connection dropped with 1006 instead of the close code).
         */
        fun finish(
            message: Map<String, Any?>?,
            status: CloseStatus = CloseStatus.NORMAL,
            outcome: String? = null,
        ) {
            if (!done.compareAndSet(false, true)) return
            announceFinish(outcome ?: if (message == null) OUTCOME_STOPPED else OUTCOME_FINISHED)
            val locked = awaitSendTurn()
            try {
                message?.let(::write)
                if (socket.isOpen) socket.close(status)
            } catch (e: Exception) {
                log.debug("Could not close session cleanly", e)
            } finally {
                if (locked) sendLock.unlock()
            }
            sessions.values.remove(this)
            if (!interruptExecution()) return
            // A thread that ignores the interruption keeps its slot: let the monitor track it.
            m_monitor.abandoned(this)
        }

        /**
         * Waits for the execution thread to finish the message it is writing (at most [TERMINAL_SEND_WAIT_MS], so a
         * client that stopped reading cannot hold a request thread or the watchdog). False if it did not.
         */
        private fun awaitSendTurn(): Boolean =
            try {
                sendLock.tryLock(TERMINAL_SEND_WAIT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
    }

    private companion object {
        const val OUTCOME_FINISHED = "finished"
        const val OUTCOME_ERROR = "error"
        const val OUTCOME_STOPPED = "stopped"
        const val OUTCOME_TIMEOUT = "timeout"
        const val OUTCOME_BUSY = "busy"
        const val IDLE_SECONDS = 30L
        const val SEND_TIME_LIMIT_MS = 10_000
        const val SEND_BUFFER_LIMIT = 512 * 1024
        const val TERMINAL_SEND_WAIT_MS = 1_000L
    }
}
