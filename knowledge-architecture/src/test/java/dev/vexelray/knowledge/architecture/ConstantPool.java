package dev.vexelray.knowledge.architecture;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * What a class file mentions, read from its constant pool (JVMS 4.4), as {@code vexelray-runtime-architecture} does,
 * with no bytecode library. Unlike the siblings' reader it also resolves member references, so a guard can tell
 * {@code Class.forName} from {@code Charset.forName} and {@code new Thread} from {@code Thread.currentThread}.
 *
 * @param utf8    every UTF-8 entry: names, descriptors and string constants
 * @param classes every class the file refers to, in internal form ({@code java/lang/Thread}), from class constants
 *                and from field, method and signature descriptors
 * @param members every field and method the file refers to, as {@code owner.name}
 *                ({@code java/lang/Thread.<init>})
 */
record ConstantPool(List<String> utf8, Set<String> classes, Set<String> members) {

    private static final Pattern DESCRIBED = Pattern.compile("L([\\w$]+(?:/[\\w$]+)+)[;<]");

    /** Every class file in the module (jar or classes directory) that holds {@code anchor}, by file name. */
    static Map<String, ConstantPool> module(Class<?> anchor) {
        try {
            Path where = Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
            Map<String, ConstantPool> out = new TreeMap<>();
            if (Files.isDirectory(where)) {
                try (Stream<Path> files = Files.walk(where)) {
                    for (Path f : files.filter(p -> p.toString().endsWith(".class")).toList()) {
                        out.put(where.relativize(f).toString().replace('\\', '/'), read(Files.readAllBytes(f)));
                    }
                }
            } else {
                try (JarFile jar = new JarFile(where.toFile())) {
                    for (JarEntry e : jar.stream().filter(e -> e.getName().endsWith(".class")).toList()) {
                        try (InputStream in = jar.getInputStream(e)) {
                            out.put(e.getName(), read(in.readAllBytes()));
                        }
                    }
                }
            }
            return out;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The pool of the class file holding {@code type}. */
    static ConstantPool of(Class<?> type) {
        String resource = type.getName().replace('.', '/') + ".class";
        try (InputStream in = type.getClassLoader().getResourceAsStream(resource)) {
            return read(in.readAllBytes());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Parses a class file's constant pool. */
    static ConstantPool read(byte[] b) {
        int count = u2(b, 8);
        int[] tag = new int[count];
        int[] first = new int[count];
        int[] second = new int[count];
        String[] text = new String[count];
        int i = 10;
        for (int index = 1; index < count; index++) {
            tag[index] = b[i] & 0xff;
            switch (tag[index]) {
                case 1 -> {
                    int len = u2(b, i + 1);
                    text[index] = new String(b, i + 3, len, StandardCharsets.UTF_8);
                    i += 3 + len;
                }
                case 9, 10, 11, 12 -> {            // member refs: class, name-and-type; name-and-type: name, type
                    first[index] = u2(b, i + 1);
                    second[index] = u2(b, i + 3);
                    i += 5;
                }
                case 3, 4, 17, 18 -> i += 5;
                case 5, 6 -> {
                    i += 9;
                    index++;                         // a long or a double takes two slots
                }
                case 7 -> {                          // class: name
                    first[index] = u2(b, i + 1);
                    i += 3;
                }
                case 8, 16, 19, 20 -> i += 3;
                case 15 -> i += 4;
                default -> throw new IllegalArgumentException("constant pool tag " + tag[index] + " at " + i);
            }
        }

        List<String> utf8 = new ArrayList<>();
        Set<String> classes = new TreeSet<>();
        Set<String> members = new TreeSet<>();
        for (int index = 1; index < count; index++) {
            switch (tag[index]) {
                case 1 -> {
                    utf8.add(text[index]);
                    Matcher m = DESCRIBED.matcher(text[index]);
                    while (m.find()) {
                        classes.add(m.group(1));
                    }
                }
                case 7 -> {
                    String name = text[first[index]];
                    if (!name.startsWith("[")) {     // arrays are caught by the descriptor scan above
                        classes.add(name);
                    }
                }
                case 9, 10, 11 -> {
                    String owner = text[first[first[index]]];
                    String name = text[first[second[index]]];
                    members.add(owner + "." + name);
                }
                default -> {
                }
            }
        }
        return new ConstantPool(List.copyOf(utf8), Set.copyOf(classes), Set.copyOf(members));
    }

    private static int u2(byte[] b, int at) {
        return ((b[at] & 0xff) << 8) | (b[at + 1] & 0xff);
    }
}
