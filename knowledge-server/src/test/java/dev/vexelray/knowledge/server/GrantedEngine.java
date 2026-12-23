package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.Changefeed;
import dev.vexelray.knowledge.api.CommitStream;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Definitions;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.FeedOptions;
import dev.vexelray.knowledge.api.GraphDef;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Schema;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Policy;
import dev.vexelray.knowledge.api.security.Privilege;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.Security;
import dev.vexelray.knowledge.api.security.SecurityChange;

import java.util.List;
import java.util.Optional;

/**
 * The suites as a role allowed everything (M6 plan §1 item 2): what a suite reads and writes goes through a client
 * logged in as {@link #ROLE}, a role without {@code ADMIN} that owns nothing. The schema is the admin's: each table a
 * suite creates is made by the admin, then granted whole to the role, with its row security on and a permissive policy
 * for each action, so every read and write passes the grant and policy checks a limited role's do.
 *
 * <p>Picked by {@code -Dknowledge.client.as=granted} on {@link ClientHost}. With {@code granted-grants}, the tables are
 * granted but row security stays off, for the feeds, which A-16 refuses on a table whose policy applies to the role.
 */
final class GrantedEngine implements Engine {

    /** The role the suites run as. */
    static final String ROLE = "suite_user";

    /** The engine privileges it holds: all but {@code ADMIN}, so a suite's trusted transactions are honoured. */
    static final Role DEFINITION = Role.user(ROLE).with(Privilege.TRUSTED_CLOCK, Privilege.COMMIT_PRIORITY);

    private final Engine admin;
    private final Engine user;
    private final boolean rowSecurity;

    private GrantedEngine(Engine admin, Engine user, boolean rowSecurity) {
        this.admin = admin;
        this.user = user;
        this.rowSecurity = rowSecurity;
    }

    /** {@code admin}'s shard, read and written as {@link #ROLE} through {@code host}; closes with {@code admin}. */
    static Engine over(ClientHost host, Engine admin, boolean rowSecurity) {
        try {
            if (admin.security().role(ROLE).isEmpty()) {         // a store reopened has it
                ok(admin, new SecurityChange.CreateRole(DEFINITION));
            }
            return new GrantedEngine(admin, host.as(admin, ROLE), rowSecurity);
        } catch (RuntimeException e) {
            admin.close();
            throw e;
        }
    }

    /** The engine the admin's changes go through, for {@link ClientHost#as} on this one. */
    Engine admin() {
        return admin;
    }

    private static void ok(Engine admin, SecurityChange change) {
        if (!admin.security().change(change).committed()) {
            throw new EngineException("the suite's admin could not " + change);
        }
    }

    /** Grants {@code table} whole to the role, and on its row security, with a permissive policy per action. */
    private void grant(String table) {
        for (Action a : Action.values()) {
            ok(admin, new SecurityChange.AddGrant(Grant.on(ROLE, a, table)));
        }
        if (!rowSecurity) {
            return;
        }
        String mine = "$role." + ROLE;                 // true for a session of the role: one comparison per row
        ok(admin, new SecurityChange.CreatePolicy(Policy.of(table, "suite_read", Action.SELECT, mine, null)));
        ok(admin, new SecurityChange.CreatePolicy(Policy.of(table, "suite_insert", Action.INSERT, null, mine)));
        ok(admin, new SecurityChange.CreatePolicy(Policy.of(table, "suite_update", Action.UPDATE, mine, mine)));
        ok(admin, new SecurityChange.CreatePolicy(Policy.of(table, "suite_delete", Action.DELETE, mine, null)));
        ok(admin, new SecurityChange.SetRowSecurity(table, true));
    }

    private Outcome granting(Outcome o, List<TableDef> created) {
        if (user instanceof dev.vexelray.knowledge.client.ClientEngine c) {
            c.forgetSchema();                         // the admin changed it, not this client
        }
        if (o.committed()) {
            for (TableDef t : created) {
                if (admin.security().grants(ROLE).stream().noneMatch(g -> g.table().equals(t.name()))) {
                    grant(t.name());
                }
            }
        }
        return o;
    }

    @Override
    public Outcome ddl(Ddl ddl) {
        Outcome o = admin.ddl(ddl);
        return granting(o, ddl instanceof Ddl.CreateTable(TableDef t) ? List.of(t) : List.of());
    }

    @Override
    public Outcome register(Schema schema) {
        Outcome o = granting(admin.register(schema), Definitions.of(schema).tables());
        if (o.committed()) {
            user.use(schema);
        }
        return o;
    }

    @Override
    public void use(Schema schema) {
        user.use(schema);
    }

    @Override
    public Outcome register(Definitions definitions) {
        return granting(admin.register(definitions), definitions.tables());
    }

    @Override
    public Txn begin(TxnOptions options) {
        return user.begin(options);
    }

    @Override
    public <T> T run(dev.vexelray.knowledge.api.RunOptions options, java.util.function.Function<Txn, T> work) {
        return user.run(options, work);
    }

    @Override
    public Optional<Outcome> settle(byte[] key) {
        return user.settle(key);
    }

    @Override
    public CommitStream stream() {
        return user.stream();
    }

    @Override
    public Changefeed feed(FeedOptions options) {
        return user.feed(options);
    }

    @Override
    public java.util.List<dev.vexelray.knowledge.api.vector.EmbedWork> take(String space, int n) {
        return user.take(space, n);
    }

    @Override
    public dev.vexelray.knowledge.api.vector.CoverageInfo coverage(String space) {
        return user.coverage(space);
    }

    @Override
    public dev.vexelray.knowledge.api.Replicas replicas() {
        return admin.replicas();
    }

    @Override
    public Security security() {
        return user.security();
    }

    @Override
    public Optional<TableDef> table(String name) {
        return user.table(name);
    }

    @Override
    public Optional<GraphDef> graph(String name) {
        return user.graph(name);
    }

    @Override
    public Optional<EmbeddingDef> embedding(String key) {
        return user.embedding(key);
    }

    @Override
    public void close() {
        admin.close();                                  // closes the role's client first
    }
}
