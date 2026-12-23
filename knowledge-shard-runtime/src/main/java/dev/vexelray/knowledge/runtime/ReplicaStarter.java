package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.storage.store.Replicas;
import dev.vexelray.knowledge.storage.store.VersionStore;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.knowledge.txn.Wakeup;
import dev.vexelray.runtime.api.Configuration;
import dev.vexelray.runtime.api.Default;
import dev.vexelray.runtime.api.Provides;
import dev.vexelray.runtime.api.Setting;

import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * What makes a runtime's shard one of several replicas (slice 7 plan §6.5), for it to list beside {@link ShardStarter}:
 * the shard, opened as its store was formed, and the {@link Replicator}. The entry that lists it declares the two ends:
 * {@code @Accept(name = "peers")}, where the replicas with higher numbers connect, and {@code @Connect(name = "below",
 * to = "peers", many = true)} to those with lower ones (N-15).
 *
 * <p>A store that was never formed, or formed as the only replica, is opened as ever, and the ends go unused.
 */
@Configuration(daemons = Replicator.class)
public final class ReplicaStarter {

    /** What to do about a store that may not run, in every message that says one may not. */
    static final String TOOL = " With every replica stopped, run the server on each of their directories with"
            + " --replicas=show --knowledge.dir=<directory>. On the one furthest along, form them again with"
            + " --replicas=form --knowledge.dir=<directory> --members=1,2,3, giving the lines of the others as"
            + " --of=\"<line>\". Copy its directory to every machine, and give each copy its number with --replicas=adopt"
            + " --knowledge.dir=<directory> --self=<number>. Then start them.";

    public ReplicaStarter() {
    }

    @Provides
    public ReplicaLinks links(@Setting(value = "knowledge.replica.key.file", def = "") String keyFile) {
        return new ReplicaLinks(keyFile.isBlank() ? null : PeerKey.read(keyFile));
    }

    @Provides
    @Default
    public WhenReplaced whenReplaced() {
        return why -> {
            throw new StoreReplaced(why);
        };
    }

    /**
     * The shard, opened and recovered here, before any daemon is built (R-8): as the only replica, or as the one its
     * store says. Refuses, saying why and what to do, a store that is not what the settings expect.
     */
    @Provides
    public Shard shard(FileIO files, ShardSettings settings, Wakeup wakeup, ReplicaLinks links, StoreLock lock,
                       @Setting(value = "accept.peers.address", def = "") String accept,
                       @Setting(value = "connect.below.addresses", def = "") String below,
                       @Setting(value = "knowledge.listen.plaintext", def = "false") boolean plaintext) {
        try {
            Replicas of = VersionStore.replicas(files);
            // An end inside this process is only a way not to listen on a port, as an embedded server does.
            boolean meant = links.key != null || !accept.isBlank() && !accept.startsWith("local:") || !below.isBlank();
            mayStart(VersionStore.isEmpty(files), of, meant, links.key != null);
            if (of == null || of.members().size() == 1) {
                return Shard.open(files, settings, wakeup);
            }
            if (!plaintext) {
                inClear(accept);
                for (String a : below.split(",")) {
                    inClear(a.strip());
                }
            }
            long seed = System.nanoTime() ^ of.forming().getLeastSignificantBits() ^ (long) of.self() << 48;
            return Shard.openReplica(files, settings, wakeup, links, Replicator::millis, seed);
        } catch (IOException e) {
            throw new UncheckedIOException("could not open the shard", e);
        }
    }

    /**
     * Refuses a store that is not one of several replicas where the settings say that it is, and the other way round.
     *
     * @param empty whether there is no store at all
     * @param of    how the store was formed, if it was
     * @param meant whether any setting is given that only one of several replicas has
     */
    static void mayStart(boolean empty, Replicas of, boolean meant, boolean key) {
        boolean several = of != null && of.members().size() > 1;
        if (!several && meant) {
            throw new IllegalStateException((empty
                    ? "this is to be one of several replicas, and its directory is empty. If its disk was replaced, it"
                    + " must not begin again by itself: it has forgotten what it acknowledged, and the others would count"
                    + " on it. The others go on without it, as long as a majority of them runs."
                    : of == null
                    ? "this is to be one of several replicas, and its store was never formed as one."
                    : "this is to be one of several replicas, and its store was formed as the only one.") + TOOL);
        }
        if (several && of.self() == 0) {
            throw new IllegalStateException("this store was formed as one of replicas " + of.members()
                    + ", and has not been told which. Give it its number, another for each copy, with --replicas=adopt"
                    + " --knowledge.dir=<directory> --self=<number>.");
        }
        if (several && !key) {
            throw new IllegalStateException("this store is replica " + of.self() + " of " + of.members()
                    + ", and has no key to show the others: give every replica a file with the same random text of "
                    + PeerKey.LEAST + " characters or more, in the setting knowledge.replica.key.file.");
        }
    }

    private static void inClear(String address) {
        if (!SessionsStarter.loopbackOrLocal(address)) {
            throw new IllegalStateException("the replicas would talk through " + address + ", in clear: links are not"
                    + " encrypted yet, and these carry the whole database, passwords' verifiers included. Give loopback"
                    + " addresses that lead through a tunnel between the machines, or set knowledge.listen.plaintext=true"
                    + " to accept it (slice 7, N-14).");
        }
    }
}
