package com.crosslang.trace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.server.ConfigurableServletWebServerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.ServerSocket;

@Component
public class PortCustomizer implements WebServerFactoryCustomizer<ConfigurableServletWebServerFactory> {

    private static final Logger logger = LoggerFactory.getLogger(PortCustomizer.class);

    @Value("${server.port:8080}")
    private int primaryPort;

    @Value("${server.port.fallback:8081}")
    private int fallbackPort;

    @Override
    public void customize(ConfigurableServletWebServerFactory factory) {
        int actualPort = findAvailablePort(primaryPort, fallbackPort);
        logger.info("Selected HTTP server port: {}", actualPort);
        factory.setPort(actualPort);
    }

    private int findAvailablePort(int primaryPort, int fallbackPort) {
        if (isPortAvailable(primaryPort)) {
            return primaryPort;
        }
        logger.warn("HTTP port {} is unavailable, trying fallback port {}", primaryPort, fallbackPort);
        if (isPortAvailable(fallbackPort)) {
            return fallbackPort;
        }
        logger.warn("Fallback HTTP port {} is also unavailable, using random port", fallbackPort);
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
            throw new RuntimeException("Could not find any available HTTP port", e);
        }
    }
}
