package ingsis.language.domain.model

import java.math.BigDecimal
import java.time.Duration

sealed interface DomainError {
    val code: String
    val message: String

    data class LanguageNotFound(
        val language: String,
    ) : DomainError {
        override val code: String = "LANGUAGE_NOT_FOUND"
        override val message: String = "Lenguaje no soportado: $language"
    }

    data class UnsupportedVersion(
        val language: String,
        val version: String,
    ) : DomainError {
        override val code: String = "UNSUPPORTED_VERSION"
        override val message: String = "Versión no soportada: $version para $language"
    }

    data class CapabilityNotSupported(
        val language: String,
        val capability: String,
    ) : DomainError {
        override val code: String = "CAPABILITY_NOT_SUPPORTED"
        override val message: String = "El lenguaje $language no soporta $capability"
    }

    data class InvalidSource(
        override val message: String,
        val diagnostics: List<Diagnostic> = emptyList(),
    ) : DomainError {
        override val code: String = "INVALID_SOURCE"
    }

    data class InvalidRules(
        override val message: String,
    ) : DomainError {
        override val code: String = "INVALID_RULES"
    }

    /** The engine did not finish within the configured wall-clock limit (`ingsis.execution.timeout`). */
    data class ExecutionTimeout(
        val timeout: Duration,
    ) : DomainError {
        override val code: String = "EXECUTION_TIMEOUT"
        override val message: String = "Tiempo de ejecución agotado (${secondsLabel(timeout)} s)"
    }
}

private const val MILLIS_DIGITS = 3

/** Whole seconds when exact ("10"), otherwise seconds with the needed decimals ("0.5"). */
private fun secondsLabel(duration: Duration): String =
    BigDecimal
        .valueOf(duration.toMillis())
        .movePointLeft(MILLIS_DIGITS)
        .stripTrailingZeros()
        .toPlainString()
