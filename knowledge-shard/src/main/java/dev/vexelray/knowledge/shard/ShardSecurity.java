package dev.vexelray.knowledge.shard;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.security.ScramVerifier;
import dev.vexelray.knowledge.api.security.TokenInfo;
import dev.vexelray.knowledge.auth.Crypto;
import dev.vexelray.knowledge.auth.Passwords;
import dev.vexelray.knowledge.auth.Tokens;
import dev.vexelray.knowledge.time.SecretEntropy;
import dev.vexelray.knowledge.txn.CredentialCatalog;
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

    private final SecretEntropy entropy;
    private final int iterations;
    /** Told each use of a privilege, for the audit (A-14): its engine's, which records a session's first. */
    private final java.util.function.Consumer<dev.vexelray.knowledge.api.security.Privilege> uses;

    ShardSecurity(Shard shard, String role, java.util.function.Consumer<dev.vexelray.knowledge.api.security.Privilege> uses) {
        this(shard, role, uses, Crypto.secretEntropy(), Passwords.ITERATIONS);
    }

    ShardSecurity(Shard shard, String role, java.util.function.Consumer<dev.vexelray.knowledge.api.security.Privilege> uses,
                  SecretEntropy entropy, int iterations) {
        this.shard = shard;
        this.role = role;
        this.uses = uses;
        this.entropy = entropy;
        this.iterations = iterations;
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

    @Override
    public Outcome setPassword(String name, char[] password) {
        ScramVerifier v;
        try {
            v = Passwords.verifier(password, entropy, iterations);
        } finally {
            java.util.Arrays.fill(password, '\0');
        }
        return change(new SecurityChange.SetPassword(name, v));
    }

    @Override
    public String createToken(String name, long lifeMicros) {
        Tokens.Made made = Tokens.create(name, 0, 0, entropy);
        Outcome o = change(new SecurityChange.CreateToken(made.info().id(), name, lifeMicros, made.verifier()));
        if (!o.committed()) {
            throw new EngineException("the token was not made: " + o);
        }
        return made.text();
    }

    @Override
    public List<TokenInfo> tokens(String name) {
        if (!role.equals(name) && !role.equals(Role.OWNER) && !shard.access(role).admin()) {
            throw new EngineException(role + " may not list the tokens of " + name + ": it needs ADMIN");
        }
        return shard.tokens().stream().map(CredentialCatalog.Token::info).filter(t -> t.role().equals(name)).toList();
    }

    @Override
    public List<dev.vexelray.knowledge.api.security.SecurityEvent> audit(dev.vexelray.knowledge.api.Timestamp from,
                                                                        dev.vexelray.knowledge.api.Timestamp to) {
        if (!role.equals(Role.OWNER)
                && !shard.access(role).holds(dev.vexelray.knowledge.api.security.Privilege.AUDIT_READ)) {
            throw shard.access(role).denied("read the security audit: it needs AUDIT_READ");
        }
        uses.accept(dev.vexelray.knowledge.api.security.Privilege.AUDIT_READ);
        return shard.audit().read(from, to);
    }

    @Override
    public List<dev.vexelray.knowledge.api.security.PriorityInfo> priorities() {
        admin("list priority transactions");
        return shard.priorities();
    }

    @Override
    public boolean endPriority(long id) {
        admin("end a priority transaction");
        return shard.endPriority(id, role);
    }

    private void admin(String what) {
        if (!role.equals(Role.OWNER) && !shard.access(role).admin()) {
            throw shard.access(role).denied(what + ": it needs ADMIN");
        }
    }
}
