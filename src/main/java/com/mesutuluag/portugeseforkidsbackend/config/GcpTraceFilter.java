package com.mesutuluag.portugeseforkidsbackend.config;

import java.io.IOException;
import java.util.Locale;
import java.util.regex.Pattern;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Extracts Google Cloud Run's {@code X-Cloud-Trace-Context} header into SLF4J MDC so
 * {@link GcpStructuredLogFormatter} emits {@code logging.googleapis.com/trace} and Cloud Logs
 * Explorer links application {@code WARN}/{@code ERROR} entries directly to the HTTP request log.
 *
 * <p>Runs at highest precedence so Spring Security authentication/authorization failures are also
 * correlated with their incoming request.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class GcpTraceFilter extends OncePerRequestFilter {

    static final String TRACE_HEADER = "X-Cloud-Trace-Context";
    static final String MDC_TRACE = "gcpTrace";
    static final String MDC_SPAN_ID = "gcpSpanId";
    static final String MDC_TRACE_SAMPLED = "gcpTraceSampled";

    private static final String PLACEHOLDER_PROJECT = "placeholder-gcp-project";
    private static final Pattern TRACE_ID_PATTERN = Pattern.compile("^[0-9a-fA-F]{1,64}$");

    private final String projectId;

    public GcpTraceFilter(
            @Value("${GOOGLE_CLOUD_PROJECT:${spring.ai.vertex.ai.gemini.project-id:}}") String projectId) {
        String trimmed = projectId != null ? projectId.trim() : "";
        this.projectId = (!trimmed.isEmpty() && !PLACEHOLDER_PROJECT.equals(trimmed)) ? trimmed : "";
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        boolean populated = populateMdc(request.getHeader(TRACE_HEADER));
        try {
            filterChain.doFilter(request, response);
        } finally {
            if (populated) {
                MDC.remove(MDC_TRACE);
                MDC.remove(MDC_SPAN_ID);
                MDC.remove(MDC_TRACE_SAMPLED);
            }
        }
    }

    private boolean populateMdc(String header) {
        if (projectId.isEmpty() || header == null || header.isBlank()) {
            return false;
        }
        String trimmed = header.trim();
        String traceAndSpan = trimmed;
        String optionsPart = null;

        int semicolonIdx = trimmed.indexOf(';');
        if (semicolonIdx >= 0) {
            traceAndSpan = trimmed.substring(0, semicolonIdx);
            optionsPart = trimmed.substring(semicolonIdx + 1);
        }

        String traceId = traceAndSpan;
        String spanPart = null;
        int slashIdx = traceAndSpan.indexOf('/');
        if (slashIdx >= 0) {
            traceId = traceAndSpan.substring(0, slashIdx);
            spanPart = traceAndSpan.substring(slashIdx + 1);
        }

        if (!TRACE_ID_PATTERN.matcher(traceId).matches()) {
            return false;
        }

        MDC.put(MDC_TRACE, "projects/" + projectId + "/traces/" + traceId.toLowerCase(Locale.ROOT));

        if (spanPart != null && !spanPart.isEmpty()) {
            try {
                long spanNumeric = Long.parseUnsignedLong(spanPart);
                if (spanNumeric != 0L) {
                    MDC.put(MDC_SPAN_ID, String.format("%016x", spanNumeric));
                }
            } catch (NumberFormatException ignored) {
                // Ignore malformed span id; keep trace correlation
            }
        }

        if (optionsPart != null) {
            for (String token : optionsPart.split(";")) {
                String opt = token.trim();
                if ("o=1".equals(opt)) {
                    MDC.put(MDC_TRACE_SAMPLED, "true");
                    break;
                } else if ("o=0".equals(opt)) {
                    MDC.put(MDC_TRACE_SAMPLED, "false");
                    break;
                }
            }
        }
        return true;
    }
}
