package ingsis.language.logging

import org.slf4j.MDC

/** MDC keys shared by the 4 services and helpers to set them safely. Never put code, tokens or rules in the MDC. */
object LogContext {
    const val REQUEST_ID = "requestId"
    const val USER_ID = "userId"
    const val SNIPPET_ID = "snippetId"
    const val TASK_ID = "taskId"
    const val TASK_TYPE = "taskType"
    const val REQUEST_ID_HEADER = "X-Request-ID"

    private val REQUEST_ID_PATTERN = Regex("[A-Za-z0-9._-]{8,64}")

    /** The id when it is a reasonable one (8-64 chars of `[A-Za-z0-9._-]`), otherwise null. */
    fun validRequestId(raw: String?): String? = raw?.takeIf { REQUEST_ID_PATTERN.matches(it) }

    /** Runs [block] with the non-blank [entries] in the MDC and restores the previous values afterwards. */
    fun <T> with(
        vararg entries: Pair<String, String?>,
        block: () -> T,
    ): T {
        val previous = entries.associate { (key, _) -> key to MDC.get(key) }
        entries.forEach { (key, value) -> if (!value.isNullOrBlank()) MDC.put(key, value) }
        try {
            return block()
        } finally {
            previous.forEach { (key, value) -> if (value == null) MDC.remove(key) else MDC.put(key, value) }
        }
    }
}
