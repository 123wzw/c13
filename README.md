# 跨语言可观测性解决方案 - Python Flask + Java Sidecar

本项目实现了一个无侵入的跨语言链路追踪方案，使用Python的import hook机制配合Java Sidecar服务来收集和转发OpenTelemetry链路数据到Jaeger，支持B3到W3C Trace Context的格式转换。

## 架构设计

```
Python Flask应用
    ↓ (import hook自动埋点)
OpenTelemetry SDK
    ↓ (异步队列缓冲 + 后台线程批量发送)
    ↓ (gRPC)
Java Sidecar服务
    ├─ gRPC Server (接收Python的Span数据)
    ├─ HTTP Server (8080/8081, 提供B3→W3C转换过滤器)
    └─ OpenTelemetry (转发到Jaeger)
```

## 核心性能优化

### 异步Span导出器

为了避免gRPC同步发送带来的延迟，我们实现了高性能的异步导出器:

- **内存队列缓冲**: 使用 `queue.Queue` 作为Span缓冲区，避免阻塞请求处理
- **后台批量发送**: 独立线程定期批量发送Span，减少网络往返次数
- **智能重试机制**: 指数退避算法处理发送失败
- **优雅关闭**: 进程退出时自动flush剩余数据，确保不丢数

### 性能对比

| 指标 | 同步发送 | 异步批量发送 |
|------|---------|-------------|
| 每个请求延迟增加 | ~200ms | <1ms |
| 网络开销 | 高 | 低(批量) |
| 数据可靠性 | 进程崩溃丢数据 | 支持graceful shutdown |
| 吞吐量 | 低 | 高 |

## 目录结构

```
c13/
├── proto/                          # gRPC proto定义
│   └── trace_service.proto         # Trace服务定义
├── python/                         # Python端代码
│   ├── sitecustomize.py            # import hook实现和异步导出器
│   ├── generate_grpc.py            # Python gRPC代码生成脚本
│   ├── requirements.txt            # Python依赖
│   ├── app.py                      # 示例Flask应用
│   ├── env_setup.bat              # Windows环境变量配置脚本
│   ├── run_app.bat                 # Windows启动脚本
│   └── run_app.sh                 # Linux/Mac启动脚本
└── java-sidecar/                   # Java Sidecar服务
    ├── pom.xml                     # Maven配置
    └── src/main/
        ├── java/com/crosslang/trace/
        │   ├── TraceSidecarApplication.java    # Spring Boot主应用
        │   ├── GrpcServer.java                 # gRPC服务器
        │   ├── PortCustomizer.java             # 端口自动配置
        │   ├── TraceServiceImpl.java          # Trace服务实现
        │   ├── TraceContextFilter.java        # B3→W3C转换过滤器
        │   └── TraceContextPropagator.java    # Trace Context传播器
        └── resources/
            └── application.yml                 # 应用配置
```

## 快速开始

### 前置要求

- Python 3.8+
- Java 17+
- Maven 3.8+
- Docker (用于运行Jaeger)

### 1. 启动Jaeger

```bash
docker-compose up -d
```

Jaeger UI地址: http://localhost:16686

### 2. 生成Python gRPC代码

```bash
cd python
pip install -r requirements.txt
python generate_grpc.py
```

### 3. 启动Java Sidecar服务

```bash
cd java-sidecar
mvn clean package
java -jar target/trace-sidecar-1.0.0.jar
```

或者使用Maven直接运行:

```bash
mvn spring-boot:run
```

### 4. 启动Python Flask应用

Windows:
```bash
cd python
env_setup.bat
```

Linux/Mac:
```bash
export OTEL_EXPORTER_GRPC_ENDPOINT=localhost:50051
export OTEL_SERVICE_NAME=python-flask-app
./run_app.sh
```

### 5. 测试

访问以下接口来生成链路数据:

- http://localhost:5000/
- http://localhost:5000/api/users
- http://localhost:5000/api/call-external

然后在Jaeger UI (http://localhost:16686) 中查看追踪数据。

## 配置说明

### Python端环境变量

#### 基础配置

| 变量名 | 默认值 | 说明 |
|--------|--------|------|
| OTEL_EXPORTER_GRPC_ENDPOINT | localhost:50051 | Java Sidecar gRPC地址 |
| OTEL_SERVICE_NAME | python-flask-app | 服务名称 |

#### 性能调优配置

| 变量名 | 默认值 | 说明 |
|--------|--------|------|
| OTEL_BATCH_SIZE | 100 | 批量发送的Span数量，减少网络往返 |
| OTEL_BATCH_TIMEOUT_MS | 1000 | 批量发送超时(毫秒)，防止数据延迟太久 |
| OTEL_MAX_QUEUE_SIZE | 10000 | 内存队列最大容量，防止内存溢出 |
| OTEL_RETRY_COUNT | 3 | 失败重试次数 |
| OTEL_RETRY_DELAY_MS | 100 | 重试基础延迟(毫秒)，实际延迟=delay×2^attempt |

#### 性能调优指南

**低延迟场景** (QPS < 100):
```bash
export OTEL_BATCH_SIZE=10
export OTEL_BATCH_TIMEOUT_MS=500
```

**高吞吐场景** (QPS > 1000):
```bash
export OTEL_BATCH_SIZE=500
export OTEL_BATCH_TIMEOUT_MS=2000
```

**内存敏感场景**:
```bash
export OTEL_MAX_QUEUE_SIZE=1000
export OTEL_BATCH_SIZE=50
```

### Java端配置 (application.yml)

```yaml
server:
  port: 8080              # HTTP端口
  port:
    fallback: 8081        # 备用HTTP端口

grpc:
  server:
    port: 50051          # gRPC端口
    port:
      fallback: 50052     # 备用gRPC端口

jaeger:
  endpoint: http://localhost:14250

service:
  name: java-trace-sidecar
```

## 集成到现有Python应用

### 方式一: 使用sitecustomize.py

1. 复制 `python/sitecustomize.py` 和生成的gRPC代码到项目根目录
2. 确保 `PYTHONPATH` 包含项目根目录
3. 设置环境变量:

```bash
export OTEL_EXPORTER_GRPC_ENDPOINT=your-sidecar-host:50051
export OTEL_BATCH_SIZE=100
export OTEL_BATCH_TIMEOUT_MS=1000
python your_application.py
```

### 方式二: 使用env_setup脚本

复制并修改 `env_setup.bat` 或 `env_setup.sh`:

```bash
# Windows
set OTEL_EXPORTER_GRPC_ENDPOINT=your-sidecar-host:50051
set OTEL_BATCH_SIZE=100
set OTEL_BATCH_TIMEOUT_MS=1000
python your_application.py
```

## Trace Context传播流程

```
1. 外部请求 (B3 headers)
   └─→ Python Flask (提取B3, 创建Span)
       └─→ 异步队列 (放入缓冲区)
           └─→ 后台线程 (批量发送到gRPC)
               └─→ Java Sidecar gRPC Server (接收并转发到Jaeger)
```

对于Java服务:

```
1. Python请求 (B3 headers)
   └─→ Java Sidecar HTTP Filter (B3 → W3C Traceparent)
       └─→ Java Spring Boot (使用W3C Trace Context)
           └─→ 继续传播到下游服务
```

## Graceful Shutdown机制

Python导出器实现了完善的优雅关闭机制:

1. **信号捕获**: 监听 `SIGTERM` 和 `SIGINT` 信号
2. **atexit钩子**: 确保Python进程退出时执行清理
3. **数据flush**: 关闭前将队列中的剩余Span全部发送
4. **超时保护**: flush操作有超时限制，防止hang住

```
进程收到SIGTERM
    ↓
停止接收新Span
    ↓
等待后台线程完成当前批次
    ↓
Flush剩余Span (最多10秒)
    ↓
关闭gRPC连接
    ↓
进程退出
```

## 支持的埋点

目前支持以下模块的自动埋点:

- **Flask**: 自动追踪所有HTTP请求
- **requests**: 自动追踪所有HTTP客户端调用

## 故障排查

### Python端看不到埋点日志

- 检查 `sitecustomize.py` 是否在 `PYTHONPATH` 中
- 检查环境变量 `OTEL_EXPORTER_GRPC_ENDPOINT` 是否设置正确
- 查看Python启动日志是否有埋点初始化成功的消息

### Java Sidecar收不到数据

- 检查gRPC端口是否匹配 (默认50051)
- 检查防火墙设置
- 查看Java应用日志

### Jaeger中看不到数据

- 检查Jaeger是否正常运行
- 检查 `jaeger.endpoint` 配置是否正确
- 查看Java应用日志中的OpenTelemetry相关错误

### 链路无法打通

- 检查HTTP请求是否携带了B3头信息
- 查看Java Sidecar的HTTP端口是否正确 (8080或8081)
- 检查 `traceparent` 头是否正确生成

### 性能问题

- **延迟仍然高**: 尝试降低 `OTEL_BATCH_TIMEOUT_MS`
- **内存占用高**: 降低 `OTEL_MAX_QUEUE_SIZE`
- **丢数据**: 检查日志中的 "buffer full" 警告

## 生产环境建议

1. **采样率配置**: 根据流量配置适当的采样率
2. **TLS加密**: gRPC通信启用TLS
3. **健康检查**: 添加gRPC和HTTP的健康检查端点
4. **日志级别**: 生产环境建议将日志级别调整为INFO
5. **资源限制**: 根据QPS配置合理的内存和CPU限制
6. **监控指标**: 监控队列大小、丢包率等关键指标
