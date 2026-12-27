package com.mesutuluag.portugeseforkidsbackend.config;

import java.time.Instant;
import java.util.Map;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.pattern.RootCauseFirstThrowableProxyConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;
import org.springframework.boot.json.JsonWriter;
import org.springframework.boot.logging.structured.StructuredLogFormatter;

/**
 * Formats Logback events as single-line JSON using Google Cloud Logging special fields:
 * <ul>
 *   <li>{@code severity} mapped to Cloud Logging {@code LogSeverity} ({@code WARN} &rarr; {@code WARNING})</li>
 *   <li>{@code message} with root-cause-first stack traces appended so Cloud Error Reporting groups
 *       exceptions cleanly and Logs Explorer previews show the root cause first</li>
 *   <li>{@code logging.googleapis.com/trace}, {@code spanId}, and {@code trace_sampled} from MDC
 *       (populated by {@link GcpTraceFilter}) so app logs nest under Cloud Run HTTP request logs</li>
 * </ul>
 */
public class GcpStructuredLogFormatter implements StructuredLogFormatter<ILoggingEvent> {

    private final RootCauseFirstThrowableProxyConverter throwableConverter;
    private final JsonWriter<ILoggingEvent> jsonWriter;

    public GcpStructuredLogFormatter() {
        this.throwableConverter = new RootCauseFirstThrowableProxyConverter();
        this.throwableConverter.start();

        this.jsonWriter = JsonWriter.<ILoggingEvent>of(members -> {
            members.add("timestamp", event -> Instant.ofEpochMilli(event.getTimeStamp()).toString());
            members.add("severity", event -> mapSeverity(event.getLevel()));
            members.add("message", this::formatMessage);
            members.add("logger", ILoggingEvent::getLoggerName).whenHasLength();
            members.add("thread", ILoggingEvent::getThreadName).whenHasLength();
            members.add("logging.googleapis.com/trace", event -> mdcValue(event, GcpTraceFilter.MDC_TRACE))
                    .whenHasLength();
            members.add("logging.googleapis.com/spanId", event -> mdcValue(event, GcpTraceFilter.MDC_SPAN_ID))
                    .whenHasLength();
            members.add("logging.googleapis.com/trace_sampled", GcpStructuredLogFormatter::traceSampled)
                    .whenNotNull();
        }).withNewLineAtEnd();
    }

    @Override
    public String format(ILoggingEvent event) {
        return jsonWriter.writeToString(event);
    }

    private String formatMessage(ILoggingEvent event) {
        String message = event.getFormattedMessage();
        String base = message != null ? message : "";
        if (event.getThrowableProxy() == null) {
            return base;
        }
        String stackTrace = throwableConverter.convert(event);
        if (stackTrace == null || stackTrace.isBlank()) {
            return base;
        }
        String trimmedTrace = stackTrace.stripTrailing();
        return base.isEmpty() ? trimmedTrace : base + "\n" + trimmedTrace;
    }

    static String mapSeverity(Level level) {
        if (level == null) {
            return "DEFAULT";
        }
        return switch (level.toInt()) {
            case Level.TRACE_INT, Level.DEBUG_INT -> "DEBUG";
            case Level.INFO_INT -> "INFO";
            case Level.WARN_INT -> "WARNING";
            case Level.ERROR_INT -> "ERROR";
            default -> "DEFAULT";
        };
    }

    private static String mdcValue(ILoggingEvent event, String key) {
        try {
            Map<String, String> mdc = event.getMDCPropertyMap();
            return mdc != null ? mdc.get(key) : null;
        } catch (NullPointerException ignored) {
            return null;
        }
    }

    private static Boolean traceSampled(ILoggingEvent event) {
        String trace = mdcValue(event, GcpTraceFilter.MDC_TRACE);
        if (trace == null || trace.isEmpty()) {
            return null;
        }
        String sampled = mdcValue(event, GcpTraceFilter.MDC_TRACE_SAMPLED);
        if ("true".equals(sampled)) {
            return Boolean.TRUE;
        }
        if ("false".equals(sampled)) {
            return Boolean.FALSE;
        }
        return null;
    }
}
