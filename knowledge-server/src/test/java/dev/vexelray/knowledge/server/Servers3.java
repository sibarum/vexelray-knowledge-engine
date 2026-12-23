package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.ReplicaInfo;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * Three servers, the replicas of one shard, as an operator runs them: each a process of its own, with its shard as that
 * one's child, on loopback TCP and with the settings' defaults. Each replica reaches those below it through a
 * {@link Relay}, so a test can cut one off from the others while clients still reach it.
 */
final class Servers3 implements AutoCloseable {

    private final Path dir;
    private final int[] clients = new int[4];
    private final int[] peers = new int[4];
    /** The link from the first to the second, by "2-1" and so on. */
    private final Map<String, Relay> links = new TreeMap<>();
    private final Map<Integer, Process> running = new TreeMap<>();

    Servers3(Path dir) throws Exception {
        this.dir = dir;
        Files.writeString(dir.resolve("key"), "0123456789abcdef0123456789abcdef\n");
        Path formed = dir.resolve("formed");
        FormTest.tool("form", formed, "--members=1,2,3", "--new");
        for (int n : Replicas3.MEMBERS) {
            clients[n] = ClientHost.freePort();
            peers[n] = ClientHost.freePort();
            FormTest.copy(formed, dir.resolve("" + n));
            FormTest.tool("adopt", dir.resolve("" + n), "--self=" + n);
            for (int m = 1; m < n; m++) {
                links.put(n + "-" + m, new Relay(peers[m]));
            }
        }
        for (int n : Replicas3.MEMBERS) {
            launch(n);
        }
    }

    void launch(int n) throws IOException {
        List<String> below = new ArrayList<>();
        for (int m = 1; m < n; m++) {
            below.add(links.get(n + "-" + m).address());
        }
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:TieredStopAtLevel=1", "-cp", System.getProperty("surefire.test.class.path",
                        System.getProperty("java.class.path")), Server.class.getName(),
                "--knowledge.dir=" + dir.resolve("" + n), "--knowledge.replica.key.file=" + dir.resolve("key"),
                "--accept.clients.address=" + address(n), "--accept.peers.address=tcp:127.0.0.1:" + peers[n]));
        if (!below.isEmpty()) {
            command.add("--connect.below.addresses=" + String.join(",", below));
        }
        command.addAll(ClientHost.initAdmin());
        running.put(n, new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(dir.resolve(n + ".log").toFile())).start());
    }

    String address(int n) {
        return "tcp:127.0.0.1:" + clients[n];
    }

    /** A proxy in front of all three. */
    Proxy proxy(long everyMillis) throws IOException {
        return new Proxy(everyMillis, clients[1], clients[2], clients[3]);
    }

    /** Every replica's address, as a client is given them. */
    String all() {
        return String.join(",", Replicas3.MEMBERS.stream().map(this::address).toList());
    }

    /** Every address but replica {@code n}'s. */
    String others(int n) {
        return String.join(",", Replicas3.MEMBERS.stream().filter(m -> m != n).map(this::address).toList());
    }

    private List<ProcessHandle> tree(int n) {
        Process p = running.get(n);
        List<ProcessHandle> all = new ArrayList<>(p.descendants().toList());
        all.add(p.toHandle());
        return all;
    }

    /** Kills replica {@code n}, its server and its shard, with no word to anyone. */
    void kill(int n) throws Exception {
        List<ProcessHandle> all = tree(n);
        all.forEach(ProcessHandle::destroyForcibly);
        running.remove(n);
        for (ProcessHandle p : all) {
            p.onExit().get(30, TimeUnit.SECONDS);
        }
    }

    /** Has replica {@code n} stand still, as a machine that is suspended does, or go on. */
    void pause(int n, boolean still) throws Exception {
        for (ProcessHandle p : tree(n)) {
            Still.set(p.pid(), still);
        }
    }

    /** Cuts replica {@code n} off from the others: {@code silently}, no end of a link is told. */
    void cutOff(int n, boolean silently) {
        of(n).forEach(r -> {
            r.refusing = true;
            if (silently) {
                r.stall();
            } else {
                r.cut();
            }
        });
    }

    void heal(int n) {
        of(n).forEach(r -> {
            r.refusing = false;
            r.cut();            // those that carry nothing, too: their ends connect again
        });
    }

    private List<Relay> of(int n) {
        return links.entrySet().stream().filter(l -> l.getKey().contains("" + n)).map(Map.Entry::getValue).toList();
    }

    /** Whether replica {@code n}'s port for clients accepts, which is all a proxy knows of it. */
    boolean accepts(int n) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), clients[n]), 2_000);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** The one that leads, as {@code e} is told. */
    static int leader(Engine e) {
        long until = System.nanoTime() + 30_000_000_000L;
        while (true) {
            try {
                return e.replicas().list().stream().filter(ReplicaInfo::leads).findFirst().orElseThrow().number();
            } catch (EngineException x) {
                if (System.nanoTime() > until) {
                    throw x;
                }
            }
        }
    }

    /** Waits until every replica has what the leader has, or nearly, while clients write. */
    void whole(Engine e) throws Exception {
        long until = System.nanoTime() + 60_000_000_000L;
        String last = "";
        while (System.nanoTime() < until) {
            try {
                List<ReplicaInfo> all = e.replicas().list();
                last = all.toString();
                if (all.size() == 3 && all.stream().allMatch(r -> !r.copying() && r.silent() < 500 && r.behind() < 200)) {
                    return;
                }
            } catch (EngineException x) {
                last = x.getMessage();
            }
            Thread.sleep(20);
        }
        throw new AssertionError("a replica did not catch up: " + last + "\n" + logs());
    }

    /** What they printed: the last lines of each. */
    String logs() throws IOException {
        StringBuilder all = new StringBuilder();
        for (int n : Replicas3.MEMBERS) {
            List<String> lines = Files.readAllLines(dir.resolve(n + ".log"));
            all.append("---- replica ").append(n).append('\n');
            lines.subList(Math.max(0, lines.size() - 40), lines.size()).forEach(l -> all.append(l).append('\n'));
        }
        return all.toString();
    }

    @Override
    public void close() throws Exception {
        for (int n : List.copyOf(running.keySet())) {
            kill(n);
        }
        links.values().forEach(Relay::close);
    }

    /** Suspends a process and has it go on: {@code SIGSTOP} and {@code SIGCONT}, or what Windows has for them. */
    private static final class Still {
        private static final int SUSPEND_RESUME = 0x0800;

        static void set(long pid, boolean still) throws Exception {
            if (!System.getProperty("os.name").startsWith("Windows")) {
                int status = new ProcessBuilder("kill", still ? "-STOP" : "-CONT", Long.toString(pid)).inheritIO()
                        .start().waitFor();
                if (status != 0) {
                    throw new IOException("kill answered " + status);
                }
                return;
            }
            try (Arena arena = Arena.ofConfined()) {
                Linker linker = Linker.nativeLinker();
                SymbolLookup kernel = SymbolLookup.libraryLookup("kernel32", arena);
                SymbolLookup nt = SymbolLookup.libraryLookup("ntdll", arena);
                MethodHandle open = linker.downcallHandle(kernel.findOrThrow("OpenProcess"), FunctionDescriptor.of(
                        ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
                MethodHandle close = linker.downcallHandle(kernel.findOrThrow("CloseHandle"),
                        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
                MethodHandle act = linker.downcallHandle(
                        nt.findOrThrow(still ? "NtSuspendProcess" : "NtResumeProcess"),
                        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
                MemorySegment process = (MemorySegment) open.invokeExact(SUSPEND_RESUME, 0, (int) pid);
                if (process.address() == 0) {
                    throw new IOException("process " + pid + " could not be opened");
                }
                int status = (int) act.invokeExact(process);
                int closed = (int) close.invokeExact(process);
                if (status != 0 || closed == 0) {
                    throw new IOException("process " + pid + " was not " + (still ? "suspended" : "resumed") + ": "
                            + Integer.toHexString(status));
                }
            } catch (Exception | Error e) {
                throw e;
            } catch (Throwable e) {
                throw new IOException(e);
            }
        }
    }
}
