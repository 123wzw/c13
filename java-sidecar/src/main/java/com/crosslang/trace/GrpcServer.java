package com.crosslang.trace;

import io.grpc.Server;
import io.grpc.ServerBuilder;
import jakarta.annotation.PostConstruct;
import jakarta.inject.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.ServerSocket;

@Component
public class GrpcServer {

    private static final Logger logger = LoggerFactory.getLogger(GrpcServer.class);

    @Value("${grpc.server.port:50051}")
    private int port;

    @Value("${grpc.server.port.fallback:50052}")
    private int fallbackPort;

    @Inject
    private TraceServiceImpl traceService;

    private Server server;
    private int actualPort;

    @PostConstruct
    public void init() {
        actualPort = findAvailablePort(port, fallbackPort);
        logger.info("Selected gRPC port: {}", actualPort);
        server = ServerBuilder.forPort(actualPort)
                .addService(traceService)
                .build();
    }

    private int findAvailablePort(int primaryPort, int fallbackPort) {
        if (isPortAvailable(primaryPort)) {
            return primaryPort;
        }
        logger.warn("Port {} is unavailable, trying fallback port {}", primaryPort, fallbackPort);
        if (isPortAvailable(fallbackPort)) {
            return fallbackPort;
        }
        logger.warn("Fallback port {} is also unavailable, using random port", fallbackPort);
        return findRandomPort();
    }

    private boolean isPortAvailable(int port) {
        try (ServerSocket serverSocket = new ServerSocket(port)) {
            serverSocket.setReuseAddress(true);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private int findRandomPort() {
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            serverSocket.setReuseAddress(true);
            return serverSocket.getLocalPort();
        } catch (IOException e) {
            throw new RuntimeException("Could not find any available port", e);
        }
    }

    public void start() throws Exception {
        server.start();
        logger.info("gRPC Server started on port {}", actualPort);
        
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            logger.info("Shutting down gRPC server");
            try {
                GrpcServer.this.stop();
            } catch (InterruptedException e) {
                logger.error("Error shutting down gRPC server", e);
            }
        }));
    }

    public void stop() throws InterruptedException {
        if (server != null) {
            server.shutdown().awaitTermination();
        }
    }

    public int getActualPort() {
        return actualPort;
    }
}
