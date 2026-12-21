package dev.vexelray.knowledge.shard;

import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.ScramVerifier;
import dev.vexelray.knowledge.auth.Secret;
import dev.vexelray.knowledge.auth.Verifiers;
import dev.vexelray.knowledge.time.SecretEntropy;
import dev.vexelray.knowledge.txn.CredentialCatalog;
import dev.vexelray.knowledge.txn.Shard;

import java.util.Optional;

/**
 * {@link Verifiers} over a shard's {@code $credential} (M6 plan §6.2, §9 rule 5): the one reader of its rows, for a
 * server's end of an exchange. A login that may succeed is one of a role that may log in and is not locked, by its
 * password, or by a token of it that has not expired. Read now, at each lookup, so a password changed, a role locked or
 * a token revoked counts from the next login.
 */
public final class ShardVerifiers implements Verifiers {

    private final Shard shard;
    private final SecretEntropy entropy;
    private volatile byte[] secret;

    public ShardVerifiers(Shard shard, SecretEntropy entropy) {
        this.shard = shard;
        this.entropy = entropy;
    }

    private boolean mayLogIn(String role) {
        Role r = shard.security().roles().get(role);
        return r != null && r.login() && !r.locked();
    }

    @Override
    public Optional<Login> password(String role) {
        if (Role.isSystem(role) || !mayLogIn(role)) {
            return Optional.empty();
        }
        return shard.password(role).map(v -> new Login(role, v, null));
    }

    @Override
    public Optional<Login> token(String id) {
        Optional<CredentialCatalog.Token> t = shard.token(id);
        if (t.isEmpty() || t.get().info().expired(shard.nowMicros()) || !mayLogIn(t.get().info().role())) {
            return Optional.empty();
        }
        ScramVerifier v = t.get().verifier();
        return Optional.of(new Login(t.get().info().role(), v, id));
    }

    /**
     * Whether a session logged in as {@code role}, by token {@code token} or by password if null, may go on now (A-15):
     * the role may still log in and is unlocked, and the token, if one, is neither revoked nor expired.
     */
    public boolean live(String role, String token) {
        if (!mayLogIn(role)) {
            return false;
        }
        if (token == null) {
            return true;
        }
        return shard.token(token).filter(t -> t.info().role().equals(role) && !t.info().expired(shard.nowMicros()))
                .isPresent();
    }

    @Override
    public Secret serverSecret() {
        byte[] s = secret;
        if (s == null) {
            s = shard.serverSecret(entropy);
            secret = s;
        }
        return new Secret(s.clone());
    }
}
