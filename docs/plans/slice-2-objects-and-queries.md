# Slice 2: objects and queries

Status: **done** (2026-11-30): T0 to T10, and §1 holds in full. What was left for later is in §13. Planned 2026-11-29. This is the second slice of [architecture.md](../architecture.md), after
[slice 1](slice-1-single-node-core.md): what is built, the decisions taken for it, the order to build it in, and how
each step is shown to be done.

Slice 1 left a row store driven by table names and `Row`s. This slice puts the engine's real interface on top of it
(architecture.md §3.1): `@Entity` records compiled by an annotation processor, typed references, hierarchies and
extensions, and typed queries that travel as a plan IR and are analysed, planned and executed by the engine. It adds
what the object model needs underneath: foreign keys with delete rules, check constraints, online index builds, and
the `decimal`, array and `json` types. It is architecture.md's M3, still on one node with no network.

It settles §17 Q11 (§4): **the plan IR is the contract**, and a typed Java query API builds it. A Cardinal front end
can compile to the same IR later without changing the engine.

---

## 1. Done when

All of these are green, checked by tests, not by eye:

1. **The bar.** `mvn verify` on `develop` passes, including the architecture guards (§9) with this slice's new rules,
   each shown red on a planted violation.
2. **Native.** `mvn -Pnative verify` builds `knowledge-acceptance` with **empty** reachability config. Its workload
   now declares `@Entity` types, including a hierarchy, an extension and references with each delete rule, and runs
   queries with joins and aggregates, as a native binary, through a kill and a restart.
3. **Referential integrity.** A randomized concurrent suite (§8.3) inserting, re-pointing and deleting referenced
   entities under `SNAPSHOT` never leaves a reference to a missing entity in any snapshot, for `RESTRICT`, `CASCADE`
   and `SET NULL`, and across crashes (§8.2). The guard rule it depends on is proved in Lean first (§8.1a).
4. **Online index builds.** An index (unique and not) built on a populated table while writers run equals, at every
   snapshot at or after it is published, the index rebuilt from the rows at that snapshot. A crash during the build
   resumes it or leaves the table as it was, never with a half-built index in use.
5. **Query results.** A differential query fuzzer (§8.4) runs random queries over random data and schemas, and every
   result equals a naive reference evaluator's at the same snapshot, whatever plan the planner picked.
6. **Schema evolution.** Registering a changed entity type accepts each compatible change of §7.3 and refuses each
   incompatible one with a description of the difference, tested change by change.

---

## 2. Scope

**In:**

- `@Entity` records, compiled by `knowledge-processor` into codecs, catalog definitions and a typed metamodel; a
  generated schema per module, registered explicitly (no discovery).
- `Ref<T>`: typed references, checked by classifier, resolved explicitly or by a fetch plan.
- Embedded value records and enums as components; nullability.
- Types: `decimal`, arrays of scalars, `json` (architecture.md §3).
- Foreign keys: every `Ref` component is one, with `RESTRICT` (default), `CASCADE` or `SET NULL` on delete
  (architecture.md §4.2).
- Check constraints over one entity's own fields.
- Hierarchies (architecture.md §3.3): parent declarations, ancestor-path storage keys, subtree scans, the per-type ID
  index, cascading subtree deletes, re-parenting.
- Extensions (architecture.md §3.2): declared extensions of a base type, promotion and demotion, stored as extension
  tables keyed by the base entity.
- Online index builds, and adding a check constraint to a populated table.
- Schema registration with compatibility checking.
- The plan IR, its versioned binary codec, the typed query API, the analyser, the planner and the executor: filters,
  projections, access-path choice, fetch plans, joins along references and general equi-joins, sort, limit, grouping
  and aggregates; `EXPLAIN` and audit records (architecture.md §11.5).

**Out, and where it goes:**

| Not in slice 2 | Where |
|---|---|
| Storage groups (several hot components laid out together, architecture.md §3.2) | A later slice. They are a layout under the same queries; this slice stores every extension as its own table. |
| Systems (daemons over entity column batches, §3.2), the columnar memory layout (§17 Q12, Q13) | After slice R, when there are daemons to run them. |
| Graph declarations, adjacency indexes beyond a reference's reverse index, traversals, edge entities | The graph slice (M4). The reverse index this slice builds for every reference is its in-edge index. |
| Vector sets | The vector slice (M5). |
| A Cardinal front end; the engine re-proving queries with Cardinal's notary | A later slice, compiling to this slice's IR (§4). |
| SQL, JDBC, Postgres wire (§17 Q4) | Later, if at all. |
| `SERIALIZABLE` | Later. This slice's range guards are the first part of its validation. |
| Cost-based join reordering, statistics, spilling sorts and aggregates to disk | Later. Joins run in the order written (§7.9); sorts and aggregates are bounded in memory. |
| Indexes over `json` paths or array elements | Later. Arrays may be whole-value index keys; `json` is never a key. |
| Cross-entity checks (constraints over more than one row) | Later. |
| Removing a dropped table's data; the other leftovers of slice 1 §13 | Unchanged, except that the crash suite now crashes DDL (§8.2). |
| Persisting audit records | The server slice. This slice returns them to the caller and to an `AuditSink`. |

---

## 3. Rules that hold for the whole slice

Slice 1's rules hold unchanged (its §3): libraries own no threads, no reflection or runtime discovery, the outside is
behind interfaces, every file format is versioned and checksummed. In addition:

- **The processor is the only place types are inspected.** It reads `javax.lang.model` at compile time and emits
  plain Java. Nothing at runtime looks at a record's components; generated code reads and writes them directly.
- **Queries are data.** The IR holds no lambdas, no `Class` objects and no references to user code. Everything a
  query says can be encoded, stored, shown and re-checked by the engine.
- **The engine re-analyses every query.** It trusts nothing the client built: names, types and references are
  checked against the catalog at the query's snapshot, as the server will have to when queries arrive over a wire.
- **A protocol change is proved before it is built.** Range guards and the online index build both change what the
  sequencer accepts or what a read may see; both are modelled in `proofs/` first (§8.1a).

---

## 4. Decisions taken for this slice

These settle architecture.md's open questions where the slice needs an answer. Q11 is decided; the rest are
provisional defaults, cheap to revisit, and architecture.md §17 records them.

| Question | Decision for slice 2 |
|---|---|
| The query language (arch. Q11) | **Decided: the plan IR is the contract.** Queries are IR values (§7.8), built in this slice by a typed Java API over the generated metamodel. The IR is designed so a Cardinal front end can compile to it later: its predicates are the fragment refinement types express (comparisons, boolean connectives, arithmetic, null tests), and it is plain data with a binary codec, so a client's Cardinal IR and the engine's plan IR can be mapped both ways. The protocol DSL (§16.1) is a separate question and stays open. |
| An entity's own ID | **A component of type `Ref<Self>` marked `@Id`**, required on every entity. `t.newRef(Person_.TYPE)` allocates the ID before the entity is written, so a transaction can create entities that refer to each other. |
| Nullability | **Components are `NOT NULL` unless annotated `@Nullable`.** Primitive components can never be null. `Optional` is not a component type. |
| Embedded records and enums | **A component whose type is a record and not an entity is embedded**, flattened into columns named `<component>_<field>` (nested records recursively). The processor refuses a name collision. **An enum is stored as `text`**, its constant's name, so reordering constants changes nothing stored. |
| Reverse indexes for references | **Every `Ref` component gets a non-unique B-tree index**, created with its table. Delete rules need it to find referrers; the graph slice reuses it as the in-edge index. |
| Foreign keys under `SNAPSHOT` | **Writing a reference guards the referenced row; deleting a referenced entity guards its reverse-index range** (§7.4). Slice 1's key guards become key and range guards, checked by the sequencer like write conflicts. |
| A hierarchy's parent | **A `Ref` component marked `@Parent`.** Its delete rule defaults to `RESTRICT` like any reference; `CASCADE` deletes the subtree. Changing it is not a `put`; `t.reparent(ref, newParent)` moves the subtree in one transaction. |
| Finding a hierarchical entity by ID (arch. Q19) | **An ID index per hierarchical type**, ID to storage key, maintained in the writing transaction. |
| Extensions | **An extension is a record implementing `Extension<B>`**, so promoting a `B` to an undeclared extension does not compile. Each extension is its own table, keyed by the base entity's storage key; demotion deletes the row, and deleting the base deletes its extensions. Storage groups are later. |
| Schema compatibility | **Compatible: a new type, a new `@Nullable` component, a new index, a new extension, a new check.** Everything else (a removed, retyped or renamed component, a nullability change, a changed parent) is refused with the difference. Components are matched by name. |
| Online index build | **Write-only, backfill, then public** (§7.7): the index is maintained by every commit after it is added, filled for the rows as of that commit, then published. A unique build that finds a duplicate fails and the index is dropped. |
| `decimal` ordering | **By numeric value**: `1.0` and `1.00` are equal and have the same key; a row keeps the scale it was written with. An optional `@Decimal(precision, scale)` bounds a component. |
| Join order and memory | **Joins run in the order the query writes them**; the planner picks each join's algorithm and each access path. Sorts and aggregates hold at most `query.maxRows` (default 1,000,000) rows in memory and fail the query past it (`QueryTooLarge`). |
| Audit records | **Returned on request and passed to an optional `AuditSink`** set in the engine's config. Not stored. |

---

## 5. Modules

New modules, and what changes in slice 1's:

| Module | Contents | Depends on |
|---|---|---|
| `knowledge-api` | Adds: `@Entity`, `@Id`, `@Parent`, `@Nullable`, `@OnDelete`, `@Check`, `@Index`, `@Decimal`; `Ref<T>`, `Extension<B>`, `Json`; the `EntityType<T>` interface the processor implements; the typed `Txn` methods (§6); the query IR (`dev.vexelray.knowledge.api.query`) and the typed query builder | JDK only |
| `knowledge-processor` *(new)* | The annotation processor: per entity, a codec, a `TableDef`, a metamodel class (`Person_`); per module, a `Schema` listing its types | `-api`, `-expr` (compile time only) |
| `knowledge-expr` *(new)* | Typing and evaluation of the IR's scalar expressions; the IR's binary and text forms | `-api`, `-encoding` (varints, the row codec for literals) |
| `knowledge-encoding` | Adds key and row encodings for `decimal`, arrays and `json` | `-api` |
| `knowledge-txn` | Adds range guards, reference and delete-rule maintenance, check constraints, hierarchy keys and the ID index, extension tables, online index builds, schema registration | `-index`, `-expr` |
| `knowledge-query` *(new)* | The analyser, the logical and physical planners, `EXPLAIN` | `-txn` |
| `knowledge-exec` *(new)* | The executor's operators, fetch-plan resolution, audit records | `-query` |
| `knowledge-shard` | `ShardEngine` gains the typed API and `query` | `-exec` |

The IR is in `knowledge-api` so that generated code, and later the client and a Cardinal front end, need nothing
else. `knowledge-expr` is separate so the write path (checks) and the query path evaluate expressions the same way.

---

## 6. The API (indicative)

```java
@Entity record Team(@Id Ref<Team> id, String name) {}

@Entity
@Index(name = "person_email", on = "email", unique = true)
@Check(name = "adult", expr = "(>= age 18)")                  // the IR's text form, see §7.5 and §7.8
record Person(@Id Ref<Person> id, String name, @Nullable String email, int age,
              @OnDelete(SET_NULL) @Nullable Ref<Team> team) {}

@Entity record Customer(@Id Ref<Customer> id, String name) {}
@Entity record Order(@Id Ref<Order> id, @Parent @OnDelete(CASCADE) Ref<Customer> customer,
                     @Decimal(precision = 12, scale = 2) BigDecimal total, List<String> tags) {}

record Flagged(String reason, Instant at) implements Extension<Order> {}

Engine engine = ShardEngine.open(ShardConfig.at(dir), driver);
engine.register(ShopSchema.INSTANCE);                          // generated; compatibility-checked (§7.3)

try (Txn t = engine.begin(TxnOptions.snapshot())) {
    Ref<Team> core = t.newRef(Team_.TYPE);
    Ref<Person> ada = t.newRef(Person_.TYPE);                  // ID known before commit
    t.put(new Team(core, "core"));
    t.put(new Person(ada, "Ada", "ada@example.org", 36, core));
    t.promote(orderRef, new Flagged("chargeback", now));       // only an Extension<Order> compiles
    t.commit(CommitOptions.sync());
}

try (Txn t = engine.begin(TxnOptions.snapshot())) {
    Result<Person> r = t.query(Query.from(Person_.TYPE)
            .where(Person_.age.ge(30).and(Person_.team.isNotNull()))
            .orderBy(Person_.name.asc())
            .limit(50)
            .fetch(Person_.team));                             // loads each team with the people
    for (Person p : r) { Team team = r.resolve(p.team()); }    // no query behind the caller's back

    Result<Tuple2<Ref<Team>, Long>> perTeam = t.query(Query.from(Person_.TYPE)
            .groupBy(Person_.team)
            .select(Person_.team, Agg.count()));

    Result<Tuple2<Order, Flagged>> flagged = t.query(Query.from(Order_.TYPE)
            .with(Flagged_.TYPE)                               // has the extension
            .under(customerRef));                              // a subtree: one range scan

    Plan plan = t.explain(someQuery);                          // the physical plan, as data
}
```

- The untyped API of slice 1 (`insert(String, Row)` and so on) stays, for system code and tests.
- `Outcome.ConstraintViolated` now also names reference, check and delete-rule violations.
- `Result` is read at the transaction's snapshot and records its reads like any other read (slice 1 §7.5).

---

## 7. Design, by component

### 7.1 Types (`knowledge-encoding`, `knowledge-api`)

- **`decimal`** (`BigDecimal`): key encoding by sign, then a base-100 exponent, then base-100 digit pairs, negatives
  inverted, as FoundationDB and CockroachDB do; trailing zeros are stripped first, so equal values have equal keys.
  The row stores the unscaled value and the scale. `@Decimal(precision, scale)` is checked at write time.
- **Arrays** (`List<T>` of a scalar `T`, not nested): the row stores a count, a null bitmap and the elements. The
  key is the elements' keys each preceded by a marker byte and the whole ended by a terminator, so arrays order
  lexicographically and keep the prefix property. An empty array is not null.
- **`json`** (`Json`, an immutable sealed tree in `-api`): stored in a versioned binary form (type tags, varint
  lengths, object keys sorted). Equality only; never a key, so never indexed or sorted on.
- Type tags: `decimal` 10 and `json` 11, from slice 1's reserved range.

As built in T1:

- **Array types are one `ColumnType` per element type** (`INT4_ARRAY` and so on, for every scalar but `json`), coded
  128 + the element's code, so the catalog still stores a type in one byte and `ColumnType` stays an enum. Code 12,
  reserved for arrays in slice 1, is unused. Elements may be `null`; the Java value is a `List`, copied into and out
  of a `Row`.
- **Limits:** a `decimal` holds at most 1,000 significant digits (`MAX_DECIMAL_DIGITS`), an array at most 2^20
  elements, a `json` value nests at most 256 deep. Any scale is allowed.
- **`Json`** is a sealed tree in canonical form: object keys in code point order and never repeated, numbers as
  exact `BigDecimal`s with trailing zeros stripped, so equal JSON is `equals`. It parses and prints RFC 8259 text.
  `ColumnType.isOrdered()` is false only for `json`, and a table refuses an index over it.

### 7.2 The processor (`knowledge-processor`)

For each `@Entity` record, and each record implementing `Extension<B>`, it emits:

- **`<Type>Entity`**, implementing `EntityType<T>`: the `TableDef` (columns, indexes, checks, parent, delete rules),
  `toRow` and `fromRow` as straight-line code, and the `@Id` accessor.
- **`<Type>_`**, the metamodel: a typed field per column (`Column<Person, Integer> age`), per reference
  (`RefColumn<Person, Team> team`) and per embedded path, and `TYPE`. The query builder takes only these, so a query
  naming a column that does not exist does not compile.
- **One `Schema` per package** that has entities, listing its types, which the application registers. Registration
  is explicit: the engine never looks for schemas.

It refuses at compile time: an entity with no `@Id Ref<Self>` or more than one; a component of an unsupported type;
an `@Id` or `@Parent` that is `@Nullable`; a `Ref` to a type that is not an entity; a flattened name collision; an
extension of a non-entity; a check that does not parse or type (§7.5); a cycle of `@Parent` types.

The emitter is plain string building, as `intrabuf-processor` and `vexelray-runtime-processor` do; no code
generation library.

As built in T3:

- **One generated class per entity, `<Type>_`**, holding the metamodel fields and `TYPE`, whose private nested class
  implements `EntityType<T>`; there is no separate `<Type>Entity`. A nested record `Outer.Person` gets `Outer_Person_`.
  `EntityType` also gives `javaType()`, which `Txn.put(entity)` finds the type by (`getClass()`, not reflection).
- **`RefColumn<E, T>` names its target by table**, not by the target's `EntityType`, so two metamodels referring to
  each other never wait on each other's class initialisation. `Column<E, V>` and `RefColumn` carry no query methods
  yet; T8 adds them.
- **Names:** the table is `@Entity(table)` or the record's simple name in snake case (`OrderLine` is `order_line`);
  columns are component names, embedded ones `<component>_<field>`. The schema is named after the package's last
  segment, written in the round that found the package's entities.
- **The processor depends on `knowledge-expr`** (not on `-api` alone, as §5 had it), to parse and type `@Check` at
  compile time. Generated code references only `knowledge-api` and the JDK; its helpers are in
  `dev.vexelray.knowledge.api.entity.Codecs`. The annotations are in that package too, so `@Id` does not clash with
  the `Id` value type.
- **Refused besides §7.2's list:** a generic or private entity, one with no column besides its `@Id`, `@Nullable` on a
  primitive, `SET_NULL` on a reference that is not `@Nullable`, `@OnDelete` off a `Ref`, `@Decimal` off a
  `BigDecimal`, an index over a missing or `json` column, a `List` of `Json`, an entity as a component (use `Ref`),
  and **a `@Nullable` embedded record**, for now: its null and a record of nulls would store alike.
- **`@Decimal` is checked in the generated `toRow`**, so only typed writes enforce it; the bound is not in the
  catalog. A value is never rounded.
- `@Parent` and `Extension<B>` are T5's and T6's.

### 7.3 Registration and schema evolution (`knowledge-txn`)

`engine.register(schema)` is one DDL transaction. For each type it compares the generated `TableDef` with the
`$table` row at the transaction's snapshot:

- **New type:** create the table, its reverse and ID indexes, its declared indexes.
- **Compatible change** (§4): add the nullable columns (free, slice 1 §7.1), start the online builds of new indexes
  and checks (§7.7), record new extensions.
- **Anything else:** refused, naming each difference (`Person.age: int4 → int8`). Nothing is applied.

A table's classifier is its catalog id, assigned on creation; generated code never knows it. The registered schema
keeps the map from `EntityType` to classifier, which is what checks a `Ref<T>`'s classifier on every write and read.

As built in T3:

- **New indexes and checks on an existing table are built online** (§7.7, since T7; in T3 they were built inside the
  registering commit under a range guard over the whole table). `register` waits for the builds. A unique index or a
  check the stored rows break is dropped again, the outcome is `ConstraintViolated`, and the types are not
  registered; the registration's other changes stay.
- **Stored column order is kept**: a new column goes at the end of the `$table` row whatever its place in the record,
  and the shard maps between the generated order and the stored one by name.
- **Refused:** a removed, retyped or renamed component, a nullability change, a new `NOT NULL` component, a removed or
  changed index or check, a changed reference (target or rule), a column becoming a reference, two types of one
  table. A new nullable reference column is compatible: its rows are all null, so its reverse index starts empty.
- Registration is held by the engine in memory, by record class and by table, until it closes; the catalog is what
  persists. A type whose columns no longer match its table (an older version after a newer one registered) is
  refused at `put` and `get`.
- `Ddl.createTable` takes references and checks too (`TableDef.Builder.references`, `.check`), validated the same
  way; `Ddl.dropTable` refuses a table another table refers to.

### 7.4 References (`knowledge-txn`)

- A `Ref<T>` is stored as an `id` column. Writing one checks its classifier against `T`'s.
- Every reference column has a **reverse index** (§4), entries `(referenced ID, referrer ID)`.
- **Insert or re-point:** the referenced entity must exist at the transaction's snapshot (with its own writes),
  else `ConstraintViolated`. Its row key becomes a **key guard**: if anything writes it after the snapshot, the
  commit conflicts. A concurrent delete is a write, so it cannot slip under the new reference.
- **Delete** of an entity with incoming references, per reference column that targets its type:
  - `RESTRICT`: the reverse-index range for its ID must be empty at the snapshot; that range becomes a **range
    guard**, so a reference committed into it after the snapshot makes the delete conflict.
  - `CASCADE`: each referrer found is deleted in the same transaction, recursively, and the range is guarded.
  - `SET NULL`: each referrer is rewritten with the reference null, and the range is guarded.
- Guards are validated by the sequencer at the same step as write conflicts (slice 1 §7.5 step 3): against versions
  committed after the snapshot, in flight, and accepted earlier in the batch. A range guard checks the index's
  version keys in the range. The Lean model gains guards first (§8.1a).

### 7.5 Check constraints (`knowledge-txn`, `knowledge-expr`)

A check is a boolean IR expression over one entity's own columns, stored in its `$table` row (format 3) as IR bytes.
It is evaluated at write time on the new row, like `NOT NULL`; `NULL` passes, as in SQL. Its source in `@Check` is
the IR's text form (§7.8), parsed and typed by the processor so a bad check fails the build, and again by the engine
when it registers the type.

As built in T4 (§7.4 and §7.5):

- **References and checks are checked at commit, against the transaction's final writes**, not at each write, so
  entities may be written in any order (a person before its team) and a row broken only on the way passes. A
  reference's classifier is checked at write time. Each written reference adds a key guard on its target; each
  deleted row adds a range guard over the reverse-index range of every reference to its table, whatever the rule.
  `CASCADE` and `SET_NULL` are applied when the delete is written, through the reverse index in the transaction's
  view; `RESTRICT` is the commit-time check that no referrer is left. A violation is `ConstraintViolated`, naming it.
- **A reverse index is an ordinary B-tree index** named `<table>__<column>`, derived by `TableDef` from each
  `RefDef` (`allIndexes()` lists the declared indexes, then the reverse ones). Its entries are maintained with the
  row like any index's.
- **Guards are `ReadItem`s** in `CommitRequest.guards`, as in the model: a key guard is a `KeyRead`, a range guard a
  `RangeRead`. A range guard conflicts with any version in the range after the snapshot, tombstones included
  (`VersionStore.newestTimestampIn`), in flight or accepted earlier in the batch.
- **`$table` format 3** adds references and checks (as IR bytes, `IrCodec`); format 2 rows still read.
- **The check's text is canonical once stored**: the catalog gives back `IrText.print` of its IR, and registration
  compares checks in that form.

### 7.6 Hierarchies and extensions (`knowledge-txn`)

- **Storage key:** for a type with a `@Parent`, the parent's storage key followed by its own ID; otherwise its ID
  (slice 1 §7.1 fixed the encoding for this). The parent must exist, as for any reference; the key guard on it is
  the same.
- **ID index:** one per hierarchical type, ID → storage key, unique, maintained with the row. `get(ref)` on a
  hierarchical type reads it first.
- **Subtree scan:** `under(ref)` is one range over each descendant type's table whose key begins with `ref`'s key.
  Each descendant type is its own table, so a subtree of several types is a merge of a few ranges in key order.
- **Cascade** writes one tombstone per descendant row (range tombstones are later). `RESTRICT` on a parent with
  children fails, guarded by the child range as a range guard.
- **`reparent`** reads the subtree at the snapshot, deletes it and writes it again under the new parent's key in the
  same transaction; IDs do not change, the ID index moves, references into the subtree are untouched.
- **Extensions:** the extension's table holds one row per promoted base entity, keyed by the base's storage key, so
  it sits beside its base in the same shard. `promote` inserts (or replaces) it, `demote` deletes it, deleting the
  base deletes all its extension rows. Extensions may have indexes and checks; they hold no references to their base
  (the key is the link) and may not be parents.

As built in T5 and T6:

- **A parent is an ordinary reference** that `TableDef.parent` names: `NOT NULL`, its delete rule its own (`RESTRICT`
  unless `@OnDelete`). Children are found, cascaded and restricted through its reverse index, by ID, exactly as for
  any reference, so cascade and `RESTRICT` needed nothing new; the range guard of §7.4 is the child-range guard.
- **The ID index is its own object** (ID → storage key), one per hierarchical table, numbered after the table's
  indexes; `$table` format 4 records it with the parent and the extension's base. Every read of a hierarchical row by
  ID goes through it, in the transaction's view; entries in secondary and reverse indexes stay keyed by ID.
- **A child's key needs its parent's**, so writing a child whose parent is itself hierarchical needs that parent in
  the transaction's view first; a root parent's key is its ID, so its child may come first. Existence is checked at
  commit as for any reference. A `put` that changes the parent is refused; `reparent` moves the subtree, its
  extensions and its ID-index entries, children found through the reverse index.
- **`@Parent` types may not cycle, a type may not be its own parent,** and so a tree of one type (folders in folders)
  is not a hierarchy here: it is a self-reference. A subtree is therefore spread over tables of distinct types.
- **`under` is on `Txn` for now** (`under(ref, type)` and the untyped `scanUnder`), one table at a time; merging a
  subtree of several types in key order is the query executor's (T8, T9), as are `with` and `without`. T6 gives
  `promote`, `extension(ref, type)` and `demote`.
- **An extension type is a record implementing `Extension<B>`**, with no annotation; the processor finds it among all
  types and generates `<Record>_` holding an `ExtensionType<X, B>`, listed in the schema's `extensions()`. Its table
  is its simple name in snake case. Its rows are identified by their base's ID, in indexes as elsewhere.
- **An extension row checks its base like a reference**: the base must exist at commit, and its key is guarded.
  Deleting a base writes a tombstone for each extension table whether or not the row exists, so a concurrent
  `promote` conflicts rather than leaving an orphan.
- `Column` and `RefColumn` name their table rather than holding the type, so extension metamodels have them too.

### 7.7 Online index and check builds (`knowledge-txn`)

Adding an index to a populated table, through registration or DDL:

1. **Write-only.** A DDL commit at timestamp B adds the index to the `$table` row as `building`. Every commit after B
   maintains it. A writer whose snapshot is before B conflicts on the `$table` guard (slice 1 §7.4) and retries with
   the new definition.
2. **Backfill.** A step-driven `IndexBuilder` (owning no thread, like the flusher) scans the table at snapshot B in
   key order and writes each row's entries **stamped B**, in batches through the sequencer as backfill records,
   recording its progress in a `$build` row in the same force. After a crash it resumes from that row.
3. **Validate.** For a unique index, a scan of the finished index finds any duplicate; if there is one, the build
   fails, the index is dropped, and the failure is the registration's outcome.
4. **Public.** A DDL commit at P marks it `public`. The planner uses an index only at snapshots at or after P.

The backfill writes below the applied watermark, which no other write does. It is safe only because no read at a
snapshot below P reads the index, and because the entries for row versions after B are written by their own commits:
this is the invariant §8.1a proves before it is built. GC keeps the table's versions at B while a build runs (the
build is a snapshot holder for the horizon, slice 1 §7.3).

Adding a check to a populated table is the same without the backfill: enforced from B, then the rows at B are
checked; any failure fails the change.

As built in T7:

- **"Building" is per table in the catalog** (`$table` format 5 lists the indexes and checks being built). A building
  index is maintained and, if unique, enforced by every commit; a building check is enforced; `scanIndex` refuses a
  building index, so nothing reads it below its publication. New tables' indexes are public at once.
- **B is the builder's own snapshot**, taken when it first sees the build in the catalog, not the change's commit
  timestamp: any B at or after that change works, since every later commit maintains the index. So a build whose
  first batch was never written simply starts again after a crash with a new B, and the change needs no timestamp
  recorded. The builder holds B against GC, and again after a restart from its `$build` row.
- **Backfill batches go through the sequencer** (`Sequencer.backfill`): the entries stamped B, then the `$build`
  progress row at a fresh tick, appended in the same force. A crash can keep the entries and lose the row, never the
  reverse; the batch is then written again, as the same versions, which the store's merge already de-duplicates.
- **Validation** of a unique index scans the whole index once the last batch is applied. A commit judged before that
  batch was applied is applied with it, so the scan sees it; one judged after checked itself against the complete
  index. A failed build is dropped by the same kind of schema change that publishes a good one, which also deletes
  the `$build` row. Its entries stay under the dropped index's object id (as a dropped table's do; slice 1 §13).
- **`Ddl.addIndex` and `Ddl.addCheck`** add them by hand, built the same way. They and `register` wait for the builds,
  up to the shard's wait limit; a longer build carries on, and the caller gets an `EngineException`.
- **The builder is one more `Step`** (`IndexBuilder`, owning no thread), advancing one build by one batch or phase per
  step and never blocking: it waits for the watermark and its batches by returning "nothing to do".
- Tested (`BuildTest`): builds over several batches; a unique build the rows break, dropped; checks; a building index
  never read; writers updating, deleting and inserting throughout a build, with the index exact at snapshots after
  it; a duplicate inserted during a unique build failing the build or the insert; and crashes at random points of a
  build, after which it resumes and ends exact, or the change was lost and the table is as it was. The crash suite
  with DDL (§8.2) is still T10's.

### 7.8 The plan IR (`knowledge-api`, `knowledge-expr`)

- **Scalar expressions:** column references (by table and column, resolved by the analyser), literals of every column
  type, comparisons, `and`/`or`/`not`, `isNull`, arithmetic on numerics, `like` prefix on text, `in` lists, and
  `json` path access returning a scalar or null.
- **Relational nodes:** `Scan(type)`, `Under(ref)`, `With(extension)`/`Without(extension)`, `Filter`, `Project`,
  `Join(kind, left, right, on)` (inner and left; `on` an equality of columns), `Follow(reference)` (a join along a
  `Ref`), `GroupBy(keys, aggregates)` (`count`, `sum`, `min`, `max`, `avg`), `Sort`, `Limit`, `Fetch(reference
  paths)`.
- **Two forms:** a binary codec (versioned, used for stored checks and later the wire) and a text form for checks,
  `EXPLAIN` and tests. Both round-trip exactly.
- The typed builder in `-api` produces these nodes and nothing else; there is no way to put code into a query.

As built in T2 (`dev.vexelray.knowledge.api.query`, `knowledge-expr`):

- **The text form is S-expressions**, `(and (>= p.age 18) (starts-with p.name "A"))`: one unambiguous grammar for
  checks, `EXPLAIN` and tests, rather than an infix language with precedence. `IrText` documents it; bare integers
  are `int4` (`int8` if they do not fit), bare numbers with a point or exponent are `decimal`, every other type is a
  typed literal such as `(int8 5)`.
- **Evaluation is compiled:** `Compiler.compile(expr, scope)` types an expression once and returns its evaluator,
  so rows pay no type checks. Comparison is the column type's value order (`ValueOrder`, tested against the key
  encoding), so a filter and an index scan agree; `json` compares only by equality.
- **Arithmetic** promotes `int4` → `int8` → `decimal`, and an integer with `float8` to `float8`; `decimal` with
  `float8` needs a `cast`. Integer overflow and division by zero, `float8` included, are errors. Decimal division
  rounds to 34 digits, half to even; everything else is exact. Casts to integers and `decimal` are exact or an error;
  to `float8` they round.
- **The binary form's tags and enum codes are explicit and permanent** (never ordinals); a literal is stored as a
  one-column row. Decoding refuses anything the constructors refuse, and trees deeper than 1,000.

### 7.9 Analyse, plan, execute (`knowledge-query`, `knowledge-exec`)

- **Analyse:** resolve every name against the catalog at the snapshot, type every expression, check classifiers and
  extension bases, refuse what does not type. The output is a typed logical plan.
- **Plan:** push filters down to scans; for each scan pick an access path among the table scan, the ID or storage-key
  range (`under`, ID equality), and each public index whose `cost()` is lowest for the pushed predicate (index
  prefix, range or equality). Joins keep the written order. A `Follow` is an index-free lookup by ID per row (an ID
  is the key, or an ID-index probe for hierarchies); a `With` is a merge on the shared key; other equi-joins are hash
  joins with the smaller estimated side built. `Sort` plus `Limit` becomes a top-k.
- **Execute:** pull-based operators on the caller's thread over the transaction's read path, so every row read is in
  the read set and respects the snapshot. `Fetch` collects the referenced IDs and loads them in one pass after the
  main result.
- **`EXPLAIN`** returns the physical plan as data, with each choice's estimated cost. **Audit records**
  (architecture.md §11.5): the plan as run, indexes used, snapshot, watermark waits, rows per operator and timings.

As built in T8 (single-type queries):

- **One pass analyses and plans** (`knowledge-query`'s `Planner`): names resolved against the catalog at the
  statement's snapshot, expressions typed with `knowledge-expr`, a physical plan out (`Physical`). Single-type nodes
  only: `Scan`, `Under`, `Filter`, `Project`, `Sort`, `Limit`, `Fetch`; joins, `Follow`, `With`, `Without` and
  grouping are refused until T9. A scan of an extension table is refused (its base is queried `with` it, T9).
- **The entity ID is the column `id`** of an entity source, unless the table has a column of that name.
- **Access paths:** a filter directly over a scan is pushed into it; the candidates are an ID lookup (`id =
  constant`), each public index whose leading columns the conjuncts pin by equality and then bound by one range or a
  text prefix (`KeyRange.range`, new, with inclusive, exclusive or open bounds), and the table scan; `under` has its
  subtree range only. Costs are each index's `cost()`, 1,000 for a table scan, 1 for an ID. A constant used for a
  path must be of exactly the column's type and not null; otherwise the conjunct is only filtered. **The pushed
  predicate is applied whole to every path's rows**, so a path need only cover them: every path gives the same rows.
  Disjunctions use no index yet.
- **Execution** (`knowledge-exec`'s `Executor`) is pull-based iterators over one statement's reads of the transaction
  (`QueryReads`, new in `knowledge-txn`: every read at one snapshot, in the read set, own writes applied, even under
  `READ_COMMITTED`). A sort keeps arrival order among equal keys; under a limit it is a top-k holding k rows; either
  fails with `QueryTooLarge` past 1,000,000 rows held. A fetch loads what its paths reach from the final rows, a level
  at a time, each entity once; a fetch under a projection is refused, as it could not be resolved.
- **The API:** `Txn.query(Rel)` gives a `QueryResult` (columns, rows, entity IDs, fetched rows), `Txn.query(Query)` a
  typed `Result<T>` whose `resolve(ref)` reads nothing, `Txn.explain(Rel)` a `Plan` with costs. `Query.from(type)`
  builds IR from the metamodels, whose `Column` and `RefColumn` now have `eq`, `lt`, `in`, `isNull`, `asc` and the
  rest. `ShardEngine.begin` returns a transaction that can run queries (a wrapper over the shard's), and
  `begin(options, chooser)` forces access paths, for the fuzzer.
- Tested: golden `EXPLAIN` for each path and the analyser's refusals (`PlannerTest`); typed queries with fetch paths,
  `under`, enums and own writes (`QueryTest`); and §8.4's fuzzer on single-type queries (`QueryFuzzTest`), 2,000
  random queries over a root and a hierarchical table, each run with every candidate path forced and compared with a
  naive evaluator, which catches a planted off-by-one in a range bound at once. Audit records are T9's.

As built in T9 (joins, aggregates, audit):

- **Joins** are hash joins on the equalities in `on` between an expression of each side; the rest of `on` is a
  residual applied to each pair, and a join with no such equality is refused (no nested loops). The inner join builds
  the side estimated smaller, by its access paths' costs (no statistics); a left join builds the right. Keys compare
  as `=` does: each pair is converted to the type it compares as (`int4` with `int8` as `int8`, with `decimal` as
  `decimal`, with `float8` as `float8`) and hashed by its key encoding, under which equal values have equal bytes; a
  null key matches nothing. A source a left join or follow found nothing for is bound to null.
- **`Follow`** looks each reference up by ID (the read path does the ID-index probe for a hierarchy). **`With` and
  `Without` look the extension's row up by the base's key** per row, rather than merging two ranges as §7.9 had it:
  the same reads, simpler, and in the order of the input. `Query.with(ext)` and `without(ext)` give the typed form,
  and the extension's metamodel columns can then be filtered and sorted on.
- **Filters push down through joins:** a conjunct naming only the left side's sources goes into the left side, and
  for an inner join one naming only the right side's into the right; the rest stay above.
- **Grouping** hashes the keys the same way, nulls together. A count is `int8`; a sum of integers `int8`
  (overflow is an error), of `decimal` or `float8` its own type; min and max their argument's ordered type; an average
  of integers or `decimal` a `decimal` rounded to 34 digits, of `float8` a `float8`. Nulls are skipped; over no
  values a count is 0 and the rest null; with no keys there is one row even over no input. **Equal decimals of
  different scales (1.5, 1.50) share a group and tie for min and max, and which one is kept depends on the order
  rows arrive in.**
- **A query over several sources** returns each source's ID (for an entity) and columns as `<source>.<column>`.
- **Audit records** (`AuditRecord`): the query's IR text, the snapshot, the plan, the indexes read, each operator's
  rows and time (its inputs' included), the rows returned and the total time. Every `QueryResult` and `Result`
  carries one, and `ShardSettings.with(AuditSink)` sends each to a sink. Watermark waits are not recorded yet.
- **Not built:** the typed grouping and tuple results of §6 (`groupBy(...).select(..., Agg.count())` giving
  `Tuple2`s); grouping and joins are queried as IR through `Txn.query(Rel)` for now.
- Tested: golden plans for each new node and eleven more refusals (`PlannerTest`); typed `with`/`without` and the
  audit sink (`QueryTest`); and §8.4's fuzzer on everything (`QueryFuzzTest`): joins inner and left on IDs and on
  numbers of different types with residuals, follows both ways, `with`/`without`, and groupings with every aggregate,
  checked against nested loops and a linear-search grouping. It catches a planted bug in join-key promotion at once.

---

## 8. Tests

### 8.1 Deterministic unit tests

- Encodings: `decimal`, arrays and `json` round trips; key order equals value order for `decimal` (with scales and
  signs) and arrays, and the prefix property holds for both.
- The processor, through `javax.tools` compile tests: each refusal in §7.2 is a compile error with a clear message;
  generated codecs round-trip every component type, including embedded records, enums and nulls.
- Registration: each compatible and incompatible change of §4, one test each.
- References: each delete rule; re-pointing; a `Ref` of the wrong classifier; a reference to an entity created in
  the same transaction.
- Guards: a delete racing an insert of a reference, each order and each rule, in one batch and across batches.
- Hierarchies: subtree scans over several descendant types; cascade; `reparent` keeps IDs and references; lookup by ID.
- Extensions: promote, replace, demote, base delete; `with` and `without`.
- The IR: binary and text round trips for every node; the analyser's refusals; the planner's choices on fixed
  catalogs (golden `EXPLAIN` output).

### 8.1a Against the Lean model

Before the code: [`proofs/`](../../proofs/README.md) gains

- **Guards** in `Model.lean`: a commit carries key and range guards, refused if a guarded key or range has a version
  above its snapshot. Proved: with the reference rules of §7.4, no committed state at any timestamp has a reference to
  a missing entity (`no_dangling_ref`), under each delete rule.
- **The backfill:** a build that writes at B below the watermark changes no read served at a snapshot below P, and
  from P on the index equals the index of the rows (`backfill_exact`).

`DifferentialTest` extends its histories with guards and runs them through both, as in slice 1 §8.1a.

As built in T0:

- `Commit` and `Entry` carry `guards`, and `conflicts` refuses a commit whose written *or guarded* keys changed
  after its snapshot; every slice 1 result still holds (`guards_hold` is new). The oracle's commit lines take
  guards as extra tokens, `g<k>` for a key and `g<lo>-<hi>` for a range, so slice 1's histories still parse (T4
  generates them).
- `References.lean` proves `no_dangling_ref` for every log the sequencer produces, **given that each commit is
  well-formed**: it follows §7.4 against its own view, and writes its rows' reverse-index entries. That is the
  transaction layer's obligation in T4, and the T4 tests check it. `unguarded_dangles` shows the delete's range
  guard is needed.
- `Backfill.lean` abstracts the sequencer to its timestamp rule (commits applied one at a time with the right
  `before`, which validation guarantees). It does not model unique validation, GC during a build or a crash
  mid-build; those are T7's tests (§8.2, §8.3). `early_publish_misses` shows publication must wait for the backfill.

### 8.2 Crash suite

Slice 1's suite gains entities with references, hierarchies and extensions in the workload, and **DDL under
crashes**: registrations, and online index builds crashed during backfill, validation and publication. After
recovery, slice 1's invariants hold, every reference resolves, and an index is either public and exact or not in use.

### 8.3 Concurrency suite

On `LocalDriver`, with histories checked afterwards:

- **Referential integrity:** concurrent inserts, re-points and deletes over a small set of hot targets, each delete
  rule; no snapshot read ever finds a dangling reference, and every refusal names a real conflict.
- **Online builds under load:** writers update and delete the indexed columns throughout a build; afterwards, at
  sampled snapshots at or after P, the index equals a rebuild from the rows.
- **Unique builds:** a duplicate inserted during the build fails it, or the insert, never neither.

### 8.4 Query differential fuzzer

Seeded random schemas (types, indexes, references, a hierarchy, an extension), random data, and random queries drawn
from the IR. Each query runs through the planner and through a reference evaluator that scans every table at the
snapshot and evaluates the IR naively; results must be equal (as multisets, or in order under `Sort`). The planner's
choices are also forced to each legal alternative and must agree. Runs in CI on a fixed seed set.

### 8.5 Native

`knowledge-acceptance`'s workload uses the generated code and queries, built native with empty reachability config,
and survives slice 1's kill test.

As built in T10:

- **§8.2** (`EntityCrashTest`, 30 seeds in CI, `-Dknowledge.crash.entity.runs`): transactions over references with
  each delete rule, a hierarchy with cascading deletes, an extension, and an index or a check added online alongside,
  on a `FaultyFileIO` that crashes at a random write or force; power returns with a random part of what was not
  forced. After recovery every acknowledged commit is there, no reference, parent or extension base is missing, every
  hierarchical row is found by its ID, every index (the built one once public) holds exactly its table's rows, and a
  public check holds. Crashes during `register` itself are not in it: a registration is one schema commit, as an
  `addIndex` is, and its builds are the same builder's. Online builds' own crash test is T7's (`BuildTest`).
- **§8.3** (`IntegrityTest`): four writers insert, re-point and delete references to six hot targets under each rule,
  and delete and recreate the targets, while a checker reads snapshot after snapshot: none holds a dangling
  reference, every conflict names a version after its snapshot, every violation is a restrict or a missing target.
  Without the delete's range guard it finds dangling references within a second. Online and unique builds under load
  are T7's.
- **§8.5:** the workload's entity half (`EntityWorkload`, the model in `knowledge-acceptance`'s main code, compiled by
  the processor in `provided` scope): regions, customers, orders and lines in a hierarchy, products, reps and a VIP
  extension, with every delete rule and a check; queries with a follow, a hash join, grouping with each aggregate,
  `with` and `under`; deletes under each rule; checked after each of two restarts. The kill test's writer commits an
  order and its lines with each batch, and the verifier checks every order is whole and every reference resolves.
  `mvn -Pnative verify` builds it with empty reachability config (the image in about 30 s) and both native tests pass.

---

## 9. Architecture guards (`knowledge-architecture`)

Slice 1's four guards hold, with the new modules placed in the dependency order of §5. New:

5. `knowledge-api` stays JDK-only, now with the IR in it.
6. Generated code (the processor's test outputs, and `knowledge-acceptance`'s) references nothing outside
   `knowledge-api` and the JDK, and nothing reflective.
7. `knowledge-processor` is not a runtime dependency of any main module (it is on the annotation-processor path
   only).

Each is shown red on a planted violation.

As built: guard 5 is guard 1 over `knowledge-api`'s classes, IR included. Guard 6 scans `knowledge-acceptance`'s
generated classes (every `<Record>_`, its nested type, and the schema) and allows `knowledge-api`, the JDK and their
own package, nothing reflective. Guard 7 is guard 1 at the class level (no module may name the processor) and, at the
POM level, refuses a dependency on `knowledge-processor` in any module's POM that is not `test` or `provided` scope
(`knowledge-acceptance` compiles its entities with it `provided`). Each is shown red on a planted violation:
generated-looking code naming the engine and reflection, a POM with the processor in compile scope.

---

## 10. Work order

Each step ends with `mvn verify` green and a commit on `develop`.

| Step | Deliverable | Done when |
|---|---|---|
| **T0 Proofs** | Guards and the backfill in `proofs/` (§8.1a); Q11 and this slice's defaults recorded in architecture.md §17 | `lake build`, `AxiomCheck.lean` with no `sorry`; `no_dangling_ref` and `backfill_exact` proved |
| **T1 Types** | `decimal`, arrays, `json` in `-api` and `-encoding` | §8.1 encoding tests |
| **T2 IR and expressions** | The IR in `-api`, `knowledge-expr` (typing, evaluation, binary and text codecs) | IR round-trip and evaluation tests |
| **T3 Processor and registration** | `knowledge-processor`, `EntityType`, the typed `Txn` methods, `Schema`, registration and compatibility | Processor compile tests; registration tests |
| **T4 References and checks** | Reverse indexes, range guards in the sequencer, delete rules, check constraints | Reference and guard tests; `DifferentialTest` with guards |
| **T5 Hierarchies** | Parent keys, ID index, `under`, cascade, `reparent` | Hierarchy tests |
| **T6 Extensions** | Extension tables, `promote`, `demote`, `with`, `without` | Extension tests |
| **T7 Online builds** | `IndexBuilder`, `$build`, write-only/backfill/validate/public, checks on populated tables | Build tests; §8.3 online and unique builds |
| **T8 Queries, single type** | `knowledge-query`, `knowledge-exec`: analyse, access paths, filter, project, sort, limit, fetch | Planner golden tests; the fuzzer on single-type queries |
| **T9 Joins and aggregates** | `Follow`, `With`, hash joins, `GroupBy`, `EXPLAIN`, audit records | The fuzzer on everything |
| **T10 Hardening** | §8.2 with DDL, §8.3 in full, the acceptance workload native | §1 in full |

T1 and T2 are independent of each other and of T0. T3 needs T1 and T2. T4 needs T0 and T3. T5 and T6 need T4. T7
needs T0 and T4. T8 needs T3; T9 needs T5, T6 and T8.

---

## 11. Risks

- **The slice is large.** It is a whole milestone plus four items deferred from slice 1. If it runs long, it splits
  after T7 (the object model, complete) and T9 (queries).
- **Writing below the watermark.** The backfill is the first write that is not a normal commit. If the proof turns up
  a case it cannot cover, the fallback is the slower classic build: backfill entries stamped at fresh timestamps as
  ordinary commits, with a final catch-up from the log before publication.
- **Planning without statistics.** Index `cost()` estimates are all the planner has; a bad estimate picks a slow
  plan, never a wrong one (the fuzzer forces every alternative). `EXPLAIN` and audit records make it visible.
- **The `decimal` key encoding** is easy to get subtly wrong at signs, zero and exponent boundaries; the property
  tests must cover them before any index uses it.
- **Processor ergonomics.** Incremental compilation in IDEs can miss a regenerated `Schema`; the processor writes
  each type's files independently and the `Schema` as an aggregating output, as `vexelray-runtime-processor` does.

---

## 12. After this slice

The graph slice (M4) builds on the reverse indexes, references and edge entities (an edge entity is an entity with
`@Source` and `@Target` references). Slice R, moving `ShardEngine`'s stepped objects (now including `IndexBuilder`)
onto daemons, can come before or after it, as soon as `vexelray-runtime` reaches R3. A Cardinal front end compiling to
the IR can start any time after T9.

---

## 13. Left for later

What the slice built differently or left, beyond §2's "out" table (each is in the "as built" notes above):

- **The typed grouping and tuple results of §6** (`groupBy(...).select(..., Agg.count())`, `Tuple2`): grouping and
  joins run as IR through `Txn.query(Rel)`. Typed queries cover one type, `with`, `without`, `under` and fetch paths.
- **A tree of one type** (folders in folders): a type may not be its own parent, since a parent is never null. It
  needs a nullable parent meaning a root, or a root type.
- **Equal decimals of different scales in a grouping** (1.5, 1.50): which one a group key or a min or max keeps
  depends on the order rows arrive in. A rule (the smallest scale, say) would make it deterministic.
- **Planning without statistics:** costs are each index's `cost()`; a hash join's build side is guessed from them.
  Disjunctions and constants of another type than the column use no index.
- **`With` and `Without` look up by key per row**, not as the merge of two ranges §7.9 had.
- **Online builds:** the caller waits up to the shard's wait limit, after which the build carries on unseen; there is
  no way to ask a build's progress. A failed build's entries stay under its object id, as a dropped table's rows do.
- **Audit records** have no watermark waits, and are not stored (the server slice).
- **The processor** refuses a `@Nullable` embedded record (its null and a record of nulls would store alike); the
  `@Decimal` bound is checked by generated code only, not the catalog.
- **A child whose parent is itself hierarchical** must be written after its parent in a transaction.
- **The crash suite** does not crash inside `register`; its schema commit and builds are those `addIndex` exercises.
