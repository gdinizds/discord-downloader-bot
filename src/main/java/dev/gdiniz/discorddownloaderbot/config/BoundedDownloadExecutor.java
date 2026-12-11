package dev.gdiniz.discorddownloaderbot.config;

import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;

import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

public class BoundedDownloadExecutor implements Executor, ApplicationListener<ContextClosedEvent> {

    private final int maxConcurrent;
    private final Semaphore permits;
    private final Duration pollInterval;
    private final ThreadFactory threadFactory = Thread.ofVirtual().name("download-", 0).factory();
    private volatile boolean closing;

    public BoundedDownloadExecutor(int maxConcurrent) {
        this(maxConcurrent, Duration.ofSeconds(1));
    }

    BoundedDownloadExecutor(int maxConcurrent, Duration pollInterval) {
        this.maxConcurrent = Math.max(1, maxConcurrent);
        this.permits = new Semaphore(this.maxConcurrent, true);
        this.pollInterval = pollInterval;
    }

    @Override
    public void execute(Runnable task) {
        acquire();
        try {
            threadFactory.newThread(() -> {
                try {
                    task.run();
                } finally {
                    permits.release();
                }
            }).start();
        } catch (RuntimeException | Error e) {
            permits.release();
            throw e;
        }
    }

    private void acquire() {
        try {
            while (!permits.tryAcquire(pollInterval.toMillis(), TimeUnit.MILLISECONDS)) {
                if (closing) {
                    throw new RejectedExecutionException("Shutting down, no download slot taken");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RejectedExecutionException("Interrupted while waiting for a download slot", e);
        }
        if (closing) {
            permits.release();
            throw new RejectedExecutionException("Shutting down, no download slot taken");
        }
    }

    @Override
    public void onApplicationEvent(ContextClosedEvent event) {
        closing = true;
    }

    public int maxConcurrent() {
        return maxConcurrent;
    }

    public int inUse() {
        return maxConcurrent - permits.availablePermits();
    }
}
