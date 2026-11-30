package ingsis.language.services

import ingsis.language.domain.model.ExecutionReport
import ingsis.language.domain.model.LanguageResult
import ingsis.language.execution.EngineGuard
import org.springframework.stereotype.Service

@Service
class ExecutionService(
    private val m_registry: LanguageRegistry,
    private val m_guard: EngineGuard,
) {
    fun execute(
        language: String,
        version: String,
        content: String,
        inputs: List<String>,
    ): LanguageResult<ExecutionReport> =
        m_registry
            .getExecutor(language, version)
            .flatMap { executor -> m_guard.call { executor.execute(content, version, inputs) } }
}
