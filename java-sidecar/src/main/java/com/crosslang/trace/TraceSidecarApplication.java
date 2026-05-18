package com.crosslang.trace;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;

@SpringBootApplication
public class TraceSidecarApplication {

    @Inject
    private GrpcServer grpcServer;

    public static void main(String[] args) {
        SpringApplication.run(TraceSidecarApplication.class, args);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void startGrpcServer() throws Exception {
        grpcServer.start();
    }

    @PreDestroy
    public void stopGrpcServer() throws InterruptedException {
        grpcServer.stop();
    }
}
