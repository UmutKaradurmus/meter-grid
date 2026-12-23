package dev.karadurmus.metergrid.api;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * The open event streams. Each has its own short queue and its own thread, so publishing never waits for a network:
 * a client that falls a queue behind is let go, and the others do not notice.
 */
final class Watchers {

    static final int QUEUE = 32;

    private record Event(String name, Object data) {
    }

    private final class Watcher {
        private final SseEmitter emitter;
        private final BlockingQueue<Event> queue = new ArrayBlockingQueue<>(QUEUE);
        private final Thread sender = Thread.ofVirtual().unstarted(this::send);

        private Watcher(SseEmitter emitter) {
            this.emitter = emitter;
        }

        private void send() {
            try {
                while (true) {
                    Event event = queue.take();
                    emitter.send(SseEmitter.event().name(event.name()).data(event.data(), MediaType.APPLICATION_JSON));
                }
            } catch (IOException | IllegalStateException e) {
                drop(this);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private final int limit;
    private final Supplier<SseEmitter> emitters;
    private final Set<Watcher> watchers = ConcurrentHashMap.newKeySet();
    /** Streams not yet ended: a place is free again only when its connection has been closed. */
    private final AtomicInteger open = new AtomicInteger();

    Watchers(int limit, Supplier<SseEmitter> emitters) {
        this.limit = limit;
        this.emitters = emitters;
    }

    /** Taking a place and checking that there is one happen together. */
    synchronized SseEmitter add() {
        if (open.get() >= limit) {
            throw new TooManyWatchersException();
        }
        Watcher watcher = new Watcher(emitters.get());
        watcher.emitter.onCompletion(() -> drop(watcher));
        watcher.emitter.onTimeout(() -> drop(watcher));
        watcher.emitter.onError(e -> drop(watcher));
        open.incrementAndGet();
        // Published last, so that whoever finds it finds all of it.
        watchers.add(watcher);
        watcher.sender.start();
        return watcher.emitter;
    }

    void publish(String name, Object data) {
        for (Watcher watcher : watchers) {
            if (!watcher.queue.offer(new Event(name, data))) {
                drop(watcher);
            }
        }
    }

    int size() {
        return open.get();
    }

    /** Ending a stream can block behind a send that is stuck, so it happens on a thread of its own. */
    private void drop(Watcher watcher) {
        if (watchers.remove(watcher)) {
            watcher.sender.interrupt();
            Thread.ofVirtual().start(() -> {
                try {
                    watcher.emitter.complete();
                } finally {
                    open.decrementAndGet();
                }
            });
        }
    }
}
