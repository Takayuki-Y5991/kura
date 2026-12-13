# Issue 26: how the service is placed

Status: purpose and goals agreed by the author on 2026-12-13; the prototype's structure
approved on 2026-12-13; built and checked (Result, below), accepted by the author on 2026-12-13.
It is the third issue toward the stage 2 exit (PRODUCT.md, "Stage 2 exit",
condition 3). Issues 1 to 25 are done; their conclusions are in ARCHITECTURE.md and
PRODUCT.md, and the plan of issue 25 with its diagram and evidence is in commit
`27e76d3`.

## Purpose

Whoever puts Kura into service can do it from the documents and a configuration file,
without reading or changing the code. Today four things stand in the way: the Pro
adapter can only build the address of dev storage (`datomic:dev://host:port/...`), so
the storage ARCHITECTURE.md already names for production (PostgreSQL) cannot be
configured; a password containing `&` or `#` breaks that address; a password is hidden
from errors only where it is printed as `password=...`; and the two commands an operator
runs (`serve`, `tenant`) live under `demo/`, beside the dev data. And nothing says in
one place how the service is meant to sit: where TLS ends, how many processes, what is
backed up and how.

## Goals (each checked by `clojure -M:test` in `kura/`, and by `-M:test:pro`)

1. The Pro adapter takes the storage's address from the configuration, so storage other
   than the dev transactor's is a change of configuration, not of code. The dev
   configurations (`pro.edn`, `pro-kept.edn`) work as before.
2. A password with characters that mean something in an address (`&`, `#`, `%`, space)
   either connects, or is refused at start with one plain line that says what to do.
   Never a connection attempt with a cut-off password. Checked against a real transactor.
3. No error, record or log shows a secret from the configuration, in whatever form it is
   printed, not only as `password=...`. Checked by making the store fail with the secret
   in several forms.
4. `serve` and `tenant` start from `src/`, with no dev data and no dev token hook on
   their path; `demo/` keeps the story, the dev data and the hook. The boundary test
   says what the new entry point may know.
5. A sample production configuration is in the repository: secrets from the
   environment, a kept store, no dev data, no dev hook, a real issuer's address to fill
   in. Starting it without its environment variables is one plain line, not a stack
   trace.
6. One section a new operator reads first, "Running Kura": TLS ends at a proxy in front;
   one Kura process per store and why; the storage (PostgreSQL) and how its address is
   written; backup and restore, per tenant database; creating a tenant; running the
   `tenant` command with the service's own version; and what has not been tried.

## Not in this issue

- Running Kura on PostgreSQL storage here (decided below).
- A container image or deployment files for Kura itself; a proxy's configuration.
- More than one Kura process on a store; scheduled backups; monitoring.
- An issuer other than the dev Hydra (the sample only leaves the place to name one).
- The whole-cycle walk on `-M:serve:pro` (condition 4, the next issue).

## Decided

- PostgreSQL storage (author, 2026-12-13): not run in this issue, and written as not tried.
  No PostgreSQL container, no JDBC driver, no new dependency. The address is configurable
  (goal 1) and proven on dev storage only; "Running Kura" says PostgreSQL storage has not
  been run. Running it is one more issue with those two additions.
- After the prototype (author, 2026-12-13, all four as proposed):
  1. Two configuration shapes for Pro stay: `:uri`, or `:host :port :password`.
  2. A `:service` alias with `src/` alone; production is
     `clojure -J-Dkura.config=production -M:pro:service`.
  3. The sample stays `config/production.sample.edn`, copied to `config/production.edn`,
     which git ignores.
  4. No time bound on `:uri`'s first call; the `shortcut:` note stays.

## Means

```mermaid
flowchart LR
  subgraph src [src/: what -M:service and -M:tenant have on their path]
    SV["kura.service (new, from demo's kura.system): read the configuration with the secret readers, start keys, halt at JVM exit, -main of the service"]
    NT["kura.new-tenant (moved from demo/): -main of the tenant command"]
    PRO["kura.adapter.datomic-pro: the store's address, :uri or :host :port :password; a password the dev address cannot carry refused at start"]
    HIDE["kura.adapter.datomic-pro hiding-password: every form of each configured secret hidden in the printed chain (was: password=... only)"]
  end
  subgraph demo [demo/: on the path of -M:serve, -M:demo and the tests only]
    SYS["kura.system (slimmed): tenants and ledger, the tests' and demo's fixture"]
    DEMO["kura.demo: story, :kura.demo/tenants dev data"]
    HOOK["kura.token-hook"]
  end
  subgraph config [config/]
    DEV["local.edn, pro.edn, pro-kept.edn: unchanged"]
    PRD["production.sample.edn (new): :uri from KURA_DATOMIC_URI, kept prefix, issuer placeholders, no dev keys"]
  end
  NT --> SV
  SYS --> SV
  SV -.loads the keys a file names.-> PRO
  SV -.only when a dev file names them, with demo/ on the path.-> DEMO
  SV -.-> HOOK
  PRO --> HIDE
  DEV -.-> SV
  PRD -.-> SV
  T[tests] --> SYS
  T -.2 call sites: config, readers.-> SV
```

Aliases: `:serve` = `src/` + `demo/`, main `kura.service`; `:service` = `src/` alone, main
`kura.service`; `:tenant` = `src/` alone, main `kura.new-tenant`. Under `:service` a dev
configuration stops with one line, `No such namespace: kura.demo`, exit 1 (local.edn, and
pro.edn with the transactor up); with the transactor down, the store's line comes first.
`:tenant` starts only the store, so it runs under any file: under local.edn and pro.edn it
refuses the store that does not last, one line, exit 1.

Where one purpose is still scattered, accepted as built:

- `kura.service/tenants` serves the `tenant` command and, with overrides merged into every
  key, the tests.
- "An unreachable store" is answered in two places: a socket check for the dev shape, the
  first peer call for `:uri`.
- Keeping secrets out of prints is in three places: the char-array readers
  (`kura.service`), the secret set and `hiding-password` (Pro adapter), and what the HTTP
  adapter prints on a 500.

## Result (accepted by the author on 2026-12-13)

`clojure -M:test`: 164 tests, 2240 assertions, 0 failures, exit 0. `clojure -M:test:pro`: 164 tests, 2278 assertions, 0 failures, exit 0. Before this issue
160 tests, 2234 assertions on Local.

1. The address from the configuration. `:uri` is Datomic's listing address with `*` for
   the database name (checked in the `connect` and `get-database-names` docstrings of
   the peer jar 1.0.7745). `a-store-is-named-by-its-whole-address` runs a store from a
   `datomic:dev` `:uri` and refuses one without `*` or beside `:host`; pro.edn and
   pro-kept.edn are unchanged and the whole Pro run passes on them. **Proven on dev storage
   only**: an sql address was tried only as far as "No suitable driver".
2. A password the address cannot carry. A second transactor (`kura-transactor-pwtest`,
   removed) had a password with `&`, `#`, `%` and a space; no form connected: raw, the URI
   fails Java's parse and its message quotes the whole URI; `+` or `%xx` reaches storage
   still encoded ("Wrong user name or password"); `%20` fails the parse after Datomic
   decodes once; double encoding arrives encoded. So the dev shape refuses at start, before
   any connection, a password outside `A-Z a-z 0-9 - . _ ~`, in one line
   (`a-password-the-dev-address-cannot-carry-is-refused-before-any-connection`). **Holds
   fully for the dev shape only**: with `:uri` the encoding is the operator's, and how the
   PostgreSQL driver reads an encoded password has not been tried.
3. Secrets in any printed form. `a-secret-is-hidden-in-whatever-form-it-is-printed`: a
   store failing at start with the secret written encoded and raw in the address, a
   storage with no driver, and errors naming the secret raw, `+`-encoded and
   `%20`-encoded in a message, in ex-data and in a cause, without `password=` before it;
   no assertion prints what it compares. Mutation check: dropping the encoded forms fails 3
   assertions, dropping the decoded form fails 6. The first version of the test passed
   the first mutation, because a secret cut at `&` had registered a two-letter prefix that hid
   everything; the rewritten test caught a real gap (a secret written with `+` was not
   hidden in its `%20` form), fixed in `forms`. **Holes**: logging through
   `java.util.logging` (Datomic's JDBC pool printed connection failures to stderr, none
   with a secret in the cases tried), a cut-off piece of a secret without `password=`
   before it, peer calls outside `hiding-password`, a very short secret hidden wherever
   its characters appear.
4. `serve` and `tenant` from `src/`. `the-service-starts-from-src-alone` (boundary test):
   both entry points are under `src/`, nothing there requires a namespace of `demo/` or
   `test/`, `kura.service` requires Integrant only and `kura.new-tenant` the core and
   `kura.service` only. `clojure -Spath` of `:service` and `:tenant` holds no `demo`.
   Test call sites changed: 2, and one require. `clojure -M:serve` served by hand (401 with
   no token, 404 on an unknown path) and was stopped.
5. `config/production.sample.edn`: `:uri` from `KURA_DATOMIC_URI`, prefix `kura-`, the
   issuer to fill in, no dev data or hook (the boundary test checks the last two and that
   no secret is written in it). Without the variable: one line, `The environment variable
   KURA_DATOMIC_URI is not set; the configuration reads a secret from it`, exit 1.
6. "Running Kura" in README.md, linked from ARCHITECTURE.md: TLS at a proxy, one process
   per store and why, the storage (PostgreSQL named, not run), the address with `*`, the
   dev password rule, backup and restore per tenant database, creating a tenant, the same
   version for `tenant`, the three commands, and what has not been tried.
