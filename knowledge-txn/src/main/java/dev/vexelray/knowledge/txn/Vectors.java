package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.vector.Embedded;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.RowCodec;
import dev.vexelray.knowledge.vector.Elements;
import dev.vexelray.knowledge.vector.Scoring;
import dev.vexelray.knowledge.vector.XxHash64;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A space's vector rows (slice 4 plan §4, §7.3): columns {@code vec}, {@code coef}, {@code instruction} and
 * {@code digest}, as {@link EmbeddingDef#storageTable} defines them.
 *
 * <p><b>The source digest</b>, format 1, is XXH64 (seed 0) of: the byte 1; the entity's source columns, in the space's
 * order, encoded as one row by {@link RowCodec} with their types in the entity's table; then the byte 0 for no
 * instruction, or the byte 1 and the instruction in UTF-8. It changes when a source or the instruction does, and
 * not when any other column does.
 */
final class Vectors {

    static final int VEC = 0;
    static final int COEF = 1;
    static final int INSTRUCTION = 2;
    static final int DIGEST = 3;
    private static final int DIGEST_FORMAT = 1;

    private Vectors() {
    }

    /** The vector row of {@code vec} for an entity of {@code entity} stored as {@code row}. */
    static Row row(EmbeddingDef space, TableDef entity, Row row, Vec vec, String instruction) {
        return Row.of(Elements.encode(vec), (double) Scoring.coefficient(vec), instruction,
                digest(space, entity, row, instruction));
    }

    /** The source digest of an entity of {@code entity} stored as {@code row}, with {@code instruction}. */
    static long digest(EmbeddingDef space, TableDef entity, Row row, String instruction) {
        List<ColumnType> types = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        for (String s : space.sources()) {
            int i = entity.columnIndex(s);
            types.add(entity.columns().get(i).type());
            values.add(row.get(i));
        }
        ByteWriter out = new ByteWriter();
        out.writeByte(DIGEST_FORMAT);
        out.writeBytes(RowCodec.encode(types, Row.of(values)));
        if (instruction == null) {
            out.writeByte(0);
        } else {
            out.writeByte(1);
            out.writeBytes(instruction.getBytes(StandardCharsets.UTF_8));
        }
        return XxHash64.hash(out.toByteArray());
    }

    /** Whether two rows of {@code entity} have the same sources. */
    static boolean sameSources(EmbeddingDef space, TableDef entity, Row a, Row b) {
        for (String s : space.sources()) {
            int i = entity.columnIndex(s);
            if (!Objects.deepEquals(a.get(i), b.get(i))) {
                return false;
            }
        }
        return true;
    }

    /** Whether the vector row {@code vector} is current for an entity stored as {@code row}. */
    static boolean current(EmbeddingDef space, TableDef entity, Row row, Row vector) {
        return (long) vector.get(DIGEST) == digest(space, entity, row, instruction(vector));
    }

    static String instruction(Row vector) {
        return (String) vector.get(INSTRUCTION);
    }

    /** The vector row {@code vector} as read, for an entity stored as {@code row}. */
    static Embedded read(EmbeddingDef space, TableDef entity, Row row, Row vector) {
        return new Embedded(Elements.decode(space.type(), space.dims(), (byte[]) vector.get(VEC)),
                instruction(vector), !current(space, entity, row, vector));
    }
}
