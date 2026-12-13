# Pro test runs without an ever-growing dev volume

Status: (b) and (d) done, measured, awaiting the author's acceptance (2026-12-14). Not
committed. See "Choice and result" at the end.

## Purpose

A developer can run the Pro tests (`clojure -M:test:pro`) as often as they like without the
dev transactor's volume (`kura_kura-datomic-data`) growing without bound or collecting
leftover databases.

## Where the databases come from and go

- `config/pro.edn` asks for `:prefix :fresh`. Every `kura.system/tenants` (demo/) starts a new
  Integrant system through `kura.service/tenants`; the adapter's `ig/init-key ::tenants`
  (`src/kura/adapter/datomic_pro.clj`) makes a new prefix `kura-<uuid>-` for it. A database
  is made per tenant by `Tenants/create!` (`creating-…` then renamed into the prefix);
  `kura.system/ledger` makes one, tenant `default`.
- They are deleted only by `ig/halt-key! ::tenants`: every database whose name holds the
  prefix, one `delete-database` after another. Halt is called only by the shutdown hook in
  `kura.service` (over every system started in the JVM), or after a failed start.
- No test halts what it started: there is no `use-fixtures` in `test/`. So every store lives
  until JVM exit, and the whole run's databases are deleted after the summary line.
- Where the ~680 come from (database count from a read-only watcher, by namespace):
  `answer-key-test` 258 and `ledger-properties-test` ~236, one ledger per seed (250 random +
  3 scripted) each, and both load the same story per seed; `core-test` ~80;
  `adapter.http-test` ~56; `adapter.datomic-test` ~20; the rest ~30. Peak 680–688 per run.

## Measurements

Dev transactor from an empty volume, 2026-12-13. `h2` is `data/db/datomic.mv.db` in the
container; `dbs` are names listed through the peer after the run. Every run: 192 tests,
2663 assertions, 0 failures, exit 0. gc is `bin/datomic gc-deleted-dbs
datomic:dev://localhost:4334/?password=…` (exit 0, 26–28 s for ~1380 deleted databases,
~11 s for ~690).

| Step | h2 | Δ | dbs left |
|---|---|---|---|
| transactor started, empty volume | 32 KB | | 0 |
| run 1 | 207 MB | +207 MB | 0 |
| run 2 | 625 MB | +419 MB | 0 |
| gc (runs 1–2, 1379 dbs), settled | 1033 MB | +408 MB | 0 |
| run 3 | 1043 MB | +10 MB | 0 |
| run 4, no gc before | 1448 MB | +406 MB | 0 |
| gc (runs 3–4), settled | 1834 MB | +386 MB | 0 |
| run 5, then gc | 1905 → 2052 MB | +71, +146 | 0 |
| run 6, then gc | 2170 → 2304 MB | +118, +135 | 0 |
| run 7, then gc | 2411 → 2550 MB | +106, +139 | 0 |
| transactor stopped (H2 closed) | 2550 MB | 0 | |

- Without gc the file grows ~410 MB per run, linearly (55 GB is ~130 runs).
- gc removes the deleted databases' storage, but writing that removal grows the file
  too; the next run reuses part of what it frees. With gc after every run the file still
  grows ~250 MB per run. gc halves the growth; it does not bound it.
- H2 never gave space back: not idle, not after gc, not when the transactor stopped.
  Shrinking would need H2's own compaction (`SHUTDOWN COMPACT`, offline), not applied.
  Datomic's documentation recommends deleting the underlying storage in development and
  testing, and `gc-deleted-dbs` for production, where that cannot be done.
- A clean run leaves zero databases. The end-of-run deletion (summary line to JVM exit)
  took 9.8, 12.7, 10.1, 13.6, 11.1, 14.0, 17.3 s, about 55 databases a second; whole runs
  88–122 s. Stopping the transactor inside that window is what left today's 809 behind.

## Options

(a) Halt each test's stores when the test ends (an `:each` fixture in the 13 integration
namespaces that call `kura.system`, and in `ledger-properties-test`, which starts stores
through answer-key's `load!`, plus a way to halt "the systems started since": a few lines
in `kura.system`, demo/, reading `kura.service`'s systems, or a public function there in
src/). Protects against leftovers from a cut-short run (at most one test's databases) and
removes the 10–17 s exit window. Does not reduce growth: the same databases are made and
deleted. Peak alive drops to ~253, since answer-key and ledger-properties each make theirs
in one test. Risks: every namespace must carry the fixture; a test that keeps a store past
its own end (`core-test`'s `shared` delay, used by one property) must not be halted early.

(b) Fewer databases. Store sharing does not help: a database is per tenant, and each test
needs its own tenant-wide rules. The one real saving: `answer-key-test` and
`ledger-properties-test` load the same 253 stories; memoizing `load!` (tests only, ~2 lines)
makes 253 fewer databases a run (~37%, so ~37% less growth and exit deletion, and ~15 s
less run time, estimated, not measured). After loading, both only read. Risk: the two
namespaces share ledgers; nothing writes after load today.

(c) A cleanup command for leftovers plus gc. Names cannot tell a stale `kura-<uuid>-`
database from a live one: `-M:serve:pro` also uses `config/pro.edn`, so a running service's
databases have the same form, as does a test run beside it. Only safe by hand when no other
Kura JVM uses the transactor. `kura-kept-…` and `kura-durability-…` do not match the form.
gc then only halves growth (above). Never at start, automatically.

(d) Empty the dev volume now and then, documented in the README: after every test JVM has
exited, `docker compose -f docker/compose.yaml down`, `docker volume rm
kura_kura-datomic-data`, `up -d`. Reclaims everything, leftovers included, in seconds; what
`docker/durability.sh` already does. Deletes the kept store (`kura-kept-…`) and durability
databases on the dev transactor; the backup volume is separate and stays. Docs only.

(e) README only: Pro test runs grow the dev volume ~400 MB each and it never shrinks; wait
for the test JVM to exit before stopping the transactor.

## Recommendation

(d) + (e), with (b). README only for (d) and (e) (~6 lines beside the Pro test commands);
(b) is ~2 lines in `kura.answer-key-test`. Growth is bounded by how often the volume is
emptied (~410 MB a run without, ~260 MB with (b)), leftovers go with it, and no code can
delete another process's databases. gc-deleted-dbs is not recommended: 11–28 s a time for
half the growth. (a) only if cut-short runs keep happening after the README warning: it
fixes leftovers, not size.

## Open questions for the author

1. (d) deletes `kura-kept-…` on the dev transactor. Is anything kept there worth a
   `backup-db` first, or is the dev volume disposable?
2. Take (b)? It couples two test namespaces through one memoized function.
3. PostgreSQL storage (`docker/sql.yaml`, `-J-Dkura.config=pro-sql`) makes the same
   databases; not measured here. Same treatment (empty its volume), or measure it first?
4. A threshold for (d) in the README ("when the volume passes N GB", checked with
   `docker system df -v`), or "every so often"?

## Choice and result

The author (2026-12-14): (b) and (d); not (a), not (c), no gc. Everything on the dev
transactor is disposable, `kura-kept-…` included, and the README says so.

Done:

- (b) `kura.answer-key-test/load!` is memoized: one ledger per story, shared with
  `kura.ledger-properties-test` (+12 −10 lines, mostly the body re-indented under
  `memoize`; tests only, nothing under `src/`). After loading, both only read: `adjustment` (`core/owed-as-known`, `port/knowledge`) and
  `read-back`, which calls it. Each seed is still its own assertion with its own message.
- (d) README, "Try it": growth per run, how to see the volume's size, the three commands
  to empty it, what that deletes (everything on the dev transactor, `kura-kept-…` and
  `docker/durability.sh`'s leftovers included) and keeps (backup volume, PostgreSQL), and
  the stop-before-exit warning. Fixed: "deleted at the end" → "deleted as the JVM exits",
  and the stale 339 s → 70–85 s. One clause in `docs/walkthrough.md` (the kept store goes
  with the volume), one sentence in ARCHITECTURE.md (storage not given back), a Decision
  record line in PRODUCT.md.

Measured 2026-12-14 on the existing dev volume (2.55 GB, not emptied), with (b):

| | before (2026-12-13) | after |
|---|---|---|
| `clojure -M:test` | 192 tests, 2624 assertions, 0 failures | same, 33 s |
| each namespace alone (`-n`) | | 1 test, 253 assertions, 0 failures, each |
| `clojure -M:test:pro` | 192 tests, 2663 assertions, 0 failures | same, 3 runs |
| databases at peak | 680–688 | 435, 435, 435 |
| h2 growth per run | ~410 MB | +5, +124, +255 MB |
| whole run | 88–122 s | 69, 76, 83 s |
| summary line to JVM exit | 9.8–17.3 s | 4.0, 7.1, 7.9 s |

- Runs 1 and 2 reused space freed by the gc of 2026-12-13 (as run 3 did then, +10 MB);
  run 3, with none left, is the figure: ~255 MB a run, ~37% less, as estimated. A third
  run was added to get it. h2 2549583872 → 2933399552 bytes; the volume 2.948 GB.
- The transactor was stopped after each test JVM had exited. `kura-transactor-sql`
  (`docker/sql.yaml`) was found restarting on its own (`restart: on-failure`, PostgreSQL
  stopped); not touched.
- Not measured: PostgreSQL storage (open question 3).
