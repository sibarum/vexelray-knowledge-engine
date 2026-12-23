package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.storage.store.Replicas;
import dev.vexelray.knowledge.storage.store.StoreConfig;
import dev.vexelray.knowledge.storage.store.VersionStore;

import java.io.Closeable;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Forms a shard's replicas while they are stopped (slice 7 plan N-7, §6.5): the server's own program, given
 * {@code --replicas=} and a directory.
 *
 * <ul>
 *   <li>{@code show} says which replica a directory is, and how far its log goes.
 *   <li>{@code form --members=1,2,3} makes the directory the start of a new cluster of these replicas. It wants to be
 *       shown a majority of the old ones ({@code --of=}, as {@code show} prints it), and none of them may be further
 *       along than this one: then this one holds everything that was ever acknowledged.
 *   <li>The directory is then copied to every machine, and {@code adopt --self=2} gives a copy its number.
 * </ul>
 *
 * <p>It holds the directory as a server does, so it never touches one that runs.
 */
final class ReplicaTool {

    static final String WHICH = "--replicas=";
    private static final String DIR = "--knowledge.dir=";
    private static final String MEMBERS = "--members=";
    private static final String OF = "--of=";
    private static final String SELF = "--self=";
    private static final String NEW = "--new";
    private static final String ACCEPT_LOSS = "--accept-loss";

    /** What the tool will not do, and why. */
    static final class Refused extends Exception {
        Refused(String why) {
            super(why);
        }
    }

    /**
     * One of the old replicas, as {@code show} found it. Written as one word, to be carried from machine to machine.
     *
     * @param forming its forming; {@code null} if it never was formed
     * @param self    its number; 0 if it has none yet
     * @param term    the term of its last record
     * @param index   its last record
     */
    record Shown(UUID forming, List<Integer> members, int self, long term, long index) {

        static Shown parse(String word) throws Refused {
            String[] p = word.split("/", -1);
            try {
                if (p.length == 5) {
                    return new Shown(p[0].equals("alone") ? null : UUID.fromString(p[0]), numbers(p[1]),
                            Integer.parseInt(p[2]), Long.parseLong(p[3]), Long.parseLong(p[4]));
                }
            } catch (IllegalArgumentException e) {
                // said below
            }
            throw new Refused(OF + word + " is not what --replicas=show prints");
        }

        boolean furtherThan(Shown other) {
            return term != other.term ? term > other.term : index > other.index;
        }

        String word() {
            return (forming == null ? "alone" : forming.toString()) + "/" + joined(members) + "/" + self + "/" + term
                    + "/" + index;
        }
    }

    private ReplicaTool() {
    }

    /** Whether {@code args} ask for the tool rather than for a server. */
    static boolean asked(String[] args) {
        return Arrays.stream(args).anyMatch(a -> a.startsWith(WHICH));
    }

    /** Does what {@code args} ask, says what it did or why not, and returns the program's status. */
    static int run(String[] args, PrintStream out, PrintStream err) {
        try {
            apply(args, out);
            return 0;
        } catch (Refused e) {
            err.println("refused: " + e.getMessage());
            return 2;
        } catch (IOException | RuntimeException e) {
            err.println("failed: " + e.getMessage());
            return 1;
        }
    }

    static void apply(String[] args, PrintStream out) throws IOException, Refused {
        String which = null;
        String dir = null;
        String members = null;
        String self = null;
        List<Shown> of = new ArrayList<>();
        boolean empty = false;
        boolean loss = false;
        for (String a : args) {
            if (a.startsWith(WHICH)) {
                which = a.substring(WHICH.length());
            } else if (a.startsWith(DIR)) {
                dir = a.substring(DIR.length());
            } else if (a.startsWith(MEMBERS)) {
                members = a.substring(MEMBERS.length());
            } else if (a.startsWith(SELF)) {
                self = a.substring(SELF.length());
            } else if (a.startsWith(OF)) {
                of.add(Shown.parse(a.substring(OF.length())));
            } else if (a.equals(NEW)) {
                empty = true;
            } else if (a.equals(ACCEPT_LOSS)) {
                loss = true;
            } else {
                // Not passed over: a mistyped option may be the one that says what is to be accepted.
                throw new Refused(a + " is not an option of " + WHICH + "show, form or adopt");
            }
        }
        if (dir == null || dir.isBlank()) {
            throw new Refused("which directory? Give it with " + DIR + "<directory>");
        }
        Path path = Path.of(dir);
        if (!Files.isDirectory(path) && !empty) {
            throw new Refused(path + " is not a directory");
        }
        DirectoryFileIO io = new DirectoryFileIO(path);
        try (Closeable held = io.lock()) {
            switch (which) {
                case "show" -> show(io, path, out);
                case "form" -> form(io, path, asked(members, MEMBERS + "1,2,3"), of, empty, loss, out);
                case "adopt" -> adopt(io, path, asked(self, SELF + "<number>"), out);
                default -> throw new Refused(WHICH + which + " is none of show, form and adopt");
            }
        }
    }

    private static String asked(String given, String option) throws Refused {
        if (given == null) {
            throw new Refused("it needs " + option);
        }
        return given;
    }

    private static List<Integer> numbers(String list) {
        List<Integer> numbers = Arrays.stream(list.split(",")).map(String::strip).map(Integer::parseInt).sorted()
                .toList();
        if (numbers.getFirst() < 1 || numbers.stream().distinct().count() < numbers.size()) {
            throw new IllegalArgumentException(list);
        }
        return numbers;
    }

    private static String joined(List<Integer> numbers) {
        return String.join(",", numbers.stream().map(String::valueOf).toList());
    }

    /** What is in the directory. Its log is recovered as a server's start would, so the end is the one that counts. */
    private static Shown look(DirectoryFileIO io, Path path) throws IOException, Refused {
        if (VersionStore.isEmpty(io)) {
            throw new Refused(path + " holds no store");
        }
        Replicas r = VersionStore.replicas(io);
        try (VersionStore store = VersionStore.open(io, StoreConfig.DEFAULT)) {
            return r == null ? new Shown(null, List.of(1), 1, store.lastTerm(), store.lastIndex())
                    : new Shown(r.forming(), r.members(), r.self(), store.lastTerm(), store.lastIndex());
        }
    }

    private static void show(DirectoryFileIO io, Path path, PrintStream out) throws IOException, Refused {
        Shown s = look(io, path);
        out.println(path + ": " + (s.forming == null ? "never formed, so the only one"
                : (s.self == 0 ? "not told its number yet, one" : "replica " + s.self) + " of " + joined(s.members)
                + ", formed as " + s.forming) + "; its log ends at record " + s.index + " of term " + s.term);
        out.println("To form a new cluster from it or from another, show this to " + WHICH + "form:");
        out.println(OF + s.word());
    }

    private static void form(DirectoryFileIO io, Path path, String to, List<Shown> of, boolean empty, boolean loss,
                             PrintStream out) throws IOException, Refused {
        List<Integer> members;
        try {
            members = numbers(to);
        } catch (IllegalArgumentException e) {
            throw new Refused(MEMBERS + to + " is not a list of different numbers from 1, as in " + MEMBERS + "1,2,3");
        }
        if (VersionStore.isEmpty(io)) {
            if (!empty) {
                throw new Refused(path + " holds no store. If this is a new database, add " + NEW + "; if its disk was"
                        + " replaced, form from the directory of one that still has the data");
            }
            VersionStore.open(io, StoreConfig.DEFAULT).close();
        } else if (empty) {
            throw new Refused(path + " holds a store, so it is not to be formed as " + NEW);
        }
        Shown mine = look(io, path);
        String lacks = lacks(mine, of);
        if (lacks != null && !loss) {
            throw new Refused(lacks + ". If the others are lost for good, " + ACCEPT_LOSS + " forms from this one all the"
                    + " same, and what only they had is lost");
        }
        UUID forming = UUID.randomUUID();
        VersionStore.form(io, new Replicas(forming, members, members.size() == 1 ? members.getFirst() : 0));
        if (lacks != null) {
            out.println("Formed although commits may be lost: " + lacks);
        }
        out.println(path + " is the start of a new cluster of replicas " + joined(members) + ", formed as " + forming
                + ", from record " + mine.index + " of term " + mine.term);
        if (members.size() == 1) {
            out.println("It is the only one, and may be started. Any other copy must not run any more");
            return;
        }
        if (members.size() == 2) {
            out.println("Two replicas write only while both run, so they stop more often than one would. Three go on"
                    + " without any one of them");
        }
        out.println("Next: copy the whole directory to every machine of the cluster, in place of what is there, and"
                + " give each copy its own number, once, before it is started:");
        for (int m : members) {
            out.println("  " + WHICH + "adopt " + DIR + "<directory> " + SELF + m);
        }
        out.println("The old directories must not run any more");
    }

    /** What speaks against forming from {@code mine}, or {@code null}: nothing acknowledged can be missing from it. */
    static String lacks(Shown mine, List<Shown> of) {
        if (mine.forming != null && mine.self == 0) {
            return "this directory was formed and never told its number, so it is not known to be one of the old"
                    + " replicas";
        }
        TreeMap<Integer, Shown> seen = new TreeMap<>();
        seen.put(mine.self, mine);
        for (Shown s : of) {
            if (s.forming == null || !s.forming.equals(mine.forming)) {
                if (!s.equals(mine)) {
                    return OF + s.word() + " is of another forming, " + (s.forming == null ? "alone" : s.forming)
                            + ", so it says nothing about this one's";
                }
                continue;
            }
            Shown before = seen.put(s.self, s);
            if (before != null && !before.equals(s)) {
                return "two different directories say that they are replica " + s.self;
            }
        }
        seen.remove(0);
        int majority = mine.members.size() / 2 + 1;
        for (Shown s : seen.values()) {
            if (s.furtherThan(mine)) {
                return "replica " + s.self + " is further along, at record " + s.index + " of term " + s.term
                        + ", and this one, replica " + mine.self + ", ends at record " + mine.index + " of term "
                        + mine.term + ". Form from that one's directory";
            }
        }
        if (seen.size() < majority) {
            return "only " + seen.size() + " of the " + mine.members.size() + " old replicas " + joined(mine.members)
                    + " is known here, and it takes " + majority + " to be sure that this one has every commit. Run "
                    + WHICH + "show on another's directory, and give what it prints";
        }
        return null;
    }

    private static void adopt(DirectoryFileIO io, Path path, String number, PrintStream out) throws IOException, Refused {
        if (VersionStore.isEmpty(io)) {
            throw new Refused(path + " holds no store: copy the directory that was formed there first");
        }
        Replicas r = VersionStore.replicas(io);
        if (r == null) {
            throw new Refused(path + " was never formed: that comes first, with " + WHICH + "form");
        }
        int self;
        try {
            self = Integer.parseInt(number);
        } catch (NumberFormatException e) {
            self = 0;
        }
        if (!r.members().contains(self)) {
            throw new Refused(SELF + number + " is not one of replicas " + joined(r.members()));
        }
        if (r.self() == self) {
            out.println(path + " is replica " + self + " already");
            return;
        }
        if (r.self() != 0) {
            throw new Refused(path + " is replica " + r.self() + " of " + joined(r.members()) + " already. One that has"
                    + " voted as that must not come back as another: to give it another number, form again");
        }
        VersionStore.form(io, new Replicas(r.forming(), r.members(), self));
        out.println(path + " is replica " + self + " of " + joined(r.members()) + ", and may be started");
    }
}
