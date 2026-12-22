package dev.bullvane.marketdata;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * One connected client. The hub thread only ever {@link #offer}s to its queue and never waits on it; a
 * dedicated virtual thread drains the queue onto the socket. However slow this client's network is,
 * it can't hold up the hub or any other client.
 *
 * <p>{@link #channels} and the conflation fields are touched only by the hub thread.
 */
final class ClientSession {

    /** The socket, abstracted so tests can simulate slow or stuck clients. */
    interface Outbound {
        String id();

        void send(String text) throws IOException;

        void close(int code, String reason);

        boolean isOpen();
    }

    private final Outbound out;
    private final LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    final Set<String> channels = new LinkedHashSet<>();
    boolean conflating;
    long conflatingSince;
    private volatile boolean stopped;
    private volatile boolean sending;
    private Thread sender;

    ClientSession(Outbound out) {
        this.out = out;
    }

    void start() {
        sender = Thread.ofVirtual().name("ws-" + out.id()).start(this::drain);
    }

    String id() {
        return out.id();
    }

    void offer(String json) {
        queue.offer(json);
    }

    int backlog() {
        return queue.size();
    }

    /** Nothing queued and nothing mid-send: the client has really caught up. */
    boolean idle() {
        return !sending && queue.isEmpty();
    }

    void dropBacklog() {
        queue.clear();
    }

    void close(int code, String reason) {
        stop();
        out.close(code, reason);
    }

    void stop() {
        stopped = true;
        if (sender != null) {
            sender.interrupt();
        }
    }

    private void drain() {
        try {
            while (!stopped && out.isOpen()) {
                String next = queue.poll(500, TimeUnit.MILLISECONDS);
                if (next != null) {
                    sending = true;
                    try {
                        out.send(next);
                    } finally {
                        sending = false;
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            if (!stopped) {                    // a failure of our own; if the hub stopped us, it chose the close code
                out.close(1011, "send failed");
            }
        }
    }
}
