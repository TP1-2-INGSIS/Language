package ingsis.language.worker.events

data class TaskEvent(
    val taskId: String = "",
    val snippetId: String = "",
    val type: TaskType = TaskType.VALIDATE,
    val language: String = "",
    val version: String = "",
    val content: String = "",
    val rules: String = "{}",
    val inputs: List<String> = emptyList(),
    val expectedOutputs: List<String> = emptyList(),
    /** SHA-256 (hex) of [content]; echoed back in the result so the consumer can discard stale results. */
    val contentHash: String? = null,
    /** Correlation id of the request that originated the task (optional: absent in older producers). Only used for logging. */
    val requestId: String? = null,
)
