package dev.vexelray.knowledge.processor;

import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.expr.Compiler;
import org.junit.jupiter.api.Test;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.OutputStream;
import java.io.StringWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 2 plan §8.1, the processor through {@code javax.tools}: a valid entity compiles with the code it generates,
 * and each refusal of §7.2 is a compile error with a clear message. The generated codecs' round trips are tested
 * through the engine, in {@code knowledge-testkit}, whose test entities this processor compiles.
 */
final class ProcessorTest {

    /** What compiling some sources with the processor gave. */
    record Result(List<String> errors, Map<String, String> generated) {
    }

    static final String IMPORTS = """
            package p;
            import dev.vexelray.knowledge.api.DeleteRule;
            import dev.vexelray.knowledge.api.Json;
            import dev.vexelray.knowledge.api.entity.*;
            import java.math.BigDecimal;
            import java.time.Instant;
            import java.util.List;
            import java.util.UUID;
            """;

    static Result compile(String... sources) {
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        StandardJavaFileManager standard = javac.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8);
        Map<String, String> generated = new LinkedHashMap<>();
        JavaFileManager files = new ForwardingJavaFileManager<>(standard) {
            @Override
            public JavaFileObject getJavaFileForOutput(Location location, String className, JavaFileObject.Kind kind,
                                                       FileObject sibling) {
                URI uri = URI.create("mem:///" + className.replace('.', '/') + kind.extension);
                return new SimpleJavaFileObject(uri, kind) {
                    @Override
                    public OutputStream openOutputStream() {
                        return new ByteArrayOutputStream();
                    }

                    @Override
                    public java.io.Writer openWriter() {
                        return new StringWriter() {
                            @Override
                            public void close() {
                                generated.put(className, toString());
                            }
                        };
                    }

                    @Override
                    public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                        return generated.get(className);
                    }
                };
            }
        };
        List<JavaFileObject> units = new ArrayList<>();
        for (int i = 0; i < sources.length; i++) {
            String src = sources[i];
            // A source may name its file in a first line "// file: q/Name.java", for a public type.
            String name = src.startsWith("// file: ") ? src.substring(9, src.indexOf('\n')) : "p/Src" + i + ".java";
            units.add(new SimpleJavaFileObject(URI.create("mem:///" + name), JavaFileObject.Kind.SOURCE) {
                @Override
                public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return src;
                }
            });
        }
        String classpath = String.join(File.pathSeparator, location(Ref.class), location(Compiler.class),
                location(Keys.class));
        JavaCompiler.CompilationTask task = javac.getTask(null, files, diagnostics,
                List.of("-classpath", classpath, "-proc:full"), null, units);
        task.setProcessors(List.of(new EntityProcessor()));
        task.call();
        List<String> errors = new ArrayList<>();
        for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
            if (d.getKind() == Diagnostic.Kind.ERROR) {
                errors.add(d.getMessage(Locale.ROOT));
            }
        }
        return new Result(errors, generated);
    }

    static String location(Class<?> c) {
        try {
            return Path.of(c.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Every top-level type in one source: records need not be public, so they may share a file. */
    static Result entity(String body) {
        return compile(IMPORTS + body);
    }

    static void refused(String body, String message) {
        Result r = entity(body);
        assertTrue(r.errors().stream().anyMatch(e -> e.contains(message)),
                "expected an error containing \"" + message + "\", got " + r.errors());
    }

    @Test
    void aValidEntityCompilesWithItsGeneratedCode() {
        Result r = entity("""
                @Entity record Team(@Id Ref<Team> id, String name) {}
                enum Kind { A, B }
                record Money(BigDecimal amount, Kind kind) {}
                @Entity
                @Index(name = "person_email", on = "email", unique = true)
                @Index(name = "person_price", on = {"price_amount", "age"})
                @Check(name = "adult", expr = "(>= age 18)")
                @Check(name = "named", expr = "(not (= name \\"\\"))")
                record Person(@Id Ref<Person> id, String name, @Nullable String email, int age,
                              @OnDelete(DeleteRule.SET_NULL) @Nullable Ref<Team> team,
                              @Decimal(precision = 12, scale = 2) @Nullable BigDecimal total,
                              @Nullable List<String> tags, Money price, @Nullable Json doc, @Nullable byte[] blob,
                              @Nullable List<byte[]> blobs, @Nullable Instant at, @Nullable UUID uuid,
                              @Nullable dev.vexelray.knowledge.api.Id raw, boolean ok, long big, double x,
                              @Nullable Kind kind) {}
                @Entity(table = "order_line") record Line(@Id Ref<Line> id, @OnDelete(DeleteRule.CASCADE) Ref<Person> who) {}
                """);
        assertEquals(List.of(), r.errors(), () -> String.join("\n\n", r.generated().values()));
        assertTrue(r.generated().containsKey("p.Person_"), r.generated().keySet().toString());
        assertTrue(r.generated().containsKey("p.PSchema"), r.generated().keySet().toString());
        String person = r.generated().get("p.Person_");
        assertTrue(person.contains("new dev.vexelray.knowledge.api.ColumnDef(\"price_amount\""), person);
        assertTrue(person.contains("new dev.vexelray.knowledge.api.RefDef(\"team\", \"team\", "
                + "dev.vexelray.knowledge.api.DeleteRule.SET_NULL)"), person);
        assertTrue(r.generated().get("p.Line_").contains("TableDef(\"order_line\""));
    }

    @Test
    void eachRefusalIsACompileError() {
        refused("@Entity class NotARecord {}", "@Entity is for records");
        refused("@Entity record NoId(String name) {}", "needs an @Id component");
        refused("@Entity record TwoIds(@Id Ref<TwoIds> a, @Id Ref<TwoIds> b, String n) {}", "one @Id");
        refused("@Entity record WrongId(@Id Ref<Other> id, String n) {} @Entity record Other(@Id Ref<Other> id, int x) {}",
                "the @Id must be a Ref<WrongId>");
        refused("@Entity record NullId(@Id @Nullable Ref<NullId> id, String n) {}", "may not be @Nullable");
        refused("@Entity record OnlyId(@Id Ref<OnlyId> id) {}", "a column besides its @Id");
        refused("@Entity record Short(@Id Ref<Short> id, short s) {}", "unsupported component type short");
        refused("@Entity record Obj(@Id Ref<Obj> id, Object o) {}", "unsupported component type java.lang.Object");
        refused("@Entity record Bad(@Id Ref<Bad> id, Ref<String> r) {}", "a Ref must name an @Entity or @Edge type");
        refused("record Plain(int x) {} @Entity record ToPlain(@Id Ref<ToPlain> id, Ref<Plain> r) {}",
                "a Ref must name an @Entity or @Edge type");
        refused("record In(int b) {} @Entity record Clash(@Id Ref<Clash> id, int a_b, In a) {}",
                "two components are stored as column a_b");
        refused("@Entity @Check(name = \"c\", expr = \"(>= age\") record Unparsed(@Id Ref<Unparsed> id, int age) {}",
                "check c (>= age");
        refused("@Entity @Check(name = \"c\", expr = \"(+ age 1)\") record NotBool(@Id Ref<NotBool> id, int age) {}",
                "expected BOOL");
        refused("@Entity @Check(name = \"c\", expr = \"(>= nosuch 1)\") record NoCol(@Id Ref<NoCol> id, int age) {}",
                "no column nosuch");
        refused("@Entity record T(@Id Ref<T> id, int x) {} @Entity record SetNull(@Id Ref<SetNull> id, "
                + "@OnDelete(DeleteRule.SET_NULL) Ref<T> t) {}", "SET_NULL on delete must be @Nullable");
        refused("@Entity record NullPrim(@Id Ref<NullPrim> id, @Nullable int x) {}", "a primitive component cannot be null");
        refused("@Entity @Index(name = \"i\", on = \"nosuch\") record NoIdxCol(@Id Ref<NoIdxCol> id, int x) {}",
                "index i names no column: nosuch");
        refused("@Entity @Index(name = \"i\", on = \"doc\") record JsonIdx(@Id Ref<JsonIdx> id, Json doc) {}",
                "which has no order");
        refused("@Entity record T2(@Id Ref<T2> id, int x) {} @Entity record Embeds(@Id Ref<Embeds> id, T2 t) {}",
                "refer to it with a Ref<T2>");
        refused("@Entity record Dec(@Id Ref<Dec> id, @Decimal(precision = 4, scale = 2) int x) {}",
                "@Decimal is for BigDecimal components");
        refused("@Entity record Del(@Id Ref<Del> id, @OnDelete(DeleteRule.CASCADE) String s) {}",
                "@OnDelete is for Ref components");
        refused("@Entity record JsonList(@Id Ref<JsonList> id, List<Json> docs) {}", "other than Json");
        refused("record Box(int v) {} @Entity record NullEmbed(@Id Ref<NullEmbed> id, @Nullable Box b) {}",
                "cannot be @Nullable yet");
        refused("@Entity record Gen<X>(@Id Ref<Gen> id, int x) {}", "may not be generic");
    }

    @Test
    void parentsAndExtensionsCompile() {
        Result r = entity("""
                @Entity record Customer(@Id Ref<Customer> id, String name) {}
                @Entity record Order(@Id Ref<Order> id, @Parent @OnDelete(DeleteRule.CASCADE) Ref<Customer> customer,
                                     int n) {}
                @Entity record Line(@Id Ref<Line> id, @Parent Ref<Order> order, int qty) {}
                record Flagged(String reason, @Nullable Instant at) implements Extension<Order> {}
                @Entity record Holder(@Id Ref<Holder> id, int x) {
                    record Tag(String label) implements Extension<Holder> {}
                }
                """);
        assertEquals(List.of(), r.errors(), () -> String.join("\n\n", r.generated().values()));
        String order = r.generated().get("p.Order_");
        assertTrue(order.contains("\"customer\", null,"), order);
        String flagged = r.generated().get("p.Flagged_");
        assertTrue(flagged.contains("ExtensionType<p.Flagged, p.Order> TYPE"), flagged);
        assertTrue(flagged.contains("null, \"order\","), flagged);
        assertTrue(r.generated().containsKey("p.Holder_Tag_"), r.generated().keySet().toString());
        String schema = r.generated().get("p.PSchema");
        assertTrue(schema.contains("extensions()") && schema.contains("Flagged_.TYPE")
                && schema.contains("Holder_Tag_.TYPE"), schema);
    }

    @Test
    void parentAndExtensionRefusalsAreCompileErrors() {
        refused("@Entity record A(@Id Ref<A> id, @Parent @Nullable Ref<A> up) {}", "may not be @Nullable");
        refused("@Entity record Self(@Id Ref<Self> id, @Parent Ref<Self> up) {}", "come back to it");
        refused("@Entity record X(@Id Ref<X> id, @Parent Ref<Y> y) {} @Entity record Y(@Id Ref<Y> id, @Parent Ref<X> x) {}",
                "come back to it");
        refused("@Entity record T(@Id Ref<T> id, int a) {} @Entity record Two(@Id Ref<Two> id, @Parent Ref<T> a, "
                + "@Parent Ref<T> b) {}", "one @Parent");
        refused("@Entity record P(@Id Ref<P> id, @Parent int up) {}", "a @Parent must be a Ref");
        refused("record Plain(int x) {} record Ext(int y) implements Extension<Plain> {}",
                "must name an @Entity type");
        refused("@Entity record B(@Id Ref<B> id, int x) {} record WithId(@Id Ref<B> id, int y) implements Extension<B> {}",
                "has no @Id or @Parent");
        refused("@Entity record B2(@Id Ref<B2> id, int x) {} @Entity record Both(@Id Ref<Both> id, int y) "
                + "implements Extension<B2> {}", "an extension is not an @Entity");
        refused("@Entity record B3(@Id Ref<B3> id, int x) {} final class NotRecord implements Extension<B3> {}",
                "an extension must be a record");
    }

    @Test
    void edgesCompile() {
        Result r = entity("""
                @Entity record Person(@Id Ref<Person> id, String name) {}
                @Entity record Report(@Id Ref<Report> id, String title) {}
                @Edge record Authored(@Id Ref<Authored> id,
                                      @Source @Parent @OnDelete(DeleteRule.CASCADE) Ref<Person> author,
                                      @Target @OnDelete(DeleteRule.CASCADE) Ref<Report> report, Instant at) {}
                @Edge(table = "knows_of") record Knows(@Id Ref<Knows> id, @Source Ref<Person> from,
                                                       @Target Ref<Person> to, int since) {}
                @Edge record Disputes(@Id Ref<Disputes> id, @Source Ref<Person> who, @Target Ref<Authored> what,
                                      @Nullable String why) {}
                record Note(String text) implements Extension<Authored> {}
                """);
        assertEquals(List.of(), r.errors(), () -> String.join("\n\n", r.generated().values()));
        String authored = r.generated().get("p.Authored_");
        assertTrue(authored.contains("\"author\", null,\n                new dev.vexelray.knowledge.api.EdgeDef("
                + "\"author\", \"report\"));"), authored);
        assertTrue(authored.contains("EntityType<p.Authored> TYPE"), authored);
        assertTrue(r.generated().get("p.Knows_").contains("TableDef(\"knows_of\""));
        String disputes = r.generated().get("p.Disputes_");
        assertTrue(disputes.contains("RefDef(\"what\", \"authored\", dev.vexelray.knowledge.api.DeleteRule.RESTRICT)"),
                "an edge is a node: another edge's target");
        assertTrue(r.generated().get("p.Person_").contains("null, null,\n                null);"), "not an edge");
        String schema = r.generated().get("p.PSchema");
        assertTrue(schema.contains("Authored_.TYPE") && schema.contains("Knows_.TYPE") && schema.contains("Note_.TYPE"),
                schema);
    }

    @Test
    void edgeRefusalsAreCompileErrors() {
        String nodes = "@Entity record N(@Id Ref<N> id, int x) {} ";
        refused(nodes + "@Edge record NoTarget(@Id Ref<NoTarget> id, @Source Ref<N> a, Ref<N> b) {}",
                "needs one @Source and one @Target");
        refused(nodes + "@Edge record NoEnds(@Id Ref<NoEnds> id, int y) {}", "needs one @Source and one @Target");
        refused(nodes + "@Edge record TwoSources(@Id Ref<TwoSources> id, @Source Ref<N> a, @Source Ref<N> b, "
                + "@Target Ref<N> c) {}", "an edge has one @Source; a is already");
        refused(nodes + "@Edge record TwoTargets(@Id Ref<TwoTargets> id, @Source Ref<N> a, @Target Ref<N> b, "
                + "@Target Ref<N> c) {}", "an edge has one @Target; b is already");
        refused(nodes + "@Edge record NullSource(@Id Ref<NullSource> id, @Source @Nullable Ref<N> a, "
                + "@Target Ref<N> b) {}", "the @Source may not be @Nullable");
        refused(nodes + "@Edge record NullTarget(@Id Ref<NullTarget> id, @Source Ref<N> a, "
                + "@Target @OnDelete(DeleteRule.SET_NULL) @Nullable Ref<N> b) {}", "the @Target may not be @Nullable");
        refused(nodes + "@Edge record NotRef(@Id Ref<NotRef> id, @Source Ref<N> a, @Target long b) {}",
                "the @Target must be a Ref");
        refused(nodes + "@Edge record Both(@Id Ref<Both> id, @Source @Target Ref<N> a, int y) {}",
                "source and target are two components");
        refused(nodes + "@Entity record NotEdge(@Id Ref<NotEdge> id, @Source Ref<N> a, @Target Ref<N> b) {}",
                "for the components of an @Edge record");
        refused(nodes + "@Entity @Edge record Twice(@Id Ref<Twice> id, @Source Ref<N> a, @Target Ref<N> b) {}",
                "@Edge implies @Entity");
        refused("@Edge class NotARecord {}", "@Edge is for records");
        refused(nodes + "record Plain(int z) {} @Edge record ToPlain(@Id Ref<ToPlain> id, @Source Ref<N> a, "
                + "@Target Ref<Plain> b) {}", "a Ref must name an @Entity or @Edge type");
    }

    static final String ORG = """
            @Entity record Person(@Id Ref<Person> id, String name,
                                  @OnDelete(DeleteRule.SET_NULL) @Nullable Ref<Team> team) {}
            @Entity record Team(@Id Ref<Team> id, String name) {}
            @Entity record Report(@Id Ref<Report> id, String title) {}
            @Edge record Authored(@Id Ref<Authored> id, @Source @Parent @OnDelete(DeleteRule.CASCADE) Ref<Person> author,
                                  @Target @OnDelete(DeleteRule.CASCADE) Ref<Report> report) {}
            @Edge record Knows(@Id Ref<Knows> id, @Source Ref<Person> from, @Target Ref<Person> to, int since) {}
            """;

    @Test
    void graphsCompileIntoTypedMetamodels() {
        Result r = entity(ORG + """
                @Graph(nodes = {Person.class, Team.class, Report.class}, edges = {Authored.class, Knows.class},
                       references = "Person.team", aliases = @Graph.Alias(label = "Knows", as = "acquainted"))
                interface Org {}
                @Graph(name = "people", nodes = Person.class, edges = Knows.class) interface Small {}
                class Use {
                    static dev.vexelray.knowledge.api.entity.EdgeLabel<Person, Report> a = Org_.authored;
                    static dev.vexelray.knowledge.api.entity.EdgeLabel<Person, Team> t = Org_.person_team;
                    static dev.vexelray.knowledge.api.entity.EdgeLabel<Person, Person> k = Org_.acquainted;
                }
                """);
        assertEquals(List.of(), r.errors(), () -> String.join("\n\n", r.generated().values()));
        String org = r.generated().get("p.Org_");
        assertTrue(org.contains("GraphDef(\"org\",\n                java.util.List.of(\"person\", \"team\", \"report\")"),
                org);
        assertTrue(org.contains("GraphDef.Label(\"authored\", \"authored\", null)"), org);
        assertTrue(org.contains("GraphDef.Label(\"acquainted\", \"knows\", null)"), org);
        assertTrue(org.contains("GraphDef.Label(\"person.team\", \"person\", \"team\")"), org);
        assertTrue(r.generated().get("p.Small_").contains("GraphDef(\"people\""));
        String schema = r.generated().get("p.PSchema");
        assertTrue(schema.contains("graphs()") && schema.contains("Org_.TYPE") && schema.contains("Small_.TYPE"),
                schema);
        // A package of graphs alone still gets a schema.
        Result alone = compile("""
                // file: p/Person.java
                package p;
                import dev.vexelray.knowledge.api.entity.*;
                @Entity public record Person(@Id Ref<Person> id, String name) {}
                """, """
                // file: p/Knows.java
                package p;
                import dev.vexelray.knowledge.api.entity.*;
                @Edge public record Knows(@Id Ref<Knows> id, @Source Ref<Person> from, @Target Ref<Person> to) {}
                """, """
                // file: q/Friends.java
                package q;
                import dev.vexelray.knowledge.api.entity.Graph;
                @Graph(nodes = p.Person.class, edges = p.Knows.class) interface Friends {}
                """);
        assertEquals(List.of(), alone.errors(), () -> String.join("\n\n", alone.generated().values()));
        assertTrue(alone.generated().get("q.QSchema").contains("Friends_.TYPE"), alone.generated().keySet().toString());
    }

    @Test
    void graphRefusalsAreCompileErrors() {
        refused("@Graph(nodes = {}) interface Empty {}", "graph empty has no nodes");
        refused(ORG + "@Graph(nodes = Person.class) class NotIface {}", "@Graph is for interfaces");
        refused(ORG + "record Plain(int x) {} @Graph(nodes = Plain.class) interface G {}",
                "node Plain is not an @Entity or @Edge type");
        refused(ORG + "@Graph(nodes = {Person.class, Person.class}) interface G {}", "node Person is named twice");
        refused(ORG + "@Graph(nodes = {Person.class, Report.class}, edges = Report.class) interface G {}",
                "edge Report is not an @Edge type");
        refused(ORG + "@Graph(nodes = Person.class, edges = Authored.class) interface G {}",
                "edge Authored: target Report is not a node of the graph");
        refused(ORG + "@Graph(nodes = Person.class, references = \"Person.team\") interface G {}",
                "reference Person.team: target Team is not a node of the graph");
        refused(ORG + "@Graph(nodes = Person.class, references = \"Person.nosuch\") interface G {}",
                "reference Person.nosuch does not exist");
        refused(ORG + "@Graph(nodes = Person.class, references = \"Person.name\") interface G {}",
                "reference Person.name is not a Ref");
        refused(ORG + "@Graph(nodes = Person.class, references = \"Person.id\") interface G {}",
                "reference Person.id is not a Ref");
        refused(ORG + "@Graph(nodes = Person.class, references = \"Team.name\") interface G {}",
                "Team is not a node of the graph");
        refused(ORG + "@Graph(nodes = Person.class, references = \"team\") interface G {}",
                "is not <NodeType>.<component>");
        refused(ORG + "@Graph(nodes = Person.class, edges = {Knows.class, Knows.class}) interface G {}",
                "names Knows twice");
        refused(ORG + "@Graph(nodes = {Person.class, Report.class}, edges = {Knows.class, Authored.class}, "
                + "aliases = @Graph.Alias(label = \"Knows\", as = \"authored\")) interface G {}",
                "two labels named authored");
        refused(ORG + "@Graph(nodes = Person.class, edges = Knows.class, aliases = @Graph.Alias(label = \"Nope\", "
                + "as = \"x\")) interface G {}", "an alias names no label of the graph: Nope");
        refused(ORG + "@Graph(nodes = Person.class, edges = Knows.class, aliases = @Graph.Alias(label = \"Knows\", "
                + "as = \"class\")) interface G {}", "the alias class of Knows is not a name");
        refused(ORG + "@Graph(nodes = Person.class, edges = Knows.class, aliases = @Graph.Alias(label = \"Knows\", "
                + "as = \"TYPE\")) interface G {}", "would be field TYPE");
        refused(ORG + "@Graph(name = \"9x\", nodes = Person.class) interface G {}", "the graph name 9x is not a name");
    }

    @Test
    void namesAreSnakeCase() {
        assertEquals("order_line", EntityProcessor.snake("OrderLine"));
        assertEquals("person", EntityProcessor.snake("Person"));
        assertEquals("v2_thing", EntityProcessor.snake("V2Thing"));
        assertEquals("\"a\\\"b\\\\c\\n\\u00e9\"", EntityProcessor.literal("a\"b\\c\né"));
    }

    // ---- embedding spaces (slice 4 plan §7.1) ----

    static final String KB = """
            @Entity record Doc(@Id Ref<Doc> id, String title, Money price) {}
            record Money(java.math.BigDecimal amount, String currency) {}
            @Entity record Chunk(@Id Ref<Chunk> id, @Parent @OnDelete(DeleteRule.CASCADE) Ref<Doc> doc, String text) {}
            @Edge record Cites(@Id Ref<Cites> id, @Source Ref<Doc> from, @Target Ref<Doc> to, String title) {}
            """;

    static Result space(String body) {
        return compile(IMPORTS + "import dev.vexelray.knowledge.api.vector.*;\n" + KB + body);
    }

    static void spaceRefused(String body, String message) {
        Result r = space(body);
        assertTrue(r.errors().stream().anyMatch(e -> e.contains(message)),
                "expected an error containing \"" + message + "\", got " + r.errors());
    }

    @Test
    void spacesCompileIntoTypedMetamodels() {
        Result r = space("""
                @Embedding(key = "doc@v1", of = Chunk.class, from = "text", type = ElementType.FLOAT32, dims = 384,
                           indexes = @Hnsw(metric = ScoreMode.COSINE), threshold = 0.82)
                interface DocV1 {}
                @Embedding(key = "meta@v1", of = {Doc.class, Cites.class}, from = "title", type = ElementType.INT8,
                           dims = 8, synchronous = false, state = EmbeddingState.BUILDING,
                           indexes = {@Hnsw(metric = ScoreMode.DOT, m = 4, efConstruction = 10), @Hnsw(metric = ScoreMode.L2)})
                interface Meta {}
                class Use {
                    static Space<Chunk> c = DocV1_.SPACE;
                    static Space<Doc> d = Meta_.SPACE_DOC;
                    static Space<Cites> e = Meta_.SPACE_CITES;
                }
                """);
        assertEquals(List.of(), r.errors(), () -> String.join("\n\n", r.generated().values()));
        String v1 = r.generated().get("p.DocV1_");
        assertTrue(v1.contains("EmbeddingDef(\"doc@v1\",\n                java.util.List.of(\"chunk\"),\n"
                + "                java.util.List.of(\"text\"),\n"
                + "                dev.vexelray.knowledge.api.vector.ElementType.FLOAT32, 384, true"), v1);
        assertTrue(v1.contains("EmbeddingDef.VectorIndex(\"hnsw\", dev.vexelray.knowledge.api.vector.ScoreMode.COSINE, "
                + "java.util.Map.ofEntries(java.util.Map.entry(\"ef_construction\", \"200\"), java.util.Map.entry(\"m\", "
                + "\"16\")))"), v1);
        assertTrue(v1.contains("Double.valueOf(0.82), dev.vexelray.knowledge.api.vector.EmbeddingState.ACTIVE"), v1);
        String meta = r.generated().get("p.Meta_");
        assertTrue(meta.contains("java.util.List.of(\"doc\", \"cites\")") && meta.contains("INT8, 8, false")
                && meta.contains("ScoreMode.DOT, java.util.Map.ofEntries(java.util.Map.entry(\"ef_construction\", \"10\"), "
                + "java.util.Map.entry(\"m\", \"4\"))")
                && meta.contains("ScoreMode.L2, java.util.Map.ofEntries(java.util.Map.entry(\"ef_construction\", \"200\")")
                && meta.contains("null, dev.vexelray.knowledge.api.vector.EmbeddingState.BUILDING"), meta);
        String schema = r.generated().get("p.PSchema");
        assertTrue(schema.contains("embeddings()") && schema.contains("DocV1_.TYPE") && schema.contains("Meta_.TYPE"),
                schema);
    }

    @Test
    void spaceRefusalsAreCompileErrors() {
        String ok = "type = ElementType.FLOAT32, dims = 4";
        spaceRefused("@Embedding(key = \"d@v1\", of = Doc.class, " + ok + ") class NotIface {}",
                "@Embedding is for interfaces");
        spaceRefused("@Embedding(key = \"d@v1\", of = Doc.class, " + ok + ") interface G<T> {}", "may not be generic");
        spaceRefused("@Embedding(key = \"d@v1\", of = Money.class, " + ok + ") interface G {}",
                "Money is not an @Entity or @Edge type");
        spaceRefused("@Embedding(key = \"d@v1\", of = {Doc.class, Doc.class}, " + ok + ") interface G {}",
                "Doc is named twice");
        spaceRefused("@Embedding(key = \"d@v1\", of = {}, " + ok + ") interface G {}", "applies to no type");
        spaceRefused("@Embedding(key = \"d@v1\", of = {Doc.class, Chunk.class}, from = \"title\", " + ok
                + ") interface G {}", "source title is not a component of Chunk");
        spaceRefused("@Embedding(key = \"d@v1\", of = Doc.class, from = \"price\", " + ok + ") interface G {}",
                "source price of Doc is an embedded record");
        spaceRefused("@Embedding(key = \"d\", of = Doc.class, " + ok + ") interface G {}", "<base>@<version>");
        spaceRefused("@Embedding(key = \"d@V1\", of = Doc.class, " + ok + ") interface G {}",
                "lower-case letters, digits and underscores");
        spaceRefused("@Embedding(key = \"d@v1\", of = Doc.class, type = ElementType.FLOAT32, dims = 0) interface G {}",
                "1 to 4096 dimensions, not 0");
        spaceRefused("@Embedding(key = \"d@v1\", of = Doc.class, " + ok + ", indexes = {@Hnsw(metric = ScoreMode.DOT), "
                + "@Hnsw(metric = ScoreMode.DOT, m = 4)}) interface G {}", "two vector indexes for DOT");
        spaceRefused("@Embedding(key = \"d@v1\", of = Doc.class, " + ok + ", indexes = @Hnsw(metric = ScoreMode.DOT), "
                + "vectorIndexes = @VectorIndex(kind = \"tree\", metric = ScoreMode.DOT)) interface G {}",
                "two vector indexes for DOT");
        spaceRefused("@Embedding(key = \"d@v1\", of = Doc.class, " + ok + ", vectorIndexes = @VectorIndex(kind = \"tree\", "
                + "metric = ScoreMode.L2, params = \"depth\")) interface G {}", "parameter depth is not name=value");
        spaceRefused("@Embedding(key = \"d@v1\", of = Doc.class, " + ok + ", vectorIndexes = @VectorIndex(kind = \"tree\", "
                + "metric = ScoreMode.L2, params = {\"d=1\", \"d=2\"})) interface G {}", "names parameter d twice");
        spaceRefused("@Embedding(key = \"d@v1\", of = Doc.class, " + ok + ", vectorIndexes = @VectorIndex(kind = \"Tree!\", "
                + "metric = ScoreMode.L2)) interface G {}", "vector index kind");
        spaceRefused("@Embedding(key = \"d@v1\", of = Doc.class, " + ok + ", indexes = @Hnsw(metric = ScoreMode.L2, "
                + "m = 1)) interface G {}", "HNSW m is 2 to 128, not 1");
        spaceRefused("@Embedding(key = \"d@v1\", of = Doc.class, " + ok + ", state = EmbeddingState.DEFAULT) "
                + "interface G {}", "declared ACTIVE or BUILDING, not DEFAULT");
        spaceRefused("@Embedding(key = \"d@v1\", of = Doc.class, " + ok + ", threshold = Double.POSITIVE_INFINITY) "
                + "interface G {}", "threshold is not finite");
    }
}
