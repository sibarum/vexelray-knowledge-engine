package dev.vexelray.knowledge.processor;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.entity.Check;
import dev.vexelray.knowledge.api.entity.Decimal;
import dev.vexelray.knowledge.api.entity.Edge;
import dev.vexelray.knowledge.api.entity.Embedding;
import dev.vexelray.knowledge.api.entity.Entity;
import dev.vexelray.knowledge.api.entity.Graph;
import dev.vexelray.knowledge.api.entity.Id;
import dev.vexelray.knowledge.api.entity.Index;
import dev.vexelray.knowledge.api.entity.Nullable;
import dev.vexelray.knowledge.api.entity.OnDelete;
import dev.vexelray.knowledge.api.entity.Parent;
import dev.vexelray.knowledge.api.entity.Source;
import dev.vexelray.knowledge.api.entity.Target;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.expr.Compiler;
import dev.vexelray.knowledge.expr.ExprException;
import dev.vexelray.knowledge.expr.IrText;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.tools.Diagnostic;
import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The annotation processor of slice 2 plan §7.2. For each {@link Entity @Entity} record it writes a metamodel class,
 * {@code <Record>_}, holding the type's {@code EntityType} as {@code TYPE} (its {@code TableDef} and a codec as
 * straight-line code calling the record's accessors and canonical constructor) and a field per column. For each
 * package with entities it writes a {@code Schema}, named after the package's last segment. Generated code
 * references only {@code knowledge-api} and the JDK. An {@link Edge @Edge} record is an entity whose table also names
 * its source and target (slice 3 plan §7.1).
 *
 * <p>Everything §7.2 refuses is a compile error at the offending element. The emitter is plain string building.
 */
// Every type: extensions are records implementing Extension<B>, found without an annotation.
@SupportedAnnotationTypes("*")
public final class EntityProcessor extends AbstractProcessor {

    private static final String API = "dev.vexelray.knowledge.api.";
    private static final String ENTITY = "dev.vexelray.knowledge.api.entity.";

    /** The scalar Java types and their column types, by qualified name. */
    private static final Map<String, ColumnType> SCALARS = Map.ofEntries(
            Map.entry("java.lang.Boolean", ColumnType.BOOL),
            Map.entry("java.lang.Integer", ColumnType.INT4),
            Map.entry("java.lang.Long", ColumnType.INT8),
            Map.entry("java.lang.Double", ColumnType.FLOAT8),
            Map.entry("java.lang.String", ColumnType.TEXT),
            Map.entry("java.util.UUID", ColumnType.UUID),
            Map.entry("java.time.Instant", ColumnType.TIMESTAMP),
            Map.entry("java.math.BigDecimal", ColumnType.DECIMAL),
            Map.entry("dev.vexelray.knowledge.api.Json", ColumnType.JSON),
            Map.entry("dev.vexelray.knowledge.api.Id", ColumnType.ID));

    /** How a column's value is read from and written to its component. */
    private enum Conv { PLAIN, REF, ENUM, LIST }

    /** A part of an entity: one column, or an embedded record of parts. */
    private sealed interface Part {
    }

    /**
     * One column.
     *
     * @param component the record component
     * @param column    the column's name
     * @param javaType  the component's type, as source
     * @param boxed     the type a row holds it as, as source
     */
    private record Leaf(String component, String column, ColumnType type, boolean notNull, Conv conv,
                        String javaType, String boxed, String refTarget, DeleteRule onDelete, int[] decimal)
            implements Part {
    }

    /** An embedded record. */
    private record Embedded(String component, String javaType, List<Part> parts) implements Part {
    }

    /**
     * What is known of one entity, or extension, once it has been read.
     *
     * @param idComponent the @Id component; null for an extension
     * @param parent      the @Parent component's column, or null
     * @param base        an extension's base entity, its qualified name and table; null for an entity
     * @param edge        an edge's source and target columns; null for any other entity
     */
    private record Model(TypeElement element, String pkg, String metaName, String javaType, String table,
                         String idComponent, List<Part> parts, List<Leaf> leaves, List<Index> indexes,
                         List<Check> checks, String parent, String[] base, String[] edge) {
    }

    private final Map<String, List<String>> schemas = new LinkedHashMap<>();
    private final Map<String, List<String>> extensionSchemas = new LinkedHashMap<>();
    private final Map<String, List<String>> graphSchemas = new LinkedHashMap<>();
    private final Map<String, List<String>> spaceSchemas = new LinkedHashMap<>();
    private final Set<String> schemasWritten = new HashSet<>();

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latestSupported();
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
        Map<String, List<String>> found = new LinkedHashMap<>();
        Map<String, List<String>> foundExtensions = new LinkedHashMap<>();
        Set<Element> entities = new java.util.LinkedHashSet<>(round.getElementsAnnotatedWith(Entity.class));
        entities.addAll(round.getElementsAnnotatedWith(Edge.class));
        for (Element e : entities) {
            if (e.getAnnotation(Entity.class) != null && e.getAnnotation(Edge.class) != null) {
                error(e, "@Edge implies @Entity: use one");
                continue;
            }
            Model m = read(e, null);
            if (m != null) {
                write(m);
                found.computeIfAbsent(m.pkg(), k -> new ArrayList<>()).add(m.metaName());
            }
        }
        List<TypeElement> extensions = new ArrayList<>();
        for (Element e : round.getRootElements()) {
            extensions(e, extensions);
        }
        for (TypeElement x : extensions) {
            Model m = read(x, extensionBase(x));
            if (m != null) {
                write(m);
                found.computeIfAbsent(m.pkg(), k -> new ArrayList<>());
                foundExtensions.computeIfAbsent(m.pkg(), k -> new ArrayList<>()).add(m.metaName());
            }
        }
        Map<String, List<String>> foundGraphs = new LinkedHashMap<>();
        for (Element e : round.getElementsAnnotatedWith(Graph.class)) {
            String meta = graph(e);
            if (meta != null) {
                String pkg = packageOf((TypeElement) e);
                found.computeIfAbsent(pkg, k -> new ArrayList<>());
                foundGraphs.computeIfAbsent(pkg, k -> new ArrayList<>()).add(meta);
            }
        }
        Map<String, List<String>> foundSpaces = new LinkedHashMap<>();
        for (Element e : round.getElementsAnnotatedWith(Embedding.class)) {
            String meta = embedding(e);
            if (meta != null) {
                String pkg = packageOf((TypeElement) e);
                found.computeIfAbsent(pkg, k -> new ArrayList<>());
                foundSpaces.computeIfAbsent(pkg, k -> new ArrayList<>()).add(meta);
            }
        }
        for (Map.Entry<String, List<String>> p : found.entrySet()) {
            if (schemasWritten.contains(p.getKey())) {
                error(null, "entities of package " + p.getKey() + " appeared in a later round; its schema is written");
                continue;
            }
            schemas.computeIfAbsent(p.getKey(), k -> new ArrayList<>()).addAll(p.getValue());
            extensionSchemas.computeIfAbsent(p.getKey(), k -> new ArrayList<>())
                    .addAll(foundExtensions.getOrDefault(p.getKey(), List.of()));
            graphSchemas.computeIfAbsent(p.getKey(), k -> new ArrayList<>())
                    .addAll(foundGraphs.getOrDefault(p.getKey(), List.of()));
            spaceSchemas.computeIfAbsent(p.getKey(), k -> new ArrayList<>())
                    .addAll(foundSpaces.getOrDefault(p.getKey(), List.of()));
            writeSchema(p.getKey(), schemas.get(p.getKey()), extensionSchemas.get(p.getKey()),
                    graphSchemas.get(p.getKey()), spaceSchemas.get(p.getKey()));
            schemasWritten.add(p.getKey());
        }
        // Claims nothing: it sees every type, and a claim would hide the runtime's and intrabuf's annotations from
        // their processors in the same compilation.
        return false;
    }

    // ---- reading ----

    /** Every type in {@code e}, and nested in it, that implements {@code Extension}. */
    private void extensions(Element e, List<TypeElement> out) {
        if (e instanceof TypeElement t) {
            if (implementsExtension(t)) {
                out.add(t);
            }
            for (Element inner : t.getEnclosedElements()) {
                extensions(inner, out);
            }
        }
    }

    private static boolean implementsExtension(TypeElement t) {
        return t.getInterfaces().stream().anyMatch(i -> isNamed(i, ENTITY + "Extension"));
    }

    /** The base type an extension names in {@code Extension<B>}, or null if it names none. */
    private static TypeElement extensionBase(TypeElement t) {
        for (TypeMirror i : t.getInterfaces()) {
            if (isNamed(i, ENTITY + "Extension")) {
                return refTarget((DeclaredType) i);
            }
        }
        return null;
    }

    /** An entity ({@code base} null) or an extension of {@code base}; null after reporting why it cannot be one. */
    private Model read(Element e, TypeElement base) {
        boolean extension = e instanceof TypeElement t0 && implementsExtension(t0);
        if (extension && isEntity(e)) {
            error(e, "an extension is not an @Entity: it has no ID of its own");
            return null;
        }
        if (extension && (base == null || !isEntity(base))) {
            error(e, "an Extension<B> must name an @Entity type as B");
            return null;
        }
        if (e.getKind() != ElementKind.RECORD) {
            error(e, extension ? "an extension must be a record"
                    : e.getAnnotation(Edge.class) != null ? "@Edge is for records" : "@Entity is for records");
            return null;
        }
        TypeElement type = (TypeElement) e;
        if (!type.getTypeParameters().isEmpty()) {
            error(e, "an entity may not be generic");
            return null;
        }
        if (type.getModifiers().contains(Modifier.PRIVATE)) {
            error(e, "an entity may not be private");
            return null;
        }
        String table = extension ? snake(type.getSimpleName().toString()) : tableName(type);
        if (!validName(table)) {
            error(e, "the table name " + table + " is not a name: letters, digits and underscores, from a letter");
            return null;
        }
        boolean ok = true;
        String idComponent = null;
        String parent = null;
        boolean edge = type.getAnnotation(Edge.class) != null;
        String sourceEnd = null;
        String targetEnd = null;
        List<Part> parts = new ArrayList<>();
        for (RecordComponentElement c : type.getRecordComponents()) {
            boolean isSource = c.getAnnotation(Source.class) != null;
            boolean isTarget = c.getAnnotation(Target.class) != null;
            if ((isSource || isTarget) && !edge) {
                error(c, "@Source and @Target are for the components of an @Edge record");
                ok = false;
                continue;
            }
            if (isSource && isTarget) {
                error(c, "an edge's source and target are two components");
                ok = false;
                continue;
            }
            if (isSource || isTarget) {
                String end = isSource ? "@Source" : "@Target";
                if (isSource ? sourceEnd != null : targetEnd != null) {
                    error(c, "an edge has one " + end + "; " + (isSource ? sourceEnd : targetEnd) + " is already");
                    ok = false;
                } else if (!isRef(c.asType())) {
                    error(c, "the " + end + " must be a Ref to an entity type");
                    ok = false;
                } else if (c.getAnnotation(Nullable.class) != null) {
                    error(c, "the " + end + " may not be @Nullable");
                    ok = false;
                } else if (isSource) {
                    sourceEnd = c.getSimpleName().toString();
                } else {
                    targetEnd = c.getSimpleName().toString();
                }
            }
            if (extension && (c.getAnnotation(Id.class) != null || c.getAnnotation(Parent.class) != null)) {
                error(c, "an extension has no @Id or @Parent: it is keyed by its base");
                ok = false;
                continue;
            }
            if (c.getAnnotation(Parent.class) != null) {
                if (parent != null) {
                    error(c, "an entity has one @Parent; " + parent + " is already");
                    ok = false;
                } else if (!isRef(c.asType())) {
                    error(c, "a @Parent must be a Ref to an @Entity type");
                    ok = false;
                } else if (c.getAnnotation(Nullable.class) != null) {
                    error(c, "the @Parent may not be @Nullable");
                    ok = false;
                } else if (parentCycle(type)) {
                    error(c, "the @Parent types of " + type.getSimpleName() + " come back to it");
                    ok = false;
                } else {
                    parent = c.getSimpleName().toString();
                }
            }
            if (c.getAnnotation(Id.class) != null) {
                if (idComponent != null) {
                    error(c, "an entity has one @Id; " + idComponent + " is already");
                    ok = false;
                } else if (!isRefTo(c.asType(), type)) {
                    error(c, "the @Id must be a Ref<" + type.getSimpleName() + ">");
                    ok = false;
                } else if (c.getAnnotation(Nullable.class) != null) {
                    error(c, "the @Id may not be @Nullable");
                    ok = false;
                } else {
                    idComponent = c.getSimpleName().toString();
                }
                continue;
            }
            Part p = part(c, "", new HashSet<>());
            if (p == null) {
                ok = false;
            } else {
                parts.add(p);
            }
        }
        if (edge && (sourceEnd == null || targetEnd == null)) {
            error(e, "an @Edge needs one @Source and one @Target component, each a Ref");
            ok = false;
        }
        if (idComponent == null && !extension) {
            error(e, "an entity needs an @Id component of type Ref<" + type.getSimpleName() + ">");
            ok = false;
        }
        List<Leaf> leaves = new ArrayList<>();
        for (Part p : parts) {
            flatten(p, leaves);
        }
        if (ok && leaves.isEmpty()) {
            error(e, "an entity needs a column besides its @Id");
            ok = false;
        }
        Map<String, Leaf> byName = new HashMap<>();
        for (Leaf l : leaves) {
            if (byName.put(l.column(), l) != null) {
                error(e, "two components are stored as column " + l.column());
                ok = false;
            }
            if (l.column().equals("TYPE")) {
                error(e, "a column may not be named TYPE, the metamodel's field for the type");
                ok = false;
            }
        }
        List<Index> indexes = List.of(type.getAnnotationsByType(Index.class));
        for (Index i : indexes) {
            if (!validName(i.name())) {
                error(e, "index " + i.name() + " is not a name");
                ok = false;
            }
            if (i.on().length == 0) {
                error(e, "index " + i.name() + " has no columns");
                ok = false;
            }
            for (String c : i.on()) {
                Leaf l = byName.get(c);
                if (l == null) {
                    error(e, "index " + i.name() + " names no column: " + c + "; columns are " + byName.keySet());
                    ok = false;
                } else if (!l.type().isOrdered()) {
                    error(e, "index " + i.name() + " is over " + c + ", a json column, which has no order");
                    ok = false;
                }
            }
        }
        List<Check> checks = List.of(type.getAnnotationsByType(Check.class));
        Set<String> checkNames = new HashSet<>();
        for (Check k : checks) {
            if (!validName(k.name()) || !checkNames.add(k.name())) {
                error(e, "check " + k.name() + " is not a name, or not the only one so named");
                ok = false;
                continue;
            }
            try {
                Compiler.predicate(IrText.parseExpr(k.expr()), (source, column) -> {
                    Leaf l = source.isEmpty() ? byName.get(column) : null;
                    if (l == null) {
                        throw new ExprException("no column " + (source.isEmpty() ? "" : source + ".") + column);
                    }
                    return l.type();
                });
            } catch (ExprException x) {
                error(e, "check " + k.name() + " " + k.expr() + ": " + x.getMessage());
                ok = false;
            }
        }
        if (!ok) {
            return null;
        }
        String pkg = packageOf(type);
        String[] baseOf = extension ? new String[] {base.getQualifiedName().toString(), tableName(base)} : null;
        return new Model(type, pkg, metaName(type), type.getQualifiedName().toString(), table, idComponent, parts,
                leaves, indexes, checks, parent, baseOf, edge ? new String[] {sourceEnd, targetEnd} : null);
    }

    /** The part a component is stored as, or null after reporting why it cannot be. */
    private Part part(RecordComponentElement c, String prefix, Set<String> enclosing) {
        String component = c.getSimpleName().toString();
        String column = prefix + component;
        TypeMirror t = c.asType();
        boolean nullable = c.getAnnotation(Nullable.class) != null;
        OnDelete onDelete = c.getAnnotation(OnDelete.class);
        Decimal decimal = c.getAnnotation(Decimal.class);
        if (c.getAnnotation(Id.class) != null) {
            error(c, "only an entity's own component may be @Id");
            return null;
        }
        if (!validName(column)) {
            error(c, "the column name " + column + " is not a name");
            return null;
        }
        if (onDelete != null && !isRef(t)) {
            error(c, "@OnDelete is for Ref components");
            return null;
        }
        if (decimal != null) {
            if (!isNamed(t, "java.math.BigDecimal")) {
                error(c, "@Decimal is for BigDecimal components");
                return null;
            }
            if (decimal.precision() < 1 || decimal.scale() < 0 || decimal.scale() > decimal.precision()) {
                error(c, "@Decimal(precision = " + decimal.precision() + ", scale = " + decimal.scale()
                        + ") is not 0 <= scale <= precision, 1 <= precision");
                return null;
            }
        }
        int[] bounds = decimal == null ? null : new int[] {decimal.precision(), decimal.scale()};
        if (t.getKind().isPrimitive()) {
            if (nullable) {
                error(c, "a primitive component cannot be null; use its box");
                return null;
            }
            ColumnType ct = switch (t.getKind()) {
                case BOOLEAN -> ColumnType.BOOL;
                case INT -> ColumnType.INT4;
                case LONG -> ColumnType.INT8;
                case DOUBLE -> ColumnType.FLOAT8;
                default -> null;
            };
            if (ct == null) {
                error(c, "unsupported component type " + t + "; use boolean, int, long or double");
                return null;
            }
            String boxed = processingEnv.getTypeUtils().boxedClass((javax.lang.model.type.PrimitiveType) t)
                    .getQualifiedName().toString();
            return new Leaf(component, column, ct, true, Conv.PLAIN, t.toString(), boxed, null, null, null);
        }
        if (isBytes(t)) {
            return new Leaf(component, column, ColumnType.BYTES, !nullable, Conv.PLAIN, "byte[]", "byte[]", null,
                    null, null);
        }
        if (t.getKind() != TypeKind.DECLARED) {
            error(c, "unsupported component type " + t);
            return null;
        }
        DeclaredType d = (DeclaredType) t;
        TypeElement te = (TypeElement) d.asElement();
        String name = te.getQualifiedName().toString();
        ColumnType scalar = SCALARS.get(name);
        if (scalar != null) {
            return new Leaf(component, column, scalar, !nullable, Conv.PLAIN, name, name, null, null, bounds);
        }
        if (isRef(t)) {
            TypeElement target = refTarget(d);
            if (target == null || !isEntity(target)) {
                error(c, "a Ref must name an @Entity or @Edge type: " + t);
                return null;
            }
            DeleteRule rule = onDelete == null ? DeleteRule.RESTRICT : onDelete.value();
            if (rule == DeleteRule.SET_NULL && !nullable) {
                error(c, "a reference SET_NULL on delete must be @Nullable");
                return null;
            }
            String targetName = target.getQualifiedName().toString();
            return new Leaf(component, column, ColumnType.ID, !nullable, Conv.REF, ENTITY + "Ref<" + targetName + ">",
                    API + "Id", tableName(target), rule, null);
        }
        if (name.equals("java.util.List")) {
            if (d.getTypeArguments().size() != 1) {
                error(c, "a List component needs its element type");
                return null;
            }
            TypeMirror el = d.getTypeArguments().getFirst();
            ColumnType elType = isBytes(el) ? ColumnType.BYTES
                    : el.getKind() == TypeKind.DECLARED
                    ? SCALARS.get(((TypeElement) ((DeclaredType) el).asElement()).getQualifiedName().toString()) : null;
            if (elType == null || elType == ColumnType.JSON) {
                error(c, "a List component's elements must be a scalar type other than Json, not " + el);
                return null;
            }
            String elName = isBytes(el) ? "byte[]" : ((TypeElement) ((DeclaredType) el).asElement())
                    .getQualifiedName().toString();
            return new Leaf(component, column, ColumnType.arrayOf(elType), !nullable, Conv.LIST,
                    "java.util.List<" + elName + ">", elName, null, null, null);
        }
        if (te.getKind() == ElementKind.ENUM) {
            return new Leaf(component, column, ColumnType.TEXT, !nullable, Conv.ENUM, name, name, null, null, null);
        }
        if (te.getKind() == ElementKind.RECORD) {
            if (isEntity(te)) {
                error(c, te.getSimpleName() + " is an entity: refer to it with a Ref<" + te.getSimpleName() + ">");
                return null;
            }
            if (nullable) {
                error(c, "an embedded record cannot be @Nullable yet");
                return null;
            }
            if (!te.getTypeParameters().isEmpty() || !enclosing.add(name)) {
                error(c, "an embedded record may not be generic or contain itself: " + name);
                return null;
            }
            List<Part> parts = new ArrayList<>();
            boolean ok = true;
            for (RecordComponentElement f : te.getRecordComponents()) {
                Part p = part(f, column + "_", enclosing);
                if (p == null) {
                    ok = false;
                } else {
                    parts.add(p);
                }
            }
            enclosing.remove(name);
            if (!ok) {
                error(c, "embedded record " + te.getSimpleName() + " cannot be stored");
                return null;
            }
            return new Embedded(component, name, parts);
        }
        error(c, "unsupported component type " + t);
        return null;
    }

    /** Whether following @Parent references from {@code type} comes back to it. */
    private static boolean parentCycle(TypeElement type) {
        Set<String> seen = new HashSet<>();
        for (TypeElement t = type; t != null; ) {
            if (!seen.add(t.getQualifiedName().toString())) {
                return t.getQualifiedName().contentEquals(type.getQualifiedName());
            }
            TypeElement next = null;
            for (RecordComponentElement c : t.getRecordComponents()) {
                if (c.getAnnotation(Parent.class) != null && c.asType().getKind() == TypeKind.DECLARED) {
                    next = refTarget((DeclaredType) c.asType());
                }
            }
            t = next == null || next.getKind() != ElementKind.RECORD ? null : next;
        }
        return false;
    }

    private static void flatten(Part p, List<Leaf> out) {
        switch (p) {
            case Leaf l -> out.add(l);
            case Embedded e -> e.parts().forEach(q -> flatten(q, out));
        }
    }

    /** Whether {@code e} is an entity type: {@code @Entity}, or {@code @Edge}, which implies it. */
    private static boolean isEntity(Element e) {
        return e.getAnnotation(Entity.class) != null || e.getAnnotation(Edge.class) != null;
    }

    private boolean isRef(TypeMirror t) {
        return isNamed(t, ENTITY + "Ref");
    }

    private boolean isRefTo(TypeMirror t, TypeElement self) {
        if (!isRef(t)) {
            return false;
        }
        TypeElement target = refTarget((DeclaredType) t);
        return target != null && target.getQualifiedName().contentEquals(self.getQualifiedName());
    }

    private static TypeElement refTarget(DeclaredType ref) {
        if (ref.getTypeArguments().size() != 1 || ref.getTypeArguments().getFirst().getKind() != TypeKind.DECLARED) {
            return null;
        }
        return (TypeElement) ((DeclaredType) ref.getTypeArguments().getFirst()).asElement();
    }

    private static boolean isNamed(TypeMirror t, String name) {
        return t.getKind() == TypeKind.DECLARED
                && ((TypeElement) ((DeclaredType) t).asElement()).getQualifiedName().contentEquals(name);
    }

    private static boolean isBytes(TypeMirror t) {
        return t.getKind() == TypeKind.ARRAY && ((ArrayType) t).getComponentType().getKind() == TypeKind.BYTE;
    }

    /** The table of an entity type: {@code @Entity(table)} or {@code @Edge(table)}, or its simple name in snake case. */
    static String tableName(TypeElement type) {
        Entity e = type.getAnnotation(Entity.class);
        if (e != null && !e.table().isEmpty()) {
            return e.table();
        }
        Edge g = type.getAnnotation(Edge.class);
        if (g != null && !g.table().isEmpty()) {
            return g.table();
        }
        return snake(type.getSimpleName().toString());
    }

    /** {@code OrderLine} as {@code order_line}: an underscore before each capital that follows a small letter or digit. */
    static String snake(String name) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (Character.isUpperCase(ch) && i > 0
                    && (Character.isLowerCase(name.charAt(i - 1)) || Character.isDigit(name.charAt(i - 1)))) {
                out.append('_');
            }
            out.append(Character.toLowerCase(ch));
        }
        return out.toString();
    }

    /** The engine's rule for names (letters, digits and underscores, from a letter or underscore, at most 128). */
    static boolean validName(String name) {
        if (name.isEmpty() || name.length() > 128) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = c == '_' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || i > 0 && c >= '0' && c <= '9';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private String packageOf(TypeElement type) {
        PackageElement p = processingEnv.getElementUtils().getPackageOf(type);
        return p.isUnnamed() ? "" : p.getQualifiedName().toString();
    }

    /** {@code Person_} for {@code Person}; {@code Outer_Person_} for a record nested in {@code Outer}. */
    private static String metaName(TypeElement type) {
        StringBuilder name = new StringBuilder(type.getSimpleName()).append('_');
        for (Element e = type.getEnclosingElement(); e instanceof TypeElement outer; e = outer.getEnclosingElement()) {
            name.insert(0, outer.getSimpleName() + "_");
        }
        return name.toString();
    }

    // ---- graphs ----

    /**
     * A label of a graph being read.
     *
     * @param key    how the annotation names it: an edge type's simple name, or {@code <Type>.<component>}
     * @param field  its field in the metamodel
     * @param source the source end's entity type, qualified, and its metamodel's
     * @param target the target end's, likewise
     */
    private record LabelModel(String key, String name, String field, String table, String column, String source,
                              String target, String sourceMeta, String targetMeta) {

        LabelModel as(String alias) {
            return new LabelModel(key, alias, alias, table, column, source, target, sourceMeta, targetMeta);
        }
    }

    /** The qualified name of a type's metamodel class. */
    private String metaOf(TypeElement type) {
        String pkg = packageOf(type);
        return pkg.isEmpty() ? metaName(type) : pkg + "." + metaName(type);
    }

    /**
     * Checks a {@link Graph @Graph} interface and writes its metamodel; answers the metamodel's simple name, or null
     * after reporting why it cannot be a graph (slice 3 plan §7.2).
     */
    private String graph(Element e) {
        if (e.getKind() != ElementKind.INTERFACE) {
            error(e, "@Graph is for interfaces");
            return null;
        }
        TypeElement type = (TypeElement) e;
        if (!type.getTypeParameters().isEmpty()) {
            error(e, "a graph may not be generic");
            return null;
        }
        Map<String, AnnotationValue> values = values(mirror(e, ENTITY + "Graph"));
        String declared = (String) values.get("name").getValue();
        String name = declared.isEmpty() ? snake(type.getSimpleName().toString()) : declared;
        boolean ok = true;
        if (!validName(name)) {
            error(e, "the graph name " + name + " is not a name");
            ok = false;
        }
        String g = "graph " + name;
        Map<String, TypeElement> nodes = new LinkedHashMap<>();       // by qualified name
        for (TypeElement n : classes(values.get("nodes"))) {
            if (!isEntity(n)) {
                error(e, g + ": node " + n.getSimpleName() + " is not an @Entity or @Edge type");
                ok = false;
            } else if (nodes.put(n.getQualifiedName().toString(), n) != null) {
                error(e, g + ": node " + n.getSimpleName() + " is named twice");
                ok = false;
            }
        }
        if (nodes.isEmpty() && ok) {
            error(e, g + " has no nodes");
            ok = false;
        }
        List<LabelModel> labels = new ArrayList<>();
        for (TypeElement x : classes(values.get("edges"))) {
            String key = x.getSimpleName().toString();
            if (x.getAnnotation(Edge.class) == null) {
                error(e, g + ": edge " + key + " is not an @Edge type");
                ok = false;
                continue;
            }
            TypeElement source = null;
            TypeElement target = null;
            for (RecordComponentElement c : x.getRecordComponents()) {
                if (isRef(c.asType()) && c.getAnnotation(Source.class) != null) {
                    source = refTarget((DeclaredType) c.asType());
                }
                if (isRef(c.asType()) && c.getAnnotation(Target.class) != null) {
                    target = refTarget((DeclaredType) c.asType());
                }
            }
            if (source == null || target == null) {
                ok = false;                                           // reported on the edge type itself
                continue;
            }
            ok &= endsAreNodes(e, g + ": edge " + key, source, target, nodes);
            String table = tableName(x);
            labels.add(new LabelModel(key, table, table, table, null, source.getQualifiedName().toString(),
                    target.getQualifiedName().toString(), metaOf(source), metaOf(target)));
        }
        for (AnnotationValue v : list(values.get("references"))) {
            String key = (String) v.getValue();
            String r = g + ": reference " + key;
            int dot = key.indexOf('.');
            if (dot < 1 || dot != key.lastIndexOf('.') || dot == key.length() - 1) {
                error(e, r + " is not <NodeType>.<component>");
                ok = false;
                continue;
            }
            String typeName = key.substring(0, dot);
            String component = key.substring(dot + 1);
            List<TypeElement> owners = nodes.values().stream()
                    .filter(n -> n.getSimpleName().contentEquals(typeName)).toList();
            if (owners.size() != 1) {
                error(e, r + ": " + (owners.isEmpty() ? typeName + " is not a node of the graph"
                        : "two nodes are named " + typeName));
                ok = false;
                continue;
            }
            TypeElement owner = owners.getFirst();
            RecordComponentElement c = owner.getRecordComponents().stream()
                    .filter(x -> x.getSimpleName().contentEquals(component)).findFirst().orElse(null);
            if (c == null) {
                error(e, r + " does not exist");
                ok = false;
                continue;
            }
            if (!isRef(c.asType()) || c.getAnnotation(Id.class) != null || refTarget((DeclaredType) c.asType()) == null) {
                error(e, r + " is not a Ref");
                ok = false;
                continue;
            }
            TypeElement target = refTarget((DeclaredType) c.asType());
            ok &= endsAreNodes(e, r, owner, target, nodes);
            String table = tableName(owner);
            labels.add(new LabelModel(key, table + "." + component, table + "_" + component, table, component,
                    owner.getQualifiedName().toString(), target.getQualifiedName().toString(), metaOf(owner),
                    metaOf(target)));
        }
        for (AnnotationValue v : list(values.get("aliases"))) {
            Map<String, AnnotationValue> alias = values((AnnotationMirror) v.getValue());
            String key = (String) alias.get("label").getValue();
            String as = (String) alias.get("as").getValue();
            int at = -1;
            for (int i = 0; i < labels.size(); i++) {
                if (labels.get(i).key().equals(key)) {
                    at = i;
                }
            }
            if (at < 0) {
                error(e, g + ": an alias names no label of the graph: " + key);
                ok = false;
            } else if (!validName(as) || !SourceVersion.isName(as)) {
                error(e, g + ": the alias " + as + " of " + key + " is not a name");
                ok = false;
            } else {
                LabelModel l = labels.get(at);
                labels.set(at, l.as(as));
            }
        }
        Set<String> names = new HashSet<>();
        Set<String> fields = new HashSet<>();
        Set<String> keys = new HashSet<>();
        for (LabelModel l : labels) {
            if (!keys.add(l.key())) {
                error(e, g + " names " + l.key() + " twice");
                ok = false;
            } else if (!names.add(l.name())) {
                error(e, g + " has two labels named " + l.name());
                ok = false;
            } else if (!fields.add(l.field()) || l.field().equals("TYPE") || !SourceVersion.isName(l.field())) {
                error(e, g + ": label " + l.name() + " would be field " + l.field()
                        + ", which is taken or not a Java name; give it an alias");
                ok = false;
            }
        }
        if (!ok) {
            return null;
        }
        writeGraph(type, name, nodes.values().stream().map(EntityProcessor::tableName).toList(), labels);
        return metaName(type);
    }

    private boolean endsAreNodes(Element e, String what, TypeElement source, TypeElement target,
                                 Map<String, TypeElement> nodes) {
        boolean ok = true;
        for (TypeElement end : List.of(source, target)) {
            if (!nodes.containsKey(end.getQualifiedName().toString())) {
                error(e, what + ": " + (end == source ? "source " : "target ") + end.getSimpleName()
                        + " is not a node of the graph");
                ok = false;
            }
        }
        return ok;
    }

    private void writeGraph(TypeElement type, String name, List<String> nodes, List<LabelModel> labels) {
        String pkg = packageOf(type);
        String meta = metaName(type);
        StringBuilder s = new StringBuilder();
        if (!pkg.isEmpty()) {
            s.append("package ").append(pkg).append(";\n\n");
        }
        s.append("/** The metamodel of graph {@link ").append(type.getQualifiedName())
                .append("}, generated by knowledge-processor. */\n");
        s.append("@javax.annotation.processing.Generated(\"").append(EntityProcessor.class.getName()).append("\")\n");
        s.append("public final class ").append(meta).append(" {\n\n");
        s.append("    private ").append(meta).append("() {\n    }\n\n");
        s.append("    /** The graph type: its definition. */\n");
        s.append("    public static final ").append(ENTITY).append("GraphType TYPE = new Type();\n");
        for (LabelModel l : labels) {
            s.append("\n    /** Label ").append(l.name()).append(". */\n");
            s.append("    public static final ").append(ENTITY).append("EdgeLabel<").append(l.source()).append(", ")
                    .append(l.target()).append("> ").append(l.field()).append(" =\n            new ").append(ENTITY)
                    .append("EdgeLabel<>(TYPE, ").append(literal(l.name())).append(", ").append(l.sourceMeta())
                    .append(".TYPE, ").append(l.targetMeta()).append(".TYPE);\n");
        }
        s.append("\n    private static final class Type implements ").append(ENTITY).append("GraphType {\n\n");
        s.append("        private static final ").append(API).append("GraphDef GRAPH = new ").append(API)
                .append("GraphDef(").append(literal(name)).append(",\n                java.util.List.of(");
        for (int i = 0; i < nodes.size(); i++) {
            s.append(i == 0 ? "" : ", ").append(literal(nodes.get(i)));
        }
        s.append("),\n                java.util.List.of(");
        for (int i = 0; i < labels.size(); i++) {
            LabelModel l = labels.get(i);
            s.append(i == 0 ? "\n" : ",\n").append("                        new ").append(API)
                    .append("GraphDef.Label(").append(literal(l.name())).append(", ").append(literal(l.table()))
                    .append(", ").append(l.column() == null ? "null" : literal(l.column())).append(')');
        }
        s.append("));\n\n");
        s.append("        @Override\n        public ").append(API).append("GraphDef graph() {\n")
                .append("            return GRAPH;\n        }\n    }\n}\n");
        writeFile(pkg.isEmpty() ? meta : pkg + "." + meta, s.toString(), type);
    }

    // ---- embedding spaces ----

    /**
     * Checks an {@link Embedding @Embedding} interface and writes its metamodel; answers the metamodel's simple name,
     * or null after reporting why it cannot be a space (slice 4 plan §7.1).
     */
    private String embedding(Element e) {
        if (e.getKind() != ElementKind.INTERFACE) {
            error(e, "@Embedding is for interfaces");
            return null;
        }
        TypeElement type = (TypeElement) e;
        if (!type.getTypeParameters().isEmpty()) {
            error(e, "an embedding space may not be generic");
            return null;
        }
        Map<String, AnnotationValue> values = values(mirror(e, ENTITY + "Embedding"));
        String key = (String) values.get("key").getValue();
        String s = "embedding " + key;
        boolean ok = true;
        Map<String, TypeElement> of = new LinkedHashMap<>();         // by qualified name
        for (TypeElement t : classes(values.get("of"))) {
            if (!isEntity(t)) {
                error(e, s + ": " + t.getSimpleName() + " is not an @Entity or @Edge type");
                ok = false;
            } else if (of.put(t.getQualifiedName().toString(), t) != null) {
                error(e, s + ": " + t.getSimpleName() + " is named twice");
                ok = false;
            }
        }
        List<String> sources = new ArrayList<>();
        for (AnnotationValue v : list(values.get("from"))) {
            String component = (String) v.getValue();
            sources.add(component);
            for (TypeElement t : of.values()) {
                RecordComponentElement c = t.getRecordComponents().stream()
                        .filter(x -> x.getSimpleName().contentEquals(component)).findFirst().orElse(null);
                if (c == null) {
                    error(e, s + ": source " + component + " is not a component of " + t.getSimpleName());
                    ok = false;
                } else if (c.asType() instanceof DeclaredType d && d.asElement().getKind() == ElementKind.RECORD
                        && !isRef(c.asType())) {
                    error(e, s + ": source " + component + " of " + t.getSimpleName()
                            + " is an embedded record; name one of its columns' components instead");
                    ok = false;
                }
            }
        }
        dev.vexelray.knowledge.api.vector.ElementType elementType = dev.vexelray.knowledge.api.vector.ElementType
                .valueOf(enumName(values.get("type")));
        int dims = (Integer) values.get("dims").getValue();
        boolean synchronous = (Boolean) values.get("synchronous").getValue();
        double threshold = (Double) values.get("threshold").getValue();
        EmbeddingState state = EmbeddingState.valueOf(enumName(values.get("state")));
        if (state != EmbeddingState.ACTIVE && state != EmbeddingState.BUILDING) {
            error(e, s + ": a space is declared ACTIVE or BUILDING, not " + state);
            ok = false;
        }
        List<EmbeddingDef.VectorIndex> indexes = new ArrayList<>();
        for (AnnotationValue v : list(values.get("indexes"))) {
            Map<String, AnnotationValue> h = values((AnnotationMirror) v.getValue());
            try {
                indexes.add(EmbeddingDef.Hnsw.of(ScoreMode.valueOf(enumName(h.get("metric"))),
                        (Integer) h.get("m").getValue(), (Integer) h.get("efConstruction").getValue()));
            } catch (IllegalArgumentException x) {
                error(e, s + ": " + x.getMessage());
                ok = false;
            }
        }
        // Indexes of other kinds: their plugins check the parameters when the space is registered (§17 Q25).
        for (AnnotationValue v : list(values.get("vectorIndexes"))) {
            Map<String, AnnotationValue> x = values((AnnotationMirror) v.getValue());
            String kind = (String) x.get("kind").getValue();
            Map<String, String> params = new java.util.TreeMap<>();
            for (AnnotationValue pv : list(x.get("params"))) {
                String p = (String) pv.getValue();
                int eq = p.indexOf('=');
                if (eq <= 0) {
                    error(e, s + ": vector index " + kind + ": parameter " + p + " is not name=value");
                    ok = false;
                } else if (params.put(p.substring(0, eq), p.substring(eq + 1)) != null) {
                    error(e, s + ": vector index " + kind + " names parameter " + p.substring(0, eq) + " twice");
                    ok = false;
                }
            }
            try {
                indexes.add(new EmbeddingDef.VectorIndex(kind, ScoreMode.valueOf(enumName(x.get("metric"))), params));
            } catch (IllegalArgumentException y) {
                error(e, s + ": " + y.getMessage());
                ok = false;
            }
        }
        if (of.isEmpty() && ok) {
            error(e, s + " applies to no type");
            ok = false;
        }
        if (!ok) {
            return null;
        }
        List<String> tables = of.values().stream().map(EntityProcessor::tableName).toList();
        EmbeddingDef def;
        try {
            def = new EmbeddingDef(key, tables, sources, elementType, dims, synchronous, indexes,
                    Double.isNaN(threshold) ? null : threshold, state);
        } catch (IllegalArgumentException x) {
            error(e, x.getMessage());
            return null;
        }
        writeEmbedding(type, def, List.copyOf(of.values()));
        return metaName(type);
    }

    /** The constant an enum-valued annotation element names. */
    private static String enumName(AnnotationValue v) {
        return ((javax.lang.model.element.VariableElement) v.getValue()).getSimpleName().toString();
    }

    private void writeEmbedding(TypeElement type, EmbeddingDef def, List<TypeElement> of) {
        String pkg = packageOf(type);
        String meta = metaName(type);
        String vector = API + "vector.";
        StringBuilder s = new StringBuilder();
        if (!pkg.isEmpty()) {
            s.append("package ").append(pkg).append(";\n\n");
        }
        s.append("/** The metamodel of embedding space {@link ").append(type.getQualifiedName())
                .append("}, generated by knowledge-processor. */\n");
        s.append("@javax.annotation.processing.Generated(\"").append(EntityProcessor.class.getName()).append("\")\n");
        s.append("public final class ").append(meta).append(" {\n\n");
        s.append("    private ").append(meta).append("() {\n    }\n\n");
        s.append("    /** The space type: its definition. */\n");
        s.append("    public static final ").append(ENTITY).append("SpaceType TYPE = new Type();\n");
        for (TypeElement t : of) {
            String field = of.size() == 1 ? "SPACE" : "SPACE_" + tableName(t).toUpperCase(Locale.ROOT);
            s.append("\n    /** The space over {@link ").append(t.getQualifiedName()).append("}. */\n");
            s.append("    public static final ").append(ENTITY).append("Space<").append(t.getQualifiedName())
                    .append("> ").append(field).append(" =\n            new ").append(ENTITY).append("Space<>(TYPE, ")
                    .append(metaOf(t)).append(".TYPE);\n");
        }
        s.append("\n    private static final class Type implements ").append(ENTITY).append("SpaceType {\n\n");
        s.append("        private static final ").append(API).append("EmbeddingDef DEF = new ").append(API)
                .append("EmbeddingDef(").append(literal(def.key())).append(",\n                java.util.List.of(");
        for (int i = 0; i < def.tables().size(); i++) {
            s.append(i == 0 ? "" : ", ").append(literal(def.tables().get(i)));
        }
        s.append("),\n                java.util.List.of(");
        for (int i = 0; i < def.sources().size(); i++) {
            s.append(i == 0 ? "" : ", ").append(literal(def.sources().get(i)));
        }
        s.append("),\n                ").append(vector).append("ElementType.").append(def.type().name()).append(", ")
                .append(def.dims()).append(", ").append(def.synchronous()).append(",\n                java.util.List.of(");
        for (int i = 0; i < def.indexes().size(); i++) {
            EmbeddingDef.VectorIndex h = def.indexes().get(i);
            s.append(i == 0 ? "" : ", ").append("new ").append(API).append("EmbeddingDef.VectorIndex(")
                    .append(literal(h.kind())).append(", ").append(vector).append("ScoreMode.").append(h.metric().name())
                    .append(", java.util.Map.ofEntries(");
            int j = 0;
            for (Map.Entry<String, String> p : h.params().entrySet()) {
                s.append(j++ == 0 ? "" : ", ").append("java.util.Map.entry(").append(literal(p.getKey())).append(", ")
                        .append(literal(p.getValue())).append(')');
            }
            s.append("))");
        }
        s.append("),\n                ").append(def.threshold() == null ? "null"
                        : "Double.valueOf(" + Double.toString(def.threshold()) + ")")
                .append(", ").append(vector).append("EmbeddingState.").append(def.state().name()).append(");\n\n");
        s.append("        @Override\n        public ").append(API).append("EmbeddingDef embedding() {\n")
                .append("            return DEF;\n        }\n    }\n}\n");
        writeFile(pkg.isEmpty() ? meta : pkg + "." + meta, s.toString(), type);
    }

    /** The annotation named {@code name} on {@code e}. */
    private static AnnotationMirror mirror(Element e, String name) {
        for (AnnotationMirror m : e.getAnnotationMirrors()) {
            if (((TypeElement) m.getAnnotationType().asElement()).getQualifiedName().contentEquals(name)) {
                return m;
            }
        }
        throw new IllegalStateException("no @" + name + " on " + e);
    }

    /** An annotation's values, defaults included, by element name. */
    private Map<String, AnnotationValue> values(AnnotationMirror m) {
        Map<String, AnnotationValue> out = new HashMap<>();
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> v
                : processingEnv.getElementUtils().getElementValuesWithDefaults(m).entrySet()) {
            out.put(v.getKey().getSimpleName().toString(), v.getValue());
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<? extends AnnotationValue> list(AnnotationValue v) {
        return v.getValue() instanceof List<?> l ? (List<? extends AnnotationValue>) l : List.of(v);
    }

    /** The types an array of class literals names; one that does not resolve is left to javac to report. */
    private static List<TypeElement> classes(AnnotationValue v) {
        List<TypeElement> out = new ArrayList<>();
        for (AnnotationValue x : list(v)) {
            if (x.getValue() instanceof DeclaredType d && d.asElement() instanceof TypeElement t) {
                out.add(t);
            }
        }
        return out;
    }

    // ---- writing ----

    private void write(Model m) {
        String self = m.javaType();
        StringBuilder s = new StringBuilder();
        if (!m.pkg().isEmpty()) {
            s.append("package ").append(m.pkg()).append(";\n\n");
        }
        s.append("/** The metamodel of {@link ").append(self).append("}, generated by knowledge-processor. */\n");
        s.append("@javax.annotation.processing.Generated(\"").append(EntityProcessor.class.getName()).append("\")\n");
        s.append("public final class ").append(m.metaName()).append(" {\n\n");
        s.append("    private ").append(m.metaName()).append("() {\n    }\n\n");
        String typeIface = m.base() == null ? ENTITY + "EntityType<" + self + ">"
                : ENTITY + "ExtensionType<" + self + ", " + m.base()[0] + ">";
        s.append("    /** The ").append(m.base() == null ? "entity" : "extension")
                .append(" type: its table and its codec. */\n");
        s.append("    public static final ").append(typeIface).append(" TYPE = new Type();\n");
        for (Leaf l : m.leaves()) {
            s.append('\n');
            if (l.conv() == Conv.REF) {
                String target = l.javaType().substring((ENTITY + "Ref<").length(), l.javaType().length() - 1);
                s.append("    public static final ").append(ENTITY).append("RefColumn<").append(self).append(", ")
                        .append(target).append("> ").append(l.column()).append(" =\n            new ")
                        .append(ENTITY).append("RefColumn<>(").append(literal(m.table())).append(", ").append(literal(l.column())).append(", ")
                        .append(literal(l.refTarget())).append(");\n");
            } else {
                String v = l.conv() == Conv.ENUM ? l.javaType() : l.conv() == Conv.LIST ? l.javaType() : l.boxed();
                s.append("    public static final ").append(ENTITY).append("Column<").append(self).append(", ")
                        .append(v).append("> ").append(l.column()).append(" =\n            new ").append(ENTITY)
                        .append("Column<>(").append(literal(m.table())).append(", ").append(literal(l.column())).append(", ").append(API)
                        .append("ColumnType.").append(l.type().name()).append(");\n");
            }
        }
        s.append("\n    private static final class Type implements ").append(typeIface).append(" {\n\n");
        s.append("        private static final ").append(API).append("TableDef TABLE = new ").append(API)
                .append("TableDef(").append(literal(m.table())).append(",\n");
        s.append("                java.util.List.of(");
        for (int i = 0; i < m.leaves().size(); i++) {
            Leaf l = m.leaves().get(i);
            s.append(i == 0 ? "\n" : ",\n").append("                        new ").append(API).append("ColumnDef(")
                    .append(literal(l.column())).append(", ").append(API).append("ColumnType.").append(l.type().name())
                    .append(", ").append(l.notNull()).append(')');
        }
        s.append("),\n                java.util.List.of(");
        for (int i = 0; i < m.indexes().size(); i++) {
            Index x = m.indexes().get(i);
            s.append(i == 0 ? "\n" : ",\n").append("                        new ").append(API).append("IndexDef(")
                    .append(literal(x.name())).append(", java.util.List.of(");
            for (int k = 0; k < x.on().length; k++) {
                s.append(k == 0 ? "" : ", ").append(literal(x.on()[k]));
            }
            s.append("), ").append(x.unique()).append(')');
        }
        s.append("),\n                java.util.List.of(");
        boolean first = true;
        for (Leaf l : m.leaves()) {
            if (l.conv() == Conv.REF) {
                s.append(first ? "\n" : ",\n").append("                        new ").append(API).append("RefDef(")
                        .append(literal(l.column())).append(", ").append(literal(l.refTarget())).append(", ")
                        .append(API).append("DeleteRule.").append(l.onDelete().name()).append(')');
                first = false;
            }
        }
        s.append("),\n                java.util.List.of(");
        for (int i = 0; i < m.checks().size(); i++) {
            Check k = m.checks().get(i);
            s.append(i == 0 ? "\n" : ",\n").append("                        new ").append(API).append("CheckDef(")
                    .append(literal(k.name())).append(", ").append(literal(k.expr())).append(')');
        }
        s.append("),\n                ").append(m.parent() == null ? "null" : literal(m.parent())).append(", ")
                .append(m.base() == null ? "null" : literal(m.base()[1])).append(",\n                ")
                .append(m.edge() == null ? "null" : "new " + API + "EdgeDef(" + literal(m.edge()[0]) + ", "
                        + literal(m.edge()[1]) + ")").append(");\n\n");
        s.append("        @Override\n        public ").append(API).append("TableDef table() {\n")
                .append("            return TABLE;\n        }\n\n");
        s.append("        @Override\n        public Class<").append(self).append("> javaType() {\n")
                .append("            return ").append(self).append(".class;\n        }\n\n");
        if (m.base() == null) {
            s.append("        @Override\n        public ").append(ENTITY).append("Ref<").append(self).append("> id(")
                    .append(self).append(" e) {\n            return e.").append(m.idComponent())
                    .append("();\n        }\n\n");
        }
        s.append("        @Override\n        public ").append(API).append("Row toRow(").append(self).append(" e) {\n");
        s.append("            Object[] v = new Object[").append(m.leaves().size()).append("];\n");
        int[] next = {0};
        for (Part p : m.parts()) {
            toRow(s, p, "e", next);
        }
        s.append("            return ").append(API).append("Row.of(v);\n        }\n\n");
        s.append("        @Override\n        public ").append(self).append(" fromRow(")
                .append(m.base() == null ? API + "Id id, " : "").append(API).append("Row r) {\n");
        s.append("            return new ").append(self).append('(');
        next[0] = 0;
        boolean firstArg = true;
        for (RecordComponentElement c : m.element().getRecordComponents()) {
            s.append(firstArg ? "" : ", ");
            firstArg = false;
            if (m.idComponent() != null && c.getSimpleName().contentEquals(m.idComponent())) {
                s.append(ENTITY).append("Ref.of(id)");
            } else {
                Part p = m.parts().stream().filter(q -> component(q).contentEquals(c.getSimpleName())).findFirst()
                        .orElseThrow();
                fromRow(s, p, next);
            }
        }
        s.append(");\n        }\n    }\n}\n");
        String fqn = m.pkg().isEmpty() ? m.metaName() : m.pkg() + "." + m.metaName();
        writeFile(fqn, s.toString(), m.element());
    }

    private static String component(Part p) {
        return switch (p) {
            case Leaf l -> l.component();
            case Embedded e -> e.component();
        };
    }

    private static void toRow(StringBuilder s, Part p, String owner, int[] next) {
        switch (p) {
            case Leaf l -> {
                String read = owner + "." + l.component() + "()";
                String value = switch (l.conv()) {
                    case PLAIN -> l.decimal() == null ? read : ENTITY + "Codecs.decimal(" + read + ", "
                            + l.decimal()[0] + ", " + l.decimal()[1] + ", " + literal(l.column()) + ")";
                    case REF -> ENTITY + "Codecs.id(" + read + ")";
                    case ENUM -> ENTITY + "Codecs.name(" + read + ")";
                    case LIST -> read;
                };
                s.append("            v[").append(next[0]++).append("] = ").append(value).append(";\n");
            }
            case Embedded e -> {
                String local = "x_" + (owner.equals("e") ? "" : owner.substring(2) + "_") + e.component();
                s.append("            ").append(e.javaType()).append(' ').append(local).append(" = ")
                        .append(ENTITY).append("Codecs.present(").append(owner).append('.').append(e.component())
                        .append("(), ").append(literal(e.component())).append(");\n");
                for (Part q : e.parts()) {
                    toRow(s, q, local, next);
                }
            }
        }
    }

    private static void fromRow(StringBuilder s, Part p, int[] next) {
        switch (p) {
            case Leaf l -> {
                String get = "r.get(" + next[0]++ + ")";
                switch (l.conv()) {
                    case PLAIN -> s.append('(').append(l.boxed()).append(") ").append(get);
                    case REF -> s.append(ENTITY).append("Codecs.<")
                            .append(l.javaType(), (ENTITY + "Ref<").length(), l.javaType().length() - 1)
                            .append(">ref(").append(get).append(')');
                    case ENUM -> s.append(ENTITY).append("Codecs.constant(").append(get).append(", ")
                            .append(l.javaType()).append(".values())");
                    case LIST -> s.append(ENTITY).append("Codecs.<").append(l.boxed()).append(">list(").append(get)
                            .append(')');
                }
            }
            case Embedded e -> {
                s.append("new ").append(e.javaType()).append('(');
                for (int i = 0; i < e.parts().size(); i++) {
                    s.append(i == 0 ? "" : ", ");
                    fromRow(s, e.parts().get(i), next);
                }
                s.append(')');
            }
        }
    }

    private void writeSchema(String pkg, List<String> metas, List<String> extensions, List<String> graphs,
                             List<String> spaces) {
        String last = pkg.isEmpty() ? "Default" : pkg.substring(pkg.lastIndexOf('.') + 1);
        String name = Character.toUpperCase(last.charAt(0)) + last.substring(1) + "Schema";
        StringBuilder s = new StringBuilder();
        if (!pkg.isEmpty()) {
            s.append("package ").append(pkg).append(";\n\n");
        }
        s.append("/** The entity types, graphs and embedding spaces of this package, for Engine.register; generated by knowledge-processor. */\n");
        s.append("@javax.annotation.processing.Generated(\"").append(EntityProcessor.class.getName()).append("\")\n");
        s.append("public final class ").append(name).append(" implements ").append(ENTITY).append("Schema {\n\n");
        s.append("    public static final ").append(name).append(" INSTANCE = new ").append(name).append("();\n\n");
        s.append("    private ").append(name).append("() {\n    }\n\n");
        s.append("    @Override\n    public java.util.List<").append(ENTITY).append("EntityType<?>> types() {\n");
        s.append("        return java.util.List.of(");
        for (int i = 0; i < metas.size(); i++) {
            s.append(i == 0 ? "" : ", ").append(metas.get(i)).append(".TYPE");
        }
        s.append(");\n    }\n");
        if (!extensions.isEmpty()) {
            s.append("\n    @Override\n    public java.util.List<").append(ENTITY)
                    .append("ExtensionType<?, ?>> extensions() {\n        return java.util.List.of(");
            for (int i = 0; i < extensions.size(); i++) {
                s.append(i == 0 ? "" : ", ").append(extensions.get(i)).append(".TYPE");
            }
            s.append(");\n    }\n");
        }
        if (!graphs.isEmpty()) {
            s.append("\n    @Override\n    public java.util.List<").append(ENTITY)
                    .append("GraphType> graphs() {\n        return java.util.List.of(");
            for (int i = 0; i < graphs.size(); i++) {
                s.append(i == 0 ? "" : ", ").append(graphs.get(i)).append(".TYPE");
            }
            s.append(");\n    }\n");
        }
        if (!spaces.isEmpty()) {
            s.append("\n    @Override\n    public java.util.List<").append(ENTITY)
                    .append("SpaceType> embeddings() {\n        return java.util.List.of(");
            for (int i = 0; i < spaces.size(); i++) {
                s.append(i == 0 ? "" : ", ").append(spaces.get(i)).append(".TYPE");
            }
            s.append(");\n    }\n");
        }
        s.append("}\n");
        writeFile(pkg.isEmpty() ? name : pkg + "." + name, s.toString(), null);
    }

    private void writeFile(String fqn, String source, Element origin) {
        try (Writer w = (origin == null ? processingEnv.getFiler().createSourceFile(fqn)
                : processingEnv.getFiler().createSourceFile(fqn, origin)).openWriter()) {
            w.write(source);
        } catch (IOException e) {
            error(origin, "cannot write " + fqn + ": " + e.getMessage());
        }
    }

    /** A Java string literal. */
    static String literal(String s) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20 || c > 0x7E) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    private void error(Element e, String message) {
        processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, message, e);
    }
}
