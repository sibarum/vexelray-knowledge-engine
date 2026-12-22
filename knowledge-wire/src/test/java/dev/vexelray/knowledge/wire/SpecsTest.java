package dev.vexelray.knowledge.wire;

import dev.vexelray.knowledge.api.Claim;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Definitions;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.WriteRefused;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.vector.Embedded;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.encoding.MalformedException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The engine's values to the wire's records and back (slice 5 plan §8): each comes back equal, through the record's
 * bytes as it would cross a link; and a malformed record is refused, not half-read.
 */
final class SpecsTest {

    /** Through bytes and back, as across a link. */
    @SuppressWarnings("unchecked")
    static <R extends Record> R across(R r) {
        return (R) WireTest.fromBytes(r.getClass(), WireTest.toBytes(r));
    }

    @Test
    void definitionsComeBackEqual() {
        Definitions d = new Definitions(List.of(Samples.CLUB, Samples.MEMBER, Samples.FOLLOWS), List.of(Samples.GRAPH),
                List.of(Samples.SPACE));
        assertEquals(d, Specs.definitions(across(Specs.register(1, 500, d))));
        for (TableDef t : d.tables()) {
            assertEquals(t, Specs.table(across(new Described(1, Specs.table(t), null, null)).table()));
        }
    }

    @Test
    void everySchemaChangeComesBackEqual() {
        for (Ddl ddl : Samples.DDLS) {
            assertEquals(ddl, Specs.ddl(across(Specs.alter(1, 500, ddl))));
        }
    }

    @Test
    void aRowOfEveryTypeComesBackEqual() {
        Row back = Specs.row(across(new Got(1, Samples.rowBytes())).row());
        assertEquals(Samples.ROW, back);
        assertEquals(Samples.ALL_TYPES, Specs.types(Samples.rowBytes().types()));
        assertEquals(null, Specs.row(across(new Got(1, null)).row()), "no row");
    }

    @Test
    void everyKeyRangeComesBackEqual() {
        for (KeyRange r : Samples.RANGES) {
            RangeSpec s = across(new ScanIndex(1, 500, 2, 3, 10, "i", Specs.range(r, Samples.INDEX))).range();
            assertEquals(r, Specs.range(s));
        }
    }

    @Test
    void everyOutcomeComesBackEqual() {
        for (Outcome o : Samples.OUTCOMES) {
            assertEquals(o, Specs.outcome(across(new Ended(1, Specs.outcome(o))).outcome()));
        }
    }

    @Test
    void plansAuditsVectorsAndIdsComeBackEqual() {
        assertEquals(Samples.PLAN, Specs.plan(across(new Planned(1, Specs.plan(Samples.PLAN))).plan()));
        assertEquals(Samples.AUDIT, Specs.audit(Specs.audit(Samples.AUDIT)));
        for (Vec v : Samples.VECS) {
            Optional<Embedded> e = Optional.of(new Embedded(v, "why", false));
            assertEquals(e, Specs.embedded(across(Specs.vectorFound(1, e))));
        }
        assertEquals(Optional.empty(), Specs.embedded(across(Specs.vectorFound(1, Optional.empty()))));
        List<Id> ids = List.of(Samples.ID, Samples.ID2);
        assertEquals(ids, Specs.idsOf(across(new IdBlock(1, "member", Specs.ids(ids))).ids()));
    }

    @Test
    void aWriteRefusedComesBackWithWhatRefusedIt() {
        for (Outcome o : List.of(new Outcome.Stale(List.of("member " + Samples.ID)),
                new Outcome.Claimed(List.of("member " + Samples.ID), Samples.TS),
                new Outcome.Conflict(List.of("member " + Samples.ID), Samples.TS))) {
            WriteRefused x = new WriteRefused(o);
            WriteRefused back = assertInstanceOf(WriteRefused.class, Specs.exception(across(Specs.refused(1, x))));
            assertEquals(o, back.outcome());
            assertEquals(x.getMessage(), back.getMessage());
        }
    }

    @Test
    void beginAndCommitOptionsComeBackEqual() {
        for (TxnOptions o : List.of(TxnOptions.snapshot(), TxnOptions.readCommitted(),
                TxnOptions.trustedAt(Samples.TS), TxnOptions.snapshot().withPriority(),
                TxnOptions.snapshot().withPriority(Claim.rows("member", Samples.ID, Samples.ID2), Claim.table("club"),
                        Claim.subtree("club", Samples.ID)))) {
            Begin b = across(Specs.begin(1, 500, 2, o, Samples.TS));
            assertEquals(o, Specs.options(b));
            assertEquals(Samples.TS, Specs.timestamp(b.floor()));
        }
        CommitOptions c = new CommitOptions(Samples.KEY, Samples.TS);
        assertEquals(c, Specs.options(across(Specs.commit(1, 500, 2, c, Samples.KEY, true))));
    }

    @Test
    void aQueryResultComesBackFromItsPages() {
        List<ColumnType> types = List.of(ColumnType.TEXT, ColumnType.INT4);
        List<Row> rows = new ArrayList<>();
        List<Id> ids = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            rows.add(Row.of("r" + i, i % 3 == 0 ? null : i));
            ids.add(Id.of(1_765_000_000_000L + i, 42, 1, i));
        }
        Map<Id, Row> fetched = new LinkedHashMap<>();
        fetched.put(Samples.ID, Row.of("club one"));
        QueryResult r = new QueryResult(List.of("name", "age"), types, rows, ids, fetched, Samples.AUDIT);
        List<Page> pages = Specs.pages(1, 3, r, 10, id -> List.of(ColumnType.TEXT)).stream()
                .map(SpecsTest::across).toList();
        assertEquals(3, pages.size());
        assertEquals(List.of(false, false, true), pages.stream().map(Page::last).toList());
        assertEquals(r, Specs.result(pages));

        QueryResult empty = new QueryResult(List.of("name"), List.of(ColumnType.TEXT), List.of(), List.of(), Map.of(),
                null);
        List<Page> one = Specs.pages(1, 3, empty, 10, id -> List.of());
        assertEquals(1, one.size(), "an empty result is one last page");
        assertEquals(empty, Specs.result(one));
    }

    @Test
    void aMalformedRecordIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> Specs.ddl(new Alter(1, 500, "nope", null, null, null, 0,
                null, null, null, null, null)));
        assertThrows(IllegalArgumentException.class, () -> Specs.ddl(new Alter(1, 500, "dropTable", null, null, null,
                0, null, null, null, null, null)), "a part missing");
        assertThrows(IllegalArgumentException.class, () -> Specs.row(new RowBytes(new byte[]{99}, new byte[0])));
        assertThrows(MalformedException.class, () -> Specs.row(new RowBytes(Specs.types(List.of(ColumnType.INT4)),
                new byte[]{1, 2})));
        assertThrows(MalformedException.class, () -> Specs.id(new byte[11]));
        assertThrows(IllegalArgumentException.class, () -> Specs.outcome(new OutcomeSpec("duplicate", null,
                List.of(), null, null)));
        assertThrows(IllegalArgumentException.class, () -> Specs.range(new RangeSpec("equal", null, false, null, false,
                null)));
        assertThrows(IllegalArgumentException.class, () -> Specs.range(KeyRange.equal("a", 1, 2), Samples.INDEX),
                "more values than the index has columns");
        assertArrayEquals(new byte[0], new Inserted(1, new byte[0]).rowId());
    }
}
