package ingsis.language.logging

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory

/** Collects the events of one logger (Logback) so tests can assert the exact message. */
class LogCapture(
    type: Class<*>,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(type) as Logger
    private val appender = ListAppender<ILoggingEvent>().apply { start() }

    init {
        logger.addAppender(appender)
    }

    val events: List<ILoggingEvent> get() = appender.list.toList()

    fun messages(prefix: String): List<String> = events.map { it.formattedMessage }.filter { it.startsWith(prefix) }

    override fun close() {
        logger.detachAppender(appender)
    }
}
