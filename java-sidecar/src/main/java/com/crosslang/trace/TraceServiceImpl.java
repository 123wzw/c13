package com.crosslang.trace;

import com.crosslang.trace.proto.AttributeValue;
import com.crosslang.trace.proto.ExportSpanResponse;
import com.crosslang.trace.proto.SpanData;
import com.crosslang.trace.proto.TraceServiceGrpc;
import io.grpc.stub.StreamObserver;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.exporter.jaeger.JaegerGrpcSpanExporter;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

@Service
public class TraceServiceImpl extends TraceServiceGrpc.TraceServiceImplBase {

    private static final Logger logger = LoggerFactory.getLogger(TraceServiceImpl.class);

    @Value("${jaeger.endpoint:http://localhost:14250}")
    private String jaegerEndpoint;

    @Value("${service.name:java-trace-sidecar}")
    private String serviceName;

    private io.opentelemetry.api.trace.Tracer tracer;

    @PostConstruct
    public void init() {
        Resource resource = Resource.getDefault()
                .merge(Resource.create(io.opentelemetry.api.common.Attributes.of(
                        io.opentelemetry.semconv.resource.attributes.ResourceAttributes.SERVICE_NAME,
                        serviceName
                )));

        JaegerGrpcSpanExporter jaegerExporter = JaegerGrpcSpanExporter.builder()
                .setEndpoint(jaegerEndpoint)
                .setTimeout(30, TimeUnit.SECONDS)
                .build();

        SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(BatchSpanProcessor.builder(jaegerExporter).build())
                .setResource(resource)
                .build();

        OpenTelemetry openTelemetry = OpenTelemetrySdk.builder()
                .setTracerProvider(tracerProvider)
                .build();

        tracer = openTelemetry.getTracer("trace-sidecar");
        logger.info("OpenTelemetry initialized with Jaeger exporter: {}", jaegerEndpoint);
    }

    @Override
    public void exportSpan(SpanData request, StreamObserver<ExportSpanResponse> responseObserver) {
        try {
            logger.debug("Received span: {}", request.getName());

            SpanContext parentContext = null;
            if (request.getParentSpanId() != 0) {
                String traceIdHex = Long.toHexString(request.getTraceId());
                String spanIdHex = Long.toHexString(request.getParentSpanId());
                while (traceIdHex.length() < 32) {
                    traceIdHex = "0" + traceIdHex;
                }
                while (spanIdHex.length() < 16) {
                    spanIdHex = "0" + spanIdHex;
                }
                parentContext = SpanContext.createFromRemoteParent(
                        traceIdHex,
                        spanIdHex,
                        TraceFlags.getSampled(),
                        TraceState.getDefault()
                );
            }

            Span.Builder spanBuilder = tracer.spanBuilder(request.getName());

            if (parentContext != null) {
                spanBuilder.setParent(Context.current().with(Span.wrap(parentContext)));
            }

            AttributesBuilder attributesBuilder = Attributes.builder();
            request.getAttributesMap().forEach((key, value) -> {
                switch (value.getValueCase()) {
                    case STRING_VALUE:
                        attributesBuilder.put(key, value.getStringValue());
                        break;
                    case INT_VALUE:
                        attributesBuilder.put(key, value.getIntValue());
                        break;
                    case DOUBLE_VALUE:
                        attributesBuilder.put(key, value.getDoubleValue());
                        break;
                    case BOOL_VALUE:
                        attributesBuilder.put(key, value.getBoolValue());
                        break;
                }
            });
            spanBuilder.setAllAttributes(attributesBuilder.build());

            Span span = spanBuilder.startSpan();

            if (request.getStatusCode() == 2) {
                span.setStatus(StatusCode.ERROR, request.getStatusMessage());
            } else {
                span.setStatus(StatusCode.OK);
            }

            long startTimeMillis = request.getStartTimeUnixNano() / 1_000_000;
            long endTimeMillis = request.getEndTimeUnixNano() / 1_000_000;
            long durationMillis = endTimeMillis - startTimeMillis;

            span.end(durationMillis, TimeUnit.MILLISECONDS);

            ExportSpanResponse response = ExportSpanResponse.newBuilder()
                    .setSuccess(true)
                    .build();

            responseObserver.onNext(response);
            responseObserver.onCompleted();

        } catch (Exception e) {
            logger.error("Error exporting span", e);
            ExportSpanResponse response = ExportSpanResponse.newBuilder()
                    .setSuccess(false)
                    .build();
            responseObserver.onNext(response);
            responseObserver.onCompleted();
        }
    }
}
