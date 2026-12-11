package dev.gdiniz.discorddownloaderbot.config;

import org.junit.jupiter.api.Test;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.kafka.listener.ListenerExecutionFailedException;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class BoundedDownloadExecutorTest {

    @Test
    void runsTasksOffTheCallerThreadUpToTheLimit() throws Exception {
        var executor = new BoundedDownloadExecutor(2, Duration.ofMillis(20));
        var release = new CountDownLatch(1);
        var running = new AtomicInteger();
        var maxRunning = new AtomicInteger();
        Runnable task = () -> {
            maxRunning.accumulateAndGet(running.incrementAndGet(), Math::max);
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                running.decrementAndGet();
            }
        };

        executor.execute(task);
        executor.execute(task);
        await().atMost(Duration.ofSeconds(2)).until(() -> running.get() == 2);

        var third = Thread.ofVirtual().start(() -> executor.execute(task));
        Thread.sleep(200);
        assertThat(third.isAlive()).isTrue();
        assertThat(executor.inUse()).isEqualTo(2);

        release.countDown();
        third.join(2000);
        assertThat(third.isAlive()).isFalse();
        await().atMost(Duration.ofSeconds(2)).until(() -> executor.inUse() == 0);
        assertThat(maxRunning.get()).isLessThanOrEqualTo(2);
    }

    @Test
    void releasesTheSlotWhenTheTaskFails() {
        var executor = new BoundedDownloadExecutor(1, Duration.ofMillis(20));

        executor.execute(() -> {
            throw new IllegalStateException("boom");
        });

        await().atMost(Duration.ofSeconds(2)).until(() -> executor.inUse() == 0);
    }

    @Test
    void rejectsWaitingCallersOnceTheContextCloses() throws Exception {
        var executor = new BoundedDownloadExecutor(1, Duration.ofMillis(20));
        var release = new CountDownLatch(1);
        executor.execute(() -> {
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        var rejected = new AtomicInteger();
        var waiting = Thread.ofVirtual().start(() -> {
            try {
                executor.execute(() -> {});
            } catch (RejectedExecutionException e) {
                rejected.incrementAndGet();
            }
        });
        Thread.sleep(100);

        executor.onApplicationEvent(new ContextClosedEvent(new GenericApplicationContext()));
        waiting.join(2000);
        release.countDown();

        assertThat(rejected.get()).isEqualTo(1);
        assertThatThrownBy(() -> executor.execute(() -> {})).isInstanceOf(RejectedExecutionException.class);
        await().atMost(Duration.ofSeconds(2)).until(() -> executor.inUse() == 0);
    }

    @Test
    void rejectedDownloadsAreRecognisedThroughListenerWrappers() {
        var wrapped = new ListenerExecutionFailedException("listener failed",
                new RejectedExecutionException("shutting down"));

        assertThat(KafkaConfig.isRejectedDownload(wrapped)).isTrue();
        assertThat(KafkaConfig.isRejectedDownload(new IllegalStateException("other"))).isFalse();
    }
}
