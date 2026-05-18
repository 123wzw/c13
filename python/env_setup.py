@echo off
REM Python OpenTelemetry Environment Setup Script

REM Set the Java Sidecar gRPC endpoint (default: localhost:50051)
REM You can change this to match your Java Sidecar service address
set OTEL_EXPORTER_GRPC_ENDPOINT=localhost:50051

REM Set the Python service name for tracing
set OTEL_SERVICE_NAME=python-flask-app

REM Set Python path to include site-packages and current directory
set PYTHONPATH=%~dp0;%PYTHONPATH%

REM Set to avoid bytecode compilation
set PYTHONDONTWRITEBYTECODE=1

echo Environment variables configured:
echo   OTEL_EXPORTER_GRPC_ENDPOINT=%OTEL_EXPORTER_GRPC_ENDPOINT%
echo   OTEL_SERVICE_NAME=%OTEL_SERVICE_NAME%
echo.

REM Run the Flask application
python app.py
