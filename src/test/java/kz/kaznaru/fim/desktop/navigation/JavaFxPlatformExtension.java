package kz.kaznaru.fim.desktop.navigation;

import javafx.application.Platform;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Shares one JavaFX Toolkit for the complete JUnit engine lifetime. */
public final class JavaFxPlatformExtension implements BeforeAllCallback {

    private static final ExtensionContext.Namespace NAMESPACE =
            ExtensionContext.Namespace.create(JavaFxPlatformExtension.class);
    private static final long TOOLKIT_TIMEOUT_SECONDS = 10;

    @Override
    public void beforeAll(ExtensionContext context) throws Exception {
        FxToolkit toolkit = context.getRoot()
                .getStore(NAMESPACE)
                .getOrComputeIfAbsent(FxToolkit.class, ignored -> new FxToolkit(), FxToolkit.class);
        toolkit.start();
    }

    private static final class FxToolkit implements AutoCloseable {

        private final CountDownLatch started = new CountDownLatch(1);
        private final AtomicBoolean startupRequested = new AtomicBoolean();
        private final AtomicBoolean shutdownRequested = new AtomicBoolean();
        private volatile Thread fxApplicationThread;
        private volatile boolean startupCompleted;

        synchronized void start() throws Exception {
            if (shutdownRequested.get()) {
                throw new IllegalStateException("JavaFX Toolkit has already been shut down");
            }

            if (startupRequested.compareAndSet(false, true)) {
                try {
                    Platform.startup(this::initializeOnFxThread);
                } catch (IllegalStateException alreadyStarted) {
                    Platform.runLater(this::initializeOnFxThread);
                }
            }

            if (!started.await(TOOLKIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("JavaFX Toolkit did not start within 10 seconds");
            }
            if (!startupCompleted) {
                throw new IllegalStateException("JavaFX Toolkit startup callback did not complete");
            }
        }

        private void initializeOnFxThread() {
            if (!Platform.isFxApplicationThread()) {
                started.countDown();
                throw new IllegalStateException("JavaFX initialization ran outside the FX thread");
            }

            Platform.setImplicitExit(false);
            fxApplicationThread = Thread.currentThread();
            startupCompleted = true;
            started.countDown();
        }

        @Override
        public void close() throws Exception {
            if (!startupCompleted || !shutdownRequested.compareAndSet(false, true)) {
                return;
            }

            Platform.exit();
            Thread applicationThread = fxApplicationThread;
            if (applicationThread == null || applicationThread == Thread.currentThread()) {
                return;
            }

            try {
                applicationThread.join(TimeUnit.SECONDS.toMillis(TOOLKIT_TIMEOUT_SECONDS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw interrupted;
            }
            if (applicationThread.isAlive()) {
                throw new IllegalStateException(
                        "JavaFX Application Thread remained alive after Platform.exit()");
            }
        }
    }
}
