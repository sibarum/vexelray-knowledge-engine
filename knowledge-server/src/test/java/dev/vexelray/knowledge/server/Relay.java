package dev.vexelray.knowledge.server;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A loopback TCP relay between a client and a server, which a test cuts (slice 5 plan §1 item 4): each connection to it
 * is carried to the server on a connection of its own, and {@link #cut} closes every one at once, wherever its bytes
 * are, as a network that fails would. It goes on listening, so the client's connect end comes back through it.
 *
 * <p>A test fixture: it owns its threads, which only test code may.
 */
final class Relay implements AutoCloseable {

    private final ServerSocket listening;
    private final InetSocketAddress target;
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private final AtomicInteger accepted = new AtomicInteger();
    private volatile boolean closed;
    /** What it takes to carry a piece one way, in milliseconds: a slow network. */
    volatile long wayMillis;
    /** Whether it turns every new connection away, as a network that is down does. */
    volatile boolean refusing;
    /** Those that carry nothing more and are not closed either: their other end has silently gone. */
    private final Set<Socket> stalled = ConcurrentHashMap.newKeySet();
    /** What it has carried to the server and from it, and at how many bytes of each it cuts. */
    private final AtomicLong up = new AtomicLong();
    private final AtomicLong down = new AtomicLong();
    private volatile long upTo = Long.MAX_VALUE;
    private volatile long downTo = Long.MAX_VALUE;
    private final java.util.List<java.io.ByteArrayOutputStream> recorded = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final boolean recording;

    /** A relay to the server listening on loopback at {@code port}. */
    Relay(int port) throws IOException {
        this(port, false);
    }

    /**
     * A relay that, if {@code recording}, keeps every byte it carries (M6 plan §1 item 6): each connection's each
     * direction as one stream, so what one frame holds is contiguous in it.
     */
    Relay(int port, boolean recording) throws IOException {
        this.recording = recording;
        InetAddress loopback = InetAddress.getLoopbackAddress();
        listening = new ServerSocket(0, 50, loopback);
        target = new InetSocketAddress(loopback, port);
        Thread.ofPlatform().daemon().name("relay-accept").start(this::accept);
    }

    /** Where a client connects to reach the server through it. */
    String address() {
        return "tcp:127.0.0.1:" + listening.getLocalPort();
    }

    /** How many connections it has carried. */
    int accepted() {
        return accepted.get();
    }

    /** Whether a connection is being carried now. */
    boolean carrying() {
        return !open.isEmpty();
    }

    private void accept() {
        while (!closed) {
            Socket in;
            try {
                in = listening.accept();
            } catch (IOException e) {
                return;
            }
            if (refusing) {
                quietly(in);
                continue;
            }
            Socket out = new Socket();
            try {
                out.connect(target, 5_000);
                in.setTcpNoDelay(true);
                out.setTcpNoDelay(true);
            } catch (IOException e) {
                quietly(in);
                quietly(out);
                continue;
            }
            open.add(in);
            open.add(out);
            accepted.incrementAndGet();
            pump(in, out, true);
            pump(out, in, false);
        }
    }

    /** How many bytes it has carried to the server ({@code up}) or from it. */
    long carried(boolean up) {
        return (up ? this.up : down).get();
    }

    /** Cuts once it has carried {@code more} bytes more that way, wherever in a message that is; the rest is lost. */
    void cutAfter(boolean up, long more) {
        if (up) {
            upTo = this.up.get() + more;
        } else {
            downTo = down.get() + more;
        }
    }

    /** Cuts no more by itself; whether it still would have. */
    boolean cutNoMore() {
        boolean was = upTo != Long.MAX_VALUE || downTo != Long.MAX_VALUE;
        upTo = Long.MAX_VALUE;
        downTo = Long.MAX_VALUE;
        return was;
    }

    /** The connections there are carry nothing more, and neither end is told. */
    void stall() {
        stalled.addAll(open);
    }

    /** Whether {@code n} more bytes that way reach the limit, and then how many of them it still carries. */
    private synchronized int carry(boolean up, int n) {
        AtomicLong so = up ? this.up : down;
        long left = (up ? upTo : downTo) - so.get();
        if (left >= n) {
            so.addAndGet(n);
            return n;
        }
        cutNoMore();
        so.addAndGet(Math.max(0, left));
        return (int) Math.max(0, left);
    }

    /** Every stream of bytes it has carried: one per connection and direction. */
    List<byte[]> recorded() {
        return recorded.stream().map(s -> { synchronized (s) { return s.toByteArray(); } }).toList();
    }

    private void pump(Socket from, Socket to, boolean up) {
        java.io.ByteArrayOutputStream log = recording ? new java.io.ByteArrayOutputStream() : null;
        if (log != null) {
            recorded.add(log);
        }
        Thread.ofPlatform().daemon().name("relay-pump").start(() -> {
            byte[] buffer = new byte[64 << 10];
            try {
                InputStream i = from.getInputStream();
                OutputStream o = to.getOutputStream();
                for (int n; (n = i.read(buffer)) >= 0; ) {
                    if (wayMillis > 0) {
                        Thread.sleep(wayMillis);
                    }
                    if (stalled.contains(from)) {
                        continue;
                    }
                    int some = carry(up, n);
                    o.write(buffer, 0, some);
                    if (some < n) {
                        o.flush();
                        cut();
                        return;
                    }
                    if (log != null) {
                        synchronized (log) {
                            log.write(buffer, 0, n);
                        }
                    }
                    o.flush();
                }
            } catch (IOException | InterruptedException e) {
                // cut, or the other side went
            } finally {
                quietly(from);
                quietly(to);
            }
        });
    }

    /** Cuts every connection it carries, now. */
    void cut() {
        for (Socket s : List.copyOf(open)) {
            quietly(s);
        }
    }

    private void quietly(Socket s) {
        open.remove(s);
        stalled.remove(s);
        try {
            s.close();
        } catch (IOException e) {
            // closing what is going anyway
        }
    }

    @Override
    public void close() {
        closed = true;
        try {
            listening.close();
        } catch (IOException e) {
            // closing what is going anyway
        }
        cut();
    }
}
