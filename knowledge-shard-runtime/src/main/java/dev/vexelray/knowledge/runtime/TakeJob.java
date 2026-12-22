package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.vector.EmbedWork;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.wire.Specs;
import dev.vexelray.knowledge.wire.Wire;
import dev.vexelray.knowledge.wire.WorkList;
import dev.vexelray.knowledge.wire.WorkSpec;
import dev.vexelray.runtime.api.Job;
import dev.vexelray.runtime.api.Local;

import java.util.ArrayList;
import java.util.List;

/**
 * Hands out embedding work on the runtime's job pool (slice 6 plan §6.8), not on the {@link Sessions} thread: under row
 * security it may read many entities that the role does not reach before it finds one that it does. It stops once the
 * sources pass a page, so that nothing leased is left out of the frame it goes in.
 */
@Job
public final class TakeJob {

    private final Shard shard;

    public TakeJob(@Local Shard shard) {
        this.shard = shard;
    }

    public TakeRan run(RunTake r) {
        try {
            List<WorkSpec> out = new ArrayList<>();
            for (EmbedWork w : shard.take(r.space(), r.n(), r.role(), Wire.PAGE_BYTES)) {
                out.add(Specs.work(w, types(r.space(), w.table())));
            }
            return new TakeRan(r.peer(), new WorkList(r.id(), out), null);
        } catch (RuntimeException e) {
            return new TakeRan(r.peer(), null, Specs.refused(r.id(), e));
        }
    }

    /** The types of the version's sources in {@code table}. */
    private List<ColumnType> types(String space, String table) {
        EmbeddingDef e = shard.embedding(space).orElseThrow(() -> new EngineException("no embedding " + space));
        TableDef t = shard.table(table).orElseThrow(() -> new EngineException("table " + table + " does not exist"));
        return e.sources().stream().map(s -> t.columns().get(t.columnIndex(s)).type()).toList();
    }
}
