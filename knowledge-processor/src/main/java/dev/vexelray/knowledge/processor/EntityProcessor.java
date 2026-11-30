package dev.vexelray.knowledge.processor;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.Check;
import dev.vexelray.knowledge.api.entity.Decimal;
import dev.vexelray.knowledge.api.entity.Entity;
import dev.vexelray.knowledge.api.entity.Id;
import dev.vexelray.knowledge.api.entity.Index;
import dev.vexelray.knowledge.api.entity.Nullable;
import dev.vexelray.knowledge.api.entity.OnDelete;
import dev.vexelray.knowledge.expr.Compiler;
import dev.vexelray.knowledge.expr.ExprException;
import dev.vexelray.knowledge.expr.IrText;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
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
 * references only {@code knowledge-api} and the JDK.
 *
 * <p>Everything §7.2 refuses is a compile error at the offending element. The emitter is plain string building.
 */
@SupportedAnnotationTypes("dev.vexelray.knowledge.api.entity.Entity")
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

    /** What is known of one entity once it has been read. */
    private record Model(TypeElement element, String pkg, String metaName, String javaType, String table,
                         String idComponent, List<Part> parts, List<Leaf> leaves, List<Index> indexes,
                         List<Check> checks) {
    }

    private final Map<String, List<String>> schemas = new LinkedHashMap<>();
    private final Set<String> schemasWritten = new HashSet<>();

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latestSupported();
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
        Map<String, List<String>> found = new LinkedHashMap<>();
        for (Element e : round.getElementsAnnotatedWith(Entity.class)) {
            Model m = read(e);
            if (m != null) {
                write(m);
                found.computeIfAbsent(m.pkg(), k -> new ArrayList<>()).add(m.metaName());
            }
        }
        for (Map.Entry<String, List<String>> p : found.entrySet()) {
            if (schemasWritten.contains(p.getKey())) {
                error(null, "entities of package " + p.getKey() + " appeared in a later round; its schema is written");
                continue;
            }
            schemas.computeIfAbsent(p.getKey(), k -> new ArrayList<>()).addAll(p.getValue());
            writeSchema(p.getKey(), schemas.get(p.getKey()));
            schemasWritten.add(p.getKey());
        }
        return true;
    }

    // ---- reading ----

    private Model read(Element e) {
        if (e.getKind() != ElementKind.RECORD) {
            error(e, "@Entity is for records");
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
        String table = tableName(type);
        if (!validName(table)) {
            error(e, "the table name " + table + " is not a name: letters, digits and underscores, from a letter");
            return null;
        }
        boolean ok = true;
        String idComponent = null;
        List<Part> parts = new ArrayList<>();
        for (RecordComponentElement c : type.getRecordComponents()) {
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
        if (idComponent == null) {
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
        return new Model(type, pkg, metaName(type), type.getQualifiedName().toString(), table, idComponent, parts,
                leaves, indexes, checks);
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
            if (target == null || target.getAnnotation(Entity.class) == null) {
                error(c, "a Ref must name an @Entity type: " + t);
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
            if (te.getAnnotation(Entity.class) != null) {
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

    private static void flatten(Part p, List<Leaf> out) {
        switch (p) {
            case Leaf l -> out.add(l);
            case Embedded e -> e.parts().forEach(q -> flatten(q, out));
        }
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

    /** The table of an entity type: {@code @Entity(table)}, or its simple name in snake case. */
    static String tableName(TypeElement type) {
        Entity e = type.getAnnotation(Entity.class);
        if (e != null && !e.table().isEmpty()) {
            return e.table();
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
        s.append("    /** The entity type: its table and its codec. */\n");
        s.append("    public static final ").append(ENTITY).append("EntityType<").append(self).append("> TYPE = new Type();\n");
        for (Leaf l : m.leaves()) {
            s.append('\n');
            if (l.conv() == Conv.REF) {
                String target = l.javaType().substring((ENTITY + "Ref<").length(), l.javaType().length() - 1);
                s.append("    public static final ").append(ENTITY).append("RefColumn<").append(self).append(", ")
                        .append(target).append("> ").append(l.column()).append(" =\n            new ")
                        .append(ENTITY).append("RefColumn<>(TYPE, ").append(literal(l.column())).append(", ")
                        .append(literal(l.refTarget())).append(");\n");
            } else {
                String v = l.conv() == Conv.ENUM ? l.javaType() : l.conv() == Conv.LIST ? l.javaType() : l.boxed();
                s.append("    public static final ").append(ENTITY).append("Column<").append(self).append(", ")
                        .append(v).append("> ").append(l.column()).append(" =\n            new ").append(ENTITY)
                        .append("Column<>(TYPE, ").append(literal(l.column())).append(", ").append(API)
                        .append("ColumnType.").append(l.type().name()).append(");\n");
            }
        }
        s.append("\n    private static final class Type implements ").append(ENTITY).append("EntityType<")
                .append(self).append("> {\n\n");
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
        s.append("));\n\n");
        s.append("        @Override\n        public ").append(API).append("TableDef table() {\n")
                .append("            return TABLE;\n        }\n\n");
        s.append("        @Override\n        public Class<").append(self).append("> javaType() {\n")
                .append("            return ").append(self).append(".class;\n        }\n\n");
        s.append("        @Override\n        public ").append(ENTITY).append("Ref<").append(self).append("> id(")
                .append(self).append(" e) {\n            return e.").append(m.idComponent()).append("();\n        }\n\n");
        s.append("        @Override\n        public ").append(API).append("Row toRow(").append(self).append(" e) {\n");
        s.append("            Object[] v = new Object[").append(m.leaves().size()).append("];\n");
        int[] next = {0};
        for (Part p : m.parts()) {
            toRow(s, p, "e", next);
        }
        s.append("            return ").append(API).append("Row.of(v);\n        }\n\n");
        s.append("        @Override\n        public ").append(self).append(" fromRow(").append(API)
                .append("Id id, ").append(API).append("Row r) {\n");
        s.append("            return new ").append(self).append('(');
        next[0] = 0;
        boolean firstArg = true;
        for (RecordComponentElement c : m.element().getRecordComponents()) {
            s.append(firstArg ? "" : ", ");
            firstArg = false;
            if (c.getSimpleName().contentEquals(m.idComponent())) {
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

    private void writeSchema(String pkg, List<String> metas) {
        String last = pkg.isEmpty() ? "Default" : pkg.substring(pkg.lastIndexOf('.') + 1);
        String name = Character.toUpperCase(last.charAt(0)) + last.substring(1) + "Schema";
        StringBuilder s = new StringBuilder();
        if (!pkg.isEmpty()) {
            s.append("package ").append(pkg).append(";\n\n");
        }
        s.append("/** The entity types of this package, for Engine.register; generated by knowledge-processor. */\n");
        s.append("@javax.annotation.processing.Generated(\"").append(EntityProcessor.class.getName()).append("\")\n");
        s.append("public final class ").append(name).append(" implements ").append(ENTITY).append("Schema {\n\n");
        s.append("    public static final ").append(name).append(" INSTANCE = new ").append(name).append("();\n\n");
        s.append("    private ").append(name).append("() {\n    }\n\n");
        s.append("    @Override\n    public java.util.List<").append(ENTITY).append("EntityType<?>> types() {\n");
        s.append("        return java.util.List.of(");
        for (int i = 0; i < metas.size(); i++) {
            s.append(i == 0 ? "" : ", ").append(metas.get(i)).append(".TYPE");
        }
        s.append(");\n    }\n}\n");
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
