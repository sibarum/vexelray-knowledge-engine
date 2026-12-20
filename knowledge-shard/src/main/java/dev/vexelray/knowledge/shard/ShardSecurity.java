package dev.vexelray.knowledge.shard;

import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Policy;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.Security;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.txn.Catalog;
import dev.vexelray.knowledge.txn.SecurityCatalog;
import dev.vexelray.knowledge.txn.Shard;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * {@link Security} over a shard in this process (M6 plan §6.6), making every change as {@code role}:
 * {@link Role#OWNER} for {@link ShardEngine#security()}, since the code holding the engine owns the store (A-12).
 */
final class ShardSecurity implements Security {

    private final Shard shard;
    private final String role;

    ShardSecurity(Shard shard, String role) {
        this.shard = shard;
        this.role = role;
    }

    /** Whether its role sees {@code table} now (A-20): {@code $owner} sees every table. */
    private boolean sees(String table) {
        return role.equals(Role.OWNER) || shard.access(role).sees(table);
    }

    @Override
    public Outcome change(SecurityChange change) {
        return shard.secure(change, role);
    }

    @Override
    public Optional<Role> role(String name) {
        if (name.equals(Role.OWNER)) {
            return Optional.of(new Role(Role.OWNER, false, false,
                    java.util.Set.of(dev.vexelray.knowledge.api.security.Privilege.ADMIN), 0, 0));
        }
        return Optional.ofNullable(shard.security().roles().get(name));
    }

    @Override
    public List<Role> roles() {
        return shard.security().roles().values().stream().sorted(Comparator.comparing(Role::name)).toList();
    }

    @Override
    public List<String> memberOf(String role) {
        return shard.security().memberOf(role).stream().sorted().toList();
    }

    @Override
    public List<Grant> grants(String role) {
        SecurityCatalog.State s = shard.security();
        return s.grants().stream().filter(g -> g.role().equals(role) && sees(g.table())).sorted(Comparator.comparing(Grant::table)
                .thenComparing(g -> g.column() == null ? "" : g.column()).thenComparing(Grant::action)).toList();
    }

    @Override
    public List<Policy> policies(String table) {
        if (!sees(table)) {
            return List.of();
        }
        return shard.security().policies(table).stream().sorted(Comparator.comparing(Policy::name)).toList();
    }

    @Override
    public boolean rowSecurity(String table) {
        return sees(table) && shard.catalogTable(table).map(Catalog.Table::rowSecurity).orElse(false);
    }

    @Override
    public Optional<String> owner(String table) {
        return sees(table) ? shard.catalogTable(table).map(Catalog.Table::owner) : Optional.empty();
    }
}
