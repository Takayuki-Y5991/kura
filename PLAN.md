# Issue 15: production storage for stage 2

Status: done; result and the verdict on the eighth hypothesis accepted by the author on
2026-12-11. Next issue not chosen. Purpose and goals agreed on
2026-12-11; option C (Datomic Pro, peer API, dev storage, transactor in Docker) and
Integrant now, both chosen by the author the same day. Issues 1
to 14 are done; their conclusions are in ARCHITECTURE.md and PRODUCT.md.

## Purpose

Before any HTTP code exists, the author knows which storage the service will run on
and has seen the ledger work on it: the data survives a restart, it can be backed up
and restored, and the core did not have to change. This is the first step of stage 2
named in PRODUCT.md, and the first real test of the port built in issue 12.

## Goals (each checked by a command in `kura/`)

1. The storage is chosen and the reasons are written in ARCHITECTURE.md, with the
   options compared from Datomic's official documentation (at least: Datomic Local
   on disk; Datomic Pro through the client API; Datomic Pro through the peer API),
   including what each costs to run and how tenants could be kept apart on it.
2. `test/integration` runs a second time, unchanged, against the chosen storage in
   Docker, with one command. `clojure -M:test` still uses Datomic Local in memory
   and needs no Docker.
3. Restart: facts are recorded, the storage is stopped and started, and the same
   questions give the same answers, including "as known on" an earlier date.
4. Backup and restore are each one documented command, run once: restore into an
   empty storage and get the same answers. (Owed since export and import were
   dropped on 2026-12-05.)
5. Eighth hypothesis, written in PRODUCT.md and read by the author: the port holds,
   that is, `kura.core`, `kura.core.owed` and `kura.port` do not change for the new
   storage. Whatever had to change outside the adapter is listed with the reason.

## Not in this issue

- HTTP, tenants, authentication. Integrant only chooses and starts the storage
  (author, 2026-12-11). Tenant separation is compared in goal 1 but not built.
- Splitting `kura.adapter.datomic` into common, Local and Pro parts; it waits for
  the stage 2 wiring (author, 2026-12-11).
- Cloud deployment, running the Docker tests in CI, time zones, a real clock.
- Migrating data from Datomic Local; stage 1 data regenerates from its seeds.

## Means (as built)

```mermaid
flowchart LR
  T[tests, demo] -->|system/ledger| S[kura.system, in demo/]
  S -->|reads| F[config/local.edn, or config/pro.edn under :pro]
  S -->|ig/load-namespaces, ig/init| L
  S -->|ig/load-namespaces, ig/init| R
  T --> A[kura.core] --> P{{kura.port}}
  P -.implemented by.-> L[kura.adapter.datomic: schema, readers, writes, Api protocol]
  L -->|Api default: client API| D[(Datomic Local, in memory)]
  R[kura.adapter.datomic-pro] -.extends the Api of.-> L
  R -->|peer API| X[transactor in Docker, dev storage]
  X --> V[(Docker volumes: data, backup)]
```

- `kura.adapter.datomic`: its Datomic calls go through the protocol `Api` (current
  database, transact, query, as-of), whose default is the client API. Its
  `ig/init-key` starts a fresh in-memory ledger.
- `kura.adapter.datomic-pro`: the four calls on the peer API. Its `ig/init-key`
  first checks the transactor's port with a one-second timeout, then opens the
  named database or, with `:db-name :fresh`, a new `kura-<uuid>` one that its
  `halt-key!` deletes.
- `config/local.edn`, `config/pro.edn`: one ledger key each. The Pro one holds the
  host, port and dev-only password.
- `kura.system` (in `demo/`, so both the tests and the demo reach it): reads the
  file the system property `kura.config` names (default `local`; the `:pro` alias
  sets `pro`), loads only the namespaces it names, starts the system and halts every
  system it started at JVM exit. If the ledger cannot start, it prints the reason
  in one line and exits.
- `docker/`: Dockerfile from the official zip with a pinned SHA-256, compose file
  with one transactor and two volumes, its properties, and `durability.sh`.
- `deps.edn`: Integrant 1.0.1; alias `:pro` adds `com.datomic/peer` 1.0.7745.

## Goals, how each is met

1. ARCHITECTURE.md, "Storage": options A, B and C compared from the official
   documentation, with cost and tenants; C chosen.
2. `docker compose -f docker/compose.yaml up -d --build`, then
   `clojure -M:test:pro`: 67 tests, 1431 assertions, 0 failures, the same as
   `clojure -M:test` with Docker stopped. The test files changed one line each, to
   get their ledger from `kura.system`; no test changed what it checks. A Pro run
   leaves no database behind (listed before and after with
   `datomic.api/get-database-names`).
3. and 4. `docker/durability.sh`: records the demo's story, then 28 answers (4
   periods as known on 7 dates) are the same after `docker compose restart`, and
   after `backup-db`, deleting the storage volume and `restore-db` into a new name.
   The two commands are in ARCHITECTURE.md, "Critical points".
5. PRODUCT.md, the eighth hypothesis, verdict accepted by the author.
   `git diff -- src/kura/core.clj src/kura/core/owed.clj src/kura/port.clj` is empty.
