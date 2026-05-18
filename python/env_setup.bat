@echo off
REM Python OpenTelemetry Environment Setup Script with Async Export

REM ==================== Basic Configuration ====================
REM Java Sidecar gRPC endpoint (default: localhost:50051)
set OTEL_EXPORTER_GRPC_ENDPOINT=localhost:50051

REM Service name for tracing
set OTEL_SERVICE_NAME=python-flask-app

REM ==================== Performance Tuning ====================
REM Number of spans to batch before sending (default: 100)
REM Higher values reduce network overhead but increase memory usage
set OTEL_BATCH_SIZE=100

REM Time to wait before sending a batch (milliseconds, default: 1000)
REM Lower values reduce latency but increase network overhead
set OTEL_BATCH_TIMEOUT_MS=1000

REM Maximum number of spans to buffer in memory (default: 10000)
REM If buffer is full, spans will be dropped
set OTEL_MAX_QUEUE_SIZE=10000

REM ==================== Retry Configuration ====================
REM Number of retry attempts for failed exports (default: 3)
set OTEL_RETRY_COUNT=3

REM Base delay between retries (milliseconds, default: 100)
REM Actual delay = OTEL_RETRY_DELAY_MS * (2 ^ attempt)
set OTEL_RETRY_DELAY_MS=100

REM ==================== Python Configuration ====================
REM Set PYTHONPATH to include current directory
set PYTHONPATH=%~dp0;%PYTHONPATH%

REM Disable bytecode compilation
set PYTHONDONTWRITEBYTECODE=1

REM ==================== Display Configuration ====================
echo ========================================
echo   OpenTelemetry Async Export Config
echo ========================================
echo   gRPC Endpoint:     %OTEL_EXPORTER_GRPC_ENDPOINT%
echo   Service Name:      %OTEL_SERVICE_NAME%
echo   Batch Size:       %OTEL_BATCH_SIZE%
echo   Batch Timeout:    %OTEL_BATCH_TIMEOUT_MS% ms
echo   Max Queue Size:   %OTEL_MAX_QUEUE_SIZE%
echo   Retry Count:      %OTEL_RETRY_COUNT%
echo   Retry Delay:      %OTEL_RETRY_DELAY_MS% ms
echo ========================================
echo.

REM Run the Flask application
python app.py
