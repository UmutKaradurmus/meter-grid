package dev.karadurmus.metergrid.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class WatchersTest {

    @Test
    void neverAdmitsMoreThanTheLimitHoweverManyAskAtOnce() throws Exception {
        Watchers watchers = new Watchers(4, SseEmitter::new);
        CountDownLatch go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(32)) {
            List<Future<Boolean>> asked = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                asked.add(pool.submit(() -> {
                    go.await();
                    try {
                        watchers.add();
                        return true;
                    } catch (TooManyWatchersException e) {
                        return false;
                    }
                }));
            }
            go.countDown();
            int admitted = 0;
            for (Future<Boolean> one : asked) {
                admitted += one.get() ? 1 : 0;
            }
            assertThat(admitted).isEqualTo(4);
        }
        assertThatThrownBy(watchers::add).isInstanceOf(TooManyWatchersException.class);
    }

    /** A client that does not read blocks its own thread only, and is let go once its queue is full. */
    @Test
    void aStuckClientHoldsUpNobodyAndIsDropped() {
        CountDownLatch never = new CountDownLatch(1);
        Watchers watchers = new Watchers(4, () -> new SseEmitter() {
            @Override
            public void send(SseEventBuilder builder) {
                try {
                    never.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
        });
        watchers.add();
        long started = System.nanoTime();
        for (int i = 0; i < Watchers.QUEUE + 2; i++) {
            watchers.publish("stats", i);
        }
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
        for (int i = 0; i < 100 && watchers.size() > 0; i++) {
            sleep(20);
        }
        assertThat(watchers.size()).isZero();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Ending a stream can block as long as sending to it does; the publishing thread must not be the one to wait. */
    @Test
    void aBlockedCloseDoesNotBlockThePublisherAndKeepsItsPlaceUntilDone() throws Exception {
        CountDownLatch never = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Watchers watchers = new Watchers(1, () -> new SseEmitter() {
            @Override
            public void send(SseEventBuilder builder) {
                await(never);
            }

            @Override
            public void complete() {
                await(release);
            }
        });
        watchers.add();
        Thread publisher = Thread.ofVirtual().start(() -> {
            for (int i = 0; i < Watchers.QUEUE + 2; i++) {
                watchers.publish("stats", i);
            }
        });
        assertThat(publisher.join(Duration.ofSeconds(2))).isTrue();
        assertThatThrownBy(watchers::add).isInstanceOf(TooManyWatchersException.class);
        release.countDown();
        for (int i = 0; i < 100 && watchers.size() > 0; i++) {
            Thread.sleep(20);
        }
        assertThat(watchers.size()).isZero();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
