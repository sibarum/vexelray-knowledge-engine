# Queries

The engine has no SQL. A query is a **plan IR** value: plain data with a versioned codec, analysed by the engine
against the catalog and trusted in no other way (architecture.md §17 Q11: *the plan IR is the contract*). You write
one in two ways:

- **The typed API**, `Query.from(Person_.TYPE)...`, over the metamodels the annotation processor generates. It covers
  queries over one entity type, with filters, sorts, paging, fetches, hierarchies, extensions, traversals and vector
  search.
- **The IR itself**, built as `Rel` records or parsed from its text form with `IrText.parseRel(...)`. It covers
  everything the typed API does, plus joins, projections and grouping.

Both run in a transaction, at its snapshot, and see its own writes:

```java
try (Txn t = engine.begin(TxnOptions.snapshot())) {
    Result<Person> people = t.query(Query.from(Person_.TYPE).where(Person_.age.ge(30)));
    QueryResult rows = t.query(IrText.parseRel("(filter (scan person p) (>= p.age 30))"));
    Plan plan = t.explain(Query.from(Person_.TYPE).where(Person_.age.ge(30)).toRel());
}
```

The examples below use the types from [features.md](features.md): `Person`, `Team`, the `Org` graph with `Knows`
edges, and `Chunk` with the `doc@v1` embedding. Each shows the SQL it corresponds to.

---

## Filter, sort and page

```sql
SELECT * FROM person WHERE age >= 30 AND team IS NOT NULL ORDER BY name LIMIT 50;
```

```java
t.query(Query.from(Person_.TYPE)
        .where(Person_.age.ge(30).and(Person_.team.isNotNull()))
        .orderBy(Person_.name.asc())
        .limit(50));
```

```
(limit (sort (filter (scan person p) (and (>= p.age 30) (not (is-null p.team)))) (asc p.name)) 50 0)
```

Columns offer `eq`, `ne`, `lt`, `le`, `gt`, `ge`, `in`, `isNull`, `isNotNull` and `startsWith`. Predicates combine with
`and`, `or` and `not`. The planner uses a secondary index when one fits.

## Loading referenced entities

```sql
SELECT p.*, t.* FROM person p LEFT JOIN team t ON p.team = t.id WHERE p.age >= 30;
```

```java
Result<Person> r = t.query(Query.from(Person_.TYPE).where(Person_.age.ge(30)).fetch(Person_.team));
for (Person p : r) {
    Team team = r.resolve(p.team());   // loaded with the query: no hidden query behind this call
}
```

## Joins and projections

```sql
SELECT * FROM person p JOIN team t ON p.team = t.id;
```

```
(join inner (scan person p) (scan team t) (= p.team t.id))
```

Joins are `inner` or `left`. Following a reference is cheaper written as `follow`, a lookup by ID per row:

```
(follow (scan person p) p team t left)
```

A projection computes new columns:

```
(project (scan person p) q (name p.name) (next_age (+ p.age 1)))
```

## Grouping and aggregates

```sql
SELECT age, count(*), sum(age), avg(age) FROM person GROUP BY age;
```

```
(group (scan person p) g (keys (k p.age)) (aggs (n count) (s sum p.age) (a avg p.age)))
```

Aggregates are `count`, `sum`, `min`, `max` and `avg`. Grouping is IR only for now; the typed `groupBy` is on the
[roadmap](roadmap.md).

## Hierarchies and extensions

No direct SQL equivalent. A hierarchy keeps children under their parent, so a subtree is one range scan. An extension
is an optional typed facet of an entity.

```java
// every order under one customer that carries the Flagged extension
t.query(Query.from(Order_.TYPE).under(customer).with(Flagged_.TYPE));
```

In the IR, the orders under one customer whose total is over 100:

```
(filter (under order_ o (id "0123456789abcdef01234567")) (> o.total 100))
```

## Graph: hops

```sql
-- SQL/PGQ
SELECT r.* FROM GRAPH_TABLE (org MATCH (p IS person)-[IS authored]->(r IS report)
                             WHERE p.name = 'Ada' COLUMNS (r.*));
```

```java
t.query(Query.from(Person_.TYPE).where(Person_.name.eq("Ada")).hop(Org_.authored).distinct());
```

```
(distinct (expand (filter (scan person p) (= p.name "Ada")) p org (authored) out - r inner))
```

A hop names one or more labels, a direction (`out`, `in`, `both`), and optionally binds the edge entity, so its
properties can be filtered:

```
(filter (expand (scan person p) p org (knows) out k q inner) (>= k.since 2020))
```

`hopIn` walks an edge backwards in the typed API; `left` keeps nodes with no matching edge.

## Graph: bounded reach

```sql
-- a recursive CTE in SQL
WITH RECURSIVE near(id, depth) AS (...) SELECT ...;
```

```java
// everyone within three hops of Ada along "knows", either way, each once at their shortest depth
t.query(Query.from(Person_.TYPE).where(Person_.name.eq("Ada"))
        .reach(Org_.knows, Rel.Direction.BOTH, 1, 3).distinct());
```

```
(reach (filter (scan person p) (= p.name "Ada")) p org (knows) both 1 3 q d)
```

`d` binds each node's depth. A reach visits at most the query's row limit (`query.maxRows`) of nodes.

## Vectors: nearest neighbours

```sql
-- pgvector
SELECT * FROM chunk WHERE doc = $1 ORDER BY embedding <=> $2 LIMIT 10;
```

```java
Vec q = Vec.float32(queryEmbedding);
t.query(Query.from(Chunk_.TYPE).where(Chunk_.doc.eq(doc))
        .nearest(DocV1_.SPACE, q, ScoreMode.COSINE, 10));
```

```
(nearest (filter (scan chunk c) (= c.doc (id "..."))) c doc@v1 cosine (vec float32 384 "...base64...") 10 s)
```

The filter is applied first, so ten results come back whenever ten qualify. `s` binds the score. A space is named by
its key (`doc@v1`) or its base name (`doc`, the default version at the query's snapshot).

## Vectors: similarity as a value

```java
// chunks above a similarity threshold, best first
t.query(Query.from(Chunk_.TYPE)
        .where(DocV1_.SPACE.similarity(ScoreMode.COSINE, q).gt(0.8))
        .orderBy(DocV1_.SPACE.similarity(ScoreMode.COSINE, q).desc())
        .limit(20));
```

```
(filter (scan chunk c) (> (similarity cosine doc@v1 c (vec float32 384 "...")) 0.8))
```

## Everything in one query

Graph, vectors and relational filters compose, and run in one transaction at one snapshot:

```
(nearest (expand (filter (scan customer c) (= c.name "Ada")) c market (bought) out - p inner)
         p product@v1 cosine (vec float32 8 "...") 10 s)
```

*The ten products Ada bought that are nearest to a query vector.*

```java
// the chunks of one document (Chunk.doc walked backwards), within a distance of q, nearest first
t.query(Query.from(Doc_.TYPE).where(Doc_.title.eq("Rudders"))
        .hopIn(Kb_.of)
        .where(DocV1_.SPACE.similarity(ScoreMode.L2, q).lt(1.5))
        .orderBy(DocV1_.SPACE.similarity(ScoreMode.L2, q).asc())
        .limit(3));
```

Order matters: a `where` before `nearest` filters what it searches, and one after it filters its *k* results.

## Plans and audit records

`Txn.explain(rel)` answers the physical plan the engine would run, as data: access paths, the indexes and adjacency
paths chosen, and whether a vector search is flat or HNSW. Every `Result` carries an `AuditRecord` of the plan as run,
the snapshot, rows touched per step and timings.

## The IR's text form

The full grammar is in the Javadoc of `IrText` ([knowledge-expr](../knowledge-expr/src/main/java/dev/vexelray/knowledge/expr/IrText.java)).
In short:

| Kind | Forms |
|---|---|
| Expressions | literals, `p.age`, `= != < <= > >=`, `and or not is-null`, `+ - * / % neg cast`, `starts-with`, `in`, `get` (JSON) |
| Relations | `scan under with without filter project join follow group sort limit fetch` |
| Traversals | `expand reach distinct` |
| Vectors | `vec`, `similarity`, `nearest` |

## Not supported yet

- SQL text, JDBC and the Postgres wire protocol.
- Subqueries, CTEs, window functions, `UNION`.
- Set-based writes (`UPDATE ... WHERE`): writes are `put` and `delete` per entity in a transaction.
- Shortest paths, path enumeration and pattern matching.
- A traversal step whose labels reach more than one node type.
- Typed grouping and tuple results (`groupBy(...).select(...)`).

See the [roadmap](roadmap.md).
