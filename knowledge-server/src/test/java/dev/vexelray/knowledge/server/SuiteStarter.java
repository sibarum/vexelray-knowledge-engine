package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.runtime.WhenReplaced;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.runtime.api.Configuration;
import dev.vexelray.runtime.api.Provides;
import dev.vexelray.runtime.api.Setting;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The suite's files and settings, for {@link SuiteShard}: they replace {@code ShardStarter}'s, which are its defaults.
 * A suite's {@code FaultyFileIO} and settings are objects, not text, so they are handed over in this JVM under a key
 * that the runtime is launched with ({@code --suite.shard=<key>}).
 */
@Configuration
public final class SuiteStarter {

    private static final Map<String, Handed> HANDED = new ConcurrentHashMap<>();
    private static final AtomicLong NEXT = new AtomicLong();

    private record Handed(FileIO files, ShardSettings settings) {
    }

    public SuiteStarter() {
    }

    /** Hands {@code files} and {@code settings} to the next runtime launched with the key returned. */
    static String hand(FileIO files, ShardSettings settings) {
        String key = Long.toString(NEXT.incrementAndGet());
        HANDED.put(key, new Handed(files, settings));
        return key;
    }

    /** Forgets what was handed under {@code key}, once its runtime has started or failed to. */
    static void forget(String key) {
        HANDED.remove(key);
    }

    private static Handed handed(String key) {
        Handed h = HANDED.get(key);
        if (h == null) {
            throw new IllegalStateException("nothing was handed to the suite's shard under '" + key + "'");
        }
        return h;
    }

    /** This process holds other replicas too, so it does not end with one: the test stops it, and starts it again. */
    @Provides
    public WhenReplaced whenReplaced() {
        return why -> { };
    }

    @Provides
    public FileIO files(@Setting(value = "suite.shard", def = "") String key) {
        return handed(key).files();
    }

    @Provides
    public ShardSettings settings(@Setting(value = "suite.shard", def = "") String key) {
        return handed(key).settings();
    }
}
