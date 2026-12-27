package com.mesutuluag.portugeseforkidsbackend.config;

import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GcpTraceFilterTest {

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void extractsFullCloudTraceContextAndClearsMdcAfterRequest() throws Exception {
        GcpTraceFilter filter = new GcpTraceFilter("portugese-prod");
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/story");
        request.addHeader("X-Cloud-Trace-Context", "105445aa7843bc8bf206b12000100000/255;o=1");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<String> capturedTrace = new AtomicReference<>();
        AtomicReference<String> capturedSpan = new AtomicReference<>();
        AtomicReference<String> capturedSampled = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> {
            capturedTrace.set(MDC.get(GcpTraceFilter.MDC_TRACE));
            capturedSpan.set(MDC.get(GcpTraceFilter.MDC_SPAN_ID));
            capturedSampled.set(MDC.get(GcpTraceFilter.MDC_TRACE_SAMPLED));
        });

        assertThat(capturedTrace.get()).isEqualTo("projects/portugese-prod/traces/105445aa7843bc8bf206b12000100000");
        assertThat(capturedSpan.get()).isEqualTo("00000000000000ff");
        assertThat(capturedSampled.get()).isEqualTo("true");

        assertThat(MDC.get(GcpTraceFilter.MDC_TRACE)).isNull();
        assertThat(MDC.get(GcpTraceFilter.MDC_SPAN_ID)).isNull();
        assertThat(MDC.get(GcpTraceFilter.MDC_TRACE_SAMPLED)).isNull();
    }

    @Test
    void clearsMdcEvenWhenDownstreamThrows() {
        GcpTraceFilter filter = new GcpTraceFilter("portugese-prod");
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/image");
        request.addHeader("X-Cloud-Trace-Context", "abcdef1234567890/42;o=0");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThatThrownBy(() -> filter.doFilter(request, response, (req, res) -> {
            assertThat(MDC.get(GcpTraceFilter.MDC_TRACE))
                    .isEqualTo("projects/portugese-prod/traces/abcdef1234567890");
            throw new ServletException("boom");
        })).isInstanceOf(ServletException.class);

        assertThat(MDC.get(GcpTraceFilter.MDC_TRACE)).isNull();
        assertThat(MDC.get(GcpTraceFilter.MDC_SPAN_ID)).isNull();
        assertThat(MDC.get(GcpTraceFilter.MDC_TRACE_SAMPLED)).isNull();
    }

    @Test
    void ignoresPlaceholderProjectOrMalformedTraceHeader() throws Exception {
        GcpTraceFilter placeholderFilter = new GcpTraceFilter("placeholder-gcp-project");
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/user/me");
        request.addHeader("X-Cloud-Trace-Context", "105445aa7843bc8bf206b12000100000/1;o=1");

        placeholderFilter.doFilter(request, new MockHttpServletResponse(), (req, res) ->
                assertThat(MDC.get(GcpTraceFilter.MDC_TRACE)).isNull());

        GcpTraceFilter realFilter = new GcpTraceFilter("portugese-prod");
        MockHttpServletRequest badRequest = new MockHttpServletRequest("GET", "/api/user/me");
        badRequest.addHeader("X-Cloud-Trace-Context", "not-a-hex-trace!/1;o=1");

        realFilter.doFilter(badRequest, new MockHttpServletResponse(), (req, res) ->
                assertThat(MDC.get(GcpTraceFilter.MDC_TRACE)).isNull());
    }

    @Test
    void normalizesTraceCaseSkipsZeroSpanAndMatchesExactSampledOption() throws Exception {
        GcpTraceFilter filter = new GcpTraceFilter("portugese-prod");
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/user/me");
        request.addHeader("X-Cloud-Trace-Context", "ABCDEF1234567890/0;foo=1;o=0");

        AtomicReference<String> capturedTrace = new AtomicReference<>();
        AtomicReference<String> capturedSpan = new AtomicReference<>();
        AtomicReference<String> capturedSampled = new AtomicReference<>();

        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            capturedTrace.set(MDC.get(GcpTraceFilter.MDC_TRACE));
            capturedSpan.set(MDC.get(GcpTraceFilter.MDC_SPAN_ID));
            capturedSampled.set(MDC.get(GcpTraceFilter.MDC_TRACE_SAMPLED));
        });

        assertThat(capturedTrace.get()).isEqualTo("projects/portugese-prod/traces/abcdef1234567890");
        assertThat(capturedSpan.get()).isNull();
        assertThat(capturedSampled.get()).isEqualTo("false");
    }
}
