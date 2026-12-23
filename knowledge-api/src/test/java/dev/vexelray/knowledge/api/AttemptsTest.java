package dev.vexelray.knowledge.api;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** What {@link Engine#run} makes of each way a commit can end, over an engine that answers as it is told to. */
final class AttemptsTest {

    static final Outcome DONE = new Outcome.Committed(new Timestamp(5, 0));

    /** What each commit is answered with, and each settling after: an outcome, or what it throws. */
    final ArrayDeque<Object> commits = new ArrayDeque<>();
    final ArrayDeque<Object> settles = new ArrayDeque<>();
    final List<String> asked = new ArrayList<>();
    int runs;

    static Object given(ArrayDeque<Object> from) {
        Object o = from.size() > 1 ? from.removeFirst() : from.getFirst();
        if (o instanceof RuntimeException x) {
            throw x;
        }
        return o;
    }

    Engine engine() {
        Txn txn = (Txn) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Txn.class}, (p, m, a) -> {
            if (m.getName().equals("commitAsync")) {
                asked.add("commit " + ((CommitOptions) a[0]).idempotencyKey()[0]);
                try {
                    return CompletableFuture.completedFuture((Outcome) given(commits));
                } catch (EngineException x) {
                    return CompletableFuture.failedFuture(x);
                }
            }
            return null;
        });
        return (Engine) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Engine.class}, (p, m, a) -> {
            if (m.getName().equals("settle")) {
                asked.add("settle " + ((byte[]) a[0])[0]);
                return given(settles);
            }
            return txn;
        });
    }

    int run(Duration within) {
        byte[] key = new byte[1];
        return Attempts.run(engine(), RunOptions.snapshot().within(within), () -> {
            key[0]++;
            return key.clone();
        }, t -> ++runs);
    }

    static NotLeader doubt() {
        return new NotLeader("the lead is over", true);
    }

    @Test
    void aCommitInDoubtIsSettledUntilSomeoneKnows() {
        commits.add(doubt());
        settles.addAll(List.of(new NotLeader("nobody leads", false), doubt(), Optional.of(DONE)));
        assertEquals(1, run(Duration.ofSeconds(30)), "it was committed, so it is not run again");
        assertEquals(List.of("commit 1", "settle 1", "settle 1", "settle 1"), asked);
    }

    @Test
    void oneThatWasNotAppliedIsRunAgainUnderANewKey() {
        commits.addAll(List.of(doubt(), new NotLeader("it was not sent", false), new SessionLost("not applied"),
                new Outcome.Conflict(List.of(), Timestamp.ZERO), new Outcome.DeadlineExceeded(),
                new Outcome.Duplicate(DONE)));
        settles.add(Optional.empty());
        assertEquals(6, run(Duration.ofSeconds(30)));
        assertEquals(List.of("commit 1", "settle 1", "commit 2", "commit 3", "commit 4", "commit 5", "commit 6"), asked);
    }

    @Test
    void oneThatMayHaveBeenAppliedIsNeverRunAgain() {
        commits.add(doubt());
        settles.add(new NotLeader("nobody leads", false));
        assertThrows(OutcomeUnknown.class, () -> run(Duration.ofMillis(100)));
        assertEquals(1, runs);
        commits.clear();
        commits.add(new OutcomeUnknown("sent too long ago"));
        assertThrows(OutcomeUnknown.class, () -> run(Duration.ofSeconds(30)));
        assertEquals(2, runs);
    }

    @Test
    void itGivesUpInTimeAndSaysWhy() {
        commits.add(new Outcome.Conflict(List.of("item 7"), Timestamp.ZERO));
        EngineException x = assertThrows(EngineException.class, () -> run(Duration.ofMillis(50)));
        assertEquals(true, x.getMessage().contains("nothing of it was applied") && x.getMessage().contains("item 7"),
                x.getMessage());
        commits.clear();
        commits.add(new Outcome.ConstraintViolated("unique"));
        runs = 0;
        assertThrows(WriteRefused.class, () -> run(Duration.ofSeconds(30)));
        assertEquals(1, runs);
    }
}
