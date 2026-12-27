package com.mesutuluag.portugeseforkidsbackend.config;

import java.util.Map;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class GcpStructuredLogFormatterTest {

    private final GcpStructuredLogFormatter formatter = new GcpStructuredLogFormatter();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Logger testLogger = createTestLogger();

    private static Logger createTestLogger() {
        LoggerContext context = new LoggerContext();
        context.setMDCAdapter(new LogbackMDCAdapter());
        return context.getLogger("com.mesutuluag.test.Sample");
    }

    @Test
    void formatsWarnAsGcpWarningSeverityWithSingleLineJson() throws Exception {
        LoggingEvent event = new LoggingEvent("fqcn", testLogger, Level.WARN, "Cache warmup slow", null, null);
        event.setThreadName("http-nio-8080-exec-1");

        String formatted = formatter.format(event);

        assertThat(formatted).endsWith("\n");
        assertThat(formatted.stripTrailing()).doesNotContain("\n");

        JsonNode json = objectMapper.readTree(formatted);
        assertThat(json.get("severity").asText()).isEqualTo("WARNING");
        assertThat(json.get("message").asText()).isEqualTo("Cache warmup slow");
        assertThat(json.get("logger").asText()).isEqualTo("com.mesutuluag.test.Sample");
        assertThat(json.get("thread").asText()).isEqualTo("http-nio-8080-exec-1");
        assertThat(json.get("timestamp").asText()).isNotBlank();
        assertThat(json.has("logging.googleapis.com/trace")).isFalse();
        assertThat(json.has("logging.googleapis.com/spanId")).isFalse();
        assertThat(json.has("logging.googleapis.com/trace_sampled")).isFalse();
    }

    @Test
    void mapsAllLogbackLevelsToGcpSeverities() {
        assertThat(GcpStructuredLogFormatter.mapSeverity(Level.TRACE)).isEqualTo("DEBUG");
        assertThat(GcpStructuredLogFormatter.mapSeverity(Level.DEBUG)).isEqualTo("DEBUG");
        assertThat(GcpStructuredLogFormatter.mapSeverity(Level.INFO)).isEqualTo("INFO");
        assertThat(GcpStructuredLogFormatter.mapSeverity(Level.WARN)).isEqualTo("WARNING");
        assertThat(GcpStructuredLogFormatter.mapSeverity(Level.ERROR)).isEqualTo("ERROR");
        assertThat(GcpStructuredLogFormatter.mapSeverity(null)).isEqualTo("DEFAULT");
    }

    @Test
    void embedsRootCauseFirstStackTraceInMessage() throws Exception {
        IllegalStateException rootCause = new IllegalStateException("PERMISSION_DENIED: billing disabled");
        RuntimeException wrapper = new RuntimeException("Failed to generate content", rootCause);
        LoggingEvent event = new LoggingEvent(
                "fqcn", testLogger, Level.ERROR, "[story-service] LLM call failed", wrapper, null);

        String formatted = formatter.format(event);
        JsonNode json = objectMapper.readTree(formatted);

        assertThat(json.get("severity").asText()).isEqualTo("ERROR");
        String message = json.get("message").asText();
        assertThat(message).startsWith("[story-service] LLM call failed\n");
        int rootIndex = message.indexOf("PERMISSION_DENIED: billing disabled");
        int wrapperIndex = message.indexOf("Failed to generate content");
        assertThat(rootIndex).isPositive();
        assertThat(wrapperIndex).isPositive();
        assertThat(rootIndex).isLessThan(wrapperIndex);
    }

    @Test
    void includesGcpTraceFieldsFromMdcWhenPresent() throws Exception {
        LoggingEvent event = new LoggingEvent("fqcn", testLogger, Level.ERROR, "Firestore timeout", null, null);
        event.setMDCPropertyMap(Map.of(
                GcpTraceFilter.MDC_TRACE, "projects/my-gcp-project/traces/105445aa7843bc8bf206b12000100000",
                GcpTraceFilter.MDC_SPAN_ID, "0000000000000001",
                GcpTraceFilter.MDC_TRACE_SAMPLED, "true"
        ));

        JsonNode json = objectMapper.readTree(formatter.format(event));

        assertThat(json.get("logging.googleapis.com/trace").asText())
                .isEqualTo("projects/my-gcp-project/traces/105445aa7843bc8bf206b12000100000");
        assertThat(json.get("logging.googleapis.com/spanId").asText()).isEqualTo("0000000000000001");
        assertThat(json.get("logging.googleapis.com/trace_sampled").asBoolean()).isTrue();
    }
}
