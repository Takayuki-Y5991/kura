# Issue 27: Kura on PostgreSQL storage

Status: the author asked for this on 2026-12-13 ("B", together with the preparation for
publishing), and with it allowed the two additions named in issue 26: a PostgreSQL
container (the official `postgres` image, used only by the Docker files) and the
PostgreSQL JDBC driver (`org.postgresql/postgresql`, on the `:pro` classpath only). The
purpose and goals below are the assistant's reading of that request. Built and checked on
2026-12-13 (Means and Result, below); accepted by the author on 2026-12-13. Stage 2's exit is
met (PRODUCT.md); the plan of issue 26 with its diagram and evidence is in commit
`143738f`.

## Purpose

Whoever reads "the production storage named for Kura is PostgreSQL" can trust it,
because it has been run: issue 26 made the storage's address a matter of configuration
and said plainly that PostgreSQL had not been tried. An address, a driver and a
transactor's settings are the kind of thing that only shows its faults when run.

## Goals (each checked by running it; the default `-M:test` and `-M:test:pro` stay as they are)

1. One command starts PostgreSQL and a transactor that stores in it, beside the dev
   transactor and without changing it: its own compose file or profile, its own ports
   and volume, versions pinned.
2. The whole test suite passes on that storage through a configuration that names it by
   `:uri` (`-J-Dkura.config=<name> -M:test:pro`), and leaves no database behind.
3. A kept store on it: the `tenant` command creates a tenant, the service answers, and
   after PostgreSQL, the transactor and the service have each been restarted the
   answers are the same.
4. Backup and restore of one tenant's database on that storage, with the same answers
   after the restore into an emptied storage.
5. The password question left open in issue 26 is answered by trying: which characters
   a PostgreSQL password may hold in the address, raw and encoded, and what Kura does
   with one it cannot carry. No password is printed in any failure tried (a wrong
   password, PostgreSQL stopped, the transactor stopped), the libraries' own logging
   included; where one is, it is fixed or named.
6. How long the first call takes when the storage cannot be reached, and whether the
   time bound left as a `shortcut:` is now needed.
7. "Running Kura" says what was run, on which versions and when, replaces "has not been
   run" with what is true, and keeps a "not tried" list (a managed PostgreSQL, a standby
   transactor, more than one Kura process).

## Not in this issue

- A managed PostgreSQL service, TLS between the parts, a standby transactor.
- Performance on PostgreSQL storage, beyond noting the test suite's duration.
- Making PostgreSQL the default for development or for the tests.
- Changes to the core, the port or the HTTP adapter. If the Pro adapter needs more than
  a small change, the work stops for a structure review first.

## Means

Only the two additions allowed: `postgres:18.7-trixie` (18 is the newest major older than
the driver; 19.0 came out after 42.7.11 of April 2026) in `docker/sql.yaml`, and
`org.postgresql/postgresql` 42.7.11 in the `:pro` alias itself, the version the transactor
ships in its `lib/`. In `:pro` rather than an alias of its own, so the production command
(`-M:pro:service`) reaches PostgreSQL as it is; the dev configurations never load it.

```mermaid
flowchart LR
  P["Kura peer, -M:pro<br/>com.datomic/peer 1.0.7745<br/>+ org.postgresql/postgresql 42.7.11 (new)"]
  subgraph current ["unchanged"]
    C1["config/pro.edn, pro-kept.edn<br/>:host :port :password"] --> TD["kura-transactor<br/>docker/compose.yaml<br/>127.0.0.1:4334-4336"]
    TD --> H2[("dev storage, H2<br/>volume kura_kura-datomic-data")]
  end
  subgraph new ["new in issue 27"]
    C2["config/pro-sql.edn (:fresh, tests)<br/>config/pro-sql-kept.edn (kura-kept-)<br/>:uri datomic:sql://*?jdbc:postgresql://localhost:5433/..."] --> PG[("kura-postgres, postgres:18.7-trixie<br/>127.0.0.1:5433<br/>volume kura-sql_kura-postgres-data")]
    C2 -.transactor's address, read from storage.-> TS["kura-transactor-sql<br/>same image, sql-transactor.properties<br/>127.0.0.1:4337, restart: on-failure"]
    TS -->|"postgres:5432, inside Docker"| PG
    I["postgres-datomic.sql<br/>(Datomic's bin/sql/postgres-*.sql)"] -.on an empty volume.-> PG
    D["durability.sh sql"] -.backup-db, restore-db<br/>volume kura-sql_kura-sql-backup.-> TS
  end
  P --> C1
  P --> C2
```

## Result (accepted by the author on 2026-12-13)

1. `docker compose -f docker/sql.yaml up -d --build` starts `kura-postgres` (127.0.0.1:5433)
   and `kura-transactor-sql` (127.0.0.1:4337) with their own volumes; `compose.yaml`, its
   properties and volume are unchanged. Found: the transactor exits when PostgreSQL goes
   away ("Heartbeat failed"), so the file restarts it (`restart: on-failure`); it was
   back about 30 s after PostgreSQL. After a (re)start it refuses new peers for about 10 s
   past "System started" (measured: refused at 0 to 9.1 s, connected at 10.3 s).
2. `clojure -J-Dkura.config=pro-sql -M:test:pro`: 164 tests, 2278 assertions, 0 failures,
   104 s (103 and 120 s in earlier runs); on dev storage 339 s (323 s before this
   issue's changes, at `29396e9`); no database left (listed after). The one test added
   (a raw `#` refused) makes 2279 on Pro; the test against an unreachable PostgreSQL adds
   about 10 s of the peer's retries to each Pro run. Tests changed so
   the Pro checks run on any `pro*` configuration and use the configured address and
   password; the "No suitable driver" test became "PostgreSQL not reached".
3. Kept store (`config/pro-sql-kept.edn`), with the dev Hydra and token hook as README.md
   walks it: `tenant fern` created (exit 0; again, "already exists"), rules, a sign-up,
   `owed` 3,410 yen; the same answers (owed, and the sign-up sent again under its key)
   after restarting PostgreSQL (the first request took 3.3 s, none failed), then the
   transactor, then the service. A service started within 10 s of the transactor's
   restart stopped with one line (finding of goal 1); 15 s later it started.
4. `docker/durability.sh sql` (the dev script, parameterised): the story recorded, the
   same answers after a restart, backup-db, the PostgreSQL volume removed, restore-db
   into a new name: "SAME answers 28 questions". The storage then holds only the restored
   database.
5. With a throwaway role, a password holding `& # % + @ : / ? = ; ' " \ ! $ ~ *` or a space,
   one at a time and all at once: percent-encoded once, all connect; twice, none; raw,
   `&` `%` `+` fail authentication and `#` gives `No suitable driver`, the rest pass.
   Kura now refuses a `:uri` with a raw `#` at start (one line, one test); the rule
   "encode once" is in README.md. Failures captured to files and grepped for every form
   of the passwords used (raw, encoded, cut): wrong password, PostgreSQL stopped (at start
   and while running), transactor stopped, unknown host, a host that never answers, the
   transactor's and PostgreSQL's logs: none printed. The JDBC pool logs through
   `java.util.logging` on stderr, without the URL or password.
6. First call with storage unreachable, the tenant command (JVM start about 4 s
   included): refused, unknown host or wrong password 13 s (about 9 s of the peer's
   retries, 22 stack traces on stderr), then one line, exit 1; a host that never answers
   53 s, 15 s with `connectTimeout=2` in the `:uri`; the transactor stopped 4 s. While
   running, each request during a PostgreSQL stop took 10.5 s and failed. No bound built:
   the driver's `connectTimeout` covers the long case by configuration, and the rest is
   the peer's retry; the `shortcut:` in `datomic_pro.clj` now says so.
7. README.md "Running Kura", ARCHITECTURE.md, PRODUCT.md and the sample configuration no
   longer say PostgreSQL has not been run; "Not tried" keeps a managed PostgreSQL, TLS, a
   standby transactor, other majors and more than one Kura process.
