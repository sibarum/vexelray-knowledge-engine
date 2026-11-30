package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.tree.Account;
import dev.vexelray.knowledge.testkit.tree.Account_;
import dev.vexelray.knowledge.testkit.tree.Archived;
import dev.vexelray.knowledge.testkit.tree.Archived_;
import dev.vexelray.knowledge.testkit.tree.Comment;
import dev.vexelray.knowledge.testkit.tree.Comment_;
import dev.vexelray.knowledge.testkit.tree.Doc;
import dev.vexelray.knowledge.testkit.tree.Doc_;
import dev.vexelray.knowledge.testkit.tree.Folder;
import dev.vexelray.knowledge.testkit.tree.Folder_;
import dev.vexelray.knowledge.testkit.tree.Note;
import dev.vexelray.knowledge.testkit.tree.Note_;
import dev.vexelray.knowledge.testkit.tree.Starred;
import dev.vexelray.knowledge.testkit.tree.Starred_;
import dev.vexelray.knowledge.testkit.tree.TreeSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 2 plan §8.1: hierarchies (subtree scans over several descendant types, cascade, {@code reparent} keeping IDs
 * and references, lookup by ID) and extensions (promote, replace, demote, base delete), through the engine.
 */
final class HierarchyTest {

    final FaultyFileIO io = new FaultyFileIO();
    final List<ShardEngine> open = new ArrayList<>();
    LocalDriver driver;

    ShardEngine open() throws IOException {
        driver = new LocalDriver();
        ShardEngine e = ShardEngine.open(io, EngineTest.SETTINGS, driver);
        open.add(e);
        assertTrue(e.register(TreeSchema.INSTANCE).committed());
        return e;
    }

    @AfterEach
    void close() {
        for (ShardEngine e : open) {
            e.close();
        }
        if (driver != null && driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    static Outcome commit(ShardEngine e, Consumer<Txn> body) {
        return EntityTest.commit(e, body);
    }

    static <T> Optional<T> read(ShardEngine e, Ref<T> ref) {
        return EntityTest.read(e, ref);
    }

    /** Two accounts; the first with two folders of two docs each, a note, a comment on a doc and a starred doc. */
    record World(Ref<Account> a, Ref<Account> b, List<Ref<Folder>> folders, List<Ref<Doc>> docs, Ref<Note> note,
                 Ref<Comment> comment) {
    }

    static World world(ShardEngine e) {
        List<Ref<Folder>> folders = new ArrayList<>();
        List<Ref<Doc>> docs = new ArrayList<>();
        Object[] refs = new Object[4];
        assertTrue(commit(e, t -> {
            Ref<Account> a = t.newRef(Account_.TYPE);
            Ref<Account> b = t.newRef(Account_.TYPE);
            t.put(new Account(a, "a"));
            t.put(new Account(b, "b"));
            for (int f = 0; f < 2; f++) {
                Ref<Folder> folder = t.newRef(Folder_.TYPE);
                t.put(new Folder(folder, a, "f" + f));
                folders.add(folder);
                for (int d = 0; d < 2; d++) {
                    Ref<Doc> doc = t.newRef(Doc_.TYPE);
                    t.put(new Doc(doc, folder, "doc" + f + d, docs.isEmpty() ? null : docs.getFirst()));
                    docs.add(doc);
                }
            }
            Ref<Note> note = t.newRef(Note_.TYPE);
            t.put(new Note(note, a, "remember"));
            Ref<Comment> c = t.newRef(Comment_.TYPE);
            t.put(new Comment(c, docs.getLast(), "nice"));
            t.promote(docs.getLast(), new Starred("ada", null));
            refs[0] = a;
            refs[1] = b;
            refs[2] = note;
            refs[3] = c;
        }).committed());
        @SuppressWarnings("unchecked") World w = new World((Ref<Account>) refs[0], (Ref<Account>) refs[1], folders,
                docs, (Ref<Note>) refs[2], (Ref<Comment>) refs[3]);
        return w;
    }

    static <T> List<T> under(ShardEngine e, Ref<?> ancestor, dev.vexelray.knowledge.api.entity.EntityType<T> type) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            return t.under(ancestor, type);
        }
    }

    @Test
    void entitiesAreKeyedUnderTheirParentsAndFoundById() throws IOException {
        ShardEngine e = open();
        World w = world(e);
        assertEquals("doc00", read(e, w.docs().getFirst()).orElseThrow().title(), "found by ID, through the ID index");
        assertEquals(2, under(e, w.a(), Folder_.TYPE).size());
        assertEquals(4, under(e, w.a(), Doc_.TYPE).size(), "two levels down: one range");
        assertEquals(List.of("doc10", "doc11"), under(e, w.folders().get(1), Doc_.TYPE).stream().map(Doc::title).toList());
        assertEquals(List.of(), under(e, w.b(), Doc_.TYPE));
        assertThrows(EngineException.class, () -> under(e, w.a(), Comment_.TYPE), "comment is not in the hierarchy");
        assertThrows(EngineException.class, () -> under(e, w.docs().getFirst(), Folder_.TYPE), "above, not below");
        // The untyped scan sees the same rows, with their IDs.
        try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor c = t.scanUnder("doc", w.a().id())) {
            List<Id> ids = new ArrayList<>();
            while (c.next()) {
                ids.add(c.id());
            }
            assertEquals(w.docs().stream().map(Ref::id).sorted().toList(), ids.stream().sorted().toList());
        }
        // Secondary indexes name rows by ID too.
        try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor c = t.scanIndex("doc_title", KeyRange.equal("doc11"))) {
            assertTrue(c.next());
            assertEquals(w.docs().get(3).id(), c.id());
        }
    }

    @Test
    void aChildNeedsItsParentFirstUnlessTheParentIsARoot() throws IOException {
        ShardEngine e = open();
        assertThrows(EngineException.class, () -> commit(e, t -> {
            Ref<Account> a = t.newRef(Account_.TYPE);
            t.put(new Account(a, "a"));
            t.put(new Doc(t.newRef(Doc_.TYPE), t.newRef(Folder_.TYPE), "orphan", null));
        }), "the folder's key is not known until it is written");
        // A root's key is its ID, so a child may come first; the parent must exist at commit.
        assertTrue(commit(e, t -> {
            Ref<Account> a = t.newRef(Account_.TYPE);
            t.put(new Folder(t.newRef(Folder_.TYPE), a, "early"));
            t.put(new Account(a, "a"));
        }).committed());
        assertInstanceOf(Outcome.ConstraintViolated.class,
                commit(e, t -> t.put(new Folder(t.newRef(Folder_.TYPE), t.newRef(Account_.TYPE), "never"))));
    }

    @Test
    void deletingCascadesThroughTheSubtreeOrIsRestricted() throws IOException {
        ShardEngine e = open();
        World w = world(e);
        String v = assertInstanceOf(Outcome.ConstraintViolated.class, commit(e, t -> t.delete(w.a()))).constraint();
        assertTrue(v.contains("note.account"), v);
        assertTrue(read(e, w.docs().getFirst()).isPresent(), "nothing was deleted");
        assertTrue(commit(e, t -> {
            t.delete(w.note());
            t.delete(w.a());
        }).committed());
        for (Ref<?> r : List.<Ref<?>>of(w.a(), w.folders().get(0), w.folders().get(1), w.docs().get(0),
                w.docs().get(3), w.comment())) {
            assertEquals(Optional.empty(), read(e, r), r.toString());
        }
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertEquals(Optional.empty(), t.extension(w.docs().getLast(), Starred_.TYPE), "extensions go too");
            try (RowCursor c = t.scan("doc")) {
                assertFalse(c.next());
            }
        }
        assertTrue(read(e, w.b()).isPresent());
    }

    @Test
    void reparentMovesTheSubtreeKeepingIdsAndReferences() throws IOException {
        ShardEngine e = open();
        World w = world(e);
        Ref<Folder> moving = w.folders().get(1);
        assertThrows(EngineException.class, () -> commit(e, t -> t.put(new Folder(moving, w.b(), "f1"))),
                "a put does not change a parent");
        assertTrue(commit(e, t -> t.reparent(moving, w.b())).committed());
        assertEquals(w.b(), read(e, moving).orElseThrow().account());
        assertEquals(List.of("f0"), under(e, w.a(), Folder_.TYPE).stream().map(Folder::name).toList());
        assertEquals(List.of("doc10", "doc11"), under(e, w.b(), Doc_.TYPE).stream().map(Doc::title).toList());
        assertEquals(2, under(e, w.a(), Doc_.TYPE).size());
        // The same IDs, still found by ID, by index and by the references into the subtree.
        Ref<Doc> starred = w.docs().getLast();
        assertEquals("doc11", read(e, starred).orElseThrow().title());
        assertEquals(starred, read(e, w.comment()).orElseThrow().doc());
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertEquals("ada", t.extension(starred, Starred_.TYPE).orElseThrow().by(), "the extension moved along");
            try (RowCursor c = t.scanIndex("doc_title", KeyRange.equal("doc11"))) {
                assertTrue(c.next());
            }
        }
        // References still hold: deleting the moved doc cascades to its comment.
        assertTrue(commit(e, t -> t.delete(starred)).committed());
        assertEquals(Optional.empty(), read(e, w.comment()));
        // The old account no longer holds the folder back, the new one does.
        assertThrows(EngineException.class, () -> commit(e, t -> t.reparent(moving, Ref.of(w.docs().getFirst().id()))),
                "a doc cannot parent a folder");
    }

    @Test
    void aReparentRacingAWriteInTheSubtreeConflicts() throws IOException {
        ShardEngine e = open();
        World w = world(e);
        Ref<Folder> moving = w.folders().get(1);
        Ref<Doc> inside = w.docs().get(2);
        for (int order = 0; order < 3; order++) {
            Txn mover = e.begin(TxnOptions.snapshot());
            Txn writer = e.begin(TxnOptions.snapshot());
            mover.reparent(moving, order % 2 == 0 ? w.b() : w.a());
            writer.put(new Doc(inside, moving, "edited" + order, null));
            Outcome m;
            Outcome x;
            if (order == 0) {
                m = mover.commit(CommitOptions.none());
                x = writer.commit(CommitOptions.none());
            } else if (order == 1) {
                x = writer.commit(CommitOptions.none());
                m = mover.commit(CommitOptions.none());
            } else {
                CompletableFuture<Outcome> fm = mover.commitAsync(CommitOptions.none());
                CompletableFuture<Outcome> fx = writer.commitAsync(CommitOptions.none());
                m = fm.join();
                x = fx.join();
            }
            assertTrue(m.committed() != x.committed(), "order " + order + ": " + m + ", " + x);
            Doc d = read(e, inside).orElseThrow();
            assertEquals(read(e, moving).orElseThrow().id(), d.folder(), "the doc is where its folder is");
            assertEquals(1, under(e, read(e, moving).orElseThrow().account(), Folder_.TYPE).stream()
                    .filter(f -> f.id().equals(moving)).count());
        }
    }

    @Test
    void extensionsArePromotedReplacedAndDemoted() throws IOException {
        ShardEngine e = open();
        World w = world(e);
        Ref<Doc> doc = w.docs().getFirst();
        Instant at = Instant.parse("2026-11-29T10:00:00Z");
        assertTrue(commit(e, t -> t.promote(doc, new Starred("bob", at))).committed());
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertEquals(Optional.of(new Starred("bob", at)), t.extension(doc, Starred_.TYPE));
            try (RowCursor c = t.scanIndex("starred_by", KeyRange.equal("bob"))) {
                assertTrue(c.next());
                assertEquals(doc.id(), c.id(), "an extension row is named by its base's ID");
            }
        }
        assertTrue(commit(e, t -> t.promote(doc, new Starred("cy", null))).committed());
        try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor c = t.scanIndex("starred_by", KeyRange.all())) {
            List<String> by = new ArrayList<>();
            while (c.next()) {
                by.add((String) c.row().get(0));
            }
            assertEquals(List.of("ada", "cy"), by, "replaced, not added");
        }
        assertTrue(commit(e, t -> t.demote(doc, Starred_.TYPE)).committed());
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertEquals(Optional.empty(), t.extension(doc, Starred_.TYPE));
        }
        assertTrue(commit(e, t -> t.demote(doc, Starred_.TYPE)).committed(), "demoting twice is harmless");
        // A root's extension, with its check.
        assertInstanceOf(Outcome.ConstraintViolated.class, commit(e, t -> t.promote(w.b(), new Archived(""))));
        assertTrue(commit(e, t -> t.promote(w.b(), new Archived("closed"))).committed());
        assertTrue(commit(e, t -> t.delete(w.b())).committed());
        try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor c = t.scan("archived")) {
            assertFalse(c.next(), "deleting the base deletes its extensions");
        }
        // The base must exist when the transaction commits.
        String v = assertInstanceOf(Outcome.ConstraintViolated.class,
                commit(e, t -> t.promote(t.newRef(Account_.TYPE), new Archived("x")))).constraint();
        assertTrue(v.contains("extension archived of account"), v);
        assertThrows(EngineException.class, () -> commit(e, t -> t.promote(Ref.<Account>of(doc.id()),
                new Archived("x"))), "a doc is not an account");
    }

    @Test
    void aPromoteRacingADeleteOfTheBaseConflicts() throws IOException {
        ShardEngine e = open();
        for (int order = 0; order < 3; order++) {
            Ref<Account>[] a = new Ref[1];
            assertTrue(commit(e, t -> {
                a[0] = t.newRef(Account_.TYPE);
                t.put(new Account(a[0], "a"));
            }).committed());
            Txn promoter = e.begin(TxnOptions.snapshot());
            Txn deleter = e.begin(TxnOptions.snapshot());
            promoter.promote(a[0], new Archived("late"));
            deleter.delete(a[0]);
            Outcome p;
            Outcome d;
            if (order == 0) {
                p = promoter.commit(CommitOptions.none());
                d = deleter.commit(CommitOptions.none());
            } else if (order == 1) {
                d = deleter.commit(CommitOptions.none());
                p = promoter.commit(CommitOptions.none());
            } else {
                CompletableFuture<Outcome> fp = promoter.commitAsync(CommitOptions.none());
                CompletableFuture<Outcome> fd = deleter.commitAsync(CommitOptions.none());
                p = fp.join();
                d = fd.join();
            }
            assertTrue(p.committed() != d.committed(), "order " + order + ": " + p + ", " + d);
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                assertEquals(t.get(a[0]).isPresent(), t.extension(a[0], Archived_.TYPE).isPresent(),
                        "no extension without its base");
            }
        }
    }
}
