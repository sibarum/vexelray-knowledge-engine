package dev.vexelray.knowledge.wire;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Policy;
import dev.vexelray.knowledge.api.security.Privilege;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.ScramVerifier;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.api.security.PriorityInfo;
import dev.vexelray.knowledge.api.security.TokenInfo;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Converts roles, grants, policies, verifiers and security changes to and from their wire records (M6 plan §6.3).
 * Hand-written, as {@link Specs} is: no reflection.
 */
public final class SecuritySpecs {

    private SecuritySpecs() {
    }

    public static RoleSpec role(Role r) {
        return r == null ? null : new RoleSpec(r.name(), r.login(), r.locked(),
                r.privileges().stream().map(Enum::name).sorted().toList(), r.streamInflight(), r.sessionsMax());
    }

    public static Role role(RoleSpec r) {
        if (r == null) {
            return null;
        }
        Set<Privilege> privileges = EnumSet.noneOf(Privilege.class);
        for (String p : r.privileges()) {
            privileges.add(privilege(p));
        }
        return new Role(r.name(), r.login(), r.locked(), privileges, r.streamInflight(), r.sessionsMax());
    }

    public static GrantSpec grant(Grant g) {
        return new GrantSpec(g.role(), g.table(), g.column(), g.action().name());
    }

    public static Grant grant(GrantSpec g) {
        return new Grant(g.role(), g.table(), g.column(), action(g.action()));
    }

    public static PolicySpec policy(Policy p) {
        return new PolicySpec(p.table(), p.name(), p.action().name(), p.using(), p.check(),
                List.copyOf(new TreeSet<>(p.roles())));
    }

    public static Policy policy(PolicySpec p) {
        return new Policy(p.table(), p.name(), action(p.action()), p.using(), p.check(), Set.copyOf(p.roles()));
    }

    public static VerifierSpec verifier(ScramVerifier v) {
        return new VerifierSpec(v.salt(), v.iterations(), v.storedKey(), v.serverKey());
    }

    public static ScramVerifier verifier(VerifierSpec v) {
        return new ScramVerifier(v.salt(), v.iterations(), v.storedKey(), v.serverKey());
    }

    public static SecurityEventSpec event(dev.vexelray.knowledge.api.security.SecurityEvent e) {
        return new SecurityEventSpec(Specs.stamp(e.at()), e.role(), e.peer(), e.event(), e.detail());
    }

    public static dev.vexelray.knowledge.api.security.SecurityEvent event(SecurityEventSpec e) {
        return new dev.vexelray.knowledge.api.security.SecurityEvent(Specs.timestamp(e.at()), e.role(), e.peer(),
                e.event(), e.detail());
    }

    public static TokenSpec token(TokenInfo t) {
        return new TokenSpec(t.id(), t.role(), t.createdMicros(), t.expiresMicros());
    }

    public static TokenInfo token(TokenSpec t) {
        return new TokenInfo(t.id(), t.role(), t.createdMicros(), t.expiresMicros());
    }

    public static PrioritySpec priority(PriorityInfo p) {
        return new PrioritySpec(p.id(), p.role(), Specs.stamp(p.begun()), Specs.stamp(p.snapshot()), p.rows(), p.bytes(),
                p.away());
    }

    public static PriorityInfo priority(PrioritySpec p) {
        return new PriorityInfo(p.priority(), p.role(), Specs.timestamp(p.begun()), Specs.timestamp(p.snapshot()),
                p.rows(), p.bytes(), p.away());
    }

    /** {@code change} as a request. */
    public static Secure secure(long id, long within, SecurityChange change) {
        return switch (change) {
            case SecurityChange.CreateRole c -> of(id, within, "createRole", null, null, role(c.role()), null, null,
                    false, 0, null);
            case SecurityChange.AlterRole c -> of(id, within, "alterRole", null, null, role(c.role()), null, null,
                    false, 0, null);
            case SecurityChange.DropRole c -> of(id, within, "dropRole", c.role(), null, null, null, null, false, 0,
                    null);
            case SecurityChange.AddMember c -> of(id, within, "addMember", c.member(), c.role(), null, null, null,
                    false, 0, null);
            case SecurityChange.RemoveMember c -> of(id, within, "removeMember", c.member(), c.role(), null, null,
                    null, false, 0, null);
            case SecurityChange.AddGrant c -> of(id, within, "addGrant", null, null, null, grant(c.grant()), null,
                    false, 0, null);
            case SecurityChange.RemoveGrant c -> of(id, within, "removeGrant", null, null, null, grant(c.grant()),
                    null, false, 0, null);
            case SecurityChange.CreatePolicy c -> of(id, within, "createPolicy", null, null, null, null,
                    policy(c.policy()), false, 0, null);
            case SecurityChange.DropPolicy c -> of(id, within, "dropPolicy", c.table(), c.name(), null, null, null,
                    false, 0, null);
            case SecurityChange.SetRowSecurity c -> of(id, within, "setRowSecurity", c.table(), null, null, null,
                    null, c.on(), 0, null);
            case SecurityChange.SetPassword c -> of(id, within, "setPassword", c.role(), null, null, null, null,
                    false, 0, verifier(c.verifier()));
            case SecurityChange.ClearPassword c -> of(id, within, "clearPassword", c.role(), null, null, null, null,
                    false, 0, null);
            case SecurityChange.CreateToken c -> of(id, within, "createToken", c.role(), c.id(), null, null, null,
                    false, c.lifeMicros(), verifier(c.verifier()));
            case SecurityChange.RevokeToken c -> of(id, within, "revokeToken", null, c.id(), null, null, null, false,
                    0, null);
        };
    }

    private static Secure of(long id, long within, String kind, String name, String other, RoleSpec role,
                             GrantSpec grant, PolicySpec policy, boolean on, long life, VerifierSpec verifier) {
        return new Secure(id, within, kind, name, other, role, grant, policy, on, life, verifier);
    }

    /** The change a request asks for; a malformed one is refused, naming what is missing. */
    public static SecurityChange change(Secure s) {
        try {
            return switch (s.kind()) {
                case "createRole" -> new SecurityChange.CreateRole(role(need(s.role(), s)));
                case "alterRole" -> new SecurityChange.AlterRole(role(need(s.role(), s)));
                case "dropRole" -> new SecurityChange.DropRole(need(s.name(), s));
                case "addMember" -> new SecurityChange.AddMember(need(s.name(), s), need(s.other(), s));
                case "removeMember" -> new SecurityChange.RemoveMember(need(s.name(), s), need(s.other(), s));
                case "addGrant" -> new SecurityChange.AddGrant(grant(need(s.grant(), s)));
                case "removeGrant" -> new SecurityChange.RemoveGrant(grant(need(s.grant(), s)));
                case "createPolicy" -> new SecurityChange.CreatePolicy(policy(need(s.policy(), s)));
                case "dropPolicy" -> new SecurityChange.DropPolicy(need(s.name(), s), need(s.other(), s));
                case "setRowSecurity" -> new SecurityChange.SetRowSecurity(need(s.name(), s), s.on());
                case "setPassword" -> new SecurityChange.SetPassword(need(s.name(), s), verifier(need(s.verifier(), s)));
                case "clearPassword" -> new SecurityChange.ClearPassword(need(s.name(), s));
                case "createToken" -> new SecurityChange.CreateToken(need(s.other(), s), need(s.name(), s), s.life(),
                        verifier(need(s.verifier(), s)));
                case "revokeToken" -> new SecurityChange.RevokeToken(need(s.other(), s));
                default -> throw new EngineException("no security change of kind " + s.kind());
            };
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new EngineException("a malformed " + s.kind() + ": " + e.getMessage());
        }
    }

    private static <T> T need(T value, Secure s) {
        if (value == null) {
            throw new EngineException("a " + s.kind() + " is missing a field it needs");
        }
        return value;
    }

    private static Privilege privilege(String name) {
        try {
            return Privilege.valueOf(name);
        } catch (IllegalArgumentException e) {
            throw new EngineException("no privilege " + name);
        }
    }

    private static Action action(String name) {
        try {
            return Action.valueOf(name);
        } catch (IllegalArgumentException e) {
            throw new EngineException("no action " + name);
        }
    }
}
