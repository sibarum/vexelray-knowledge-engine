package dev.vexelray.knowledge.client;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Policy;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.ScramVerifier;
import dev.vexelray.knowledge.api.security.Security;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.api.security.TokenInfo;
import dev.vexelray.knowledge.auth.Crypto;
import dev.vexelray.knowledge.auth.Passwords;
import dev.vexelray.knowledge.auth.Tokens;
import dev.vexelray.knowledge.time.SecretEntropy;
import dev.vexelray.knowledge.wire.EndPriority;
import dev.vexelray.knowledge.wire.Ended;
import dev.vexelray.knowledge.wire.Inspect;
import dev.vexelray.knowledge.wire.Inspected;
import dev.vexelray.knowledge.wire.Priorities;
import dev.vexelray.knowledge.wire.PriorityList;
import dev.vexelray.knowledge.wire.SecuritySpecs;
import dev.vexelray.knowledge.wire.Specs;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * {@link Security} over a link (M6 plan §6.6), as the session's role: the server checks each change and answers each
 * read as that role sees it. A password's verifier and a token are made here, so neither the password nor the
 * token's secret crosses the link (A-8).
 */
final class ClientSecurity implements Security {

    private final ClientLink link;
    private final long within;
    private final Runnable changed;
    private final SecretEntropy entropy = Crypto.secretEntropy();

    /** {@code changed} forgets what the engine knows of tables, which a change may make visible or not (A-20). */
    ClientSecurity(ClientLink link, long within, Runnable changed) {
        this.link = link;
        this.within = within;
        this.changed = changed;
    }

    @Override
    public Outcome change(SecurityChange change) {
        try {
            return Specs.outcome(link.ask(Ended.class, within, id -> SecuritySpecs.secure(id, within, change))
                    .outcome());
        } finally {
            changed.run();
        }
    }

    private Inspected read(String kind, String name) {
        return link.ask(Inspected.class, within, id -> new Inspect(id, within, kind, name));
    }

    @Override
    public Optional<Role> role(String name) {
        return read("role", name).roles().stream().map(SecuritySpecs::role).findFirst();
    }

    @Override
    public List<Role> roles() {
        return read("roles", "").roles().stream().map(SecuritySpecs::role).toList();
    }

    @Override
    public List<String> memberOf(String role) {
        return read("memberOf", role).names();
    }

    @Override
    public List<Grant> grants(String role) {
        return read("grants", role).grants().stream().map(SecuritySpecs::grant).toList();
    }

    @Override
    public List<Policy> policies(String table) {
        return read("policies", table).policies().stream().map(SecuritySpecs::policy).toList();
    }

    @Override
    public boolean rowSecurity(String table) {
        return read("rowSecurity", table).on();
    }

    @Override
    public Optional<String> owner(String table) {
        return read("owner", table).names().stream().findFirst();
    }

    @Override
    public Outcome setPassword(String role, char[] password) {
        ScramVerifier v;
        try {
            v = Passwords.verifier(password, entropy, Passwords.ITERATIONS);
        } finally {
            Arrays.fill(password, '\0');
        }
        return change(new SecurityChange.SetPassword(role, v));
    }

    @Override
    public String createToken(String role, long lifeMicros) {
        Tokens.Made made = Tokens.create(role, 0, 0, entropy);
        Outcome o = change(new SecurityChange.CreateToken(made.info().id(), role, lifeMicros, made.verifier()));
        if (!o.committed()) {
            throw new EngineException("the token was not made: " + o);
        }
        return made.text();
    }

    @Override
    public List<TokenInfo> tokens(String role) {
        return read("tokens", role).tokens().stream().map(SecuritySpecs::token).toList();
    }

    @Override
    public List<dev.vexelray.knowledge.api.security.SecurityEvent> audit(dev.vexelray.knowledge.api.Timestamp from,
                                                                        dev.vexelray.knowledge.api.Timestamp to) {
        dev.vexelray.knowledge.wire.Audited a = link.ask(dev.vexelray.knowledge.wire.Audited.class, within,
                id -> new dev.vexelray.knowledge.wire.ReadAudit(id, within, dev.vexelray.knowledge.wire.Specs.stamp(from),
                        dev.vexelray.knowledge.wire.Specs.stamp(to)));
        return a.events().stream().map(SecuritySpecs::event).toList();
    }

    @Override
    public List<dev.vexelray.knowledge.api.security.PriorityInfo> priorities() {
        return link.ask(PriorityList.class, within, id -> new Priorities(id, within)).open().stream()
                .map(SecuritySpecs::priority).toList();
    }

    @Override
    public boolean endPriority(long priority) {
        return link.ask(PriorityList.class, within, id -> new EndPriority(id, within, priority)).ended();
    }
}
