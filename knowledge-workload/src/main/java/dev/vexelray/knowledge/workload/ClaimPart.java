package dev.vexelray.knowledge.workload;

import dev.vexelray.knowledge.api.Claim;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.WriteRefused;

import java.util.List;
import java.util.TreeMap;

/**
 * Priority transactions from an application's own process (slice 6 plan §1 item 10): one that stays open past the
 * commit deadline of its server, and one whose process is killed while it holds its claims.
 */
final class ClaimPart {

    static final TableDef ACCOUNT = TableDef.builder("account")
            .column("n", ColumnType.INT4).notNull()
            .column("balance", ColumnType.INT8).notNull()
            .build();
    static final int ACCOUNTS = 20;
    static final int CLAIMED = 5;

    /** How long the priority transaction stays open: past three times the deadline the tests give their servers. */
    static final long OPEN_MILLIS = 1_800;

    private ClaimPart() {
    }

    static String phase(Engine e, String phase) {
        return switch (phase) {
            case "1" -> outlive(e);
            case "hold" -> hold(e);
            case "2" -> released(e);
            default -> throw new IllegalArgumentException("the claims part has no phase " + phase);
        };
    }

    /**
     * A priority transaction claims five accounts, and stays open while others write: each write to a claimed account
     * is refused, naming the claim, and every other goes on. Then it commits. Answers how a normal transaction, opened
     * and closed with it, ended.
     */
    private static String outlive(Engine e) {
        ok(e.ddl(Ddl.createTable(ACCOUNT)));
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            for (int i = 0; i < ACCOUNTS; i++) {
                t.insert("account", Row.of(i, 100L));
            }
            ok(t.commit(CommitOptions.none()));
        }
        List<Id> ids = accounts(e);
        List<Id> claimed = ids.subList(0, CLAIMED);
        int refused = 0;
        int written = 0;
        try (Txn late = e.begin(TxnOptions.snapshot());
             Txn t = e.begin(TxnOptions.snapshot().withPriority(Claim.rows("account", claimed)))) {
            late.update("account", ids.getLast(), Row.of(ACCOUNTS - 1, 1L));
            long end = System.nanoTime() + OPEN_MILLIS * 1_000_000;
            for (int i = 0; System.nanoTime() < end; i++) {
                int n = i % (ACCOUNTS - 1);                 // not the last, which the late one writes
                Outcome o = set(e, ids.get(n), n, 200L + i);
                if (n < CLAIMED) {
                    if (!(o instanceof Outcome.Claimed c) || c.rows().isEmpty()) {
                        throw new IllegalStateException("a write to a claimed account ended with " + o);
                    }
                    refused++;
                } else {
                    ok(o);
                    written++;
                }
            }
            for (int n = 0; n < CLAIMED; n++) {
                t.update("account", ids.get(n), Row.of(n, 1_000L));
            }
            ok(t.commit(CommitOptions.none()));
            if (refused < CLAIMED || written < ACCOUNTS) {
                throw new IllegalStateException(refused + " refused and " + written + " written: too few to show it");
            }
            for (int n = 0; n < CLAIMED; n++) {
                expect(e, ids.get(n), 1_000L);
                ok(set(e, ids.get(n), n, 1_001L));          // the claims ended with it
            }
            return late.commit(CommitOptions.none()).getClass().getSimpleName();
        }
    }

    /** Claims every account and holds them, until the process is killed. */
    private static String hold(Engine e) {
        try (Txn t = e.begin(TxnOptions.snapshot().withPriority(Claim.table("account")))) {
            Outcome o = set(e, accounts(e).getFirst(), 0, 5L);
            if (!(o instanceof Outcome.Claimed)) {
                throw new IllegalStateException("a write to a claimed table ended with " + o);
            }
            t.update("account", accounts(e).getFirst(), Row.of(0, 6L));
            t.snapshot();
            System.out.println("holding");
            System.out.flush();
            while (true) {
                Thread.sleep(1_000);
            }
        } catch (InterruptedException x) {
            throw new IllegalStateException(x);
        }
    }

    /** What the priority transaction committed is there, nothing of one that was killed is, and no claim stands. */
    private static String released(Engine e) {
        List<Id> ids = accounts(e);
        for (int n = 0; n < CLAIMED; n++) {
            expect(e, ids.get(n), 1_001L);
        }
        long end = System.nanoTime() + 30_000_000_000L;     // a lost link is noticed in a moment, not at once
        for (Outcome o; (o = set(e, ids.getFirst(), 0, 1_001L)) instanceof Outcome.Claimed; ) {
            if (System.nanoTime() > end) {
                throw new IllegalStateException("still claimed: " + o);
            }
        }
        for (int n = 0; n < CLAIMED; n++) {
            ok(set(e, ids.get(n), n, 1_001L));
        }
        return Integer.toString(ids.size());
    }

    private static Outcome set(Engine e, Id id, int n, long balance) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.update("account", id, Row.of(n, balance));
            return t.commit(CommitOptions.none());
        } catch (WriteRefused r) {
            return r.outcome();
        }
    }

    private static void expect(Engine e, Id id, long balance) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            Row r = t.get("account", id).orElseThrow();
            if (!r.get(1).equals(balance)) {
                throw new IllegalStateException("account " + r.get(0) + " has " + r.get(1) + ", not " + balance);
            }
        }
    }

    /** The accounts' IDs, by their numbers. */
    private static List<Id> accounts(Engine e) {
        TreeMap<Integer, Id> out = new TreeMap<>();
        try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor c = t.scan("account")) {
            while (c.next()) {
                out.put((Integer) c.row().get(0), c.id());
            }
        }
        if (out.size() != ACCOUNTS) {
            throw new IllegalStateException(out.size() + " accounts, not " + ACCOUNTS);
        }
        return List.copyOf(out.values());
    }

    static void ok(Outcome o) {
        if (!o.committed()) {
            throw new IllegalStateException("did not commit: " + o);
        }
    }
}
