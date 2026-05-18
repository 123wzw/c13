import sys
import os
import time
import threading
import atexit
import signal
import queue
import logging
from typing import List, Optional, Dict, Any
from dataclasses import dataclass, field
from concurrent.futures import ThreadPoolExecutor
import grpc
from opentelemetry import trace
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import SpanExporter
from opentelemetry.sdk.resources import Resource
from opentelemetry.trace import Span, SpanContext, TraceFlags
from opentelemetry.sdk.trace.export import BatchSpanProcessor as OTelBatchSpanProcessor

try:
    import trace_service_pb2
    import trace_service_pb2_grpc
    GRPC_AVAILABLE = True
except ImportError:
    GRPC_AVAILABLE = False
    print("Warning: gRPC modules not found. Run generate_grpc.py first.", file=sys.stderr)

GRPC_SERVER_ADDRESS = os.environ.get("OTEL_EXPORTER_GRPC_ENDPOINT", "localhost:50051")
SERVICE_NAME = os.environ.get("OTEL_SERVICE_NAME", "python-flask-app")

BATCH_SIZE = int(os.environ.get("OTEL_BATCH_SIZE", "100"))
BATCH_TIMEOUT_MS = int(os.environ.get("OTEL_BATCH_TIMEOUT_MS", "1000"))
MAX_QUEUE_SIZE = int(os.environ.get("OTEL_MAX_QUEUE_SIZE", "10000"))
RETRY_COUNT = int(os.environ.get("OTEL_RETRY_COUNT", "3"))
RETRY_DELAY_MS = int(os.environ.get("OTEL_RETRY_DELAY_MS", "100"))

logging.basicConfig(level=logging.INFO, format='%(asctime)s - %(name)s - %(levelname)s - %(message)s')
logger = logging.getLogger(__name__)


@dataclass
class SpanData:
    trace_id: str
    span_id: str
    parent_span_id: Optional[str]
    name: str
    start_time: int
    end_time: int
    attributes: Dict[str, Any]
    status_code: int
    status_message: str


class AsyncSpanBuffer:
    def __init__(self, maxsize: int = MAX_QUEUE_SIZE):
        self._queue = queue.Queue(maxsize=maxsize)
        self._dropped_count = 0
        self._lock = threading.Lock()

    def put(self, span_data: SpanData, timeout: float = 0.0) -> bool:
        try:
            self._queue.put(span_data, block=True, timeout=timeout)
            return True
        except queue.Full:
            with self._lock:
                self._dropped_count += 1
            return False

    def get_batch(self, batch_size: int, timeout: float = None) -> List[SpanData]:
        batch = []
        end_time = time.time() + timeout if timeout else None
        
        while len(batch) < batch_size:
            remaining = (end_time - time.time()) if end_time else None
            if remaining is not None and remaining <= 0:
                break
            
            try:
                item = self._queue.get(block=True, timeout=min(remaining, 0.1) if remaining else 0.1)
                batch.append(item)
            except queue.Empty:
                break
        
        return batch

    def size(self) -> int:
        return self._queue.qsize()

    def is_empty(self) -> bool:
        return self._queue.empty()

    def get_dropped_count(self) -> int:
        with self._lock:
            return self._dropped_count


class GRPCConnectionManager:
    def __init__(self, address: str):
        self._address = address
        self._channel = None
        self._stub = None
        self._lock = threading.Lock()
        self._last_connect_time = 0
        self._connect_interval = 5.0

    def get_stub(self):
        with self._lock:
            current_time = time.time()
            if self._channel is None or self._channel_closed():
                self._reconnect()
                self._last_connect_time = current_time
            return self._stub

    def _channel_closed(self) -> bool:
        if self._channel is None:
            return True
        try:
            return self._channel._channel.check_not_stopped() is not None
        except:
            return True

    def _reconnect(self):
        try:
            if self._channel:
                try:
                    self._channel.close()
                except:
                    pass
            
            self._channel = grpc.insecure_channel(
                self._address,
                options=[
                    ('grpc.max_send_message_length', 50 * 1024 * 1024),
                    ('grpc.max_receive_message_length', 50 * 1024 * 1024),
                    ('grpc.keepalive_time_ms', 30000),
                    ('grpc.keepalive_timeout_ms', 10000),
                ]
            )
            if GRPC_AVAILABLE:
                self._stub = trace_service_pb2_grpc.TraceServiceStub(self._channel)
                logger.info(f"gRPC connected to {self._address}")
            else:
                self._stub = None
        except Exception as e:
            logger.error(f"Failed to connect to gRPC server: {e}")
            self._stub = None

    def close(self):
        with self._lock:
            if self._channel:
                try:
                    self._channel.close(grpc.StatusCode.OK, "Normal shutdown")
                except:
                    pass
                self._channel = None
                self._stub = None


class BackgroundSpanExporter(SpanExporter):
    def __init__(
        self,
        address: str,
        batch_size: int = BATCH_SIZE,
        batch_timeout_ms: int = BATCH_TIMEOUT_MS,
        max_queue_size: int = MAX_QUEUE_SIZE,
        retry_count: int = RETRY_COUNT
    ):
        self._buffer = AsyncSpanBuffer(max_queue_size)
        self._connection = GRPCConnectionManager(address)
        self._batch_size = batch_size
        self._batch_timeout = batch_timeout_ms / 1000.0
        self._retry_count = retry_count
        
        self._running = threading.Event()
        self._exporter_thread = None
        self._shutdown_event = threading.Event()

    def start(self):
        self._running.set()
        self._exporter_thread = threading.Thread(target=self._export_loop, daemon=True)
        self._exporter_thread.name = "SpanExporter"
        self._exporter_thread.start()
        logger.info(f"Background span exporter started. Batch size: {self._batch_size}, Timeout: {self._batch_timeout}s")

    def _export_loop(self):
        while self._running.is_set():
            try:
                batch = self._buffer.get_batch(self._batch_size, self._batch_timeout)
                if batch:
                    self._send_batch(batch)
            except Exception as e:
                logger.error(f"Error in export loop: {e}")

    def _send_batch(self, batch: List[SpanData]):
        if not GRPC_AVAILABLE:
            logger.debug(f"Skipping {len(batch)} spans (gRPC not available)")
            return

        for attempt in range(self._retry_count):
            try:
                stub = self._connection.get_stub()
                if stub is None:
                    logger.warning("gRPC stub not available")
                    time.sleep(0.1 * (attempt + 1))
                    continue

                for span_data in batch:
                    try:
                        span_proto = self._convert_to_proto(span_data)
                        response = stub.ExportSpan(span_proto, timeout=5.0)
                        if not response.success:
                            logger.warning(f"Server rejected span: {span_data.name}")
                    except Exception as e:
                        logger.error(f"Failed to send span {span_data.name}: {e}")
                        break
                
                logger.debug(f"Successfully exported {len(batch)} spans")
                return

            except grpc.RpcError as e:
                if attempt < self._retry_count - 1:
                    wait_time = (RETRY_DELAY_MS / 1000.0) * (2 ** attempt)
                    logger.warning(f"gRPC error, retrying in {wait_time}s: {e}")
                    time.sleep(wait_time)
                else:
                    logger.error(f"Failed to export batch after {self._retry_count} attempts: {e}")
            except Exception as e:
                logger.error(f"Unexpected error exporting batch: {e}")
                break

    def _convert_to_proto(self, span_data: SpanData) -> 'trace_service_pb2.SpanData':
        if not GRPC_AVAILABLE:
            return None

        attributes = {}
        for key, value in span_data.attributes.items():
            if isinstance(value, str):
                attributes[key] = trace_service_pb2.AttributeValue(string_value=value)
            elif isinstance(value, int):
                attributes[key] = trace_service_pb2.AttributeValue(int_value=value)
            elif isinstance(value, float):
                attributes[key] = trace_service_pb2.AttributeValue(double_value=value)
            elif isinstance(value, bool):
                attributes[key] = trace_service_pb2.AttributeValue(bool_value=value)

        trace_id_int = int(span_data.trace_id, 16) if span_data.trace_id else 0
        span_id_int = int(span_data.span_id, 16) if span_data.span_id else 0
        parent_span_id_int = int(span_data.parent_span_id, 16) if span_data.parent_span_id else 0

        return trace_service_pb2.SpanData(
            trace_id=trace_id_int,
            span_id=span_id_int,
            parent_span_id=parent_span_id_int,
            name=span_data.name,
            start_time_unix_nano=span_data.start_time,
            end_time_unix_nano=span_data.end_time,
            attributes=attributes,
            status_code=span_data.status_code,
            status_message=span_data.status_message
        )

    def export(self, spans: List[Span]) -> bool:
        for span in spans:
            span_data = self._span_to_data(span)
            if not self._buffer.put(span_data):
                logger.warning("Span buffer full, dropping span")
        return True

    def _span_to_data(self, span: Span) -> SpanData:
        trace_id = span.context.trace_id if hasattr(span.context, 'trace_id') else ''
        span_id = span.context.span_id if hasattr(span.context, 'span_id') else ''
        
        parent_span_id = None
        if span.parent and hasattr(span.parent, 'span_id'):
            parent_span_id = span.parent.span_id

        attributes = {}
        for key, value in span.attributes.items():
            if hasattr(value, 'value'):
                attributes[key] = value.value
            else:
                attributes[key] = value

        status_code = 0
        status_message = ""
        if span.status:
            status_code = span.status.status_code.value if hasattr(span.status.status_code, 'value') else 0
            status_message = span.status.description if span.status.description else ""

        return SpanData(
            trace_id=trace_id,
            span_id=span_id,
            parent_span_id=parent_span_id,
            name=span.name,
            start_time=span.start_time,
            end_time=span.end_time,
            attributes=attributes,
            status_code=status_code,
            status_message=status_message
        )

    def shutdown(self, timeout: float = 5.0):
        logger.info("Shutting down span exporter...")
        self._running.clear()
        
        if self._exporter_thread and self._exporter_thread.is_alive():
            self._exporter_thread.join(timeout=timeout)
        
        remaining = self._buffer.size()
        if remaining > 0:
            logger.info(f"Flushing {remaining} remaining spans...")
            batch = self._buffer.get_batch(remaining, timeout=timeout)
            if batch:
                self._send_batch(batch)
        
        self._connection.close()
        logger.info(f"Span exporter shutdown complete. Dropped: {self._buffer.get_dropped_count()}")


class TraceContextConverter:
    @staticmethod
    def extract_b3_from_headers(environ: dict) -> Optional[dict]:
        b3_single = environ.get('HTTP_B3') or environ.get('HTTP_X_B3_TRACEID')
        
        if b3_single and '-' in b3_single:
            parts = b3_single.split('-')
            if len(parts) >= 2:
                return {
                    'trace_id': parts[0],
                    'span_id': parts[1],
                    'sampled': parts[2] if len(parts) > 2 else '1'
                }
        
        trace_id = environ.get('HTTP_X_B3_TRACEID')
        span_id = environ.get('HTTP_X_B3_SPANID')
        sampled = environ.get('HTTP_X_B3_SAMPLED', '1')
        
        if trace_id and span_id:
            return {'trace_id': trace_id, 'span_id': span_id, 'sampled': sampled}
        
        return None


_exporter_instance: Optional[BackgroundSpanExporter] = None


def _setup_telemetry():
    global _exporter_instance
    
    resource = Resource(attributes={
        "service.name": SERVICE_NAME,
        "service.version": "1.0.0"
    })

    provider = TracerProvider(resource=resource)
    trace.set_tracer_provider(provider)

    if GRPC_AVAILABLE:
        try:
            _exporter_instance = BackgroundSpanExporter(
                address=GRPC_SERVER_ADDRESS,
                batch_size=BATCH_SIZE,
                batch_timeout_ms=BATCH_TIMEOUT_MS,
                max_queue_size=MAX_QUEUE_SIZE,
                retry_count=RETRY_COUNT
            )
            _exporter_instance.start()
            
            provider.add_span_processor(OTelBatchSpanProcessor(_exporter_instance))
            
            print(f"OpenTelemetry async exporter started! gRPC: {GRPC_SERVER_ADDRESS}, Batch: {BATCH_SIZE}", file=sys.stderr)
        except Exception as e:
            print(f"Failed to start async exporter: {e}", file=sys.stderr)
    else:
        print("gRPC not available, tracing disabled", file=sys.stderr)


def _graceful_shutdown(signum=None, frame=None):
    print("Received shutdown signal, flushing spans...", file=sys.stderr)
    if _exporter_instance:
        try:
            _exporter_instance.shutdown(timeout=10.0)
        except Exception as e:
            print(f"Error during shutdown: {e}", file=sys.stderr)


atexit.register(_graceful_shutdown)

try:
    signal.signal(signal.SIGTERM, _graceful_shutdown)
    signal.signal(signal.SIGINT, _graceful_shutdown)
except (AttributeError, ValueError):
    pass


class TelemetryLoader:
    def __init__(self, module_name, spec):
        self.module_name = module_name
        self.spec = spec

    def create_module(self, spec):
        return None

    def exec_module(self, module):
        sys.modules[self.module_name] = module
        self.spec.loader.exec_module(module)
        
        if self.module_name == "flask":
            self._instrument_flask(module)
        elif self.module_name == "requests":
            self._instrument_requests(module)
        
        return module

    def _instrument_flask(self, flask_module):
        original_wsgi_app = flask_module.Flask.wsgi_app

        def instrumented_wsgi_app(self, environ, start_response):
            tracer = trace.get_tracer(__name__)
            method = environ.get('REQUEST_METHOD', 'GET')
            path = environ.get('PATH_INFO', '/')
            span_name = f"{method} {path}"
            
            b3_context = TraceContextConverter.extract_b3_from_headers(environ)
            ctx = None
            
            if b3_context and len(b3_context['trace_id']) == 32 and len(b3_context['span_id']) == 16:
                try:
                    span_context = SpanContext(
                        trace_id=int(b3_context['trace_id'], 16),
                        span_id=int(b3_context['span_id'], 16),
                        is_remote=True,
                        trace_flags=TraceFlags(int(b3_context['sampled']) if b3_context['sampled'] in ['0', '1'] else 1)
                    )
                    from opentelemetry.trace import NonRecordingSpan
                    ctx = trace.set_span_in_context(NonRecordingSpan(span_context))
                except Exception:
                    pass
            
            with tracer.start_as_current_span(span_name, context=ctx) as span:
                span.set_attribute("http.method", method)
                span.set_attribute("http.url", path)
                span.set_attribute("http.host", environ.get('HTTP_HOST', ''))
                span.set_attribute("http.user_agent", environ.get('HTTP_USER_AGENT', ''))
                try:
                    return original_wsgi_app(self, environ, start_response)
                except Exception as e:
                    span.set_status(trace.Status(trace.StatusCode.ERROR, str(e)))
                    raise

        flask_module.Flask.wsgi_app = instrumented_wsgi_app
        print("Flask instrumented with async tracing", file=sys.stderr)

    def _instrument_requests(self, requests_module):
        original_request = requests_module.Session.request

        def instrumented_request(self, method, url, **kwargs):
            tracer = trace.get_tracer(__name__)
            span_name = f"{method} {url}"
            with tracer.start_as_current_span(span_name) as span:
                span.set_attribute("http.method", method)
                span.set_attribute("http.url", url)
                span.set_attribute("http.client", "requests")
                try:
                    response = original_request(self, method, url, **kwargs)
                    span.set_attribute("http.status_code", response.status_code)
                    return response
                except Exception as e:
                    span.set_status(trace.Status(trace.StatusCode.ERROR, str(e)))
                    raise

        requests_module.Session.request = instrumented_request
        print("Requests instrumented with async tracing", file=sys.stderr)


class TelemetryMetaPathFinder:
    def find_spec(self, fullname, path, target=None):
        if fullname in ["flask", "requests"]:
            spec = importlib.util.find_spec(fullname)
            if spec:
                spec.loader = TelemetryLoader(fullname, spec)
                return spec
        return None


import importlib.util
import importlib.abc

def install_import_hook():
    sys.meta_path.insert(0, TelemetryMetaPathFinder())
    print("OpenTelemetry import hook installed", file=sys.stderr)


_setup_telemetry()
install_import_hook()
