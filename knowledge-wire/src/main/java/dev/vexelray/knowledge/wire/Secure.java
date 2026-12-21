package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A change to roles, grants, policies or credentials: {@code SecurityChange} (M6 plan §6.3), made as the session's
 * role. Its kind names which, and only that kind's fields are set: {@code createRole} and {@code alterRole} (role),
 * {@code dropRole} (name), {@code addMember} and {@code removeMember} (name, the member; other, the role),
 * {@code addGrant} and {@code removeGrant} (grant), {@code createPolicy} (policy), {@code dropPolicy} (name, the table;
 * other, the policy), {@code setRowSecurity} (name, on), {@code setPassword} (name, verifier), {@code clearPassword}
 * (name), {@code createToken} (other, the id; name, the role; life, verifier) or {@code revokeToken} (other). A
 * credential crosses only as its verifier, made by the client. Answered with {@link Ended}.
 */
@IntrabufMessage(name = "knowledge.wire.Secure", compat = Compat.BACKWARD)
public record Secure(@IdempotencyKey long id, @Deadline long within, String kind, String name, String other,
                     RoleSpec role, GrantSpec grant, PolicySpec policy, boolean on, long life,
                     VerifierSpec verifier) {

    public static final Topic<Secure> TOPIC = Topic.edge(Secure.class);
}
