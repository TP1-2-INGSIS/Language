package ingsis.language.resources

import ingsis.language.execution.EngineBusyException
import ingsis.language.execution.EngineFailureException
import ingsis.language.resources.dtos.ErrorResponse
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

@RestControllerAdvice
class GlobalExceptionHandler {
    private val log = LoggerFactory.getLogger(GlobalExceptionHandler::class.java)

    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun handleUnreadableMessage(ex: HttpMessageNotReadableException): ResponseEntity<ErrorResponse> =
        ResponseEntity
            .status(HttpStatus.BAD_REQUEST)
            .body(ErrorResponse(error = "BAD_REQUEST", message = "Faltan campos obligatorios"))

    @ExceptionHandler(EngineBusyException::class)
    fun handleBusy(ex: EngineBusyException): ResponseEntity<ErrorResponse> =
        ResponseEntity
            .status(HttpStatus.SERVICE_UNAVAILABLE)
            .body(ErrorResponse(error = "BUSY", message = ex.message.orEmpty()))

    @ExceptionHandler(EngineFailureException::class)
    fun handleEngineFailure(ex: EngineFailureException): ResponseEntity<ErrorResponse> {
        log.error("Engine failure", ex)
        return ResponseEntity
            .status(HttpStatus.INTERNAL_SERVER_ERROR)
            .body(ErrorResponse(error = "ENGINE_ERROR", message = "Error interno del motor"))
    }
}
