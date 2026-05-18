package com.crosslang.trace;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapSetter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.exporter.jaeger.JaegerGrpcSpanExporter;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.TimeUnit;

@Service
public class TraceContextPropagator {

    private static final Logger logger = LoggerFactory.getLogger(TraceContextPropagator.class);

    @Value("${jaeger.endpoint:http://localhost:14250}")
    private String jaegerEndpoint;

    @Value("${service.name:java-trace-sidecar}")
    private String serviceName;

    private OpenTelemetry openTelemetry;

    @PostConstruct
    public void init() {
        io.opentelemetry.sdk.resources.Resource resource = io.opentelemetry.sdk.resources.Resource.getDefault()
                .merge(io.opentelemetry.sdk.resources.Resource.create(
                        io.opentelemetry.api.common.Attributes.of(
                                io.opentelemetry.semconv.resource.attributes.ResourceAttributes.SERVICE_NAME,
                                serviceName
                        )
                ));

        JaegerGrpcSpanExporter jaegerExporter = JaegerGrpcSpanExporter.builder()
                .setEndpoint(jaegerEndpoint)
                .setTimeout(30, TimeUnit.SECONDS)
                .build();

        SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(BatchSpanProcessor.builder(jaegerExporter).build())
                .setResource(resource)
                .build();

        openTelemetry = OpenTelemetrySdk.builder()
                .setTracerProvider(tracerProvider)
                .build();

        logger.info("OpenTelemetry initialized with Jaeger exporter: {}", jaegerEndpoint);
    }

    public OpenTelemetry getOpenTelemetry() {
        return openTelemetry;
    }

    public String getTraceparentHeader(SpanContext spanContext) {
        if (spanContext == null || !spanContext.isValid()) {
            return null;
        }
        
        String traceId = spanContext.getTraceId();
        String spanId = spanContext.getSpanId();
        String flags = spanContext.isSampled() ? "01" : "00";
        
        return String.format("00-%s-%s-%s", traceId, spanId, flags);
    }

    public String getTraceState(SpanContext spanContext) {
        if (spanContext == null || spanContext.getTraceState().isEmpty()) {
            return "converged=yes";
        }
        return spanContext.getTraceState().toString() + ",converged=yes";
    }

    public SpanContext extractSpanContextFromB3(Map<String, String> headers) {
        String traceId = headers.get("X-B3-TraceId");
        String spanId = headers.get("X-B3-SpanId");
        String sampled = headers.get("X-B3-Sampled");
        
        String b3Single = headers.get("b3");
        if (b3Single != null && !b3Single.isEmpty()) {
            String[] parts = b3Single.split("-");
            if (parts.length >= 2) {
                traceId = parts[0];
                spanId = parts[1];
                if (parts.length > 2) {
                    sampled = parts[2];
                }
            }
        }

        if (traceId == null || spanId == null) {
            return null;
        }

        traceId = padTraceId(traceId);
        spanId = padSpanId(spanId);

        boolean isSampled = "1".equalsIgnoreCase(sampled) || "d".equalsIgnoreCase(sampled);
        TraceFlags traceFlags = isSampled ? TraceFlags.getSampled() : TraceFlags.getDefault();

        try {
            return SpanContext.createFromRemoteParent(
                    traceId,
                    spanId,
                    traceFlags,
                    TraceState.getDefault()
            );
        } catch (Exception e) {
            logger.error("Failed to create SpanContext from B3 headers", e);
            return null;
        }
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
}
