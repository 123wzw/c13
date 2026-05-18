package com.crosslang.trace;

import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.IOException;

@Component
@Order(1)
public class TraceContextFilter implements Filter {

    private static final Logger logger = LoggerFactory.getLogger(TraceContextFilter.class);

    private static final String B3_TRACE_ID = "X-B3-TraceId";
    private static final String B3_SPAN_ID = "X-B3-SpanId";
    private static final String B3_SAMPLED = "X-B3-Sampled";
    private static final String B3_HEADER = "b3";
    private static final String TRACEPARENT = "traceparent";
    private static final String TRACESTATE = "tracestate";
    private static final String TRACEPARENT_HEADER = "TRACEPARENT";
    private static final String TRACESTATE_HEADER = "TRACESTATE";

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        
        HttpServletRequest httpRequest = (HttpServletRequest) request;
        HttpServletResponse httpResponse = (HttpServletResponse) response;

        String traceparent = convertB3ToTraceContext(httpRequest);
        if (traceparent != null) {
            httpResponse.setHeader(TRACEPARENT_HEADER, traceparent);
            httpResponse.setHeader(TRACESTATE_HEADER, "converged=yes");
            logger.debug("Converted B3 headers to W3C Trace Context: {}", traceparent);
        }

        chain.doFilter(request, response);
    }

    private String convertB3ToTraceContext(HttpServletRequest request) {
        String b3Single = request.getHeader(B3_HEADER);
        
        if (b3Single != null && !b3Single.isEmpty()) {
            return convertB3SingleToTraceparent(b3Single);
        }

        String traceId = request.getHeader(B3_TRACE_ID);
        String spanId = request.getHeader(B3_SPAN_ID);
        String sampled = request.getHeader(B3_SAMPLED);

        if (traceId != null && spanId != null) {
            return buildTraceparent(traceId, spanId, sampled);
        }

        return null;
    }

    private String convertB3SingleToTraceparent(String b3Single) {
        String[] parts = b3Single.split("-");
        
        if (parts.length >= 2) {
            String traceId = padTraceId(parts[0]);
            String spanId = padSpanId(parts[1]);
            String flags = determineFlags(parts.length > 2 ? parts[2] : "1");
            
            return String.format("00-%s-%s-%s", traceId, spanId, flags);
        }
        
        logger.warn("Invalid B3 single header format: {}", b3Single);
        return null;
    }

    private String buildTraceparent(String traceId, String spanId, String sampled) {
        String paddedTraceId = padTraceId(traceId);
        String paddedSpanId = padSpanId(spanId);
        String flags = determineFlags(sampled);
        
        return String.format("00-%s-%s-%s", paddedTraceId, paddedSpanId, flags);
    }

    private String padTraceId(String traceId) {
        if (traceId == null) {
            return "00000000000000000000000000000000";
        }
        if (traceId.length() < 32) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 32 - traceId.length(); i++) {
                sb.append('0');
            }
            sb.append(traceId);
            return sb.toString();
        } else if (traceId.length() > 32) {
            return traceId.substring(traceId.length() - 32);
        }
        return traceId;
    }

    private String padSpanId(String spanId) {
        if (spanId == null) {
            return "0000000000000000";
        }
        if (spanId.length() < 16) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 16 - spanId.length(); i++) {
                sb.append('0');
            }
            sb.append(spanId);
            return sb.toString();
        } else if (spanId.length() > 16) {
            return spanId.substring(spanId.length() - 16);
        }
        return spanId;
    }

    private String determineFlags(String sampled) {
        if (sampled == null) {
            return "01";
        }
        
        if ("1".equalsIgnoreCase(sampled) || "true".equalsIgnoreCase(sampled)) {
            return "01";
        } else if ("d".equalsIgnoreCase(sampled)) {
            return "02";
        }
        return "00";
    }
}
