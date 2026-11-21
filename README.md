# VexelRay Knowledge Engine

A pure-Java, distributed database for **relational**, **graph** and **vector** data behind one transaction model.
Native-image first, no reflection. Graph structure and vectors are indexes over rows, so a row and every structure
built from it change in one atomic commit. Built as a network of portable daemons on `vexelray-runtime`.

- [docs/architecture.md](docs/architecture.md): the design and the decision record.
- [docs/plans/slice-1-single-node-core.md](docs/plans/slice-1-single-node-core.md): the first slice, ready to start.
- [proofs/](proofs/README.md): Lean proofs of the commit protocol and clock bounds, and an executable model of it.

## Status

Design agreed; no code yet. Slice 1 (the single-node core: storage, MVCC, transactions, secondary indexes) is next.

## Build

Not yet buildable. Slice 1's first step (S0) creates the Maven build. It will need JDK 25 (GraalVM for `-Pnative`)
and Maven 3.9.
