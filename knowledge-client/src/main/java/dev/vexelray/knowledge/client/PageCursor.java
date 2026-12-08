package dev.vexelray.knowledge.client;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.wire.CloseCursor;
import dev.vexelray.knowledge.wire.Done;
import dev.vexelray.knowledge.wire.NextPage;
import dev.vexelray.knowledge.wire.Page;
import dev.vexelray.knowledge.wire.Specs;

/**
 * A scan's rows over the link (slice 5 plan §6.1, C-14): a page at a time, the next asked for once this one is read.
 * The server holds the cursor until its last page has been sent, or until it is closed here.
 */
final class PageCursor implements RowCursor {

    private final ClientEngine engine;
    private final long session;
    private final long cursor;
    private Page page;
    private int at = -1;
    private Id id;
    private Row row;
    private boolean closed;

    PageCursor(ClientEngine engine, long session, long cursor, Page first) {
        this.engine = engine;
        this.session = session;
        this.cursor = cursor;
        this.page = first;
    }

    /** The next page of {@code cursor}. */
    static Page next(ClientEngine engine, long session, long cursor) {
        return engine.link.ask(session, Page.class, engine.within,
                id -> new NextPage(id, engine.within, cursor, engine.page));
    }

    @Override
    public boolean next() {
        if (closed) {
            return false;
        }
        at++;
        while (at >= page.rows().size()) {
            if (page.last()) {
                id = null;
                row = null;
                return false;
            }
            page = next(engine, session, cursor);
            at = 0;
        }
        id = Specs.id(page.ids().get(at));
        row = Specs.row(page.rows().get(at));
        return true;
    }

    @Override
    public Id id() {
        if (id == null) {
            throw new IllegalStateException("no current row");
        }
        return id;
    }

    @Override
    public Row row() {
        if (row == null) {
            throw new IllegalStateException("no current row");
        }
        return row;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (!page.last()) {
            try {
                engine.link.ask(session, Done.class, engine.within,
                        id -> new CloseCursor(id, engine.within, cursor));
            } catch (EngineException e) {
                // the link is gone, and the server's cursor with its session
            }
        }
    }
}
