package ingsis.language.security

import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Shared-secret check for internal calls (only snippet-service calls this service). The expected token comes from
 * `INTERNAL_API_TOKEN`; the value is never logged.
 *
 * @throws IllegalStateException at startup when enabled with a blank token (fail fast).
 */
class InternalTokenVerifier(
    val enabled: Boolean,
    token: String,
) {
    private val expected: ByteArray = token.toByteArray(StandardCharsets.UTF_8)

    init {
        check(!enabled || token.isNotBlank()) {
            "INTERNAL_API_TOKEN is blank: set it, or disable internal authentication with INTERNAL_AUTH_ENABLED=false"
        }
        if (!enabled) {
            LoggerFactory
                .getLogger(InternalTokenVerifier::class.java)
                .warn("Internal authentication is DISABLED (INTERNAL_AUTH_ENABLED=false): requests are accepted without $HEADER")
        }
    }

    /** True when auth is disabled or [provided] equals the token (constant-time comparison). */
    fun isAuthorized(provided: String?): Boolean =
        !enabled || (provided != null && MessageDigest.isEqual(expected, provided.toByteArray(StandardCharsets.UTF_8)))

    companion object {
        const val HEADER = "X-Internal-Token"
        const val UNAUTHORIZED_CODE = "UNAUTHORIZED"
        const val UNAUTHORIZED_MESSAGE = "Falta el token interno o no es válido"

        /**
         * Strict parsing of `internal-auth.enabled`: only `true` / `false` (any case). Spring's lenient boolean
         * conversion would also take `0`, `no` or `off` and silently turn the protection off, so anything else fails
         * the startup instead.
         */
        fun parseEnabled(value: String): Boolean =
            when (value.trim().lowercase()) {
                "true" -> true
                "false" -> false
                else -> error("INTERNAL_AUTH_ENABLED must be 'true' or 'false', got '$value'")
            }

        /** Paths that never require the token: the health endpoints used by the orchestrator. */
        fun isExempt(path: String): Boolean = path == "/actuator/health" || path.startsWith("/actuator/health/")
    }
}
