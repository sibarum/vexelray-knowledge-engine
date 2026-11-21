# Working in this repo

`vexelray-knowledge-engine` is a pure-Java distributed database: relational, graph and vector data in one MVCC row
store, with one transaction model. [docs/architecture.md](docs/architecture.md) is the design and decision record;
work is planned in slices under [docs/plans/](docs/plans/). Start a session by reading the current slice's plan.

## Rules that are easy to break

- **No reflection, no runtime discovery.** No `java.lang.reflect`, `Class.forName`, `ServiceLoader` or proxies in
  main code. Every deployable builds with `native-image` and empty reachability config. Codecs are hand-written or
  generated at compile time.
- **Libraries own no threads.** Outside `knowledge-testkit` (and later the daemon modules), nothing constructs a
  `Thread`, an executor or a timer. Long-running work is an object with a step method; `vexelray-runtime` daemons
  will host it. The architecture guards enforce both rules.
- **The outside is behind interfaces:** files (`FileIO`), physical time (`PhysicalClock`), randomness (`Entropy`).
  Crash and concurrency tests depend on it.
- **Every file format is versioned and checksummed.**
- **An open question is decided by the author, not by the code.** Slice plans record provisional defaults; changing
  one means updating architecture.md §17.

## Proofs

[proofs/](proofs/README.md) is a Lean 4 + Mathlib Lake project, outside the Maven build: an executable model of the
commit protocol, with its safety, liveness and clock proofs. A protocol change is proved there before it is built.
Build from `proofs/` with `lake exe cache get`, `lake build`, then `lake env lean AxiomCheck.lean`; no `sorry`.

## The siblings

Sibling checkouts under `C:/Users/User/Documents/GitHub/`, all the author's own and modifiable. A cross-repo change
needs the dependency `mvn install`ed to the local `.m2` first.

| Repo | Why it matters here |
|---|---|
| **vexelray-runtime** | What the engine is built on: daemons, lifecycle hooks, portable-daemon rules, runtimes spawning runtimes. Its `docs/plans/clean-slate.md` §2.4–§2.7 and R6 are about this engine. Not a dependency until slice R. |
| **atchung** | The typed bus; also `elektroq`, the wire between runtimes. |
| **intrabuf** | Compile-time serialization; the engine's protocol messages will be intrabuf records. |
| **vexelray-gui** | Its automation port (`vexelray-gui-automation`) and inspector link are mostly GUI-free and are the candidate diagnostics link for the engine, so ottermate and the Inspector could attach to it. Splitting them out is not started. |

## Git

Work on `develop`; `main` is for releases. Check `git branch --show-current` before committing.
