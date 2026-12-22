package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Timestamp;

import java.util.List;

/**
 * A priority transaction asking for claims, all or none (slice 6 plan §6.2): the model's {@code claim} action
 * ({@code proofs/KnowledgeProofs/Model.lean}).
 *
 * @param owner    the transaction, by an id no other has: never 0
 * @param snapshot the snapshot it reads at, which nothing it asks for may have changed since; or {@code null} as it
 *                 begins, when its snapshot is taken after the grant
 * @param stamp    the clock when it asked, which ranks it among the claims of one batch
 * @param wants    what it asks for
 */
public record ClaimRequest(long owner, Timestamp snapshot, Timestamp stamp, List<Want> wants)
        implements Sequencer.Work {

    public ClaimRequest {
        if (owner == 0) {
            throw new IllegalArgumentException("0 is no transaction's id");
        }
        wants = List.copyOf(wants);
    }

    /** What a claim is for. */
    public enum Kind {
        /** Keys its owner will write. Overlaps no other owner's claim. */
        WRITE,
        /** Keys its owner only relies on. May overlap other holds. */
        HOLD
    }

    /** One claim asked for: a key or a range, and what for. */
    public record Want(CommitRequest.ReadItem item, Kind kind) {
    }

    /** How a request for claims ended. */
    public sealed interface Grant {

        /**
         * All of them granted.
         *
         * @param at the clock at the grant: at or above every commit decided before it
         */
        record Granted(Timestamp at) implements Grant {
        }

        /**
         * None of them granted.
         *
         * @param why {@link Outcome.Claimed} if another transaction's claims are in the way, {@link Outcome.Conflict}
         *            if something asked for changed after the snapshot
         */
        record Refused(Outcome why) implements Grant {
        }
    }

    @Override
    public boolean priority() {
        return true;
    }

    @Override
    public boolean trusted() {
        return false;
    }

    @Override
    public long txnId() {
        return owner;
    }
}
