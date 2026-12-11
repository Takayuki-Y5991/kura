# Issue 15: production storage for stage 2

Status: purpose and goals agreed by the author on 2026-12-11. Storage options are being
compared; means not chosen; nothing is built. Issues 1 to 14 are done; their conclusions are in
ARCHITECTURE.md and PRODUCT.md.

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

- HTTP, tenants, authentication, Integrant wiring. Tenant separation is compared in
  goal 1 but not built.
- Cloud deployment, running the Docker tests in CI, time zones, a real clock.
- Migrating data from Datomic Local; stage 1 data regenerates from its seeds.

## Means

To be written after the options are compared and a throwaway prototype runs.
