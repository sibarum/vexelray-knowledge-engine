package dev.vexelray.knowledge.api;

import java.util.List;

/**
 * How a commit ended (slice 1 plan §6). Every commit gets exactly one, and a failure is always reported, never silent.
 */
public sealed interface Outcome {

    /** Whether the transaction's writes are committed. A duplicate of a committed commit counts. */
    boolean committed();

    /**
     * Committed, durably, at {@code commitTs}.
     *
     * @param commitTs the commit timestamp: every write of the transaction is a version at it
     */
    record Committed(Timestamp commitTs) implements Outcome {
        @Override
        public boolean committed() {
            return true;
        }
    }

    /**
     * Refused: a row it writes has a version committed after its snapshot (architecture.md §6.4). Retrying, with a
     * fresh snapshot, is the client's job.
     *
     * @param rows   the rows or index entries in conflict, described
     * @param winner the commit timestamp of the version it lost to
     */
    record Conflict(List<String> rows, Timestamp winner) implements Outcome {
        public Conflict {
            rows = List.copyOf(rows);
        }

        @Override
        public boolean committed() {
            return false;
        }
    }

    /**
     * Refused: a priority transaction has claimed a row it writes (architecture.md §7.3). Unlike a {@link Conflict},
     * retrying at once cannot help: the claim stands until that transaction ends. In an open transaction the write call
     * throws it, as {@link WriteRefused}; it is the outcome of a commit whose rows were claimed after it wrote them, and
     * of a micro-commit.
     *
     * @param rows  the claimed rows or index entries, described
     * @param since when the earliest of those claims was made
     */
    record Claimed(List<String> rows, Timestamp since) implements Outcome {
        public Claimed {
            rows = List.copyOf(rows);
        }

        @Override
        public boolean committed() {
            return false;
        }
    }

    /** Refused: it arrived at or after its deadline, snapshot + X (architecture.md §6.3). A priority transaction has none. */
    record DeadlineExceeded() implements Outcome {
        @Override
        public boolean committed() {
            return false;
        }
    }

    /**
     * Refused: it would break a constraint, such as a unique index.
     *
     * @param constraint which, and how
     */
    record ConstraintViolated(String constraint) implements Outcome {
        @Override
        public boolean committed() {
            return false;
        }
    }

    /**
     * Refused: a vector it writes was computed from sources its entity no longer has, or the entity is gone
     * (architecture.md §5.5). Nothing is to be retried: the entity, if it still exists, is handed out again with what it
     * holds now. Only {@link Write#embed} ends so.
     *
     * @param rows the entities, described
     */
    record Stale(List<String> rows) implements Outcome {
        public Stale {
            rows = List.copyOf(rows);
        }

        @Override
        public boolean committed() {
            return false;
        }
    }

    /**
     * A retry of a commit whose idempotency key was already decided within the window: nothing was done again, and
     * this is how the first one ended.
     *
     * @param original the first one's outcome
     */
    record Duplicate(Outcome original) implements Outcome {
        @Override
        public boolean committed() {
            return original.committed();
        }
    }
}
