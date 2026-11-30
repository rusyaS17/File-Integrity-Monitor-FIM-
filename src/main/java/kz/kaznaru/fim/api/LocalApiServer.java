package kz.kaznaru.fim.api;

import kz.kaznaru.fim.application.ApiQueryService;
import kz.kaznaru.fim.application.ScanJobService;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.BindException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/** Loopback-only HTTP server exposing read-only application queries. */
public final class LocalApiServer implements AutoCloseable {

    private static final Logger LOGGER = Logger.getLogger(LocalApiServer.class.getName());
    public static final String LOOPBACK_ADDRESS = "127.0.0.1";
    private static final int WORKER_COUNT = 4;
    private static final int QUEUE_CAPACITY = 128;
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 5;

    private final ApiRouter router;
    private final int requestedPort;
    private HttpServer server;
    private ExecutorService executor;

    public LocalApiServer(
            ApiQueryService queryService, ScanJobService scanJobService, int port) {
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("Port must be between 0 and 65535");
        }
        this.router = new ApiRouter(queryService, scanJobService);
        this.requestedPort = port;
    }

    public synchronized void start() throws IOException {
        if (server != null) {
            throw new IllegalStateException("Local API server is already running");
        }

        HttpServer initializedServer;
        try {
            initializedServer = HttpServer.create(
                    new InetSocketAddress(
                            InetAddress.getByName(LOOPBACK_ADDRESS), requestedPort), 0);
        } catch (BindException exception) {
            throw new IOException(
                    "Cannot start the local FIM API on 127.0.0.1:" + requestedPort
                            + "; the port is already in use.",
                    exception);
        }
        ExecutorService initializedExecutor = new ThreadPoolExecutor(
                WORKER_COUNT,
                WORKER_COUNT,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                new ApiThreadFactory(),
                new ThreadPoolExecutor.AbortPolicy());
        try {
            initializedServer.createContext("/", router);
            initializedServer.setExecutor(initializedExecutor);
            initializedServer.start();
            server = initializedServer;
            executor = initializedExecutor;
        } catch (RuntimeException exception) {
            initializedServer.stop(0);
            initializedExecutor.shutdownNow();
            throw exception;
        }
    }

    public synchronized int port() {
        if (server == null) {
            return requestedPort;
        }
        return server.getAddress().getPort();
    }

    public synchronized InetSocketAddress socketAddress() {
        if (server == null) {
            throw new IllegalStateException("Local API server is not running");
        }
        return server.getAddress();
    }

    public String address() {
        return LOOPBACK_ADDRESS;
    }

    public synchronized boolean isRunning() {
        return server != null;
    }

    @Override
    public synchronized void close() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
        if (executor != null) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(
                        SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                    if (!executor.awaitTermination(
                            SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                        LOGGER.warning("Local API executor did not terminate cleanly.");
                    }
                }
            } catch (InterruptedException exception) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            } finally {
                executor = null;
            }
        }
    }

    private static final class ApiThreadFactory implements ThreadFactory {
        private final AtomicInteger threadNumber = new AtomicInteger();

        @Override
        public Thread newThread(Runnable task) {
            Thread thread = new Thread(task, "fim-local-api-" + threadNumber.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
