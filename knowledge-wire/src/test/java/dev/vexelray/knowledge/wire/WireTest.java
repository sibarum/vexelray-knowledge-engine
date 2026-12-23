package dev.vexelray.knowledge.wire;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.query.QueryResult;
import org.junit.jupiter.api.Test;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.SchemaInfo;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The wire's records (slice 5 plan §8): each round-trips through its codec, each has the compatibility mode C-15 rules,
 * every record that crosses the link is listed, a payload of the last build that wrote the golden files still reads,
 * and a page fits a frame whatever its rows (G4).
 */
final class WireTest {

    // The generated codecs, reached by name. Test code only: the wire's main code names each codec it uses.

    static Class<?> codec(Class<?> record) {
        try {
            return Class.forName(record.getName() + "Intrabuf");
        } catch (ClassNotFoundException e) {
            throw new AssertionError(record + " has no codec", e);
        }
    }

    static byte[] toBytes(Record r) {
        try {
            return (byte[]) codec(r.getClass()).getMethod("toBytes", r.getClass()).invoke(null, r);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    static Object fromBytes(Class<?> record, byte[] bytes) {
        try {
            return codec(record).getMethod("fromBytes", byte[].class).invoke(null, (Object) bytes);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw new AssertionError(record.getSimpleName() + " does not read: " + e.getCause(), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    static SchemaInfo schema(Class<?> record) {
        try {
            return (SchemaInfo) codec(record).getField("SCHEMA").get(null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void everyRecordRoundTripsThroughItsCodec() {
        for (Record r : Samples.messages()) {
            Object back = fromBytes(r.getClass(), toBytes(r));
            assertTrue(Samples.same(r, back), r.getClass().getSimpleName() + ": " + r + " came back " + back);
        }
    }

    @Test
    void theSamplesAreOneOfEachRecordThatCrosses() {
        List<Class<?>> sampled = Samples.messages().stream().<Class<?>>map(Record::getClass).toList();
        List<Class<?>> listed = new ArrayList<>(Wire.UP);
        listed.addAll(Wire.DOWN);
        listed.addAll(Wire.PEERS);
        assertEquals(listed, sampled);
    }

    @Test
    void requestsAreBackwardAndRepliesAndFeedsFull() {
        for (Class<?> c : Wire.UP) {
            assertEquals(Compat.BACKWARD, schema(c).compat(), c.getSimpleName());
            assertTrue(schema(c).name().equals("knowledge.wire." + c.getSimpleName()), schema(c).name());
        }
        for (List<Class<? extends Record>> both : List.of(Wire.DOWN, Wire.PEERS)) {
            for (Class<?> c : both) {
                assertEquals(Compat.FULL, schema(c).compat(), c.getSimpleName());
                assertTrue(schema(c).name().equals("knowledge.wire." + c.getSimpleName()), schema(c).name());
            }
        }
    }

    /** The module's compiled records: every one with a topic crosses, listed; every other is a part of one, FULL. */
    @Test
    void everyRecordWithATopicIsListedAndEveryPartIsFull() throws IOException {
        Path classes = Path.of("target", "classes", "dev", "vexelray", "knowledge", "wire");
        Set<Class<?>> listed = new HashSet<>(Wire.UP);
        listed.addAll(Wire.DOWN);
        listed.addAll(Wire.PEERS);
        int seen = 0;
        try (Stream<Path> files = Files.list(classes)) {
            for (Path f : files.filter(p -> p.toString().endsWith("Intrabuf.class")).toList()) {
                String simple = f.getFileName().toString().replace("Intrabuf.class", "");
                Class<?> record;
                try {
                    record = Class.forName("dev.vexelray.knowledge.wire." + simple);
                } catch (ClassNotFoundException e) {
                    throw new AssertionError(e);
                }
                seen++;
                boolean crosses = Stream.of(record.getFields()).anyMatch(x -> x.getName().equals("TOPIC"));
                if (crosses) {
                    assertTrue(listed.contains(record), simple + " has a topic but is not in Wire.UP, DOWN or PEERS");
                } else {
                    assertEquals(Compat.FULL, schema(record).compat(), simple + " is part of requests and replies");
                }
            }
        }
        assertTrue(seen > listed.size(), "the compiled records were found: " + seen);
    }

    // ---- C-15: a payload from the previous build reads ---------------------------------------------------------

    static final Path GOLDEN = Path.of("src", "test", "resources", "golden");

    /**
     * Each record's payload, as the build that last wrote the golden files encoded it, decodes to the same sample. A
     * dev build refuses a payload whose structure differs ({@code SNAPSHOT_DRIFT}), so a changed record fails here
     * until its golden file is written again on purpose: {@code mvn test -pl knowledge-wire -Dwire.golden=write}.
     * Which builds must read each other after a release waits for the first release (C-15).
     */
    @Test
    void aPayloadFromThePreviousBuildReads() throws IOException {
        boolean write = "write".equals(System.getProperty("wire.golden"));
        if (write) {
            Files.createDirectories(GOLDEN);
        }
        for (Record r : Samples.messages()) {
            Path file = GOLDEN.resolve(r.getClass().getSimpleName() + ".ibuf");
            if (write) {
                Files.write(file, toBytes(r));
            } else if (!Files.exists(file)) {
                fail(file + " is missing; write the golden files with -Dwire.golden=write");
            }
            Object back = fromBytes(r.getClass(), Files.readAllBytes(file));
            assertTrue(Samples.same(r, back), r.getClass().getSimpleName() + " read as " + back);
        }
    }

    // ---- G4: what fits a frame ----------------------------------------------------------------------------------

    static final List<ColumnType> MEMBER = List.of(ColumnType.TEXT, ColumnType.INT4, ColumnType.ID,
            ColumnType.TEXT_ARRAY);

    static QueryResult result(List<ColumnType> types, List<Row> rows) {
        List<String> columns = new ArrayList<>();
        for (int i = 0; i < types.size(); i++) {
            columns.add("c" + i);
        }
        return new QueryResult(columns, types, rows, List.of(), Map.of(), null);
    }

    static int frame(Page p) {
        return toBytes(p).length;
    }

    /** C-14's page of a thousand ordinary rows is a small fraction of a frame. */
    @Test
    void aPageOfAThousandOrdinaryRowsIsFarUnderAFrame() {
        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < Wire.PAGE_ROWS; i++) {
            rows.add(Row.of("member number " + i, 20 + i % 60, Samples.ID, List.of("a", "bb", "ccc")));
        }
        List<Page> pages = Specs.pages(1, 1, result(MEMBER, rows), Wire.PAGE_ROWS, id -> MEMBER);
        assertEquals(1, pages.size());
        assertEquals(Wire.PAGE_ROWS, pages.getFirst().rows().size());
        int bytes = frame(pages.getFirst());
        assertTrue(bytes < Wire.MAX_FRAME / 500, "a thousand rows of about 60 bytes: " + bytes + " bytes");
        assertEquals(rows, Specs.result(pages).rows());
    }

    /**
     * A thousand rows of a megabyte would be a gigabyte. Pages of large rows stop at {@link Wire#PAGE_BYTES}, and the
     * worst page, just under the budget and then the largest row a commit can write (16 MiB), still fits a frame.
     */
    @Test
    void pagesOfLargeRowsStopAtTheByteBudgetAndTheWorstFitsAFrame() {
        List<ColumnType> blob = List.of(ColumnType.BYTES);
        int mib = 1 << 20;
        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            rows.add(Row.of((Object) new byte[mib - 64]));
        }
        rows.add(Row.of((Object) new byte[16 * mib - 256]));
        rows.add(Row.of((Object) new byte[mib]));
        List<Page> pages = Specs.pages(1, 1, result(blob, rows), Wire.PAGE_ROWS, id -> blob);
        assertEquals(2, pages.size(), "the 16 MiB row ends the first page");
        assertEquals(16, pages.getFirst().rows().size());
        int worst = frame(pages.getFirst());
        assertTrue(worst > Wire.PAGE_BYTES && worst < Wire.MAX_FRAME, "the worst page: " + worst + " bytes");
        assertEquals(rows.size(), Specs.result(pages).rows().size());
    }
}
