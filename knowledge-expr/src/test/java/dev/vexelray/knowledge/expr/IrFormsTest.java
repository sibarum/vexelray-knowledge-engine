package dev.vexelray.knowledge.expr;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.query.Expr;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.encoding.MalformedException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Slice 2 plan §8.1: the IR's binary and text forms round-trip every node, and refuse what is not IR. */
final class IrFormsTest {

    static final int RUNS = 20_000;

    @Test
    void expressionsRoundTripInBothForms() {
        Random r = new Random(11);
        for (int i = 0; i < RUNS; i++) {
            Expr e = IrGen.expr(r, 4);
            assertEquals(e, IrCodec.decodeExpr(IrCodec.encode(e)), () -> IrText.print(e));
            String text = IrText.print(e);
            assertEquals(e, IrText.parseExpr(text), text);
            assertEquals(text, IrText.print(IrText.parseExpr(text)), "the printed form is canonical");
        }
    }

    @Test
    void relationsRoundTripInBothForms() {
        Random r = new Random(12);
        for (int i = 0; i < RUNS / 4; i++) {
            Rel rel = IrGen.rel(r, 4);
            assertEquals(rel, IrCodec.decodeRel(IrCodec.encode(rel)), () -> IrText.print(rel));
            String text = IrText.print(rel);
            assertEquals(rel, IrText.parseRel(text), text);
        }
    }

    @Test
    void theTextFormReadsAsWritten() {
        assertEquals(new Expr.Cmp(Expr.CmpOp.GE, new Expr.Col("", "age"), new Expr.Lit(ColumnType.INT4, 18)),
                IrText.parseExpr("(>= age 18)"));
        assertEquals(new Expr.Lit(ColumnType.INT8, 5_000_000_000L), IrText.parseExpr("5000000000"));
        assertEquals(new Expr.Lit(ColumnType.DECIMAL, new BigDecimal("1.50")), IrText.parseExpr("1.50"));
        assertEquals(new Expr.Col("p", "name"), IrText.parseExpr("p.name"));
        assertEquals(new Expr.Col("", "true"), IrText.parseExpr("(col true)"));
        assertEquals(new Expr.Lit(ColumnType.INT4_ARRAY, Arrays.asList(1, null, 3)),
                IrText.parseExpr("(int4_array 1 null 3)"));
        assertEquals(new Expr.Lit(ColumnType.TEXT, null), IrText.parseExpr("( null  text )"));
        assertEquals("(and (starts-with name \"A\\\"\") (in p.age 1 (int8 2)) (is-null (get doc text \"a\" 0)))",
                IrText.print(IrText.parseExpr(
                        "(and (starts-with name \"A\\\"\") (in p.age 1 (int8 2)) (is-null (get doc text \"a\" 0)))")));
        Rel q = IrText.parseRel("(limit (sort (filter (scan person p) (>= p.age 18)) (asc p.name)) 50 0)");
        assertEquals(new Rel.Limit(new Rel.Sort(new Rel.Filter(new Rel.Scan("person", "p"),
                new Expr.Cmp(Expr.CmpOp.GE, new Expr.Col("p", "age"), new Expr.Lit(ColumnType.INT4, 18))),
                List.of(new Rel.SortKey(new Expr.Col("p", "name"), false))), 50, 0), q);
    }

    @Test
    void traversalsReadAsWritten() {
        Rel scan = new Rel.Filter(new Rel.Scan("person", "p"),
                new Expr.Cmp(Expr.CmpOp.EQ, new Expr.Col("p", "name"), new Expr.Lit(ColumnType.TEXT, "Ada")));
        Rel reach = IrText.parseRel("(reach (filter (scan person p) (= p.name \"Ada\")) p org (knows) both 1 3 q d)");
        assertEquals(new Rel.Reach(scan, "p", "org", List.of("knows"), Rel.Direction.BOTH, 1, 3, "q", "d"), reach);
        Rel expand = IrText.parseRel("(expand (scan person p) p org (authored person.team) out a r left)");
        assertEquals(new Rel.Expand(new Rel.Scan("person", "p"), "p", "org", List.of("authored", "person.team"),
                Rel.Direction.OUT, "a", "r", Rel.JoinKind.LEFT), expand);
        Rel bare = IrText.parseRel("(expand (scan person p) p org (knows) in - q inner)");
        assertEquals(null, ((Rel.Expand) bare).edgeAs(), "- leaves the edge unbound");
        assertEquals("(expand (scan person p) p org (knows) in - q inner)", IrText.print(bare));
        Rel distinct = IrText.parseRel("(distinct (reach (scan person p) p org (knows) out 0 64 q -) q.name)");
        assertEquals(new Rel.Distinct(new Rel.Reach(new Rel.Scan("person", "p"), "p", "org", List.of("knows"),
                Rel.Direction.OUT, 0, 64, "q", null), List.of(new Expr.Col("q", "name"))), distinct);
        for (Rel rel : List.of(reach, expand, bare, distinct)) {
            assertEquals(rel, IrCodec.decodeRel(IrCodec.encode(rel)));
        }
    }

    @Test
    void traversalsRefuseWhatIsNotIr() {
        String in = "(scan person p) p org ";
        for (String bad : new String[] {
                "(reach " + in + "(knows) both 1 65 q d)",              // beyond the deepest reach
                "(reach " + in + "(knows) both 2 1 q d)",               // min above max
                "(reach " + in + "(knows) both -1 3 q d)",              // below zero
                "(reach " + in + "(knows) both 1 q d)",                 // no max
                "(reach " + in + "(knows) sideways 1 3 q d)",           // no such direction
                "(reach " + in + "() both 1 3 q d)",                    // no label
                "(reach " + in + "(knows knows) both 1 3 q d)",         // a label twice
                "(reach " + in + "(a.b.c) both 1 3 q d)",               // not a label
                "(reach " + in + "(knows) both 1 3 q q)",               // node and depth as one name
                "(reach " + in + "(knows) both 1 3 - d)",               // the node must be bound
                "(reach " + in + "knows both 1 3 q d)",                 // labels are a list
                "(expand " + in + "(knows) out e e inner)",             // edge and node as one name
                "(expand " + in + "(knows) out e q outer)",
                "(expand " + in + "(knows) out e q)",
                "(expand (scan person p) p - (knows) out e q inner)",   // no graph
                "(distinct (scan person p))"}) {
            assertThrows(ExprException.class, () -> IrText.parseRel(bad), bad);
        }
        // The binary form refuses the same: a reach beyond the deepest, and an optional name's bad flag.
        byte[] good = IrCodec.encode(new Rel.Reach(new Rel.Scan("person", "p"), "p", "org", List.of("knows"),
                Rel.Direction.OUT, 1, 64, "q", null));
        byte[] deep = good.clone();
        int max = indexOfRun(deep, new byte[] {1, 64});
        deep[max + 1] = 65;
        assertThrows(MalformedException.class, () -> IrCodec.decodeRel(deep), "depth 65");
        byte[] flag = good.clone();
        flag[flag.length - 1] = 2;
        assertThrows(MalformedException.class, () -> IrCodec.decodeRel(flag), "flag 2");
        byte[] direction = good.clone();
        direction[max - 1] = 3;
        assertThrows(MalformedException.class, () -> IrCodec.decodeRel(direction), "direction 3");
    }

    /** Slice 4 plan §8.1: vectors, similarity and nearest read as written, and refuse what is not IR. */
    @Test
    void vectorsReadAsWritten() {
        Vec q = Vec.float32(1, -0.5f, 0, 2);
        String v = "(vec float32 4 \"" + java.util.Base64.getEncoder().encodeToString(q.encoded()) + "\")";
        assertEquals("(vec float32 4 \"AACAPwAAAL8AAAAAAAAAQA==\")", v, "little-endian binary32, base64");
        Expr.Similarity s = new Expr.Similarity(ScoreMode.COSINE, "doc@v1", "c", q);
        assertEquals("(similarity cosine doc@v1 c " + v + ")", IrText.print(s));
        assertEquals(s, IrText.parseExpr(IrText.print(s)));
        Rel n = new Rel.Nearest(new Rel.Scan("chunk", "c"), "c", "doc", ScoreMode.L2_UNIT, q, 10, null);
        assertEquals("(nearest (scan chunk c) c doc l2_unit " + v + " 10 -)", IrText.print(n));
        assertEquals(n, IrText.parseRel(IrText.print(n)));
        assertEquals(n, IrCodec.decodeRel(IrCodec.encode(n)));
        Vec i8 = Vec.int8(0.5f, (byte) -128, (byte) 127);
        assertEquals(i8, ((Expr.Similarity) IrText.parseExpr(IrText.print(new Expr.Similarity(ScoreMode.DOT, "d@v2",
                "c", i8)))).query(), "an int8 vector keeps its scale");

        String in = "(scan chunk c) c doc@v1 cosine " + v + " ";
        for (String bad : new String[] {
                "(nearest " + in + "0 -)",                                       // k below 1
                "(nearest " + in + "10 c)",                                      // the score as the source
                "(nearest " + in + "10)",
                "(nearest (scan chunk c) c Doc@V1 cosine " + v + " 10 -)",       // not a space name
                "(nearest (scan chunk c) c doc@ cosine " + v + " 10 -)",
                "(nearest (scan chunk c) c doc@v1 hamming " + v + " 10 -)",      // no such mode
                "(nearest (scan chunk c) c doc@v1 cosine (vec float32 3 \"AACAPw==\") 10 -)",   // 4 bytes for 3
                "(nearest (scan chunk c) c doc@v1 cosine (vec float32 1 \"!!\") 10 -)",         // not base64
                "(nearest (scan chunk c) c doc@v1 cosine (vec float64 1 \"AACAPw==\") 10 -)",   // no such type
                "(nearest (scan chunk c) c doc@v1 cosine (vec float32 1 \"AADAfw==\") 10 -)",   // NaN
                "(nearest (scan chunk c) c doc@v1 cosine (vec float32 0 \"\") 10 -)"}) {        // no dimensions
            assertThrows(ExprException.class, () -> IrText.parseRel(bad), bad);
        }
        assertThrows(ExprException.class, () -> IrText.parseExpr("(similarity cosine doc@v1 - " + v + ")"));
        byte[] good = IrCodec.encode(s);
        byte[] mode = good.clone();
        mode[2] = 4;                                                             // after the format and the tag
        assertThrows(MalformedException.class, () -> IrCodec.decodeExpr(mode), "mode 4");
        byte[] type = good.clone();
        type[indexOfRun(type, new byte[] {1, 4, 16})] = 9;                       // float32 code, 4 dims, 16 bytes
        assertThrows(MalformedException.class, () -> IrCodec.decodeExpr(type), "element type 9");
    }

    private static int indexOfRun(byte[] b, byte[] run) {
        for (int i = 0; i + run.length <= b.length; i++) {
            if (Arrays.equals(Arrays.copyOfRange(b, i, i + run.length), run)) {
                return i;
            }
        }
        throw new AssertionError("not found");
    }

    @Test
    void theTextFormRefusesWhatIsNotIr() {
        for (String bad : new String[] {"", "(", ")", "(>= age)", "(frob a b)", "null", "(null nosuch)",
                "(int4 5000000000)", "(and a)", "(bool maybe)", "(uuid \"x\")", "(get a int4)", "a b",
                "(bytes \"0g\")", "(id \"12\")", "\"unterminated", "(= 1 2) extra", "(1 2)", "(in a)",
                "p.q.r", "9x", "(json \"{\")", "(timestamp \"2026-01-01T00:00:00.0000001Z\")"}) {
            assertThrows(ExprException.class, () -> IrText.parseExpr(bad), bad);
        }
        for (String bad : new String[] {"(scan a)", "(filter (scan a b))", "(join outer (scan a b) (scan c d) true)",
                "(sort (scan a b) (up a))", "(limit (scan a b) -1 0)", "(group (scan a b) g (keys) (aggs))",
                "(group (scan a b) g (keys) (aggs (n sum)))", "(scan a b c)", "(project (scan a b) c)"}) {
            assertThrows(ExprException.class, () -> IrText.parseRel(bad), bad);
        }
        assertThrows(ExprException.class, () -> IrText.parseExpr("(not ".repeat(1100) + "true" + ")".repeat(1100)));
    }

    @Test
    void theBinaryFormRefusesWhatIsNotIr() {
        Random r = new Random(13);
        assertThrows(MalformedException.class, () -> IrCodec.decodeExpr(new byte[] {2, 1}), "format");
        assertThrows(MalformedException.class, () -> IrCodec.decodeExpr(new byte[] {1, 99}), "tag");
        assertThrows(MalformedException.class, () -> IrCodec.decodeRel(new byte[] {1, 1}), "an expression tag");
        assertThrows(MalformedException.class,
                () -> IrCodec.decodeExpr(appended(IrCodec.encode(new Expr.Col("", "a")))), "trailing bytes");
        for (int i = 0; i < RUNS; i++) {                // every cut or flipped byte is refused cleanly, or is IR
            boolean asRel = r.nextBoolean();
            byte[] good = asRel ? IrCodec.encode(IrGen.rel(r, 3)) : IrCodec.encode(IrGen.expr(r, 3));
            byte[] bad = r.nextBoolean() ? Arrays.copyOf(good, r.nextInt(good.length)) : good.clone();
            if (bad.length == good.length) {
                bad[r.nextInt(bad.length)] ^= (byte) (1 + r.nextInt(255));
            }
            try {
                if (asRel) {
                    IrCodec.decodeRel(bad);
                } else {
                    IrCodec.decodeExpr(bad);
                }
            } catch (MalformedException expected) {
                // refused
            }
        }
    }

    private static byte[] appended(byte[] b) {
        byte[] out = Arrays.copyOf(b, b.length + 1);
        out[b.length] = 0;
        return out;
    }
}
