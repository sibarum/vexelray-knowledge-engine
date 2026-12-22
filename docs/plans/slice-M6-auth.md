# Slice M6: authentication and authorisation

Status: **done 2026-12-21.** Drafted and its decisions ruled as recommended by the author on 2026-12-20 (§4); W0 to
W7 built by 2026-12-21 (§10), and W6's findings and A-21's bound ruled that day. A-22, found in W2, is ruled as built. This is M6 in
[architecture.md](../architecture.md) §15: built-in authentication, roles, grants, row-level security across
queries, graph and vector, and the engine privileges (§12). It covers what is built, the decisions it needs, the order
to build it in, and how each step is shown to be done.

After slice 5, a client reaches the engine over a link. A session opens with the client's first request and is the
link. Nothing says who the client is. Every session is untrusted (slice 5, C-12), and `Sessions.begin` refuses
`TRUSTED_CLOCK` and `COMMIT_PRIORITY` to all of them. This slice adds:

- **Roles**: users are roles that may log in, with membership, grants and engine privileges, kept in the catalog as
  rows.
- **Authentication on the session**: a handshake before any other request. A password or a token is proved without
  being sent.
- **Grants** checked where a name is resolved, and **row-level security** checked where a row is read. The second
  covers gets, scans, queries, graph hops and vector results alike (architecture.md §1, "one permission model").
- **Privileges honoured**: a session holding `TRUSTED_CLOCK` stamps its own snapshot and commits.
- **A security audit**: logins, refusals, changes to roles and grants, and uses of privileges, stored and readable
  with `AUDIT_READ`.

**The commit protocol does not change.** Ranking already orders trusted over untrusted (§6.4), and the clamp on a
trusted stamp is already proved (§6.2, §16.1). This slice only decides who is trusted. Priority transactions, the
protocol change that needs `COMMIT_PRIORITY`, are slice 6's. No new Lean proof is needed (§6.8).

---

## 1. Done when

All of these are green, checked by tests, not by eye:

1. **The bar.** `mvn verify` on `develop` passes, including the architecture guards with this slice's rules (§9).
   Each guard is shown red on a planted violation.
2. **Nothing changes for a role allowed everything.** The suites that slice 5 runs through a client run once more,
   connected as a non-admin role granted every table, with a permissive policy on each. They give the same answers,
   and the history checkers find no anomaly.
3. **Row security is exact.** A checker generates roles, policies and workloads at random. Every answer a role gets
   equals the answer computed by brute force over the rows its policies let it see. That holds for `get`, `scan`,
   index scans, `subtree`, queries, graph hops and bounded reach, and flat vector search. HNSW's recall against flat
   over the visible rows is no worse than slice 4's bar, and a filtered search never returns fewer than *k* when *k*
   visible rows exist. A write is refused when the row after it fails its `CHECK`. An update or delete of a row the
   role cannot see is refused as not found.
4. **Grants are exact.** A matrix test sends every wire request (§6.3's table) as a role with and without each
   privilege it needs. It is allowed exactly when the privilege is held. A column without `SELECT` refuses the query
   that names it, and the whole-row reads (A-5).
5. **Authentication holds.** It is checked in each of these cases:
   - SCRAM-SHA-256 passes RFC 7677's test vectors.
   - A token login proves possession without sending the secret.
   - A recorded exchange replayed on a new link is refused.
   - A wrong password and an unknown user get the same refusal, with the same message flow.
   - Any request before the handshake ends the link.
   - A reconnect authenticates again.
   - Dropping a role, or expiring its token, ends its sessions at their next request.
6. **No secret leaks.** In a test that captures every byte a link carries, every log line and every exception's text,
   none of these appear: a password, a salted password, a token's secret, or a stored verifier. *Ruled 2026-12-21:* the one
   exception is a verifier set over a link (`setPassword`, `createToken`), which the client makes and sends once.
7. **Privileges.** These hold:
   - A session holding `TRUSTED_CLOCK` has its stamped snapshot and commit honoured, within §6.2's bounds.
   - A session without it is refused, as today.
   - `priority` is still refused, as not built (A-13).
   - Every login, every refusal, every change to roles and grants, and every session using a privilege leaves an
     audit record, which only `AUDIT_READ` can read.
8. **Latency is measured and bounded,** as slice 5's C-16 was (A-21). These are measured: a point read and a scan of
   10,000 rows, with and without a row policy, through the client and in process; and a login over TCP. *Ruled
   2026-12-21:* the bound is a ratio, a policy costing at most 1.5 times its absence; the login is printed, not bounded.
9. **Native.** `mvn -Pnative verify` builds the server and client binaries with empty reachability config. The client
   binary logs in with a password and with a token, against the server binary over UDS and TCP.

---

## 2. Scope

**In:**

- **Roles in the catalog:** roles, membership, grants, row policies, credentials and the security audit, as system
  objects (A-3). A `Security` interface in `knowledge-api` changes them, as DDL.
- **`knowledge-auth`** (new): the SCRAM-SHA-256 and token mechanisms for both ends, and the verifiers. It depends on
  no server code, so the client can use it (§9 rule 2).
- **Access at a snapshot:** a role's grants, privileges and policies, compiled from the catalog at a transaction's
  snapshot (A-15). The analyser checks names against it, and the row reads check rows against it (A-7).
- **The handshake on the wire:** `Hello`, `Challenge`, `Proof`, `Welcome` (A-8). The session's role is shared by
  `Sessions` and `Feeds`.
- **The client:** `KnowledgeClient.connect(address, credentials)`, with re-authentication on reconnect.
- **The server's first admin:** `--init-admin` (A-11). Plain TCP beyond loopback is refused unless asked for (G1).
- **Embedded as the owner** (A-12).
- **Privileges:** `ADMIN`, `TRUSTED_CLOCK` honoured, `COMMIT_PRIORITY` and `READ_UNCOMMITTED` grantable but with
  nothing to use them on yet, and `AUDIT_READ` (A-13).
- **Per-role limits** that replace C-12's per-session constant (A-18).
- **Idempotency keys scoped by role** (A-17).
- **The security audit**, stored and pruned (A-14).

**Out, and where it goes:**

| Not in M6 | Where |
|---|---|
| LDAP, Active Directory, OIDC/SAML, PAM | M11. The authenticator SPI (§6.2) is where they attach. |
| Encryption of TCP links | elektro-Q (G1). Until then no secret crosses a link (A-8), but data does in clear. |
| Priority transactions; the use of `COMMIT_PRIORITY` | Slice 6. M6 makes the privilege grantable. |
| `READ UNCOMMITTED` isolation | Later (roadmap). M6 makes the privilege grantable. |
| Row security on changefeeds | Later, §17 (A-16). A feed of a table whose policy applies to the role is refused. |
| Databases and schemas as namespaces | Not in the engine. One shard has one namespace (A-4). |
| Policies that read other tables (subqueries) | After subqueries exist (A-6). |
| Column masking (a hidden column read as null or redacted) | Later, if asked for (A-5). |
| Storing query audit records (`AuditRecord`) | Later (roadmap). They gain the role now. |
| `SET ROLE` within a session | Later, if asked for. A session acts as its login role with every role it inherits. |

---

## 3. Rules that hold for the whole slice

The earlier slices' rules hold unchanged. In addition:

- **One permission model.** A row is visible or not by one test, applied where it is read. No access path has its
  own: the query executor, graph hops, vector search and the `Txn` reads all go through `Transaction`'s reads, which
  apply it.
- **Absent, not forbidden, for rows.** A row the role cannot see is absent. It is never "refused", which would say
  that it exists. Objects the role has no privilege on are also absent, to `Describe` as to queries (A-20).
- **No secret crosses a link, enters a log or reaches an exception.** Passwords and token secrets are proved, never
  sent (A-8). Secrets are held in types whose `toString` hides them. The test of §1 item 6 enforces it.
- **The crypto is the JDK's, in one module.** `java.security` and `javax.crypto` appear only in `knowledge-auth`
  (A-10, §9). No hand-written cipher, hash or MAC unless A-10's fallback is ruled.
- **Randomness for secrets is behind an interface, like all randomness.** A new `SecretEntropy` (`knowledge-time`) is
  backed by `SecureRandom` in production and seeded in tests. `Entropy` stays "not for secrets".
- **The engine in process is unrestricted.** Code holding a `ShardEngine` owns the store (A-12). Security is enforced
  on sessions and on the transactions they open.

---

## 4. Decisions for this slice

**Ruled as recommended** (the author, 2026-12-20): each row's right-hand column is now the decision. Those that change
architecture.md are carried into it: A-1 into §15, A-4 into §12.2, A-12 into §13, A-16 into §17 as Q27, A-18 into §17
Q8, and G1 into §17 as Q28. What each became once built is carried in W7.

| | Question | Decision |
|---|---|---|
| **A-1** | What M6 holds. §12 lists authentication, grants, row security and privileges. Distribution and external auth come later. | **One slice:** built-in authentication, roles, grants, row security and the privileges, with a stored security audit. Encryption of links is elektro-Q's (G1). Priority transactions stay in slice 6, which uses the privilege made here. |
| **A-2** | What a principal is. | **Roles only, as Postgres has them.** A user is a role that may log in. A role may be a member of other roles and inherits their grants and privileges. Membership has no cycles (refused at grant). A session acts as its login role with every role it inherits. *Rejected:* separate users and groups, which give two kinds of grantee for no gain. |
| **A-3** | Where roles, grants and policies live. | **In the catalog, as system objects,** written by DDL commits as tables are (MVCC, through the log): `$role` (2), `$member` (3), `$grant` (10), `$policy` (11), `$credential` (12) and `$audit` (13), in ids slice 1 left free. `$credential` rows are read only by `knowledge-auth`'s verifier, through `Shard`. No request returns them (§9 rule 5). *Rejected:* a separate security file, which would need its own format, durability and recovery, and would not be at a snapshot. |
| **A-4** | What a grant is on. §12.2 lists databases, schemas, tables, columns, graphs and indexes. | **Tables and their columns, and ownership.** On a table: `SELECT`, `INSERT`, `UPDATE`, `DELETE`. On a column: `SELECT`, `UPDATE`. The owner (the role that created it) may change it and grant on it. Graphs and embedding spaces have no grants of their own: reading through a graph needs `SELECT` on the tables it reads, embedding a vector needs `UPDATE` on the entity's table, and changing a graph or space needs ownership of its tables. An index has no grants, and adding one needs ownership of its table. The engine has no databases or schemas. **Changes §12.2.** *Rejected:* grants on graphs and indexes, which would be a second permission over the same rows. A role granted a graph but not its tables would either read rows it may not, or be refused anyway. |
| **A-5** | Column grants and whole-row reads. A client's codec decodes whole rows into entities. | **A query that names a column without `SELECT` is refused at analysis.** A whole-row read (`get`, `scan`, an entity fetch, a hop that fetches its far node) needs `SELECT` on every column. A role limited to some columns reads them through queries that project them. *Rejected:* returning hidden columns as null. An entity cannot tell masked from null, and a non-null column would fail to decode. |
| **A-6** | What a row policy is. | **A predicate per table and per action, in the plan IR's scalar expressions** (`knowledge-expr`), over the row's columns, `session_role()` and `has_role(name)`. `SELECT`, `UPDATE` and `DELETE` policies have a `USING` predicate on the row before. `INSERT` and `UPDATE` have a `CHECK` predicate on the row after. Several policies on one action are OR'd. A table with row security on and no policy for the action shows no rows. `ADMIN` and the table's owner bypass policies. *Rejected:* policies with subqueries, which wait for subqueries; and restrictive (AND'd) policies, which are later if asked for. |
| **A-7** | Where row security is enforced. | **At row access, in `knowledge-txn`.** `Transaction.read` and `range` sit under `QueryReads`, the `Txn` reads, the executor's hops and fetches, and vector hits. They test each row against the transaction's `Access`, and a row that fails is absent. Index-only paths test the row they look up. The planner counts a policy as a filter for vector search, so filtered HNSW over-fetches rather than return fewer than *k* (§5.3). Writes: an update or delete of a row the role cannot see is refused as not found; a row after that fails `CHECK` is refused. **Known leaks, documented as Postgres documents them, not closed:** a unique or primary-key conflict, a reference check or delete rule, and a commit conflict each reveal that a hidden row exists. |
| **A-8** | How a session authenticates. TCP links are not encrypted yet (G1). | **A handshake before any other request:** `Hello` (role, mechanism, client nonce), then `Challenge`, then `Proof`, then `Welcome` (the role, its limits) or a refusal. A request of any other kind first is refused and the link closed. Two mechanisms: **SCRAM-SHA-256** (RFC 5802, RFC 7677) for passwords, and **HMAC-SHA-256 over both nonces** for tokens. A token is an id and a 256-bit secret. Neither mechanism sends its secret, and neither can be replayed, since the server's nonce is fresh. A reconnect authenticates again. The client keeps SCRAM's salted password, not the password. *Rejected:* sending a password or bearer token, which plain TCP would expose. |
| **A-9** | What is stored for a credential. | **A SCRAM verifier:** salt, iteration count (600,000 by default; the server does no stretching at login, only the client once per connect), `StoredKey` and `ServerKey`. **A token:** the SHA-256 of its secret, which needs no stretching because the secret has 256 bits of entropy, with its role, its expiry and when it was made. The secret is shown once, at creation. A role may hold several tokens, each revocable. |
| **A-10** | Where the crypto comes from, under native-image with empty config. | **The JDK's:** `MessageDigest` SHA-256, `Mac` HmacSHA256, `SecretKeyFactory` PBKDF2WithHmacSHA256 and `SecureRandom`, called with constant algorithm names, in `knowledge-auth` only. The JCA's provider lookup is the JDK's, not ours. Native-image registers security services for constant names, but W0 checks it with an empty config before anything is built on it. *If it fails:* hand-written SHA-256, HMAC and PBKDF2, checked against NIST and RFC vectors and the JDK's own output. That is the author's call, since it is crypto of our own. |
| **A-11** | How the first admin is made. | **The server refuses to start on a store with no `ADMIN` role**, and says how to make one: `knowledge-server --init-admin <name>` reads a password from stdin, or from `knowledge.auth.init.file` once, and commits the role with its verifier. No default password, and none in a log. |
| **A-12** | Embedded and in process. | **The engine in process is unrestricted.** The application holding a `ShardEngine` owns the store. **Embedded sessions act as the built-in `$owner` role (`ADMIN`) without credentials,** over the in-VM link only. `KnowledgeEmbedded.start(dir, credentials)` may name a lesser role, so an application can test its own policies. A server that also accepts remote clients authenticates every one of them. |
| **A-13** | The engine privileges. | **Granted to roles, and inherited:** `ADMIN` (everything, including roles, grants and policies, and bypassing row security); `TRUSTED_CLOCK` (`Sessions.begin` passes `trusted` and a stamped snapshot only to a holder); `COMMIT_PRIORITY` (grantable, but `priority` stays refused as "not built" until slice 6); `READ_UNCOMMITTED` (grantable, with no isolation to use it on yet); and `AUDIT_READ` (reads `$audit`). |
| **A-14** | The audit (§12.2: "every privilege check and every use of `TRUSTED_CLOCK` or `COMMIT_PRIORITY` is recordable"). | **A stored security audit in `$audit`.** It records logins and their refusals, every change to roles, members, grants, policies and credentials, and each session's first use of a privilege. With `knowledge.audit.privileges=all` it records every transaction's use too. Records are kept for `knowledge.audit.retention` (30 days) and pruned by a step-method object. Reading it needs `AUDIT_READ`, through `Security.audit(from, to)`. Query `AuditRecord`s gain the role and stay unstored. *Rejected:* recording every privilege check, which is one per row under row security. |
| **A-15** | When a revoke takes effect. | **Access is read at the transaction's snapshot.** A revoke applies to transactions begun after it commits. An open transaction keeps the access it began with, which is bounded by X for writes and R for reads. A dropped or locked role's sessions, and a session whose token expired, end at their next request. |
| **A-16** | Changefeeds and micro-commits. A feed sends the row after each change, not the row before. | **A subscription needs `SELECT` on every column of each table.** A table whose policy applies to the role **cannot be subscribed to in M6** (refused: "row security on feeds is not built"). Filtering by the row after alone would never send the delete for a row that moved out of the role's view. Doing it right needs the row before, which goes to §17 as a new question. Each micro-commit is checked as a `Txn`'s writes are (grants, `CHECK`). |
| **A-17** | Idempotency keys across roles. `Settle` and a duplicate commit answer with the first outcome under a key. | **A key belongs to the role that first committed under it.** The same key from another role is refused as unknown and applies nothing. `$idempotency` gains the role. Otherwise one role could learn another's outcomes, or block its resends. **Ruled 2026-12-21, as built in W5:** the same bytes from another role are another key, decided anew, rather than refused; neither role learns the other's outcome or blocks its resends. |
| **A-18** | Per-role limits (C-12, §17 Q8). | **Attributes of a role:** `stream.inflight` (default `knowledge.stream.inflight`, 1,000) and `sessions.max` (default unlimited). A session takes the tightest limit of its role and the roles it inherits. |
| **A-19** | Guessing passwords. | **Failed logins are delayed:** doubling per role, from 100 ms up to 10 s, and per peer address too if the runtime exposes one (G2). Every refusal says only "authentication failed". An unknown role gets a SCRAM challenge with a salt derived from a server secret, as Postgres does, so the reply does not reveal whether the role exists. |
| **A-20** | What a role can see of the catalog. | **Only the objects it has a privilege on.** `Describe` and `SpaceAt` answer others as absent, as a query would. `ADMIN` sees everything. |
| **A-21** | Latency bounds for §1 item 8. | **Measured before bounded**, as slice 5's C-16 was. W6 measures, and the bounds written into the tests are then the author's. A first guess, for scale: a point read under a one-comparison policy within 10% of one without, and a login over loopback TCP under 50 ms (the client's PBKDF2 dominates it). **Ruled by the author 2026-12-21, from W6's numbers:** under the policy, a point read and a scan take at most 1.5 times as long as without, by the medians, in process and through the client. Ratios, not times, so the test holds on any machine. The login is printed and not bounded: at 600,000 iterations it is the client's PBKDF2, the machine's speed (62 ms here). |
| **A-22** | Who may create a table. A-4 makes the creator its owner, but no rule said who may create. *Found in W2.* | **Any role may create a table, graph or space, and owns the tables it creates** (ruled by the author 2026-12-20, as built in W2). A new table's references must name tables the role sees. Ownership has meaning only if roles without `ADMIN` can hold it, and membership of an admin role would give `ADMIN`. So creation limited to `ADMIN` would leave every table owned by an admin. With no schemas there is nothing to grant `CREATE` on. Postgres before 15 let every role create in `public`. *Rejected:* a new engine privilege, `CREATE`, held by default by no one. A name taken by a table the role may not see is refused as "exists", which reveals the name, as in Postgres. |

---

## 5. What the outside does not have yet

Found while drafting.

| | Gap | For M6 |
|---|---|---|
| **G1** | **Encryption of TCP links.** elektro-Q's TCP transport is plain. Its netcode-design plans AEAD for its own UDP transport (phase 5), not TLS for TCP. The runtime's clean-slate.md (Q23, "What it leaves open") leaves TLS to elektro-Q. | **Raise with elektro-Q.** Until it is built, A-8 keeps secrets off the link, but rows cross in clear. So the server listens on UDS and loopback TCP by default, and refuses any other TCP address unless `knowledge.listen.plaintext=true` is set. It says why when it refuses. **Raised 2026-12-20** as elektro-Q's open question 6 (its netcode-design.md §10). |
| **G2** | **A peer's address.** A-19 throttles per address, and the audit records it. Whether an accepted link exposes its remote address to the runtime's parts is not checked. | Check in W0. If it does not, raise it with the runtime as slice 5's G8 was. Until then, throttle per role only, and record no address. **Checked in W0: it does not.** The runtime's `Peer` is its end, its number and the runtime name it gave. elektro-Q's `TcpTransport` accepts a `Socket` that knows the address, but nothing above it learns it. **Raised 2026-12-20** as elektro-Q's open question 7, which comes first, since the runtime can only add the address to `Peer` once elektro-Q exposes it. Until then, throttle per role only, as above. |
| **G3** | **The session's role in two daemons.** `Sessions` and `Feeds` are both keyed by `Peer`. The handshake is done in `Sessions`, and `Feeds` must know its result. | Probably nothing for the runtime: `Sessions` publishes a keyed state `Authenticated(peer, role)` on a `@Local` topic, and `Feeds` refuses a subscription from a peer without one. Shown in W4. |
| **G4** | **Closing one peer's link.** A-8 ends the link of a request sent before the handshake, or a failed proof. *Found in W4.* A daemon answers a peer through `PeerSender`, but nothing in the runtime lets it close one peer's link: only the end closes, with all its peers. | Until the runtime has it, a request heard before a login waits for it and runs only once it succeeds, and a session whose login failed refuses everything (W4, part 2). So nothing runs before a login, as A-8 says. **Closed 2026-12-22:** the runtime has `PeerSender.close`, and a refused login's link is closed once its refusal is written. |

---

## 6. Design, by component

### 6.1 The catalog (`knowledge-txn`)

- **`$role`:** name, whether it may log in, whether it is locked, its limits (A-18), and its engine privileges as a set
  (A-13).
- **`$member`:** a role and a role it belongs to. A cycle is refused when it is granted.
- **`$grant`:** a grantee role, a table, an optional column, the action, and the role that granted it.
- **`$policy`:** a table, a name, an action, `USING` and `CHECK` as IR bytes in `knowledge-expr`'s codec, and the
  roles it applies to. A table's row-security switch is a flag on its `$table` row.
- **`$credential`:** SCRAM verifiers and token hashes (A-9), keyed by role.
- **`$audit`:** time, role, peer address if known (G2), the event and its detail.
- **Owners:** `$table`, `$graph` and `$embedding` rows gain an owner role. Existing stores read with `$owner` as the
  owner of everything. The catalog's version rises, and the upgrade is tested from a slice 5 store.
- **`Access`:** a role's inherited roles, privileges, grants and compiled policies at a snapshot. It is built once per
  transaction from the catalog at its snapshot, and cached by catalog version, since the security objects change
  rarely.

### 6.2 `knowledge-auth` (new)

- **`Authenticator`:** the SPI (§12.1). Given a `Hello`, it runs a mechanism to a role or a refusal. M6 has two
  implementations, `Scram` and `Tokens`. M11 adds the rest.
- **Both ends of each mechanism.** The client end holds the salted password or the token secret. The server end
  reads verifiers through a `Verifiers` interface, which `knowledge-shard` implements over `$credential`, so this
  module depends on no server code.
- **Verifiers made from a password or a new token,** for `Security.setPassword` and `Security.createToken`.
- **Secrets** are `Secret` values (byte arrays wiped after use where possible) whose `toString` is `"[secret]"`.

### 6.3 The wire and sessions (`knowledge-wire`, `knowledge-shard-runtime`)

- **New records:** `Hello`, `Challenge`, `Proof`, `Welcome` (`BACKWARD` and `FULL`, as C-15 has it), and the
  `Security` requests (`CreateRole`, `AlterRole`, `DropRole`, `Grant`, `Revoke`, `CreatePolicy`, `DropPolicy`,
  `SetPassword`, `CreateToken`, `RevokeToken`, `ReadAudit`).
- **A session has a state:** *new*, then *challenged*, then *authenticated as R*. In *new*, only `Hello` is heard.
  Anything else, or a failed proof, ends the link after A-19's delay.
- **`Sessions.begin`** builds the `TxnOptions` from the role's privileges, not the client's word. `trusted` and a
  stamped snapshot pass only with `TRUSTED_CLOCK`. The transaction gets the role's `Access` at its snapshot.
- **Each request's privilege.** One table maps every `UP` record to what it needs: a `get` needs `SELECT` on the
  table, a `Stream` needs `INSERT`, `UPDATE` or `DELETE` by write, `Alter` needs ownership, the `Security` requests
  need `ADMIN`, and so on. The analyser checks queries itself. A guard fails the build for a request the table does
  not name (§9 rule 4).

### 6.4 Grants in the analyser (`knowledge-query`)

- `Planner.plan` gains the transaction's `Access`. Each name it resolves (a table, a column, a graph's tables, a
  space's table) is checked for the action the plan takes on it. A missing privilege is a refusal naming the object
  only if the role may see it, and otherwise "no such table" (A-20).

### 6.5 Row security at row access (`knowledge-txn`, `knowledge-exec`)

- `Transaction.read`, `range` and the loops over them test each decoded row against `Access.visible(table, row)`, a
  compiled predicate. A table without row security, or a role that bypasses, costs one branch.
- **Vector search:** `vectorSearch` takes the policy as a filter. The planner's choice between pre-filtering and
  filtered HNSW (§5.3) counts its selectivity, so *k* holds.
- **Writes:** `insert`, `update`, `delete`, `embed`, `reparent` and micro-commits test the row before against
  `USING`, and the row after against `CHECK`.

### 6.6 The client and embedded (`knowledge-client`, `knowledge-embedded`, `knowledge-api`)

- `Credentials.password(role, char[])` and `Credentials.token(String)`. `KnowledgeClient.connect(address,
  credentials)`. The client derives the salted password once and wipes the `char[]`.
- `Engine.security()` answers a `Security` interface for roles, grants, policies, passwords, tokens and the audit, in
  process as over a link (slice 5's rule: one interface).
- `KnowledgeEmbedded.start(dir)` is `$owner`; `start(dir, credentials)` is that role (A-12).

### 6.7 The server (`knowledge-server`)

- `--init-admin` (A-11). The plain-TCP refusal (G1).
- `SecretEntropy` from `SecureRandom`. The server secret for A-19's fake salts is made on first start and kept in
  `$credential`.

### 6.8 The proofs (`proofs/`)

- **Nothing new.** The commit protocol is unchanged. What M6 decides is which sessions set `trusted`, and the model
  already covers either value: the stamp clamp and its ranking (§6.2, §16.1). A-17 widens an idempotency key with
  its role, and the model's keys are abstract, so `resubmit` holds unchanged.
- `lake build` still runs in W7, to show nothing drifted.

---

## 7. Modules

| Module | Changes |
|---|---|
| `knowledge-time` | `SecretEntropy` |
| **`knowledge-auth`** (new) | The authenticator SPI, SCRAM-SHA-256 and tokens at both ends, verifiers, `Secret` |
| `knowledge-api` | `Credentials`, `Security`, `Engine.security()`; `AuditRecord` gains the role |
| `knowledge-txn` | The system objects (§6.1), `Access`, row security at row access, owners, `$idempotency`'s role |
| `knowledge-query` | Privilege checks at analysis; the policy as a vector-search filter |
| `knowledge-exec` | Hops and fetches through the checked reads (no path of their own) |
| `knowledge-shard` | `Verifiers` over `$credential`; the audit store and its pruning |
| `knowledge-wire` | The handshake and `Security` records |
| `knowledge-shard-runtime` | The session's states, the request-privilege table, `Authenticated` for `Feeds`, per-role limits |
| `knowledge-client`, `knowledge-embedded` | Credentials, re-authentication, the embedded owner |
| `knowledge-server` | `--init-admin`, the plain-TCP refusal |
| `knowledge-workload`, `knowledge-acceptance` | The suites as a granted role; the client binary logging in |
| `knowledge-architecture` | The guards of §9 |

---

## 8. Tests

- **Unit, deterministic:**
  - SCRAM and HMAC against RFC 7677's and RFC 4231's vectors;
  - a replayed `Proof` refused;
  - `Access` built from random grant graphs against a naive resolver;
  - the catalog upgraded from a slice 5 store.
- **The row-security checker** (§1 item 3): random tables, roles, policies and workloads, each read compared with a
  brute-force oracle over the visible rows; HNSW recall over the visible rows against flat; `CHECK` on random writes.
- **The grant matrix** (§1 item 4): every wire request, with and without each privilege it needs.
- **Authentication:** wrong password and unknown role answer alike; throttling with a `ManualClock`; reconnect;
  revocation and expiry ending sessions; requests before `Hello`.
- **The leak scan** (§1 item 6): a test transport records every byte, and the log and every exception's text are
  searched for each secret's bytes, in hex and base64 as well.
- **The suites as a granted role** (§1 item 2).
- **Audit:** each event of A-14 leaves one record; pruning by retention; `AUDIT_READ` alone reads it.
- **Latency:** `AccessLatencyTest` (§1 item 8).
- **Native:** the client binary logs in by password and by token (§1 item 9).

---

## 9. Architecture guards (`knowledge-architecture`)

1. **`java.security` and `javax.crypto` only in `knowledge-auth`.** `ClientEngine`'s `SecureRandom` moves behind
   `SecretEntropy`.
2. **`knowledge-auth` depends on no server code:** only `knowledge-api` and `knowledge-time`. So the client may
   depend on it, and slice 5's rule that the client names no server code holds.
3. **Row reads go through the checked reads.** No class outside `Transaction` calls the store's raw read methods for
   a user table. The executor and index plugins see only `QueryReads`.
4. **Every `UP` record is in the request-privilege table** (§6.3).
5. **`$credential` is read only through `Verifiers`.** No request answers it, and `Describe` refuses `$` objects.
6. Slice 5's rules hold.

Each is shown red on a planted violation.

---

## 10. Work order

Each step ends with `mvn verify` green and a commit on `develop`.

| Step | What | Shown by |
|---|---|---|
| **W0** | The rulings on §4. G1 raised with elektro-Q, and G2 checked. The JDK's crypto under native-image with empty config (A-10). | A native test binary computing SCRAM and PBKDF2 against the RFC vectors |
| **W1** | The system objects, owners, `Security` in process, and `Access` at a snapshot; the catalog upgrade | `Access` against the naive resolver; the upgrade from a slice 5 store |
| **W2** | Grants at analysis and on the `Txn` reads and writes; the column rule (A-5); catalog visibility (A-20) | The grant matrix in process |
| **W3** | Row security at row access, vector filtering, `CHECK` on writes | The row-security checker (§1 item 3) |
| **W4** | `knowledge-auth`; the handshake; session states; `Authenticated` (G3); client credentials and reconnect; throttling; `--init-admin`; the embedded owner; the plain-TCP refusal | §1 item 5; the grant matrix over the wire |
| **W5** | Privileges honoured; per-role limits; idempotency keys by role; feeds' rules (A-16); the audit, its pruning and `AUDIT_READ` | §1 item 7 |
| **W6** | The suites as a granted role; the leak scan; latency; native | §1 items 2, 6, 8 and 9 |
| **W7** | architecture.md says what was built (§1, §4.4, §5.3, §12, §13, §15, §17 Q8, and new questions for row security on feeds and transport encryption); `lake build` | The docs say what was built |

As built in W0 (2026-12-20), which is done:

- **The rulings:** §4, all as recommended.
- **The JDK's crypto works under native-image with empty config (A-10), so A-10's fallback is not needed.**
  - `knowledge-auth` is started early. `Crypto` wraps the JDK's SHA-256, HMAC-SHA-256, PBKDF2-HMAC-SHA-256 and
    `SecureRandom`, each asked for by a constant name. `Scram` is SCRAM-SHA-256's arithmetic at both ends: the
    salted password, the client and server keys, the proof, its check in constant time, and the server's signature.
  - `KnownAnswers` checks them against FIPS 180-2 (SHA-256), RFC 4231 cases 1 and 2 (HMAC) and RFC 7914 §11
    (PBKDF2). It also replays RFC 7677 §3's whole exchange: the proof and signature match, and a proof with one bit
    flipped is refused. `KnownAnswersTest` runs it in the JVM, with a proof replayed under another server nonce
    and a wrong password, both refused.
  - `-Pnative` builds `knowledge-auth-check` (11 MB, 23 s) with no metadata repository, and nothing under
    `META-INF/native-image`. It passes every check, and `KnownAnswersNativeTest` runs it. Native-image registers
    the JDK's security providers itself, which is the JDK's reflection, not ours.
  - **Not yet:** `SecretEntropy`, and moving `ClientEngine`'s `SecureRandom` behind it. §9's guard 1 waits for that,
    in W4. A password's normalisation (SASLprep, RFC 4013) is not decided. The RFC vectors are ASCII, so it is W4's
    question.
- **G1 and G2 raised** with elektro-Q, as its netcode-design.md §10 questions 6 and 7 (atchung `7e2d270`). G2 was
  checked, and the address is not exposed (§5).
- **The guards:** `knowledge-auth` is in `GuardsTest.MODULES`, and may name `time` and `api` only.

As built in W1 (2026-12-20), which is done:

- **The API:** `knowledge-api`'s `security` package has `Role`, `Privilege`, `Action`, `Grant`, `Policy`, the sealed
  `SecurityChange` (create, alter and drop a role; add and remove a membership or a grant; create and drop a policy;
  set row security) and `Security`. `Engine.security()` answers it. In process it is `ShardSecurity`, which makes every
  change as `$owner` (A-12). `ClientEngine` refuses it until W4.
- **The rows:** `$role` (2), `$member` (3), `$grant` (10) and `$policy` (11), each format 1, in `SecurityCatalog`. Ids
  12 and 13 are reserved for `$credential` and `$audit`, written from W4 and W5. Grants and policies are keyed by
  table first, so a table's are one key range. Dropping a table deletes them, and guards that range, so a table later
  created with the name starts with none. `SecurityCatalog.at` reads the four objects at a snapshot, cached by their
  rows' versions, as `Catalog.at` is.
- **Owners:** `$table` format 7 adds the owner and the row-security flag. `Catalog.Table.changed` keeps both through
  every schema change and finished build. A format 6 row, as slice 5 wrote it, reads as `$owner`'s without row
  security, which is the catalog upgrade. Shown on a hand-made format 6 row, as earlier format changes were. No store
  from a slice 5 binary was opened.
- **`Access`:** a role's closure by membership, its privileges (`ADMIN` holds all), its grants by table, action and
  column, ownership (`ADMIN`, or a member of the owner), bypass, and the policies that apply. It is built at a
  snapshot from the schema and the security state, and cached per role, keyed by the identity of both, which are one
  object per version. `AccessTest` compares it with a naive recursive resolver over 400 random worlds, for every role,
  table, column, action and privilege.
- **Changes** (`SecurityChanges`): roles and memberships need `ADMIN`. Grants, policies and row security need
  `ADMIN` or the table's ownership. A table the role may not see is refused as absent (A-20). Also:
  - Cycles are refused.
  - A change that would leave no unlocked login role with `ADMIN`, where there was one, is refused (§11's
    lock-out).
  - A role is not dropped while it owns a table or a policy names it.
  - Giving what exists, or taking what does not, commits and changes nothing.
  - Every change guards `$role` and `$member`, and one on a table guards its `$table` row.
- **Not as drafted:**
  - **A-6's `session_role()` and `has_role(name)` are columns of two reserved sources:** `(col $session role)`,
    text, printed `$session.role`; and `(col $role <name>)`, bool. The IR has no functions, and a column needs no new
    expression node, codec or planner case. `Expr.Col` takes these two sources and no other `$` source. So a role's
    name follows the column-name rule: an ASCII letter or underscore, then letters, digits and underscores.
  - **`$graph` and `$embedding` rows gain no owner** (§6.1 said they would). By A-4, a graph's or space's authority is
    its tables' owners', so an owner of their own would be a second answer.
  - **DDL still runs as `$owner`.** Tables are created as `$owner`'s. DDL as a session's role, with its ownership
    checks, is W2's, with the other grants.
- `SecurityTest` (in process, skipped on hosts across a link) shows these things:
  - Changes survive a restart.
  - Access is read at the transaction's snapshot: a grant, then its revoke (A-15).
  - The refusals above.
  - A dropped table's grants and policies go with it.
  - Row security is only a flag until W3.

As built in W2 (2026-12-20), which is done:

- **A role acts through `ShardEngine.as(role)`:** the same shard, with each transaction, query, schema change, feed,
  micro-commit and security change made as the role, and `table`, `graph` and `embedding` answering only what it sees.
  `Shard.begin(options, role)` gives the `Transaction` its role. It reads its `Access` at each statement's snapshot, so
  a transaction keeps the access it began with (A-15). `$owner` has no `Access` and costs nothing. A session will act
  through this view once it has logged in (W4).
- **What a role sees (A-20):** a table it holds a grant on, or owns. A graph or space, if it sees every table the graph
  or space names. A space's vector table answers as its entity table, for grants and ownership alike (A-4).
  `Access.visible()` is the schema as the role sees it, made once per `Access`. Anything else is absent: "no table",
  "no index", "no graph", "no embedding".
- **The `Txn` reads and writes:**
  - Whole-row reads need `SELECT` on every column, by a table grant or a grant on each column (A-5). These are `get`,
    `scan`, `scanIndex`, `under`, `scanUnder`, an entity's `get`, `extension` and `vector`.
  - `insert` and `promote` of a new row need `INSERT`.
  - An `update`, or a `put` of an existing row, needs `UPDATE` on each column whose value changes, or on some column if
    none does. Of a missing row it is an insert, and needs `INSERT`.
  - `delete`, an entity's `delete`, and `demote` need `DELETE`. `reparent` needs `UPDATE` on the parent column.
  - `embed` and `unembed` need `UPDATE` on the entity's table.
  - The engine's own work needs no grant: reference checks, `CASCADE`, `SET NULL`, and the extensions a delete takes.
    Postgres runs these as the table's owner.
  - A subtree needs the role to see the ancestor's table and each table between it and the scanned one: the path the
    subtree is found by, as the planner reads it.
- **Queries:** `Planner.plan` takes the `Access` and plans against `visible()`. The scope through which every
  expression names a column checks `SELECT` on that column. A similarity needs `SELECT` on the whole entity table, as
  does a nearest. A follow, fetch or hop needs `SELECT` on each reference or edge column it goes by. A fetched row, and
  each entity source the query returns unprojected, needs every column.
- **Schema changes** (`Ownership`): A-22 (§4), ruled as built.
  - A role owns the tables it creates, which `$table`'s owner records.
  - Changing or dropping a table, or adding an index or check to it, needs ownership.
  - Creating, dropping or changing the state of a graph or a space needs ownership of each table it names, except the
    tables the same registration creates.
  - `register` as a role refuses an existing table the role does not see as "exists". It checks this before comparing
    definitions, so the comparison reveals nothing of it.
- **Feeds** need `SELECT` on every column of each table (A-16's grant). The refusal under row security is W5's.
- **`Security` as a role** shows grants, policies, row security and owners only of tables it sees.
- **`AccessDenied`** (`knowledge-api`) is the refusal of an object the role sees. One it does not see gets the plain
  "no such" `EngineException`.
- `GrantTest` and `VectorGrantTest` run in process:
  - **The grant matrix:** 24 reads, writes and queries of a `Txn`, including follow, hop and fetch, and 6 vector
    operations. Each runs as roles holding exactly the grants it needs (allowed); none; each need but one; and every
    other grant on every table (refused as `AccessDenied`).
  - The column rule (A-5), and absence (A-20).
  - Ownership of DDL and registration, a revoke applying at the snapshot, and feeds.
- **Not done here:** the wire's requests still run as `$owner`. Taking `as(role)` per session and the
  request-privilege table are W4's, with the handshake.

As built in W3 (2026-12-20), which is done:

- **Policies are compiled once per `Access`.** `Access.using(table, action)` gives the `USING` predicates on the row
  before, and `checking` the `CHECK`s on the row after. Each has the predicates of the policies that apply to the
  role, OR'd. An update's `CHECK` is its `USING` where it gives none, as in Postgres. The result is `null`, one branch
  at each read, where row security is off or the role bypasses it (`ADMIN`, the owner). A table with row security on
  and no policy for the action passes no row.
  - A policy reads `$session.role` as the role's name, and `$role.<name>` as whether the role is `<name>`.
  - A predicate passes a row only if it is true: false, null, and a failure such as an overflow each hide it.
- **Reads (A-7).** `Transaction` filters each row its role may not see:
  - in `get`, `scan`, `scanIndex`, `scanUnder`, `under`, an entity's `get`, `extension` and `vector`;
  - in `QueryReads`' `get`, `scan`, `scanIndex` and `under`, which are all the executor reads by. So queries, follows,
    hops, fetches and reaches see the same rows, with no path of their own.

  A space's vector row is seen exactly when its entity's row is. The engine's own reads are not filtered: reference
  checks, cascades and the row before an update.
- **Vector search.** Visibility is added to the filter that `vectorSearch` gives the index, so a filtered HNSW search
  collects only entities the role sees, and returns *k* where *k* are visible. The flat paths read entities through
  the filtered `get`. The planner's costs do not count a policy's selectivity (§6.5 said they would): the filter at
  the index already keeps *k*.
- **Writes:**
  - An insert, `promote` of a new row, or `put` of a new entity is refused (`AccessDenied`) if the row after fails
    `INSERT`'s `CHECK`s.
  - An update, `put`, `promote` of an existing row, or `reparent` of a row its `UPDATE` `USING` hides is refused as
    "does not exist". Treating it as an absent row would make it an insert written over the row. A row after that
    fails `UPDATE`'s `CHECK`s is refused.
  - A delete, entity delete or `demote` of a row its `DELETE` `USING` hides deletes nothing, as for a row that does
    not exist. That is how A-7's "refused as not found" is built: an absent row's delete is no refusal either.
  - `embed` needs the entity's row to pass `UPDATE`'s `USING`, and otherwise says the row does not exist. `unembed`
    of a hidden row changes nothing.
  - Rules the engine applies itself (`CASCADE`, `SET NULL`) are not filtered. A-7's known leaks stand: a key
    conflict, a reference check, a cascade and a commit conflict.
- **`RowSecurityTest`, the checker of §1 item 3:**
  - **Reads:** 25 seeds of random rows and policies over two tables, with a graph between them, for three roles, two of
    them members of a group. Policies are by owner, by membership, by value, by null, and conjunctions, each to every
    role or to one. Every `scan`, `get`, `scanIndex`, query, hop and follow equals what a Java oracle lets the role
    see. The oracle evaluates the same policies apart from the engine. `$owner` sees every row.
  - **Writes:** 300 random inserts, updates and deletes by random roles, under `INSERT`, `UPDATE` and `DELETE` policies,
    each compared with the oracle: refused, hidden or applied. After each one, the store and what each role sees are
    checked.
  - **Vectors:** a nearest under a policy that leaves 8 of 200 chunks visible gives the exact top 5 of the visible
    ones by the flat-space, flat-input and HNSW paths alike.
  - **Not covered here:** `under` (it filters through the same `seenRows` as `scan`), and HNSW's recall against flat at
    scale under a policy (§1 item 3's bar). Both go to W6's runs with the suites.

As built in W4, part 1 of 3 (2026-12-20): the mechanisms and the stored credentials. W4 is built in three commits,
each with `mvn verify` green: this one; the handshake on the wire and the sessions' states; then embedded,
`--init-admin`, the plain-TCP refusal and the grant matrix over the wire.

- **`knowledge-auth`** has both ends of SCRAM-SHA-256 as messages (RFC 5802 §5.1, §7):
  - `ScramClient` and its `Exchange`: the first message, the proof, and the check of the server's signature.
  - `ScramServer`: one exchange, from the client's first message to its proof.
  - `Passwords` and `Tokens` make verifiers. `Verifiers` is the SPI the server reads them through. `Secret` hides its
    bytes from `toString`, and `Crypto.secretEntropy()` is `SecretEntropy` (`knowledge-time`) over `SecureRandom`.
  - Only channel binding `n,,` is accepted, with no authorisation identity.
- **Tokens are SCRAM too** (mechanism `TOKEN-SHA-256`). The token's 256-bit secret is the salted password, with no
  salt and no count. So the stored verifier is SCRAM's `StoredKey` and `ServerKey`, not A-9's SHA-256 of the secret.
  The difference matters: a stored SHA-256 of the secret would be the HMAC's key, so anyone who read the row could
  log in. From a verifier, no one can. A token is `kvt_<id>_<secret>`: a 16-hex-digit id, and the secret in base64url.
- **What each end refuses:**
  - The client refuses a count under 4,096 (RFC 7677 §4), since a proof under a small count is cheap to guess the
    password from. It also refuses a server whose signature is wrong.
  - The client keeps the salted password, not the password, which it wipes once salted (A-8). A server that asks with
    another salt, the password having changed, is refused: connecting again needs the password.
  - The server refuses a proof whose nonce is not its exchange's, so a recorded proof fails under a new server nonce.
  - A name with no login that may succeed is answered with a salt derived from the server's secret, the engine's count,
    and a refusal at the proof (A-19). That covers an unknown role, a locked one, one that cannot log in, one without a
    password, and a token revoked or expired. A token's is answered as a token's, with no salt.
- **`$credential` (12)** holds rows keyed by kind and name, each format 1:
  - a role's password verifier;
  - a token's id, role, when it was made and when it expires, with its verifier;
  - the server's secret, made from `SecretEntropy` and committed the first time it is asked for.

  Four changes write them: `SetPassword`, `ClearPassword`, `CreateToken` (an id, a role, a life, a verifier; made at
  the commit's time) and `RevokeToken`. Dropping a role deletes its password and tokens. `Shard.password`, `token`,
  `tokens` and `serverSecret` are its readers, and `ShardVerifiers` (`knowledge-shard`) is theirs. A login that may
  succeed is of a role that may log in and is not locked.
- **`Security`** gains `setPassword`, which makes the verifier where it is called, with 600,000 iterations, and wipes
  the password; `createToken`, which answers the token's text once; and `tokens`.
- **A-23, found here, for the author:** a role may set its own password and make and revoke its own tokens; `ADMIN`
  may for any role. §6.3 said every `Security` request needs `ADMIN`, which would leave a user unable to change its
  own password, as Postgres lets it. *Ruled by the author 2026-12-21, as built.*
- **§9 guard 1 is built:** no module but `knowledge-auth` names `java.security` or `javax.crypto`. It is shown red on
  a planted `MessageDigest` and `Mac`. `ClientEngine`'s key prefix now comes from `Crypto.secretEntropy()`.
- **Tests:**
  - `ScramExchangeTest` replays RFC 7677's exchange message for message, at both ends. It also checks a replayed
    proof, a wrong password against an unknown role (the same count, a salt of the same length, and one salt per
    name), a token whose secret appears in no message in any encoding, and what each end refuses.
  - `CredentialTest` (in process) logs in through `ShardVerifiers` by password and by token, across a restart. Locking,
    `login` off, a revoke, an expiry, clearing the password and dropping the role each stop a login, and who may change
    whose credentials is checked.
- **Not yet:** SASLprep (RFC 4013) is still not decided: a password is its UTF-8, unnormalised.

As built in W4, part 2 of 3 (2026-12-20): the handshake on the wire, the sessions' states and the client's login.

- **The records:** `Hello` and `Proof` go up (`BACKWARD`), `Challenge` and `Welcome` come down (`FULL`). A `Hello`
  names a mechanism and carries SCRAM's first message, and a `Proof` carries its last. A refusal is a `Refused` with
  the one message `authentication failed`, whatever failed.
- **A session's states** are *new*, *challenged*, *in* and *ended*, in `Sessions`.
  - **§6.3 said** that in *new* anything but `Hello` ends the link. **As built**, a request heard before the login waits
    in its session and runs once the session is *in*, in the order heard; it never runs if the login fails.
  - The reason is that the connect end keeps what its client sent while the link was down, and sends it when the link
    is back, ahead of the new session's `Hello`. Refusing it would fail a commit that was only waiting for a reconnect.
    A session holds at most a mailbox's worth before it is ended.
  - `Feeds` does the same for a `Subscribe`.
- **G4, found here:** the runtime has no way for a daemon to close one peer's link. So a failed login *ends* the
  session, which refuses everything after it, and the link stays open until the client closes it. The client does,
  since a refused login fails its engine for good. *For the runtime: a per-peer close.*
  - **Closed 2026-12-22.** The runtime built it (`PeerSender.close`), and `Sessions` closes the link of every login it
    refuses, once the refusal is written. The client's connect end then makes the link again, as after any drop, so
    `ClientLink` does not log in on it: a refused password is tried once, not at every reconnect. A session ended
    later, its role dropped or its token revoked, still refuses each request and keeps its link.
- **G3, as built:** not a topic. `Logins` is one `@Local` object shared by `Sessions` and `Feeds`. `Sessions` writes a
  peer's login before its `Welcome` is sent, so it is there before any `Subscribe` after it. `Feeds` runs what waited
  for a login when `Sessions` wakes it.
- **A session's role is checked at each request.** A role dropped, locked or unable to log in, or a token revoked or
  expired, ends the session at its next request.
- **The owner (A-12):** a `Hello` naming mechanism `OWNER`, with no credentials, logs in as `$owner`, but only on an
  accept end listening at a `local:` address. Over TCP or UDS it is refused as any failed login is.
  `ClientEngine.over(wiring, stop)` logs in so, and is how every in-VM host connects.
- **Throttling (A-19):** per name, in `Sessions`. After a failed proof, the next answer for the same name waits 100 ms,
  doubling with each failure to at most 10 s, and a success clears it. The wait is a `Timer`, so no thread sleeps. At
  most 100,000 names are remembered, the least recent forgotten first.
- **The first admin:** given `knowledge.auth.init.file`, a file of two lines (a name, a password), and a store with
  no role that may log in holding `ADMIN`, `Sessions` makes that role with `ADMIN` and the password. It does so at the
  first `Hello`, not while starting: making it commits, and the shard's daemons commit only once every daemon has
  started. `--init-admin` and refusing to start with no admin are part 3.
- **The client:** `ClientLink.login(credentials)` logs in at once if connected, and again on each reconnect, before
  anything it sends there runs.
  - `ClientEngine.over(wiring, stop, credentials)` and `KnowledgeClient.connect(address, credentials)` wait for the
    first login, and throw `EngineException` if it is refused. The password is wiped once used.
  - The workload binary logs in from `KNOWLEDGE_ROLE` and `KNOWLEDGE_PASSWORD`, or `KNOWLEDGE_TOKEN`, in its
    environment, so no password is in a command line.
- **Test servers over TCP or UDS** make their admin from an init file, with `knowledge.auth.iterations=4096` to keep
  the suites quick, and their clients log in as it.
- **Tests:**
  - `LoginTest` (over TCP) checks that a wrong password and an unknown role get the same refusal, that the owner is
    refused, and that a token logs in. A revoked token's session, and a dropped role's, end at their next request.
  - `ThrottleTest` checks the waits and their bound.
  - `LostLinkTest` and `LostStreamTest` now log in again after each of their cuts, and still lose nothing.
- **Moved to part 3:** the table of each request's privilege and §9 guard 4, with the `Security` requests it names.

As built in W4, part 3 of 3 (2026-12-20): security over the wire, the embedded owner, the first admin and the server's
refusals. W4 is done.

- **The `Security` requests** are two records, as `Alter` is for schema changes:
  - `Secure` carries any `SecurityChange`, by its kind, answered with `Ended`.
  - `Inspect` carries a read (a role, the roles, a role's memberships, grants or tokens, or a table's policies, row
    security or owner), answered with `Inspected`.
  - §6.3's list (`CreateRole`, `Grant`, `SetPassword` and the rest) is these two kinds' values, not a record each.
    `ReadAudit` is W5's.
- **No secret crosses.** `ClientEngine.security()` makes a password's verifier and a token on the client. The server
  receives only the verifier, and a token's id, life and verifier. The client answers the token's text once.
- **Each change runs as the session's role**, so the catalog checks it as it does in process: `ADMIN`, or the role
  itself for its own password and tokens (A-23). Reads are answered as the role sees them (A-20).
- **`AccessDenied` keeps its type across the link**, as `Refused` kind `denied`. That includes a pipelined write's,
  reported at the transaction's next wait.
- **Embedded (A-12):** `KnowledgeEmbedded.start(dir)` is `$owner`, without credentials, over its in-VM link.
  `start(dir, credentials)` logs in as that role.
- **`Engine.use(Schema)`, found here:** a role that may read and write entity types' tables, but not change them,
  could not use the types. Registering checks the tables, and a table the role may not see reads as a name taken
  (A-22). `use` lets the engine read and write the types with nothing stored changed. Each table is checked as it is
  used. An application's limited role needs it just as the grant matrix's roles do.
- **The first admin (A-11):**
  - `knowledge-server --init-admin=<name>` (or `--init-admin <name>`) reads the password from the console, or from
    stdin when there is none. It writes the name and password to a file only this user may read, given to the shard
    as `knowledge.auth.init.file` with `knowledge.auth.init.consume=true`. The shard makes the role with `ADMIN` and
    the password just after it starts, deletes the file, and serves.
  - An existing role of that name is made a login role with `ADMIN`.
  - The admin counts only once it has a password, so a crash between the two commits is mended at the next start.
- **The server's refusals**, both made in `Sessions`' start hook:
  - **No admin (A-11):** a server accepting clients beyond an in-VM address does not start with no role that may log
    in holding `ADMIN` and a password, and says how to make one. In-VM, the owner needs none, so embedded engines
    and the test hosts start as before.
  - **Plain TCP (G1):** it does not listen on TCP beyond loopback without `knowledge.listen.plaintext=true`, and says
    why. A host that does not resolve counts as not loopback.
  - *Found here, for the runtime:* thrown while the runtime is still being built, either refusal took 25 s, since the
    runtime waits 5 s on each unstarted daemon's stop hook. From the start hook it takes no time.
- **The request-privilege table (§6.3)** is `Requests.PRIVILEGE` (`knowledge-shard-runtime`). It names, for each
  request, what it needs and where that is checked (the transaction, the analyser, or the catalog), and grants
  nothing. **§9 guard 4 is built:** every `Wire.UP` record is in it, shown red on a planted request.
- **The grant matrix over the wire (W4's "shown by"):**
  - W2's `GrantTest` now asks the testkit's host for each role's engine (`Hosts.as`). In process that is
    `ShardEngine.as`. Behind a client (`ClientHost`) it is a new client, logged in as the role with a password.
  - The server module runs it on daemons and over an in-VM client; all ten cases pass on both. The unknown-role case
    stays in process, since a link answers it as a failed login (`LoginTest`).
  - The matrix found three differences from the engine in process, now fixed:
    - A row a transaction may read was encoded with the table as the session sees it now, so a revoke since its
      snapshot hid it. It is now encoded with the stored table (A-15).
    - A promote's check that the ID is the base's was the client's, which a role with no grant on the base cannot
      make. The server makes it now.
    - `AccessDenied` lost its type.
  - *Known, not closed:* a client describes a table as its session sees it now, not as of a transaction's snapshot.
    So a transaction begun before a revoke can still read a table it has used, but not one it touches first after the
    revoke. To be ruled with W5's privileges.
- **Tests:**
  - `LoginTest` (over TCP) changes roles, passwords and tokens through `security()` and logs in with each. A role sets
    its own password and is refused another's.
  - `KnowledgeEmbeddedTest` covers the owner and a granted role.
  - `ServerClientsTest` covers the start refusals. `InitAdminTest` covers the flag, and `ListenTest` the loopback rule.
- **§1 item 5, "any request before the handshake ends the link"**, holds as part 2 built it: nothing runs before a
  login. A request heard first waits for the login and runs only once it succeeds, and a refused login ends the link
  (G4, since 2026-12-22).

As built in W5 (2026-12-20): privileges, limits, keys and feeds. The audit follows.

- **Privileges honoured (A-13)** where a transaction begins, in `Shard.begin(options, role)`, so the engine in
  process and a session over a link are held to one rule:
  - A trusted transaction, or one at its own snapshot, needs `TRUSTED_CLOCK`. Without it, the refusal is
    `AccessDenied`.
  - `priority` is refused to every role whatever it holds, as not built (slice 6). `Sessions` refuses it to every
    session, the owner's in-VM one too. `$owner` in process is unrestricted (A-12), as `VectorTest` uses it.
  - The blanket refusal of trust in `Sessions` (slice 5, C-12) is gone: a session is its role now.
  - `READ_UNCOMMITTED` may be granted, and has no isolation to use it on yet.
- **Per-role limits (A-18):** `Access.streamInflight()` and `sessionsMax()` are the tightest set on the role or any role
  it is a member of; 0 means none set.
  - A session's micro-commits in flight are bounded by its role's `stream.inflight`, or
    `knowledge.stream.inflight` if no role it is sets one.
  - A login past its role's `sessions.max` is refused, once its proof has passed and naming the limit, since it
    then tells a guesser nothing.
- **Idempotency keys by role (A-17), as §6.8 has it:** the key is widened with its role, so the commit protocol and its
  proof do not change. A role's key is its name, a 0 byte, then the client's bytes. `$owner`'s keys stay as they were,
  so a resend across the upgrade is still known; the owner holds `ADMIN`, and nothing is kept from it.
  - **Not as A-17 says it:** the same bytes from another role are *another key*, decided anew, rather than refused as
    unknown. Neither can learn the other's outcome or block its resends, which is what A-17 is for, and a settle of
    another role's key answers unknown. *Ruled by the author 2026-12-21, as built* (A-17).
- **Feeds (A-16):** a subscription to a table whose row security applies to the role is refused, as `AccessDenied`:
  "row security on feeds is not built". The owner, and a role that owns the table or holds `ADMIN`, bypass it.
- **Tests:**
  - `PrivilegeTest` runs in process, on daemons, and over an in-VM client. It covers trust and priority, the
    tightest limits, keys by role and feeds. What reads the shard (limits, settles) is skipped across a link.
  - `LoginTest` covers `sessions.max` over TCP.
  - `EngineTest`'s trust case now expects a session to hold `TRUSTED_CLOCK`, since over a link it is the owner or
    an admin.

The audit, also in W5 (2026-12-20). W5 is done, as one commit: the two parts share `Shard` and `Sessions`.

- **`$audit` rows (A-14).**
  - Keyed by the record's time and a sequence number, so they sort as time does.
  - Row format 1: role, an optional peer (always absent: G2), the event and its detail.
  - `SecurityEvent` (API) has `at`, `role`, `peer`, `event`, `detail`. The events are `login`, `login refused`,
    `change`, `change refused` and `privilege`. A record's role is the actor's: who logged in or tried to, who made
    the change, who used the privilege.
- **Durability:**
  - **A committed change's record is in the change's own commit,** so the two are durable together. A change that
    changes nothing is not recorded.
  - **Every other record** (a login, a refusal, a privilege's use) is queued in `SecurityAudit` and rides in the
    sequencer's next force, as the ID generator's renewals do. A crash before that force loses it, and nothing else
    of the event was made durable since. `Security.audit` reads the queued records too, so a record is read at once.
- **What is recorded:**
  - Every login, with its mechanism.
  - Every refused login, under the role it claimed, with why as the client was told it (a failed proof stays
    `authentication failed`; `sessions.max` says so).
  - Every change, and every refused change with why.
  - Each session's first use of `TRUSTED_CLOCK` (a trusted begin) and of `AUDIT_READ` (a read of the audit);
    with `knowledge.audit.privileges=all`, every use.
  - A use of `ADMIN` is its change's record.
  - A session in process is an engine made by `ShardEngine.as`; the owner's engine is one session.
- **Pruning:** `SecurityAudit.prune` is a step method, run with the compactor's step, which runs periodically.
  - Each call queues the deletion of up to 1,000 records older than `knowledge.audit.retention` (default `30d`) on
    the physical clock.
  - `Durations` gains the unit `d`.
- **Reading:** `Security.audit(from, to)` needs `AUDIT_READ`, held directly or through a role; the owner holds it.
  - Over the wire it is `ReadAudit` (`BACKWARD`), answered with `Audited` (`FULL`) of `SecurityEventSpec`s, as §6.3
    names it.
  - `Requests.PRIVILEGE` names it `AUDIT_READ`.
  - Goldens are written for the two records.
- **Not done here:**
  - Query `AuditRecord`s do not gain the role yet.
  - A login to an embedded engine with credentials is not recorded.
  - Both are W6's to pick up or the author's to drop.
- **Tests:**
  - `AuditTest` runs in process, on daemons and over the in-VM client. It covers one record per change in order, a
    refused change, a first use recorded once, `AUDIT_READ` alone reading (directly or by membership), and pruning
    and durability across restarts on a manual clock (in process).
  - `LoginTest` checks a login and a refused one, read by the admin over TCP.

As built in W6 (2026-12-21): the suites as a granted role, the leak scan, latency and native. W6 is done.

- **The suites as a granted role (§1 item 2).** `knowledge-server` runs the suites through the in-VM client once
  more, as `suite_user`: a role without `ADMIN` that owns nothing and holds `TRUSTED_CLOCK` (`GrantedEngine`,
  `-Dknowledge.client.as=granted`).
  - The admin makes the schema. Each table a suite creates is then granted whole to the role, its row security turned
    on, and a permissive policy made for each action (`$role.suite_user`, one comparison per row). Every read and
    write a suite makes goes through the role, past the grant and policy checks.
  - 22 suites give the same answers as the admin's run, the history checkers (`AnomalyTest`, `HistoryTest`) among
    them.
  - **Left out:** the suites of roles themselves (`GrantTest`, `PrivilegeTest`, `AuditTest`), which need `ADMIN`. And
    `FeedTest`, since A-16 refuses a feed of a table under a policy. It runs next as the same role with the grants
    alone (`granted-grants`).
  - **Found, for the author: the client's table cache.** A client keeps the definitions it has read until it changes
    the schema itself (slice 5, as built). So a role whose tables an admin alters from another client reads stale
    definitions. Here 5 suite cases failed on it. `ClientEngine.forgetSchema()` is added, which such an
    application calls after each change, and `GrantedEngine` calls it after each of the admin's. A client that
    notices for itself would need the catalog's version on the wire, for example in each `Began`. That is a wire
    change, so it is the author's call: as built, `forgetSchema`; *ruled by the author 2026-12-21: `forgetSchema` for M6,
    and the catalog's version in `Began` to architecture.md §17 Q30 for a later slice.*
- **W3's deferrals, run here:** `under` runs under the permissive policy in `HierarchyTest` above. HNSW's recall under
  a policy at scale is `RowSecurityTest.hnswRecallUnderAPolicyHoldsAtEachSelectivity`. With 2,000 chunks and a policy
  leaving half, a tenth and a hundredth visible, 20 queries each on the index's path return k = 10 visible rows. Recall
  against brute force over the visible rows must be at least 95%; it was 200 of 200 at each selectivity.
- **The leak scan (§1 item 6): `LeakTest`.**
  - A server over loopback TCP, reached through a `Relay` that now records every byte each connection carries each
    way. Captured as well: standard output and error, the JDK's log, the security audit, and every exception's text
    a client is given.
  - Over it go logins by password and by token, right and wrong, by known and unknown roles. Also a revoked token,
    reads and writes, the security reads, a password set and a token made over the wire, and logins with those.
  - Each of 14 secrets is searched for as its bytes, as hex in either case, and as base64 and base64url at each of
    the three alignments. The secrets are passwords, salted passwords, tokens' secrets, and the stored verifiers'
    `StoredKey` and `ServerKey`.
  - 20 streams, 73,760 bytes, 21 audit records and 11 exceptions: none found. A second case checks the scan finds a
    planted secret in every form.
  - The server in the JVM prints nothing, so its log is also checked on the binaries: `Clients` checks every
    workload run for the admin's password, in what the server and the client print. The token run checks for the
    token's secret.
  - **Found, for the author: a verifier crosses when set over the wire.** `Security.setPassword` and `createToken`
    make the verifier at the client and send it (A-23, as built in W4), so `StoredKey` and `ServerKey` cross the
    link. With `StoredKey` and one observed login, an eavesdropper recovers the `ClientKey` and can log in. So
    `LeakTest` holds verifiers made in process to "never appears", and those made over the wire to "the password,
    salted password and secret never appear". On a plain link that matters until G1 encrypts it. The default refuses
    plain TCP off loopback, as §1 item 6 needs. §1 item 6 names the stored verifier without that exception: *ruled
    by the author 2026-12-21: allowed, and item 6 amended with the exception* (architecture.md §17 Q28).
- **Latency (§1 item 8, A-21): `AccessLatencyTest`, measured, and bounded since the ruling.**
  - Setup: two tables of 10,000 rows, granted to a role. One has row security on and a one-comparison policy every
    row passes. Medians over three alternating rounds, on this machine:

    | | in process | through the client, in-VM |
    |---|---|---|
    | a point read | 0.002 ms | 0.048 ms |
    | a point read under the policy | 0.002 ms | 0.049 ms |
    | a scan of 10,000 rows | 3.24 ms | 11.5 ms |
    | a scan under the policy | 3.55 ms | 10.6 ms |

  - A login over loopback TCP, from the client runtime's start to its first transaction, is 62.2 ms at 600,000
    iterations and 3.0 ms at 4,096. The client's PBKDF2 is most of it, as A-21 expected.
  - Against A-21's first guess: a point read is within it (no difference to see). A scan costs about 10% more in
    process under the policy. A login at the default count is over the 50 ms guessed.
  - *Ruled by the author 2026-12-21:* a policy costs at most 1.5 times its absence, by the medians, for a read and a
    scan, in process and through the client (`knowledge.latency.bound` loosens it). The login is printed only. A point read
    is timed 20 at a time, since one in process (about 2 µs) is near the timer's resolution.
- **Native (§1 item 9).** `mvn -Pnative verify` in `knowledge-workload` builds the server binary (26.2 MB) and the client
  binary (26.8 MB) with no reachability config, nothing under `META-INF/native-image`. `ClientWorkloadNativeTest`
  runs the client binary against the server binary over UDS and TCP, logging in by password, as since W4. It now also
  logs in by token: the admin makes a role with no password and a token for it, and the binary, given only
  `KNOWLEDGE_TOKEN`, runs the entity part's first phase as that role. 8 native tests pass, in 4 min 52 s with the
  builds.
- **Not picked up here:** query `AuditRecord`s gaining the role, and a login to an
  embedded engine with credentials being recorded (both from W5). *Ruled by the author 2026-12-21:*
  not M6 work; architecture.md §17 Q32. SASLprep likewise goes to §17 Q31.

As built in W7 (2026-12-21): the docs say what was built. M6 is done.

- **architecture.md** gains *As built in M6* in §1, §4.4 (hops), §5.3 (filtered HNSW and its recall), §12.1 (the
  mechanisms, not an SPI yet), §12.2 (the catalog's objects, `Access`, policies, authentication, privileges, the
  audit and what showed them) and §13 (logins, the security records, the server's refusals, native). §15 marks M6
  built with its latency bound. §17 Q8 and Q27 say what was built; Q28 carries the ruled exception for a verifier set
  over a link; Q30 to Q32 are new (the client's schema cache, SASLprep, the audit's gaps).
- **The roadmap** marks M6 done; slice 6 is next.
- **The proofs:** `lake build` succeeds (8,721 jobs), and `AxiomCheck.lean` finds 2,094 declarations in 15 modules
  using only `Quot.sound`, `Classical.choice` and `propext`, with no `sorry`. Nothing drifted, as §6.8 expected.

---

## 11. Risks

- **Side channels.** A-7's known leaks are real, and others will turn up: timing, error text, `EXPLAIN` showing row
  counts. Any of them can reveal that a hidden row exists. `EXPLAIN` and `AuditRecord` give a role only counts over
  what it can see. What cannot be closed is documented, as Postgres does.
- **Row security under vector search.** A selective policy can starve filtered HNSW. Pre-filtering is the planner's
  answer (§5.3), and the checker measures recall by selectivity, not just on average.
- **The JDK's crypto under native-image.** If W0 finds it needs config, A-10's fallback is crypto of our own, which
  is a decision for the author, not a default.
- **Locking out the admin.** A store whose last `ADMIN` is dropped or loses its password has no way back in over a
  link. Dropping the last `ADMIN` is refused, and an embedded or in-process engine on the same directory can always
  set a password.
- **Cost of `Access` per transaction.** Building it per transaction is too slow if done naively. It is cached by
  catalog version, and the latency test watches it.
- **Plain TCP until G1.** Data crosses in clear on any link that is not loopback or UDS. The default refuses that, and
  turning it on is explicit and logged.

---

## 12. After this slice

**Slice 6** builds priority transactions on `COMMIT_PRIORITY`, and asynchronous embedders that log in as roles with
grants on the tables they embed. Together they close M7 and the MVP. Row security on changefeeds, and TLS once
elektro-Q has it, are §17 questions for after.
