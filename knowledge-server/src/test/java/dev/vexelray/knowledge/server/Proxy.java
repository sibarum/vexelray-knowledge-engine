package dev.vexelray.knowledge.server;

import java.io.IOException;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One address in front of several servers, for clients to be given (slice 7 plan §6.7, W8). It knows nothing of the
 * engine, only which ports accept a connection, and finds that out in one of the two ways that TCP proxies have:
 *
 * <ul>
 *   <li><b>It checks:</b> it connects to each port every so often, and leaves again without a word. A new connection goes
 *       to the first that accepted last time, as HAProxy's do.</li>
 *   <li><b>It tries:</b> each new connection goes to the first that accepts it now, as with nginx.</li>
 * </ul>
 *
 * With none to go to, a connection is accepted and closed. What it carries, drops and stalls is its {@link #relay}'s.
 *
 * <p>A test fixture: it owns its threads, which only test code may.
 */
final class Proxy implements AutoCloseable {

    private static final int CONNECT_MILLIS = 1_000;

    final Relay relay;
    /** Whether it goes by its checks; otherwise it tries each port. */
    volatile boolean checking = true;
    private final int[] ports;
    private final boolean[] up;                 // guarded by itself
    private final AtomicLong checks = new AtomicLong();
    private volatile boolean closed;

    /** @param everyMillis how long after one check of a port the next is made */
    Proxy(long everyMillis, int... ports) throws IOException {
        this.ports = ports.clone();
        this.up = new boolean[ports.length];
        this.relay = new Relay(this::connect);
        for (int i = 0; i < ports.length; i++) {
            int n = i;                          // each by itself: one that does not answer holds up no other's check
            Thread.ofPlatform().daemon().name("proxy-check-" + ports[n]).start(() -> check(n, everyMillis));
        }
    }

    String address() {
        return relay.address();
    }

    /** How many checks it has made. */
    long checks() {
        return checks.get();
    }

    private void check(int n, long everyMillis) {
        while (!closed) {
            boolean accepts;
            try (Socket s = Relay.connected(ports[n], CONNECT_MILLIS)) {
                accepts = true;
            } catch (IOException e) {
                accepts = false;
            }
            checks.incrementAndGet();
            synchronized (up) {
                up[n] = accepts;
            }
            try {
                Thread.sleep(everyMillis);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private Socket connect() throws IOException {
        for (int n = 0; n < ports.length; n++) {
            if (checking) {
                boolean go;
                synchronized (up) {
                    go = up[n];
                }
                if (go) {
                    return Relay.connected(ports[n], CONNECT_MILLIS);
                }
                continue;
            }
            try {
                return Relay.connected(ports[n], CONNECT_MILLIS);
            } catch (IOException e) {
                // the next
            }
        }
        throw new IOException("no server accepts");
    }

    @Override
    public void close() {
        closed = true;
        relay.close();
    }
}
