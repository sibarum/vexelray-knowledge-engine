# Slice 3: the graph

Status: **done** (2026-11-30): G1 to G7, and §1 holds in full. What was left for later is in §13. Planned 2026-11-30. This is the third slice of [architecture.md](../architecture.md), after
[slice 2](slice-2-objects-and-queries.md): what is built, the decisions taken for it, the order to build it in, and how
each step is shown to be done.

Slice 2 left entities with typed references, each with a reverse index, hierarchies, and queries as a plan IR with
joins. This slice makes them a graph (architecture.md §4, milestone M4): **edge entities** with a source and a target,
**graphs** declared at compile time over node and edge types, and **traversals** in the plan IR: chained hops along a
reference or an edge type, and variable-length reach. Still one node, no network.

It needs no protocol change. A traversal only reads, through the transaction's read path, and every edge is made of
references, whose integrity and delete rules slice 2 built and proved. So there is no proof step before the code; the
fuzzer's naive evaluator is the specification of traversal.

---

## 1. Done when

All of these are green, checked by tests, not by eye:

1. **The bar.** `mvn verify` on `develop` passes, including the architecture guards with this slice's new rules
   (§9), each shown red on a planted violation.
2. **Native.** `mvn -Pnative verify` builds `knowledge-acceptance` with **empty** reachability config. Its workload
   declares a graph over entities and edge entities, co-located and not, and runs traversals (hops and reach, in each
   direction) as a native binary, through a kill and a restart.
3. **Traversal results.** The query fuzzer (slice 2 §8.4) grows random graphs (several node and edge types, references
   and edge entities, co-located and not, self-loops, cycles) and random traversals, and every result equals a naive
   evaluator's at the same snapshot, whatever adjacency path the planner chose, each forced in turn.
4. **Reach is bounded.** A reach visits each node at most once per start and each edge at most once per direction per
   start, shown by counting reads on a graph built to tempt a naive traversal into exponential work (a ladder of
   diamonds), and fails with `QueryTooLarge` past `query.maxRows` nodes rather than run away.
5. **Edges keep the graph whole.** Deleting a node follows each edge reference's rule, and no snapshot ever holds an
   edge to a missing node: slice 2's integrity suite (§8.3), run over edge entities with each rule and with
   co-located edges.
6. **Declarations.** Each refusal of §7.2 is a compile error with a clear message; registering a changed graph
   behaves as §7.3 says, tested change by change.

---

## 2. Scope

**In:**

- `@Edge` record types: entities (an ID, properties, extensions, indexes, checks of their own) whose type names one
  reference `@Source` and one `@Target`. An edge entity is also a node.
- Co-located edges (architecture.md §4.3): an edge type whose `@Source` is also its `@Parent`, so a node's out-edges
  of that type are one range scan.
- `@Graph` declarations on an interface: the node types, the edge types, and the references that are edges.
  Compiled by the processor into a graph metamodel, listed in the package schema, registered, and stored in the
  catalog so the analyser resolves traversals against the graph at the query's snapshot.
- Traversal in the plan IR: `Expand` (one hop along one or more edge labels, out, in or both, binding the edge and the
  far node) and `Reach` (breadth first over a set of edge labels within a depth range, each node once at its shortest
  depth, binding it and its depth); `Distinct`.
- The planner's adjacency paths, `EXPLAIN` and audit records for them; the executor's hop and breadth-first operators.
- The typed API: graph metamodels (`Org_.authored`), and `Query.hop`, `reach` and `distinct`.

**Out, and where it goes:**

| Not in slice 3 | Where |
|---|---|
| Shortest paths, path enumeration (simple paths, trails), weighted traversal | A later slice; reach returns nodes and depths, not paths (§4) |
| Pattern matching (several path patterns sharing variables, SQL/PGQ `GRAPH_TABLE`) | A later slice, over this slice's operators |
| Traversals mixing node types at one step (§4) | When the IR has union shapes |
| Row-level security per hop (architecture.md §4.4) | M6; this slice leaves the hook in the operators |
| Cross-shard traversal, hub copies (§11.2) | M9 |
| Traversal steered by meaning (§5.4) | The vector slice (M5) |
| Typed tuple results (slice 2 §13) | Still later; typed traversals give the far nodes (§7.7) |
| Graph-level statistics (degrees) for the planner | Later; adjacency costs are the indexes' `cost()` |
| Slice R (the shard on `vexelray-runtime` daemons) | Its own slice, when the runtime's R5 is closed |

---

## 3. Rules that hold for the whole slice

Slices 1 and 2's rules hold unchanged: libraries own no threads, no reflection or runtime discovery, the outside is
behind interfaces, every file format is versioned and checksummed, the processor is the only place types are
inspected, queries are data, the engine re-analyses every query. In addition:

- **A graph holds no data.** Every edge is a row of its own type's table or a reference column; a graph declaration
  only names them. So declaring, changing or dropping a graph never touches rows, and needs no build.
- **Adjacency is indexes the engine already keeps.** Every reference has a reverse index (slice 2 §4), so a
  reference's in-edges and an edge entity's out- and in-edges already have one; a co-located edge's out-edges are a
  range under its source. This slice adds no index kind.
- **Traversal work is bounded by the graph, never by the number of paths.** Every operator visits each node and edge
  a bounded number of times per input row.

---

## 4. Decisions taken for this slice

The author decided the first three (2026-11-30); the rest are provisional defaults, cheap to revisit, recorded in
architecture.md §17.

| Question | Decision for slice 3 |
|---|---|
| How a graph is declared | **Decided: `@Graph` on an interface**, naming its node types, edge types and the references that are edges: `@Graph(nodes = {Person.class, Report.class}, edges = {Authored.class}, references = {"Person.team"}) interface Org {}`. The processor checks it and generates `Org_`, which the package schema lists. |
| How much traversal | **Decided: chained hops and bounded reach.** Shortest paths and pattern matching are later. |
| What a reach returns | **Decided: each node once, at its shortest depth**, breadth first from each start, with that depth. Paths are not enumerated, so the work is bounded by the graph. |
| An edge entity's identity | **An `@Edge` type is an entity**: its own `@Id`, properties, extensions, indexes and checks. `@Source` and `@Target` are references, `NOT NULL`, each with its own delete rule, `RESTRICT` unless `@OnDelete` says otherwise (architecture.md §4.2). |
| Edge labels | **An edge entity's label is its type's table name; a reference's is `<table>.<column>`.** A graph may give either a shorter alias. |
| Mixed node types in a traversal | **One node type per step:** the labels of an `Expand` must lead to one node type in the chosen direction, and a `Reach`'s labels must each lead from its node type back to the same type. A step that would reach several types is refused; union shapes are later. |
| `both` and self-loops | **`both` is out-edges then in-edges, and an edge that is both (a self-loop) counts once.** |
| Reach bounds | **`max` is required and at most 64; `min` is at least 0** (0 includes the start). A reach holds at most `query.maxRows` visited nodes per start, and fails with `QueryTooLarge` past it. |
| Graph changes | **Any change to a graph registers**, since a graph holds no data: node and edge types added or removed, aliases renamed. Dropping a table a graph names is refused until the graph no longer names it. |
| Distinct | **`Distinct(input, keys)` keeps the first row of each distinct key tuple**, in input order; keys compare as `=` does, nulls equal. Typed traversals use it to give each far node once. |

---

## 5. Modules

No new modules. What changes:

| Module | Changes |
|---|---|
| `knowledge-api` | `@Edge`, `@Source`, `@Target`, `@Graph`; `EdgeDef` in `TableDef`; `GraphDef`; `GraphType` and `EdgeLabel<A, B>` for generated code; `Schema.graphs()`; `Rel.Expand`, `Rel.Reach`, `Rel.Distinct`, `Rel.Direction`; `Query.hop`, `reach`, `distinct`; `Ddl.createGraph`, `dropGraph` |
| `knowledge-processor` | `@Edge` and `@Graph`: checks, edge definitions, graph metamodels, schemas listing graphs |
| `knowledge-expr` | The new nodes in the IR's text and binary forms |
| `knowledge-txn` | `$graph` rows in the catalog; `$table` format 6 (an edge's source and target); registration of graphs; a read of a reverse-index range and of a subtree by table, for adjacency, on `QueryReads` |
| `knowledge-query` | Analysis of traversals against the graph at the snapshot; adjacency paths; `EXPLAIN` |
| `knowledge-exec` | The hop, reach and distinct operators |

---

## 6. The API (indicative)

```java
@Entity record Person(@Id Ref<Person> id, String name, @OnDelete(SET_NULL) @Nullable Ref<Team> team) {}
@Entity record Team(@Id Ref<Team> id, String name) {}
@Entity record Report(@Id Ref<Report> id, String title) {}

@Edge record Authored(@Id Ref<Authored> id,
                      @Source @Parent @OnDelete(CASCADE) Ref<Person> author,    // co-located with its author
                      @Target @OnDelete(CASCADE) Ref<Report> report,
                      Instant at) {}

@Edge record Knows(@Id Ref<Knows> id, @Source @OnDelete(CASCADE) Ref<Person> from,
                   @Target @OnDelete(CASCADE) Ref<Person> to, int since) {}

@Graph(nodes = {Person.class, Team.class, Report.class},
       edges = {Authored.class, Knows.class},
       references = {"Person.team"})
interface Org {}

engine.register(OrgSchema.INSTANCE);       // the package's types and its graph

try (Txn t = engine.begin(TxnOptions.snapshot())) {
    // Ada's reports: one hop out along authored (a range under Ada).
    Result<Report> reports = t.query(Query.from(Person_.TYPE).where(Person_.name.eq("Ada"))
            .hop(Org_.authored).distinct());

    // Everyone within three hops of Ada along knows, either way, nearest first.
    Result<Person> near = t.query(Query.from(Person_.TYPE).where(Person_.name.eq("Ada"))
            .reach(Org_.knows, Direction.BOTH, 1, 3).distinct());

    // As IR: the edge and its properties, and the reach's depth.
    QueryResult r = t.query(IrText.parseRel("""
            (reach (filter (scan person p) (= p.name "Ada")) p org (knows) both 1 3 q d)"""));
    Plan plan = t.explain(...);            // names each label's adjacency path
}
```

- The untyped API gains `Ddl.createGraph(GraphDef)` and `Ddl.dropGraph(name)`.
- `Rel.Expand(input, source, graph, labels, direction, edgeAs, nodeAs, kind)`: `edgeAs` binds an edge entity's row,
  or is absent for references; `kind` is inner or left, as for `Follow`.
- `Rel.Reach(input, source, graph, labels, direction, min, max, nodeAs, depthAs)`: `depthAs` binds a one-column
  source holding the depth (`int4`).

---

## 7. Design, by component

### 7.1 Edge entities (`knowledge-api`, `knowledge-processor`, `knowledge-txn`)

- `@Edge` replaces `@Entity` on an edge type and implies it: the same table, codec and metamodel, plus an `EdgeDef`
  in its `TableDef` naming the source and target columns. `$table` format 6 stores it.
- `@Source` and `@Target` are `Ref` components, `NOT NULL`, each a reference with its own reverse index and delete
  rule. A `@Source` that is also `@Parent` co-locates the edge (§4.3): its key begins with its source's.
- An edge's target may be another edge entity ("Bob disputes *Ada authored report 7*"), since an edge entity is a
  node.

As built in G1:

- **An edge's ends are ordinary references** that `TableDef.edge` (an `EdgeDef`) names, so existence at commit, the
  reverse indexes, `RESTRICT` and `CASCADE` needed nothing new; a co-located edge is a hierarchical table whose parent
  is its source (`TableDef.coLocated()`), deleted with its source as a subtree. The untyped builder marks the ends with
  `source()` and `target()`. An edge may join a node to itself.
- **`$table` format 6** writes the source and target columns after the extension's base, empty for a table that is not
  an edge; rows of format 5 and before read as tables that are not edges.
- **Registration refuses any change to an edge's ends**, a table becoming or ceasing to be an edge among them, as it
  refuses a change of parent: an edge type's ends are its identity in every graph that names it.
- `@Edge` and `@Entity` together are refused, as are `@Source` and `@Target` outside an `@Edge` record or on one
  component. An `@Edge` type may have extensions, and a `Ref` may name it.

### 7.2 Graph declarations (`knowledge-processor`)

For each `@Graph` interface the processor checks and generates `<Interface>_`: the graph's `GraphType` (its
`GraphDef`: name, node tables, edge labels with kind, table, source and target columns, and aliases) and an
`EdgeLabel<A, B>` field per label, typed by its source and target node types. The package schema lists it.

It refuses, at compile time: a node type that is not an entity; an edge type that is not an `@Edge`; a reference
named that does not exist or is not a `Ref`; an edge or reference whose source or target type is not one of the
graph's nodes; two labels or aliases with one name; an `@Edge` without exactly one `@Source` and one `@Target`, or with
either `@Nullable`.

### 7.3 Graphs in the catalog (`knowledge-txn`)

A graph is a row of `$graph`, keyed by name, holding its `GraphDef` (format 1). `engine.register(schema)` writes the
schema's graphs in its schema commit; `Ddl.createGraph` and `dropGraph` write one. The analyser reads the graph at the
query's snapshot, like a table. Any change to a graph registers (§4). A table a graph names cannot be dropped, and a
graph naming a table that does not exist, or a column that is not a reference, is refused.

As built in G2 (§7.2, §7.3):

- **A label is a name, a table and a column**: `GraphDef.Label(name, table, column)`, the column `null` for an edge
  table. The ends are not stored in the graph; they are the edge table's `EdgeDef` or the reference's own row and
  target, read from the tables at the same snapshot, so a graph cannot disagree with its tables. A label's default
  name is its table's, or `<table>.<column>` for a reference; an alias is a plain name.
- **The annotation names types, not tables**: `nodes` and `edges` are class literals, `references` are
  `"<NodeType>.<component>"` by the node's simple name, and `@Graph.Alias(label, as)` names a label the same way (an
  edge type's simple name, or the reference string). An edge type is a node only if `nodes` lists it, as it must be
  when another edge targets it. The graph's name defaults to the interface's in snake case.
- **The metamodel** `<Interface>_` holds `TYPE`, a `GraphType`, and an `EdgeLabel<A, B>` per label, its field named
  after the label (`person_team` for `person.team` without an alias). A label whose field would clash with another or
  with `TYPE`, or is not a Java name, is refused with a hint to alias it. A package with graphs and no entities gets
  a schema too.
- **`$graph` is system object 8**, rows of format 1 keyed by name. The catalog's schema at a snapshot includes the
  graphs; its cache key is the versions of the `$table` and the `$graph` rows. `Engine.graph(name)` gives a graph's
  definition now.
- **A graph and the tables it names cannot change under each other**: a DDL commit was a write set alone, so
  `createGraph`, and a registration writing a graph, guard the `$table` rows of the stored tables the graph names, and
  `dropTable` guards the whole of `$graph`. A graph created while a table it names is dropped ends one of them in a
  conflict (tested by racing them).
- Registration writes a graph only if it is new or differs from the stored one, and leaves stored graphs a schema does
  not list; `dropGraph` is the way to remove one. `createGraph` refuses a name that exists.

### 7.4 Traversal in the IR (`knowledge-api`, `knowledge-expr`)

`Expand`, `Reach` and `Distinct` join the relational nodes, with explicit, permanent tags in the binary form and
their S-expression text forms. Round trips and refusals as for slice 2's nodes (§8.1).

As built in G3:

- **Tags 44, 45 and 46** are `Expand`, `Reach` and `Distinct`; a direction is a byte (out, in, both), an optional
  binding a flag then its name. The text forms are
  `(expand rel source graph (label ...) out|in|both edge-as|- node-as inner|left)`,
  `(reach rel source graph (label ...) out|in|both min max node-as depth-as|-)` and `(distinct rel expr ...)`; `-`,
  which is not a name, leaves a binding out.
- **What the nodes refuse themselves**, so in both forms: no label, a label twice, a label that is neither a name nor
  `<table>.<column>`; a hop binding its edge and node as one name, a reach its node and depth; a reach outside
  `0 <= min <= max <= 64` (`Rel.MAX_REACH`); a distinct with no keys. A reach's depth binding is optional, as an
  expand's edge binding is. Whether a graph, label or direction fits the source is the analyser's (G4).
- Until G4 and G5 the planner refuses the three nodes with an `EngineException` naming the step that plans them.

### 7.5 Analysis and adjacency paths (`knowledge-query`)

- A traversal names a graph and labels; the analyser resolves them against the graph at the snapshot, checks the
  source is an entity of a type the labels start from (in the direction asked), and that every label leads to one
  node type (§4). The edge binding is the edge table's shape; the far node's is its table's.
- Each label in each direction gets an adjacency path:

| Edge | Out (source to target) | In (target to source) |
|---|---|---|
| A reference `T.col` | Read `col` from the row; look the target up by ID | `T`'s reverse index on `col`, a range for the node's ID |
| An edge entity, co-located | A range under the source in the edge's table | The reverse index on the target column |
| An edge entity, not co-located | The reverse index on the source column | The reverse index on the target column |

  An edge entity's far node is then looked up by ID (through the ID index if hierarchical). `EXPLAIN` names each
  path; the fuzzer forces each alternative where there is one (a co-located edge's out-edges can also be read by the
  source column's reverse index).
- A filter over a traversal pushes its conjuncts on the input's sources into the input, as for joins.

### 7.6 Execution (`knowledge-exec`)

- **Hop:** per input row, per label, the adjacency path's rows, the far node looked up once per ID per query; a left
  hop binds nulls when there is no edge.
- **Reach:** per input row, breadth first: a frontier, a visited set, depth by depth to `max`, emitting each node first
  reached at a depth in `[min, max]`, in breadth-first order (labels in declared order, edges in adjacency order).
  Each node is expanded at most once and each adjacency range read at most once per start. The visited set is bounded
  by `query.maxRows`.
- **Distinct:** keys hashed as join keys are (slice 2 T9), first occurrence kept.
- Audit records count each operator's rows and the adjacency reads.

As built in G4 (§7.5, §7.6):

- **A hop is a list of legs**, one per label per direction it is followed in: the out-legs in label order, then the
  in-legs. Each leg names its table, the column at the node's end and at the far end (none for a reference's own row),
  the far table, and its adjacency path, chosen by the same `Planner.Chooser` as a scan's path, so the fuzzer forces
  every alternative. `QueryReads` needed nothing new: `scanIndex` reads a reverse index, `under` a subtree.
- **Costs are constants** until there are degree statistics: a reference's column 1, a co-located subtree 10, a
  reverse index 20; the cheapest is the subtree, so a co-located edge's out-edges are read as a range by default.
- **A self-loop counts once going both ways**: the in-leg of a label the hop also follows out skips the edges whose far
  end is the node itself. For a reference followed in, the referring row is the far node, so the same rule skips the
  node's own row when it refers to itself.
- **The analyser refuses**: no such graph or label; a source that is not an entity, or whose table is not a node of the
  graph; a label that does not lead from the source's type in the direction asked; labels reaching several node types;
  an edge binding over a reference or over edges of two tables; a name bound twice.
- **The audit record gains `adjacencyReads`**, one per node, label and direction read; a reverse index used for
  adjacency is listed among the record's indexes once.
- **`Distinct`** keeps the first row per key tuple, keys hashed as join keys, nulls equal; it holds at most
  `query.maxRows` keys, `QueryTooLarge` past it. The fuzzer projects a distinct's rows to its keys, since which row is
  first depends on the plan.
- The hop fuzzer (`GraphFuzzTest`) is G4's part of §8.4: two node types (one hierarchical), edge tables co-located and
  not, two references, self-loops and cycles; chains of one or two hops. Planting a self-loop counted twice, or in-legs
  reading the wrong end, fails it.

As built in G5:

- **A reach is a hop's legs, read breadth first.** The analysis is shared with `Expand`; a reach additionally needs
  every label to lead from the source's type back to it. A node is visited when first reached, so each node is expanded
  at most once per start and each leg's adjacency read at most once per node; nodes at depth `max` are reached but not
  expanded. The start is visited from the outset, so a cycle never re-emits it. A null start (after a left hop) reaches
  nothing. The depth binding is a one-column source, `depth`, `int4`.
- **`query.maxRows` is a shard setting** (`ShardSettings.maxRows`, default 1,000,000), so tests can lower it; it bounds
  sorts, hash joins, groupings and distincts as before, and a reach's visited nodes per start.
- **§8.2 as built** (`ReachTest`): a ladder of 20 diamonds (2^20 paths) and a 25-node clique, over a co-located edge and
  one that is not, read exactly one adjacency range per node and leg; a reach past `maxRows` nodes fails with
  `QueryTooLarge`. The two big cases carry a JUnit timeout, so a reach that ran away by paths would fail rather than
  hang: planting that bug did hang the run before the timeout was added.
- **A cost to watch:** an adjacency read is a transactional range read, recorded in the read set; the fuzzer measured
  about 9 µs a read (5 million reads in 44 s when every query reached from every node). The fuzzer's reaches now start
  from a filtered few. Batching a frontier's reads, or a read-only path that skips the read set for snapshot
  transactions, is the way to make large reaches cheap; left for later (§13).
- The fuzzer gains reach steps (each direction, depth ranges from 0, from 1 and to 64, one or more labels back to the
  same type, the depth bound or not), against a naive breadth-first search over plain lists.

### 7.7 The typed API (`knowledge-api`, `knowledge-processor`)

`Org_.authored` is an `EdgeLabel<Person, Report>`. `Query<A>.hop(EdgeLabel<A, B>)` (out), `hop(label, direction)`,
and `reach(EdgeLabel<A, A>, direction, min, max)` give a `Query<B>` (or `Query<A>`) over the far nodes; later `where`,
`orderBy` and `fetch` apply to them. `distinct()` keeps each far node once. Results stay `Result<T>` of the far node
type; the edge's properties and the depth are in the IR form until typed tuples exist.

As built in G6:

- **Four typed traversals, one label each.** Java cannot type "out or in" as one signature, so `hop(EdgeLabel<T, B>)`
  goes out to `Query<B>`, `hopIn(EdgeLabel<A, T>)` comes back to `Query<A>`, and `hop(EdgeLabel<T, T>, direction)` and
  `reach(EdgeLabel<T, T>, direction, min, max)` take any direction along a label from a type back to it. Several
  labels at one step remain the IR's.
- **A typed query is a chain of stages**, one per traversal. `where`, `with` and `without` apply to the stage they
  follow; `distinct()` keeps each entity of the stage once (a `Distinct` on its ID); `under` is for the start only;
  `orderBy`, `limit`, `offset` and `fetch` are of the result, so a traversal after them is refused while building.
- **Bindings:** metamodel columns name their table, so the last stage is bound under its table's name and every earlier
  one as `hop<i>_<table>`, its predicates renamed to it. A hop from people to people is therefore well formed, each
  `where` on its own stage. Without traversals a typed query builds exactly the IR it did in slice 2.
- **`EdgeLabel` carries its ends' entity types**, so the generated metamodel names each end's metamodel
  (`new EdgeLabel<>(TYPE, "authored", Person_.TYPE, Report_.TYPE)`) and a hop knows the type of what it reaches.

---

## 8. Tests

### 8.1 Deterministic unit tests

- The processor (`javax.tools`): each refusal of §7.2 as a compile error; a graph metamodel compiles and is typed.
- The IR: round trips of the new nodes in both forms, and the analyser's refusals (an unknown graph or label, a label
  that does not start from the source's type, a mixed-type step, a reach without `max` or beyond 64).
- The planner: golden `EXPLAIN` for each row of §7.5's table, in each direction.
- Registration: graphs added, changed and dropped; a table a graph names refused for dropping.
- Edges: deleting a node with each rule on edge references, co-located and not; an edge whose target is an edge.

### 8.2 The bounded-reach test

A ladder of n diamonds (2^n paths from bottom to top) and a dense clique: a reach to the top reads each adjacency
range once per start (counted through the audit record's reads), and a reach past `query.maxRows` nodes fails with
`QueryTooLarge`.

### 8.3 Integrity with edges

Slice 2's `IntegrityTest` run over edge entities: writers add and remove edges and delete nodes under each rule,
co-located and not, while a checker finds no edge to a missing node in any snapshot. Slice 2's crash suite gains edge
entities.

### 8.4 The query fuzzer, with graphs

Random graphs over two or three node types (some with a hierarchy), with reference edges and edge entities, co-located
and not, self-loops and cycles; random `Expand` chains (inner and left, each direction, edge bound or not), `Reach`
(depth ranges, each direction, several labels), `Distinct`, and slice 2's operators above them. The naive evaluator
builds the adjacency by scanning every edge table and reference column, and runs breadth first with a plain list for
a frontier. Every result must equal it, with each adjacency alternative forced.

### 8.5 Native

The acceptance workload's graph half, built native with empty reachability config, through slice 1's kill test.

As built in G7 (§8.3 to §8.5, §9):

- **§8.3:** `IntegrityTest` runs one harness twice: over slice 2's plain references, and over four edge tables on the
  same hot nodes: co-located under a cascading source with a restricting target, cascading at both ends, a restricting
  source, and an edge whose target is an edge, so a node's delete cascades through two tables. Its checker also
  traverses: in every snapshot a hop out from every node and a hop in to every node each find exactly as many edges as
  the tables hold. Planting a skipped cascade is not enough to break it, since the commit's own reference check
  refuses what the cascade missed; planting edge writes that take no guards on their ends lets a concurrent delete
  through, and both checks catch it. `EntityCrashTest` gains a co-located edge (under a box, to a hot row) and one
  that is not, checked after recovery like every reference, the co-located one also found by its ID.
- **§8.4 in full:** `GraphFuzzTest` grows three random graphs (sizes 15 to 35, sparse to dense, self-loops from rare
  to common) and starts traversals from a scan, a filter or a subtree (`Under`, one node's documents); over them
  slice 2's operators: a join (inner or left) to the other node type, a grouping with each aggregate, or a sort with
  every ID as a tiebreak, and a limit, compared row by row. Every plan's audit counts its rows. A third node type was
  not needed: two, one hierarchical, already give every adjacency path and both kinds of label.
- **§8.5:** the workload's graph half (`GraphWorkload`) declares `market` over the entity workload's customers,
  products and reps: `bought` (co-located under the customer), `referred` (customer to customer, not co-located) and
  `Customer.rep` as `served_by`. It checks hops out, in and distinct, the edge bound and summed in the IR form, the
  co-located path in `EXPLAIN`, reach out, in and both with depth ranges and the deepest depth, and every edge's ends;
  before and after a restart and after the entity workload's deletes cascade a region's customers and their edges
  away (and clear `served_by` with the rep). The kill test's writer adds a `bought` edge to every batch, and the
  verifier finds one per whole batch, by a hop.
- **Guard 8:** a graph metamodel is generated code (`<Graph>_`), so guard 6's scan already covered it; the guard now
  recognises one by the `GraphType` it declares, requires the scan to find at least one in `knowledge-acceptance`,
  and is shown red on a planted graph metamodel naming the engine.

---

## 9. Architecture guards (`knowledge-architecture`)

Slices 1 and 2's guards hold. New:

8. Generated graph metamodels obey guard 6 (only `knowledge-api`, the JDK and their own package): guard 6's scan
   extended to them, shown red on a planted metamodel naming the engine.

---

## 10. Work order

Each step ends with `mvn verify` green and a commit on `develop`.

| Step | Deliverable | Done when |
|---|---|---|
| **G1 Edge entities** | `@Edge`, `@Source`, `@Target`; `EdgeDef`, `$table` format 6; processor checks | Processor tests; edges deleted under each rule, co-located and not |
| **G2 Graphs** | `@Graph`, `GraphDef`, graph metamodels, `$graph`, registration and DDL | Processor tests; registration tests |
| **G3 IR** | `Expand`, `Reach`, `Distinct` in `-api` and both forms in `-expr` | IR round trips and refusals |
| **G4 Hops** | Analysis, adjacency paths, the hop and distinct operators, `EXPLAIN` | Golden plans; the fuzzer on hops |
| **G5 Reach** | The breadth-first operator, its bounds | §8.2; the fuzzer on reach |
| **G6 Typed traversal** | `EdgeLabel`, `Query.hop`, `reach`, `distinct` | Typed traversal tests |
| **G7 Hardening** | §8.3, the fuzzer in full, the workload's graph half native, guard 8 | §1 in full |

G1 to G3 are independent of each other except that G2's labels name G1's edges. G4 needs G2 and G3; G5 needs G4; G6
needs G4 and G5; G7 needs all.

---

## 11. Risks

- **Mixed node types.** Many real graphs are heterogeneous, and refusing a step that reaches several types will be
  felt early. The way out is union shapes in the IR (a source whose rows are of one of several tables); this slice
  keeps one type per step so the analyser and the fuzzer stay simple.
- **Reach over high-degree nodes.** A hub with millions of in-edges makes one step read them all. The bound on
  visited nodes stops a run-away, but not a slow query; degree statistics and sampling are later.
- **Co-location and the ID index.** A co-located edge found by its own ID goes through the ID index, and changing its
  source is a re-parent. Edges are usually created and deleted, not moved, so this is the right default for
  co-located types, but it is why co-location is opt-in.

---

## 12. After this slice

The vector slice (M5) can steer traversals by meaning (architecture.md §5.4) using this slice's operators; slice R can
come before or after it, once the runtime's R5 is closed. Shortest paths and pattern matching build on reach and hop.

---

## 13. Left for later

Filled in while building the slice.

- **Cheaper adjacency reads** (G5): each is a transactional range read recorded in the read set, about 9 µs. A reach
  from many starts multiplies them. Reading a frontier's adjacency in one batch, or skipping read-set recording for
  snapshot reads, would cut the cost.
