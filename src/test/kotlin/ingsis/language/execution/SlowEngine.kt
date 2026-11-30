package ingsis.language.execution

import ingsis.language.domain.engine.CodeExecutor
import ingsis.language.domain.engine.InteractiveExecutor
import ingsis.language.domain.engine.LanguageEngine
import ingsis.language.domain.model.Diagnostic
import ingsis.language.domain.model.ExecutionIO
import ingsis.language.domain.model.ExecutionReport
import ingsis.language.domain.model.LanguageResult

/**
 * Fake engine whose "code" is a script of the behavior to simulate:
 * - `sleep:<ms>`: blocks interruptibly.
 * - `spin:<ms>`: busy-waits ignoring interruptions (a thread the JVM cannot stop).
 * - `input`: (interactive) reads an input and prints it.
 * - anything else: prints the code.
 */
class SlowEngine :
    LanguageEngine,
    CodeExecutor,
    InteractiveExecutor {
    override val name: String = NAME
    override val versions: List<String> = listOf(VERSION)
    override val engineVersion: String = "test"

    override fun execute(
        code: String,
        version: String,
        inputs: List<String>,
    ): LanguageResult<ExecutionReport> {
        behave(code)
        return LanguageResult.Success(ExecutionReport(outputs = listOf(code)))
    }

    override fun firstSourceError(
        code: String,
        version: String,
    ): Diagnostic? = null

    override fun run(
        code: String,
        version: String,
        io: ExecutionIO,
    ): Diagnostic? {
        if (code == "input") {
            io.output(io.input("value"))
        } else {
            behave(code)
            io.output(code)
        }
        return null
    }

    companion object {
        const val NAME = "slow"
        const val VERSION = "1"

        fun behave(code: String) {
            val millis = code.substringAfter(':', "0").toLongOrNull() ?: 0L
            when {
                code.startsWith("sleep:") -> Thread.sleep(millis)
                code.startsWith("spin:") -> spinIgnoringInterrupts(millis)
            }
        }

        /** Burns CPU for [millis] without ever looking at the interrupt flag. */
        fun spinIgnoringInterrupts(millis: Long) {
            val end = System.nanoTime() + millis * NANOS_PER_MILLI
            while (System.nanoTime() < end) Thread.onSpinWait()
        }

        private const val NANOS_PER_MILLI = 1_000_000L
    }
}
