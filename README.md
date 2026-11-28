# VexelRay Knowledge Engine

A pure-Java, distributed database for **relational**, **graph** and **vector** data behind one transaction model.
Native-image first, no reflection. Graph structure and vectors are indexes over rows, so a row and every structure
built from it change in one atomic commit. Built as a network of portable daemons on `vexelray-runtime`.

- [docs/architecture.md](docs/architecture.md): the design and the decision record.
- [docs/plans/slice-1-single-node-core.md](docs/plans/slice-1-single-node-core.md): the first slice, ready to start.
- [proofs/](proofs/README.md): Lean proofs of the commit protocol and clock bounds, and an executable model of it.

## Status

Slice 1 (the single-node core: storage, MVCC, transactions, secondary indexes) is under way. S0, the skeleton, is
done: every module of the slice exists (empty for now), with the architecture guards and a native build.

## Build

JDK 25 (GraalVM for `-Pnative`) and Maven 3.9.

```
mvn verify              # every module's tests and the architecture guards
mvn -Pnative verify     # also builds knowledge-acceptance as a native binary and runs it
```
