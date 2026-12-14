# Kura architecture

Structure reviewed by the author on 2026-12-03; ports and adapters built and agreed
on 2026-12-05. Covers stage 1 (core ledger), the port in front of it, the storage
chosen for stage 2 in issue 15 (2026-12-11), the one read-only HTTP route of
issue 16 (2026-12-12), tenants as a database each (issue 17, 2026-12-12), and
authentication by an OAuth 2.0 access token (issue 18, 2026-12-12). How the service is
placed (issue 26, 2026-12-13): the operator's entry points in `src/`, the storage's address
from the configuration; what an operator reads first is "Running Kura" in README.md. The
operator's read-only page (2026-12-14), on billing arithmetic shared with the server
(`.cljc`), is under "The operator's page" below.

## Purpose and users

See PRODUCT.md. One local user; readers of the repository are the second audience.

## Overall structure

```mermaid
flowchart LR
  C["tests, demo"] -->|"create-tenant!, ledger-of, owed-as-known, on-record?, record!, issue!"| A["kura.core"]
  N["kura.new-tenant: the operator's command, a process of its own"] -->|"ledger-of, create-tenant!"| A
  N -->|"tenants: the store alone"| S["kura.service: reads the configuration and its secrets, starts and halts the keys; -main of the service"]
  X["kura.system, in demo/: the tests' and the demo's tenants and ledger"] --> S
  H["kura.adapter.http: Ring on Jetty, reitit, Cheshire; one JSON line per request to stdout"] -->|"check-scopes!, check-month!, check-later!, check-rule!, ledger-of, acting-as, on-record?, owed-as-known, sign-up!, record-later!, record-rule!, issue!, history; today and an id generator as arguments"| A
  W["HTTP client: a tenant's backend"] -->|"GET /customers/:id/owed, POST /customers, POST /customers/:id/facts, POST /customers/:id/issued, POST /rules, GET /customers/:id/history; Authorization: Bearer"| H
  H -->|"the token, to a function given by the config; back come the tenant, the scopes and the caller"| J["kura.adapter.jwt: Nimbus JOSE+JWT"]
  J -.->|"JWKS, fetched on the first token and cached"| I["OAuth 2.0 authorization server"]
  W -->|"client credentials grant"| I
  A -->|"plain maps"| O["kura.core.owed (.cljc): the same source on the JVM and in the browser"]
  A -->|"Ledger: knowledge, record!, record-issued!, issued-periods, alone, sign-up-under, record-sign-up!, acting-as, history, rule-history"| P{{"kura.port"}}
  Q["kura.adapter.schedule: the UTC clock, at start and hourly; a line per tenant to stdout"] -->|"tenant-names, open; today"| P
  Q -->|"renew!"| RN["kura.core.renewal: the renewal as data, its two actions"]
  RN -->|"run"| WF["kura.core.workflow: runs any workflow value"]
  RN -->|"acting-as, issue!"| A
  RN -->|"anchor-of, month-end"| CAL["kura.core.calendar (.cljc): days, month-end, anchor-of; LocalDate on the JVM, ISO strings in JavaScript"]
  O -->|"days-between"| CAL
  A -->|"anchor-of, month-end"| CAL
  B["kura.browser.operator (.cljs): the operator's page, in the browser; kura.browser.account: what it reads off a history"] -->|"GET /operator; then GET history and owed, Bearer"| H
  B -->|"its months"| CAL
  B -->|"the invoice again, from the reasons"| O
  B -->|"authorization code with PKCE"| I
  RN -->|"Ledger: customers, issued-periods, knowledge"| P
  RN -->|"its collection steps' actions"| CO["kura.core.collection: an attempt on record before the port is asked"]
  CO -->|"Ledger: collections, record-attempt!; Payments: charge!"| P
  P -.->|"Payments implemented by"| SP["kura.adapter.simulated-payments: answers as scripted, keeps each key's first answer"]
  A -->|"Tenants: tenant-names, open, create!"| P
  P -.->|"Ledger implemented by"| M["kura.adapter.datomic: schema, readers, writes, Api, a lock per connection"]
  P -.->|"Tenants implemented by"| L["kura.adapter.datomic-local"]
  P -.->|"Tenants implemented by"| R["kura.adapter.datomic-pro"]
  L -.->|"extends the Api of"| M
  R -.->|"extends the Api of"| M
  L -->|"client API, a database per tenant"| D[("Datomic Local, in memory")]
  R -->|"peer API, a database per tenant, at the configured address"| T[("Datomic Pro: transactors in Docker, on dev storage or on PostgreSQL")]
  O -->|"invoice and adjustment, with :because"| A
  F["config/local.edn, pro.edn, pro-kept.edn, pro-sql.edn, pro-sql-kept.edn, or production.edn from production.sample.edn"] -.->|"read by kura.service; Integrant starts the tenants as :kura/tenants"| L
  F -.-> R
  F -.->|"with -M:serve or -M:service, also the server; the dev tenants only with -M:serve, which has demo/ on its path"| H
  F -.->|"with -M:serve or -M:service, also the renewal schedule and the simulated gateway"| Q
  F -.->|"with -M:tenant, only the tenants"| N
  F -.->|"the verifier, and the tenant claim's name"| J
  subgraph dev ["dev tooling, outside the service"]
    Y["Ory Hydra in Docker: docker/hydra.yaml"] -->|"token hook, with a shared key"| K["kura.token-hook, in demo/"]
    Y -->|"the browser, sent to log in and consent"| DL["kura.dev-login, in demo/: accepts at once"]
    DL -->|"accept, admin API"| Y
  end
  I -.->|"in dev"| Y
```

A tenant is a Datomic database. `kura.core` turns a tenant's name into that tenant's
ledger once, at the edge; from there on a ledger is one connection to one database, and
no billing rule or query knows tenants exist. Which tenant a request reads or writes
comes from its access token alone: `kura.adapter.jwt` checks the token and gives the one
tenant its tenant claim names, with the scopes its `scope` claim grants and the caller
its `sub` claim names, and no path names a tenant (issue 19). Every write over HTTP is
made by a ledger acting as that caller, so the caller is on record with it (issue 24). What the caller may record is decided in `kura.core` from
those scopes, the fact and today, before any storage call. Both bindings share one ledger record with
one schema, one set of readers and one set of writes; they differ only in six calls
(current database, transact, query, as-of, the t of a transaction, the history database), which go through the
`Api` protocol, and in how they list, open and create databases. The configuration file,
not code, says which one runs.

The central idea: facts (what customers did) and rules (prices, tax rates) live in the
same database, so one database value taken as of a date holds everything that was
known then. An old invoice is reproduced by running the same pure function on the
old value. No query mentions recorded time.

## Purpose of each component

- `kura.core`: the use cases. Ask what is owed as known on a date, ask whether a
  customer is on record as known on a date, record facts, issue an adjustment; create a
  tenant (`create-tenant!`) and find a tenant's ledger (`ledger-of`); since issue 24, the
  same ledger with its writes made by a caller (`acting-as`). Since issue 19: sign
  a customer up under an id it is given a way to make (`sign-up!`), record one later
  fact about a customer (`record-later!`: a plan change, a move, a cancellation, a
  withdrawal of one or a discount), say which scopes a caller lacks for a request (`missing-scopes`,
  pure: it reads no ledger), and make and recognise a customer id of the form
  `cus_` + ULID (`new-customer-id` from a clock and a random source, `CustomerId`). Every
  refusal is an `ex-info` with `:kura/refusal` (`:invalid`, `:not-found`, `:conflict`).
  It reads no clock: today and the id generator come as arguments. Holds the tenant name
  rule (`Tenant`) and checks every name against it before storage sees it. The only
  namespace callers use. `may-read?` of issue 18 is gone: with the tenant taken from the
  token alone, there is no other tenant to ask about. Since 2026-12-13: read every write
  made about a customer (`history`), refused as not found for a customer never on record.
- `kura.core.owed`: turn facts and rules into an invoice and an adjustment. Pure; no
  database and no clock. A `.cljc` file since 2026-12-14, run by the server and by the
  operator's page; an exact amount is an integer numerator over a denominator, rounded
  once by `to-yen`, since ClojureScript has no ratios.
- `kura.core.calendar` (2026-12-14, `.cljc`): the only date arithmetic of the shared code,
  for a day that is a `LocalDate` on the JVM and an ISO string in JavaScript, and the
  customer's month (`month-end`) and anchor day (`anchor-of`), moved from `kura.core`
  unchanged.
- `kura.browser.operator` (2026-12-14, `.cljs`): the operator's page. Signs in with an
  authorization code and PKCE, keeps the customer and month in the URL, and draws where
  the account stands, a statement of a row a month, one month's invoice with its reasons
  (checked against `kura.core.owed`) and the history. Sends GETs only; builds the page
  from text nodes only.
- `kura.browser.account` (2026-12-15, `.cljs`): what the page reads off a customer's
  history, pure: the plan changes and cancellations as they stand after corrections, moves
  and withdrawals, the months, the summary, the statement with each month's collection,
  and the invoice worked out again from the server's reasons. Tested on Node.
- `kura.port`: what the core needs from storage, in billing terms: the `Ledger`
  protocol, the fact shapes with the customer id rule (`Customer`), and the `Tenants` protocol (`tenant-names`, `open`,
  `create!`), which gives each tenant its ledger. `Ledger/alone` (issue 19) runs a
  function while no other `alone` call on the same ledger runs: how the core makes a
  check against the record and the write that follows it one step. `sign-up-under` and
  `record-sign-up!` (issue 20) read and write a sign-up's idempotency key: the first reads
  the ledger as it is now, not as known on a date; the second stores the sign-up, its key
  and what was sent in one write. `acting-as` (issue 24) gives the same ledger, whose
  writes are on record as made by a caller. `history` (2026-12-13) gives every write made
  about a customer, corrections and withdrawals included, which `knowledge` cannot: it
  reads one date's values as they stand, so two writes of one date are one value to it,
  and a withdrawn cancellation is absent. `rule-history` (2026-12-14) gives every write of
  a tenant-wide rule, read the same way. `customers` (2026-12-14) lists every customer on
  record, for the renewal. `collections` and `record-attempt!` (2026-12-14) read what was
  issued as a charge with its collection attempts, and record an attempt or its answer:
  thirteen operations in all. `Payments` (2026-12-14), the payment port: `charge!` asks for
  an amount under a key, answered as the first time when asked again.
- `kura.adapter.datomic`: store facts and rules, and return them as they were known
  on a date, common to both bindings: the ledger record, the schema, the readers, the
  writes and the `Api` protocol of six calls, `history` the sixth (2026-12-13), so the
  shared adapter reaches Datomic's history database without `requiring-resolve`. Requires no Datomic library; it reaches
  Datomic only through `Api`. Knows nothing of tenants. Answers `alone` for both
  bindings with a lock per connection, inside this process. `up-to-date!` gives one
  database the attributes of the schema it lacks (issue 20). Since issue 24 a ledger
  record holds who its writes are made by, which `transact!` puts on each transaction
  (`:tx/by`), and the readers return it with each fact, rule and issued entry.
- `kura.core.workflow` (2026-12-14): run a workflow value, `{:start step :steps {step
  {:action name :then {outcome next-step}}}}`, step by step over a context, with actions
  looked up by name. Keeps no state: a run is resumed by running it again, its actions
  reading where things stand. A budget stops a run before a step, for tests. Pure: no
  database and no clock.
- `kura.core.renewal` (2026-12-14): say what renewing one customer is, as a workflow value
  (find the next month; issue it when it has begun, then look again), and its two actions,
  which read the ledger and issue through `core/issue!`; `renew!` runs it for every
  customer of a ledger on a day it is given, acting as `renewal`. Reads no clock.
- `kura.core.collection` (2026-12-14): the actions of the renewal's collection steps: find
  the next amount to collect, put an attempt on record, ask the payment port, record its
  answer. Reads no clock and makes no key: the key generator comes as an argument.
- `kura.adapter.simulated-payments` (2026-12-14): a payment port that moves no money. It
  answers as a script says (paid, declined, failing before or after charging), keeps each
  key's first answer in memory, and forgets them when the process stops. The service's
  Integrant key `:kura.adapter.simulated-payments/payments` pays everything.
- `kura.adapter.schedule` (2026-12-14): the service's own clock driving the renewal. Its
  Integrant key `:kura.adapter.schedule/renewal` calls `tick!` for every tenant at start
  and every hour on the UTC day, with the payment port and a random key per attempt
  (`kura_` and a UUID, as tenants share the port), and prints a line for each tenant it
  issued, collected or failed for; `tick!` takes the day, so a test drives it with any. Started by every
  configuration that starts the server; the tests and the demo start only the tenants.
- `kura.adapter.datomic-local`: the `Api` calls on Datomic Local's client API, and
  `Tenants` on an in-memory Local system. May require the client API.
- `kura.adapter.datomic-pro`: the `Api` calls on Datomic Pro's peer API, and `Tenants`
  on the transactor. May require the peer API, which only the `:pro` alias puts on the
  classpath; loaded only when the configuration names it. The two bindings hold no
  query: every query is in `kura.adapter.datomic`.
- `kura.adapter.http`: a tenant's ledger over HTTP, as JSON: the central question, a
  sign-up, a later fact, a rule, issuing and a customer's history. Reads the request, asks `kura.core` and writes the answer;
  it holds no billing rule, names no scope, and requires `kura.core` only, not
  `kura.port`. It owns the clock (UTC) and the random source, and hands the core today
  and an id generator. Its Integrant key `:kura.adapter.http/server` starts Jetty on the
  tenants it is given and the token verifier (`:caller-of`), which it takes as a
  function from a token to `{:tenant :scopes :who}` or nil, so it requires neither Nimbus
  nor `kura.adapter.jwt`. It opens the tenant's ledger acting as `:who`, and writes the
  request log (issue 24). Given `:operator {:issuer :audience}` (the dev configurations
  only), it also serves the operator's page, its script and its style, with no token
  (2026-12-14).
- `kura.adapter.jwt` (issue 18): who sent a request. Checks a Bearer JWT access token
  (signature against the issuer's JWKS, RS256 only; issuer; audience; expiry) and gives
  the value of its tenant claim with the words of its `scope` claim and, since issue
  24, its `sub` claim as the caller, or nil. Knows
  nothing of a particular issuer. Its
  Integrant keys: `:kura.adapter.jwt/verifier` and `:kura.adapter.jwt/tenant-claim`, the
  claim's name, held once. The only namespace that may use Nimbus.
- `config/production.sample.edn` (issue 26): a production configuration to copy to
  `config/production.edn` (ignored by git): the store's address from the environment, a
  kept prefix, the issuer to fill in, no dev data and no dev hook.
- `config/local.edn`, `config/pro.edn`: which storage to start, with its options, and the
  service around it. `config/pro-kept.edn` (issue 25): the same as `pro.edn` on a fixed
  prefix, `kura-kept-`, whose databases outlast every process, and without the dev data,
  which a lasting store would refuse at its second start (its recorded dates go back); the
  server takes its tenants from `:kura/tenants` directly. `config/pro-sql.edn` and
  `config/pro-sql-kept.edn` (issue 27): the same stores on PostgreSQL storage
  (`docker/sql.yaml`), named by `:uri`; `pro-sql.edn` holds only the store, all the tests
  start. Integrant reads them and starts each key (`ig/init-key` lives with
  each adapter). The files sit at the repository root, outside the classpath: they
  describe this machine's setups, not the library, and a deployment brings its own.
  The shape is under "HTTP" below.
- `kura.service` (issue 26; until then part of `kura.system`, in `demo/`): the service as an
  operator starts it. Reads `config/local.edn`, or the file the system property
  `kura.config` names (the `:pro` alias sets it), with the readers `#kura/secret` and
  `#kura/secret-from-env`; starts the keys it is asked for, prints one line and exits 1 if
  they cannot start, and halts every system it started when the JVM exits. `tenants` starts
  the store alone; `-main` is the entry point of `clojure -M:serve` and `-M:service`.
  Requires Integrant only; it reaches the adapters, and the dev data, through the keys a
  file names.
- `kura.new-tenant` (issue 25, in `src/` since issue 26): the operator's command that creates
  a tenant, `clojure -M:tenant <name>` (with `-J-Dkura.config=pro-kept -M:pro` for the dev
  store that lasts). Starts only `:kura/tenants` through `kura.service`, asks `kura.core`
  whether the tenant exists and creates it, prints one line and exits: 0 for created or
  already there, 1 with the message on stderr for a refused name, a store it cannot reach
  (`kura.service`'s one line), or a store that does not outlast it. That last it reads from
  `:kura/kept` on the tenants value, which only the Pro adapter sets, for a fixed prefix;
  neither the core nor the port knows of it. Requires `kura.core` and `kura.service` only.
- `kura.system` (in `demo/`): the one place tests and the demo get their tenants
  (`tenants`) or a ledger (`ledger`, the tenant "default" in a new store), both started by
  `kura.service`.
- The split (issue 26): `src/` holds everything the service and the command run; `demo/`
  holds the story (`kura.demo`), the dev data (`:kura.demo/tenants`), the dev token hook and
  the tests' fixture. Aliases: `:serve` has `src/` and `demo/` on its path, for the dev
  configurations, which name the dev data and the hook; `:service` and `:tenant` have
  `src/` alone. Under `:service` a dev configuration stops with one line, `No such
  namespace: kura.demo`. `kura.boundary-test` checks that nothing in `src/` requires a
  namespace of `demo/` or `test/`, what each entry point requires, and that the sample
  production configuration names no dev key and holds no written-in secret.
- `docker/`: one Datomic Pro transactor on dev storage, built from the official zip,
  and `durability.sh`, the restart and backup/restore check (`compose.yaml`); the dev
  token issuer, Ory Hydra, in a file of its own (`hydra.yaml`); PostgreSQL and a second
  transactor that stores in it (`sql.yaml`, issue 27), from the same image with its own
  properties (`sql-transactor.properties`) and Datomic's set-up script
  (`postgres-datomic.sql`); `durability.sh sql` runs the same check there.
- `kura.token-hook` (in `demo/`, dev tooling, not part of the service): the dev Hydra's
  token hook, started only by `clojure -M:serve`. It writes the tenant claim from the
  client's metadata, which only Hydra's admin API sets. Scopes need no hook: Hydra
  grants a client the scopes it was registered with. Under "Authentication" below.
- `kura.dev-login` (in `demo/`, dev tooling, 2026-12-14): the dev Hydra's login and
  consent app, on 127.0.0.1:4447, for the operator's page. Hydra has no sign-in screen;
  this app accepts each request at once through the admin API, the subject being the
  client's id. Started only by `clojure -M:serve`.

Explanations need no component of their own. The adapter returns each fact and rule
with the date it was last recorded and, since issue 24, who recorded it, and `kura.core.owed` attaches the exact inputs it
used to each line and to the tax, under `:because`.

## Tools and frameworks (do not hand-build what these already do)

- Clojure 1.12 on the JVM, Clojure CLI with deps.edn.
- Datomic Local (`com.datomic/local` 1.0.301), in-process; in memory for tests.
- Datomic Pro peer library (`com.datomic/peer` 1.0.7745), only behind the `:pro` alias;
  the default classpath does without it. The transactor of the same version runs in
  Docker (`docker/compose.yaml`). Beside it under `:pro`, the PostgreSQL JDBC driver
  (`org.postgresql/postgresql` 42.7.11, the version the transactor ships), and PostgreSQL
  18.7 in Docker (`postgres:18.7-trixie`, `docker/sql.yaml`), issue 27.
- Integrant 1.0.1, for wiring only.
- HTTP (issue 16), on the default classpath:
  - Ring 1.15.6 with its Jetty adapter (`ring/ring-jetty-adapter`, Jetty 12.1.14).
  - reitit 0.11.0, two modules only: `reitit-ring` (routing) and `reitit-malli`
    (parameters read and checked with Malli, already a dependency). The umbrella
    `metosin/reitit` brings thirteen modules (Swagger, OpenAPI, interceptors, front
    end, its own JSON middleware), none of which is used, and Jackson 2.22.
  - Cheshire 6.2.1 (latest release on Clojars, checked 2026-12-12) writes JSON. It
    brings `jackson-core`, `jackson-dataformat-smile` and `-cbor` 2.21.8 and excludes
    `jackson-databind`.
  - `org.slf4j/slf4j-nop` 2.0.17, the same version as the `slf4j-api` Jetty uses. Jetty
    logs through SLF4J, which prints three warning lines when no provider is found;
    the no-op provider silences them and logs nothing. The peer library brings only
    SLF4J bridges, not a provider, so there is one provider on both classpaths.
  - Jackson, as resolved: Datomic Local's AWS SDK asks for `jackson-databind`
    2.12.7.1, `jackson-annotations` 2.12.7, `jackson-core` 2.12.7 and `-cbor` 2.12.6;
    Cheshire asks for `jackson-core` and `-cbor` 2.21.8, which win. So the classpath
    mixes `jackson-core` 2.21.8 with `jackson-databind` 2.12.7.1, the same with and
    without `:pro` (the peer library asks for no Jackson). Cheshire does not use
    databind, and nothing on the paths we run uses the AWS SDK; both test runs and the
    durability read pass. No version is pinned. If an AWS-backed storage is ever used,
    pin `jackson-databind` to Cheshire's version so the family matches.
  - `org.clojure/data.json` 2.4.0 stays on the classpath through Datomic Local; our
    code does not require it (the boundary test checks).
- Nimbus JOSE+JWT 10.3 (`com.nimbusds/nimbus-jose-jwt`, issue 18), on the default
  classpath, for checking access tokens: its JWT processor, key selector, claims
  verifier and remote JWKS source. It brings no other library.
- ClojureScript 1.12.145 (`org.clojure/clojurescript`, 2026-12-14), only behind the
  `:cljs` alias, with its own `cljs.main`: `:shared` compiles the shared tests for Node,
  which runs them (v24 here; CI's runner has its own), and `:operator` compiles the page
  with advanced optimizations into `target/operator`, on the `:serve` path. Nothing from
  npm, no shadow-cljs, no date library: the shared code needs four date functions.
- Ory Hydra v26.2.0 (`oryd/hydra:v26.2.0`), in Docker, dev only: the token issuer that
  `clojure -M:serve` is tried with. The service does not depend on it; any OAuth 2.0
  authorization server that signs JWT access tokens with RS256 and publishes a JWKS will
  do.
- Tests: clojure.test through cognitect test-runner. `test/unit` needs no database;
  `test/integration` uses Datomic in memory. `clojure -M:test` runs both;
  `clojure -M:test -d test/unit` or `-d test/integration` runs one. The HTTP routes are
  tested through their Ring handler with a fixed clock, and once through a real socket. Access tokens in
  tests are signed by a key pair made in the test (`kura.adapter.jwt-test`), so no
  issuer, Docker or network is needed; the dev token hook is tested against a fake
  admin API in the same JVM.
  `clojure -M:test:pro` runs the same tests on the transactor, each store under a new
  prefix whose databases are deleted when the run ends. Their storage is not given back:
  the dev volume grows with each run until emptied (README, "Try it").
- Seeded story generator with an answer key (`kura.stories`, test/unit):
  `java.util.Random`, no new dependency.
  The answer key is a second implementation of the billing rules (a day-by-day
  walk), so it catches the two disagreeing, not both being wrong the same way; the
  hand-written tests stay as the fixed reference. Each new rule or fact adds its
  stories and its answer-key logic. 250 seeds; the rarest tag (credit left over
  after a use) rests on five seeds and on tuned event weights, so check tag coverage
  after changing the generator. To be replaced by a story built on purpose (issue 14).
- Malli 0.20.4 validates facts at the write boundary (`kura.core/record!`); the
  schemas are plain data in `kura.port`.
- Property-based tests: test.check 1.1.3, test-only (issue 10). Properties of
  `owed/invoice` and `owed/adjustment` run on small generated maps and shrink; ledger
  properties run over the seeded stories and name the seed. The adjustment properties
  assume credit used never exceeds credit made.

## Storage (chosen in issue 15, 2026-12-11)

Datomic Pro through the peer API (option C), on dev storage first, with the transactor
in Docker. Compared from Datomic's official documentation, checked on 2026-12-11.

| Option | For | Against |
|---|---|---|
| A. Datomic Local on disk | Nothing to run beside the process; the client API the tests already use. | "Best suited for small, single-process applications". Backup is copying the directory, and whether that is safe while it runs is not documented. |
| B. Datomic Pro, client API through a peer server | The same client API as Local. | A peer server cannot create or delete databases ("create-database is not available with peer-server"), so no database per test or per tenant. |
| C. Datomic Pro, peer API (chosen) | Runs in-process next to one transactor and can create and delete databases. `backup-db` runs against a live system and is incremental; backup and restore move a database between storages. | A second Datomic API beside the client one (hence the `Api` protocol), and a transactor to run. |

- Cost: Datomic Pro has no licence fee since April 2023, and its binaries are under
  Apache 2.0; it is not open source. To run it costs one transactor process and its
  storage. There is no official Docker image; ours is built from the official zip.
- Storage under Pro: dev storage (H2 inside the transactor) "is intended for
  development". PostgreSQL storage is the production path, reached by backup and
  restore; its address is a change of configuration since issue 26 (`:uri`), and Kura
  has run on it since issue 27 (2026-12-13, not yet accepted by the author): PostgreSQL
  18.7 and a second transactor in Docker (`docker/sql.yaml`), the whole suite, a kept
  store across restarts of each part, and backup and restore (README.md, "Running
  Kura"). Datomic does not
  support a single-host installation, for reliability; that is accepted while the only
  user is local. How the service is placed, for an operator: "Running Kura" in README.md.
- Tenants: one database per tenant, decided by the author on 2026-12-12 and built in
  issue 17. A tenant's database is named by the store's prefix and the tenant's name
  (`kura-<uuid>-acme` for a fresh store). There is no registry: Datomic's list of
  databases is the list of tenants, and a tenant exists when its database exists under
  that name, which on Pro it gets only once its schema is in (see "Critical points").
  Asking for a tenant creates nothing; `create-tenant!` makes the database and records
  the schema in it. A tenant's data is reached only through its own connection, so no
  query carries a tenant condition and a forgotten condition cannot leak another
  tenant's invoices. Datomic's capacity guidance says many small databases on one
  system is reasonable. Accepted costs: the databases share the transactor's and the
  peer's memory; a schema addition is transacted once per tenant; a question across all
  tenants needs its own means. Revisit if tenants number in the thousands.
- The tenant name rule (`kura.core/Tenant`): 2 to 32 characters, lowercase ASCII
  letters, digits and hyphens, starting with a letter and not ending with a hyphen. It
  is the injection guard: the name is the one caller-controlled value that becomes part
  of a database name, and on Pro of a URI (`datomic:dev://host:port/<prefix><tenant>?password=...`).
  With only `[a-z0-9-]` allowed, a name cannot add a path, a query string, a password
  or a second database. The rule is checked by the HTTP coercion (400) and again in
  `kura.core` for every caller, and the regex ends with `\z`, so a trailing newline fails.
- The customer id rule (`kura.port/Customer`, issue 17): 1 to 64 characters, ASCII
  letters, digits, hyphens, underscores and dots, starting with a letter or digit;
  case-sensitive; the regex ends with `\z`. It is defined once, in `kura.port`, because
  it is part of every fact shape that has a `:customer`, so `record!` refuses a bad id
  with its usual message. `kura.core/Customer` names the same schema for the HTTP
  adapter, which reaches only the core; the coercion of `:customer-id` answers 400. The
  characters are the URL's unreserved ones without `~`, so an id sits in a path as it
  is; the first-character rule keeps `.` and `..` out. The read use cases
  (`owed-as-known`, `on-record?`, `issue!`) do not check it: no id that breaks the rule
  can be on record, so such an id finds nothing, as any unknown id does, and it reaches
  Datomic only as a query input. Over HTTP the rule is narrower (issue 19):
  `kura.core/CustomerId`, `cus_` followed by a ULID, 26 characters of Crockford's base32
  in upper case, the first 0 to 7; another form is 400 on every route. The server makes
  each id at sign-up (`core/new-customer-id`: the clock's millisecond in the first 48
  bits, 80 bits from `SecureRandom`), written by hand, with no library. The core's own
  rule stays the looser one, so the tests' `c1` and the stored ids still pass it.
- Injection audit (issue 17): every other caller-controlled value reaches Datomic only
  as a query input (`:in`), never as part of a query, a database name or a URI. The
  customer id is a string bound to `?cid`, now also bounded by the customer id rule; the three dates are parsed into
  `LocalDate`s and reach Datomic as an instant for `as-of` or a query input. The
  writes build `:where` clauses from a fact's values (`entity`, `:plan-change-moved`,
  `:cancellation-withdrawn`).
  Since issue 19 two HTTP routes write, but a body becomes a fact only through `fact-of`
  (strings, keywords, dates, numbers as JSON gives them), and `record!` checks each fact
  against `port/Fact` first: a customer is a string, a plan a keyword, a date a
  `LocalDate`. A Datomic query is
  data, not text, so such a value is always a constant; only a symbol is a variable,
  and no fact can carry one. No hole was found.
- Data: there is no official tool to move Datomic Local data to Pro. Stage 1 data
  regenerates from its seeds, so none is moved.

## Constraints and things we will not do

- Two time axes. Recorded time is Datomic's transaction time. Effective time is an
  ordinary attribute (`.../effective-from`) on every fact and rule, because Datomic
  tracks only one axis. Revisit by trying XTDB if effective-time handling spreads
  through the code.
- History is never destroyed. A correction is an ordinary update or a new fact;
  Datomic keeps what was there before. No excision.
- What was issued is the record. Issued amounts are stored as facts and never
  recomputed; if today's logic would give a different figure for an old invoice, the
  stored one stands, because it reflects the logic of its time. Decided by the author
  on 2026-12-03. Consequence to keep in mind: an adjustment compares today's
  calculation with stored amounts, so a change in calculation logic shows up as an
  adjustment on past periods unless it is given an effective date.
- Credit rides on issued facts (issue 7, agreed 2026-12-05). An issued fact says how
  it was settled and how much credit it used; the balance is credit made minus credit
  used, summed from one database value. No stored balance and no credit entity, so
  credit moves only when something is issued: no manual grant, no expiry, no later
  refund. Revisit by making credit its own entity if any of those is wanted. A
  promotion such as "next month free" is a discount before tax (scenario S8), not
  this credit.
- What was issued keeps its explanation (issue 8, agreed 2026-12-05). `core/issue!`
  is the only way to record an issued amount. Computed figures (amounts, lines) are
  stored as values; facts and rules behind them are stored as references and read
  back from the database value as of the issuing transaction, so nothing is copied
  and no query has a time condition. The one copy is the rounding used, because the
  default rounding has no entity. An issued fact from before issue 8 has amounts only.
- Cancellation keeps the paid period (issue 9, author's decisions of 2026-12-05). A
  cancellation is a fact with the day it was made and a reason (`:customer-request`,
  `:policy-violation` or, since 2026-12-14, `:payment-failed`); all bill the same. For a period, the latest cancellation
  dated on or before its first day ends every earlier plan change; one dated inside
  the period is ignored. No refund or credit arises, there is no reversal of the charge. A
  cancellation is final for its customer id (author, 2026-12-13): a customer who returns
  after a gap is signed up again under a new id (linking the two ids is the caller's), so
  the write check refuses a plan change, or a move's day, on or after a cancellation, and a
  cancellation on or before a plan change. One recorded by mistake, or taken back with no
  gap, is withdrawn (author, 2026-12-13; after a gap a withdrawal would bill the gap): the later fact
  `:cancellation-withdrawn {:customer :from}` names it by its natural key, as a move names
  a plan change, and is 409 when none is on that day. The adapter writes it as retractions
  of the cancellation's own three datoms (customer, effective date, reason as it stands),
  so from then on no read finds it, and as known before it still stands (`as-of`). Not
  `:db/retractEntity`: that also retracts every reference to the entity, so an issued
  record would lose the cancellation it names; with the datoms retracted, the entity id
  and the `:issued/cancellation` reference stay, and the record reads its cancellation as
  of its issuing transaction. The stored shape is unchanged: no schema change, no new port
  operation, `owed` untouched. Who withdrew it, and when, are `:tx/by` and the recorded
  date on the retracting transaction. The
  ledger stores no billing cycle: since issue 21 it holds every period to one month and
  refuses to issue a period that overlaps one already issued, and since 2026-12-14 it
  keeps a customer's anchor day ("Periods"), but it does not guard gaps. The day
  service stops is not computed.
  A downgrade still prorates; only cancellation keeps the whole period.
- The rules in force on the first day of a period apply to the whole period: prices,
  the tax rate and rounding alike. A period is never split by a rule change; a tax
  rate effective mid-period applies from the next period (S4, decided by the author
  on 2026-12-05). This is what keeps an invoice a function of one date.
- Business logic is pure functions over data; storage stays in the adapter.
- Ports and adapters (decided 2026-12-03, built in issue 12, 2026-12-05).
  `kura.port` states what the core needs from storage in billing terms: the `Ledger`
  protocol of thirteen operations (`customers`, `collections` and `record-attempt!` since 2026-12-14, `alone` since issue 19, `sign-up-under` and `record-sign-up!` since issue 20, `acting-as` since issue 24, `history` since 2026-12-13, `rule-history` since 2026-12-14), the shapes of the facts as closed maps, and since
  issue 17 the `Tenants` protocol of three. Callers use `kura.core` only. Only the two
  Datomic bindings and `kura.adapter.datomic-test` require Datomic;
  `kura.boundary-test` enforces it. It also enforces, for the HTTP adapter, that it may
  require `kura.core` but not `kura.port` or the Datomic adapters, and that only it and
  its own test require Ring, reitit or Cheshire (and the dev token hook and dev login
  Cheshire); that
  only `kura.adapter.jwt` and its test use Nimbus, the HTTP adapter does not require
  `kura.adapter.jwt`, and nothing under `src/` names Hydra or a token hook (issue 18;
  the scan reads `:import` as well as `:require`, in `.clj`, `.cljc` and `.cljs` files);
  that `kura.core.owed` requires only `kura.core.calendar` and the two read no clock
  (2026-12-14); and that neither `kura.core.owed` nor
  `kura.adapter.datomic` mentions a tenant; and (issue 19) that `kura.core` reads no
  clock and no random source, and the HTTP adapter names no scope. What still crosses the port on purpose: opaque
  ids inside `:because` (how an issued amount points at its reasons; no caller
  supplies one) and the recorded date as an argument.
- A correction is said in the fact's own terms. A fact has a natural key (plan
  change and cancellation: customer and effective date; price and policy: plan and
  effective date; tax rate and rounding rule: effective date), and recording a fact
  whose key is on record corrects it. Moving a plan change to another day is its own
  fact, and so is withdrawing a cancellation. Accepted cost: a mistaken duplicate is taken as a correction.
  A list (written by code; over HTTP a list holds one fact) is checked fact by fact against
  the record as the facts ahead of it leave it, so it records what its facts sent one by
  one would, or nothing. The adapter writes the whole list against the record before it,
  so a fact naming a natural key an earlier fact of the list names (a move names both its
  days) is refused (409) unless the two are equal: correcting, moving or withdrawing what
  the same list wrote, or a withdrawal and a cancellation of one day, would fail in the
  store or, for a plan change on a moved one's new day, store two under one key. They are
  sent as separate writes (2026-12-13; `separate-writes` in
  `kura.core-test` lists the cases, each checked against the store alone).
- Wiring: Integrant, introduced in issue 15 (2026-12-11) when the second adapter
  appeared. It chooses and starts the storage from an edn file, and since issue 16 the
  HTTP server in the same system.
- Strategies in code, chosen by data (settled by issue 6, 2026-12-05; verdict in
  PRODUCT.md). Rule parameters and the choice between named strategies (rounding
  mode, tax rounding level, tax treatment of a price) are data with effective dates.
  The formulas themselves stay code; no rule language is built.
- Absence is never given a business meaning. A new choice is written explicitly on
  every new fact; a fact without it predates the attribute and keeps one fixed
  reading (a price without a tax treatment is exclusive).
- No personal data or secrets in the repository; customers are synthetic.
- No web interface and no payment processing. The one network service is the six
  routes of issues 16 to 22 and of 2026-12-13, opened by an access token that names one
  tenant and grants scopes: a read, a sign-up, a later fact about a customer, issuing, a
  tenant-wide rule and a customer's history. No TLS, no reading rules back, no roles as named sets of scopes, no idempotency keys but
  the sign-up's, no tenant settings or catalogue.
- Not a tax-compliant billing system.

## HTTP (issues 16 to 22)

Seven routes, each answered from the ledger of the one tenant the caller's access token
names; no path names a tenant (issue 19, under "Authentication" below):

```
GET  /customers/{customer-id}/owed?start=YYYY-MM-DD&end=YYYY-MM-DD&known-on=YYYY-MM-DD
POST /customers                        {"plan": "basic", "from": "YYYY-MM-DD"}
POST /customers/{customer-id}/facts    {"fact": "plan-change", "plan": "pro", "from": "YYYY-MM-DD"}
POST /customers/{customer-id}/issued   {"start": "YYYY-MM-DD", "end": "YYYY-MM-DD"}
POST /rules                            {"fact": "price", "plan": "basic", "yen": 3100, "from": "YYYY-MM-DD", "tax-treatment": "exclusive"}
GET  /customers/{customer-id}/history
GET  /rules/history
```

Every request carries `Authorization: Bearer <access token>`. Answers and errors are
JSON; an error is `{"error": "<plain message>"}`.

- `GET .../owed` asks the ledger's central question. `end` is the first day after the
  period, and since issue 21 the period is one month for the customer ("Periods"), as
  for issuing (400 otherwise), so a caller cannot read a figure it could not issue. The
  answer is what `core/owed-for-month` returns. Any good token of the tenant may read;
  no scope is needed.
- `POST /customers` signs a customer up (`core/sign-up!`). The body has the plan and
  the first day, nothing else: the server makes the id, `cus_` + ULID, and answers 201
  with `{"customer-id": "cus_...", "recorded-on": "YYYY-MM-DD"}`. No `Location` header:
  no route reads a customer back as a whole. An optional `Idempotency-Key` header
  (issue 20) names the sign-up, so a backend that lost the answer can send it again:
  1 to 255 printable ASCII characters, the space included (400 otherwise). The adapter
  checks that rule and hands the key to the core; it compares and remembers nothing. The
  core, under `port/alone`, asks for what was first recorded under the key: nothing, and
  it signs up as without a key and stores the key with the customer; the same plan and
  first day as were first sent, and it answers 201 again with the first id and recorded
  date, recording nothing; other details, and it refuses (409). The comparison is with
  what was first sent, not with the ledger now, so a later correction of the plan does
  not turn a late retry into a 409. A key belongs to one tenant: it is stored in the
  tenant's database. Keys never expire. A retry needs `ledger:write` only: one sent
  again after UTC midnight, whose first day is now before today, is still answered as the
  first time (author, 2026-12-13); see "Scopes" for the order of the checks. The
  header is a draft standard (IETF httpapi, "The Idempotency-Key HTTP Header Field"); its
  other parts (422 for a missing key, 409 for a request in progress) are not followed.
- `POST /customers/{customer-id}/facts` records one later fact about a customer on
  record (`core/record-later!`): a plan change `{"fact": "plan-change", "plan", "from"}`,
  a move `{"fact": "plan-change-moved", "from", "to"}`, a cancellation
  `{"fact": "cancellation", "from", "reason"}`, a withdrawal of one
  `{"fact": "cancellation-withdrawn", "from"}` or a discount
  `{"fact": "discount", "percent", "from", "until"}`. These are the shapes of
  `port/Fact` without `:customer`, which the path gives. A fact with the natural key of
  one on record corrects it, as `core/record!` always has; the correction needs no route
  of its own. The answer is 200 with `{"recorded-on": "...", "fact": {...}}`, the fact
  as recorded. One route for the four kinds, the kind named by `"fact"`, rather than a
  route per kind: the body is the core's own fact, so the core's shape check is the
  only one, and the customer in the path gets the same id rule and the same 404 as the
  read route. The kind is checked first (`core/check-later!`, 400), so a rule sent here
  is refused as one, not as a write lacking `ledger:rules`.
- `POST /rules` (issue 22) records one tenant-wide rule (`core/record-rule!`): a price
  `{"fact": "price", "plan", "yen", "from", "tax-treatment"}`, a tax rate
  `{"fact": "tax-rate", "percent", "from"}`, an overpayment policy
  `{"fact": "policy", "plan", "on-overpayment", "from"}`, a rounding rule
  `{"fact": "rounding", "mode", "tax-level", "from"}` or a renewal rule
  `{"fact": "renewal", "on", "from"}` (2026-12-14, see "Renewal"), the shapes of `port/Fact`, with
  the day it takes effect as `from`. A rule with the natural key of one on record (plan
  and day for a price or policy, the day for a tax rate, rounding or renewal rule) corrects it.
  The answer is 200 with `{"recorded-on": "...", "rule": {...}}`, as for a customer's
  fact, since a rule may be a correction. The checks run in the order kind
  (`core/check-rule!`, 400), scope (`ledger:rules`, and `ledger:backdate` for a day
  before today, 403, before any storage call), shape and bounds (`port/Fact`, 400).
  No path names the tenant and no route reads the rules back: `owed` shows under
  `because` the rules it used.
- `POST /customers/{customer-id}/issued` (issue 21) issues the customer's adjustment for
  one period, as known today (`core/issue!`): 201 with `{"recorded-on": "...",
  "issued": {...}}`, the adjustment as `owed` showed it. The body is the period in the
  words of `owed`'s query, so a caller issues exactly what it asked. The checks run in
  the order period (400), scope `ledger:issue` (403, before any storage call),
  customer on record today (404); then, in one step under `port/alone`, an overlap with
  an issued period (409), what is left to settle (409 when nothing is, which is also
  what a repeat meets, and when an overpayment has no policy in force) and the write. A
  period with lines and nothing issued yet that comes to zero, such as one fully
  discounted, is issued as a record of zero (201). No idempotency key: a caller that
  lost the answer reads what was issued with `owed`. "issued" is the core's own word
  for it (`issue!`, `:because :issued`).
- `GET /customers/{customer-id}/history` (2026-12-13) answers every write made about the
  customer, oldest first (`core/history`): 200 with `{"history": [...]}`, one entry per
  fact in the words of the writes, under "A customer's history" below. The checks run in
  the order customer id (400), scope `ledger:audit` (403, before any storage call),
  customer ever on record (404: its history is empty).

The recorded date of every write is today by the server's clock, in UTC (author,
2026-12-13), never a date from the request. The service's day is the storage's: Datomic
stamps each transaction at a UTC midnight, and the adapter refuses a recorded date
after today in UTC. Until 09:00 Tokyo time the service's today is the Tokyo caller's
yesterday. The clock is an option of the handler (`:clock`, a `java.time.Clock`), so
tests pass a fixed one; the server's key uses `Clock/systemUTC`, and there is no time
zone to configure.

A body is read only by the POST routes: at most 16384 bytes (413 beyond, before it is
parsed; a fact is a few hundred), a JSON object (400 otherwise), whatever its content
type. It becomes a fact by `fact-of`, the inverse of the JSON writer: keys as keywords,
the values of `fact`, `plan` and `reason` as keywords, and `from`, `to` and `until` as
dates when they read as one. Anything else stays as it came, and the core refuses what
is still not a fact. Parameters come from the query string alone: Ring's `wrap-params`
also reads a form-encoded body, which is what `curl -d` sends, and left the body empty
for the JSON reader (found walking the README with curl, 2026-12-13).

| Status | When |
|---|---|
| 200 | `GET .../owed`: the customer is on record as known on `known-on`. `POST .../facts`: the fact is recorded. `POST /rules`: the rule is recorded. `GET .../history`: the customer was ever on record. |
| 201 | `POST .../issued`: the period is issued; the body holds what was issued and `recorded-on`. `POST /customers`: the customer is signed up; the body names its new id. The same sign-up sent again under its `Idempotency-Key`: the same body, the first id and recorded date. |
| 400 | A parameter missing or not a date (the message names it), a customer id that is not `cus_` + ULID (an empty one too), a period (of `owed` or of issuing) that is not one month: before storage, one that is no month for any customer; after reading the customer, one that is not its month by its anchor day, with the right end in the message ("Periods"), or a request Jetty refuses as malformed. A body that is not a JSON object. A body that is not a fact of the route, with the core's message: an unknown fact or choice, a missing or unknown key, a date that is not one, a sign-up that names a customer or a fact, a later fact that names a customer, a sign-up or a tenant-wide rule sent as a later fact, a customer's fact sent as a rule, a discount ending on or before its first day, a rule out of its bounds (a price below 0 or above 1,000,000,000 yen, a tax rate outside 0 to 100, a plan name that breaks its rule, in a rule, a sign-up or a plan change alike). An `Idempotency-Key` that is empty, longer than 255 characters or not printable ASCII. |
| 401 | No Bearer token, or one that is not good: malformed, unsigned or signed with another algorithm or key, from another issuer, for another audience, expired, without a tenant claim that is one non-empty string, or (issue 24) without a `sub` claim of 1 to 255 printable ASCII characters. One message for a missing token and one for a bad one, which does not say which check failed; `WWW-Authenticate: Bearer`. |
| 403 | A write whose token lacks `ledger:write`, or `ledger:backdate` for a fact reaching a day before today, or an issue whose token lacks `ledger:issue`, or a rule whose token lacks `ledger:rules`, or `ledger:backdate` for one taking effect before today; the message names the missing scope and today. A history read whose token lacks `ledger:audit`, whatever else it holds; the message names the scope, and no day. A sign-up under an `Idempotency-Key` already recorded needs no `ledger:backdate`; under an unused key it does. A good token whose tenant this service does not have, or whose tenant claim breaks the tenant name rule: the issuer's mistake, not a missing customer. |
| 404 | The customer not on record: as known on `known-on` for a read, today for a later fact or an issue, ever for a history. An unknown path. |
| 405 | A method the path does not answer. |
| 409 | A fact that contradicts the record, with the core's message: a sign-up or a plan change to a plan with no price in force on its first day, or a move of a plan change to a day on which its plan has none (issue 23; the message names the plan and the day); a sign-up for a customer already on record, a move of a plan change that is not on record or onto a day already taken, a plan change, or a move with either day, on or after a cancellation of the customer (a cancellation is final for its id unless withdrawn; the message says to sign the customer up again as a new customer), a cancellation dated on or before a plan change of the customer, a withdrawal of a cancellation not on record (sent again too; the message names the days on record), a fact naming the natural key of an earlier fact in its list, unless the two are equal (core callers only: over HTTP a list holds one fact; the message says to send them as separate writes), a cancellation dated on or before the first day of an issued period, a discount that would change an issued period. Over HTTP a sign-up for a customer on record cannot happen, since every sign-up gets a new id; a test reaches it with an id generator that repeats. An `Idempotency-Key` sent again with another plan or first day; nothing is recorded, and the message shows what was first sent. An issue of a period that overlaps one already issued to the customer (the message names it), of a period with nothing to settle (a repeat too), or of an overpayment with no policy in force; nothing is recorded. Two issues of one period at once: one is 201, the other 409. `owed` or an issue for a period that needs a rule the ledger lacks: a price for a plan with a line, or a tax rate, in force on the period's first day (the message names it); since issue 23 a missing price is met only by a period that starts before the plan's price does, such as one starting before the customer's first day. |
| 413 | A body longer than 16384 bytes. |
| 414 | A URI longer than Jetty takes. |
| 500 | Anything thrown after start, an `Error` too, such as the storage going away, and an `ex-info` that is not one of the core's refusals. The message says only that the service failed; the exception and its stack trace go to stderr. |
| 503 | The issuer's key set cannot be fetched, so no token can be checked: the issuer's failure, not the caller's. The message names no URL and no token; the cause goes to stderr. |

The checks run in this order. An unknown path or another method is answered 404 or 405
before any of them, without a token (author, 2026-12-12): the check guards the route,
and the route's shape is public. Then the token (401); the path's customer id and the
query's parameters (coercion, 400); for a POST, the body's size (413) and form (400),
then the scopes (403), all before any storage call; for `owed`, the period (400); for a
history, the scope (403). Then
whether the token's tenant exists (403), and last what the core says of the customer
and the fact (400, 404, 409). A malformed fact therefore costs one tenant lookup before
its 400: the shape check is inside `core/record!`, which needs the ledger. Path
parameters are percent-decoded before the id rule. An empty customer id matches no
route, so the not-found handler answers `/customers//owed`, `/customers//facts`,
`/customers//history` and `/customers//issued` as 400 with the rule's message, for any
method and without a token, and any other path as 404.

Refusals stay `ex-info`s (author, 2026-12-13, after the prototype): `kura.core` throws
one with a plain message and `:kura/refusal` in its data, `:invalid`, `:not-found` or
`:conflict`, and the adapter's `errors` maps the three to 400, 404 and 409 with that
message. The key has a namespace so that no other library's `ex-info` is taken for a
refusal; any other is 500. The message is the core's, written for a Clojure caller: it
quotes the fact as Clojure data (`{:fact :cancellation, ...}`), and an unreadable date
is "should be a java.time.LocalDate". Result values (railway-clj) were not taken: the
core already refused by throwing, `record!` stops at the first refusal of an
all-or-nothing list, and the mapping is one table in one place.

Jetty itself refuses some requests before the route sees them: an encoded slash, NUL
or newline, an empty or encoded dot segment, a URI too long (414), a malformed header.
Its error handler is replaced (`json-errors`, set through the adapter's
`:configurator`), so these are answered in the same JSON shape, with a fixed message
for the status: Jetty's own message is left out, since some quote bytes of the
request. Over a socket, then, an empty id is Jetty's 400 with that fixed message, not
the rule's; the handler gives the rule's message for any other server. A literal `..`
segment is not refused by Jetty; it reaches the route as it is. Only a socket test
(`what-jetty-refuses-itself-is-answered-in-the-same-json-shape`) covers what Jetty
refuses.

The read route asks `core/on-record?` first and then `core/owed-as-known`, so a request
reads the customer's knowledge twice. Reading once would mean `owed-as-known`
returning the knowledge, or a nil for an unknown customer, which gives absence a
meaning; two reads are cheaper to explain.

The JSON form: dates as ISO strings, keywords as their names (`"pro"`, `"charge"`),
`because` nested in full. Each fact, rule and issued entry under `because` carries
`recorded`, the day it was last recorded, and, beside it since issue 24, `recorded-by`,
who recorded it, absent when no one is on record (see "Who made each write" below). Entity `:id` keys are dropped: they are opaque, no route
takes one, and Datomic's can exceed what a JavaScript number holds exactly. A ratio
reaching the writer fails the request with 500: money leaves the core in whole yen, and
Cheshire would write a ratio as a decimal without a word.

The configuration shape of the dev files (`config/production.sample.edn` has no dev data
and no hook, and its server takes `:kura/tenants`):

```clojure
{[:kura/tenants :kura.adapter.datomic-local/tenants] {}              ; or the Pro tenants
 :kura.demo/tenants {:tenants #ig/ref :kura/tenants}                 ; dev data
 :kura.adapter.jwt/tenant-claim {:name "tenant"}                     ; the claim's name, once
 :kura.adapter.jwt/verifier {:issuer "http://localhost:4444/"
                             :audience "kura"
                             :jwks "http://localhost:4444/.well-known/jwks.json"
                             :tenant-claim #ig/ref :kura.adapter.jwt/tenant-claim
                             :jwks-timeout-ms 2000}                  ; optional, the default
 :kura.token-hook/server {:port 4446 :admin "http://127.0.0.1:4445"  ; dev tooling
                          :claim #ig/ref :kura.adapter.jwt/tenant-claim
                          :key-env "KURA_HOOK_KEY"}
 :kura.adapter.http/server {:tenants #ig/ref :kura.demo/tenants
                            :caller-of #ig/ref :kura.adapter.jwt/verifier
                            :port 8080}}
```

- `:kura/tenants` is the shared name of whichever storage the file starts; its value is
  the tenants (`port/Tenants`). Local takes a new prefix on each start. Pro takes the
  storage's address in one of two shapes (issue 26, both kept by the author on 2026-12-13),
  and `:prefix`:
  - `:uri`, the whole address as Datomic's `get-database-names` takes it, with `*` where
    the database name goes (`datomic:sql://*?jdbc:postgresql://...`); the adapter puts each
    database name in for the first `*`. Any storage the peer reaches is a change of
    configuration. Dev storage and PostgreSQL storage have been run (issue 27).
  - `:host`, `:port` and `:password`, the dev transactor's, from which the adapter builds
    `datomic:dev://host:port/*?password=...`.
  Giving both is refused. The address or the password is a secret, read with
  `#kura/secret "..."` (the dev one) or `#kura/secret-from-env "VARIABLE"`, readers that
  `kura.service/config` passes to Integrant; either gives a char array. `:prefix :fresh`
  makes a new one, `kura-<uuid>-`, whose databases are deleted when the system halts.
  Tests and the demo start only that key (`kura.system/tenants`), so they get a store with
  no tenant and no server.
- `clojure -M:serve` (or `-M:serve:pro`) starts every key: the store, the dev tenants,
  the verifier, the dev token hook and the server. `clojure -M:pro:service` starts every
  key with `src/` alone on the path, for a production configuration.
- `:kura.adapter.jwt/verifier` is what the service trusts: the issuer (matched
  exactly), the audience the token must name, the URL of the issuer's key set, the
  claim that names the tenant, and `:jwks-timeout-ms`, the connect and read timeout for
  the key set (optional, default 2000; Nimbus's own is 500 ms, and the dev Hydra's first
  answer after a start took up to 730 ms). The claim's name is the value of
  `:kura.adapter.jwt/tenant-claim`, a map because `kura.service` merges overrides into
  every key; the verifier and the dev hook both refer to it, and the dev Hydra names it
  once more (`OAUTH2_ALLOWED_TOP_LEVEL_CLAIMS` in `docker/hydra.yaml`).
- `:kura.token-hook/server` is dev tooling (under "Authentication"); its shared key is
  read from the environment variable `:key-env` names when it starts, not with
  `#kura/secret-from-env`, which every reader of the file, tests too, would need.
- `:kura.demo/tenants` is dev data, so the service has answers to give: `acme` with the
  demo's story and `birch` with S1 of `kura.slice-test`, each with a customer id in the
  `cus_` + ULID form (`kura.demo/customer`, bound at start; the HTTP tests bind one too,
  the core's tests keep `c1`). Its
  key returns the tenants, and the server takes them from it, so the server starts only
  once both stories are on record. Referring to the dev data was chosen over folding it
  into the store's start, which would also put it in every test's store.

## Authentication (issues 18 and 19)

The callers are machines, a tenant's own backend calling Kura server to server, and no UI
is in view, so Kura only checks a credential that comes with each request; it shows no
login screen and keeps no session (author, 2026-12-12). Kura is an OAuth 2.0 resource
server: a tenant's backend gets an access token from an authorization server by the
client credentials grant and sends it as `Authorization: Bearer`. Kura checks the token
itself and takes one tenant from it. Registering callers, issuing, rotating and revoking
their credentials is the authorization server's work, not Kura's.

The means, decided by the author on 2026-12-12 before the prototype:

| Option | For | Against |
|---|---|---|
| OAuth 2.0 client credentials, JWT access token checked by Kura (chosen) | The standard for machine callers; any authorization server can issue it; Kura checks a token with the issuer's published keys, with no call per request and no secret of its own. | A token stays good until it expires: revoking one takes effect only then. |
| API keys issued by Kura | Simple. | Kura would store, issue and rotate secrets, the identity provider's work. |
| Mutual TLS | Strong, no token. | Certificates to issue and rotate per caller; usually ends at the proxy, so the tenant would come in a header the proxy writes. |
| Opaque tokens and introspection | Revocation at once. | A call to the authorization server on every request; Kura depends on it being up for every answer. |
| HMAC request signing | No bearer secret on the wire. | A shared secret per caller held by Kura, and a signing scheme each caller must implement. |

The dev issuer is Ory Hydra (decided with the means): small, OAuth 2.0 only, one
container, in memory. Not taken: Keycloak (author's decision), a cloud identity
provider (an account and a network for a local try), a mock token server (it would not
show what a real issuer emits and refuses). The author favours OIDC; OIDC itself is not
used here: the client credentials grant is plain OAuth 2.0, and Kura needs only the
issuer and its key set (JWKS). OIDC discovery could supply both later.

How a token is checked (`kura.adapter.jwt`, Nimbus JOSE+JWT): `DefaultJWTProcessor`
with a key selector for RS256 alone, so `none`, HMAC (which would take the published
public key as its secret) and every other algorithm are refused; the type `JWT` or none
(Nimbus's default); `DefaultJWTClaimsVerifier` with the audience (the token's `aud` must
include it), the issuer (exact), `exp` and the tenant claim required, and `exp` and
`nbf` checked against the clock with Nimbus's 60-second skew. Every refusal is nil, with
the exception dropped unread, since its message may quote the token. The key set is
fetched on the first token, not at start, and cached by Nimbus's defaults (five minutes;
at most one refetch per 30 seconds); a key set that cannot be fetched is rethrown as an
ex-info of `:type :kura/unavailable`, which the HTTP adapter answers 503 without knowing
Nimbus.

The tenant is the value of one dedicated claim of the checked token, its name in the
configuration (`"tenant"` in dev). Agreed by the author on 2026-12-12 after a prototype
that carried it in the scope. It must be one non-empty string; missing, empty, a list or
another type is 401. A real issuer often requires a namespaced name, such as
`https://kura.example/tenant`, so the name may hold `:` and `/`. Scopes are read since
issue 19, for what a caller may do, never for which tenant (below).
Where the tenant could ride:

- A dedicated claim (chosen): it says one thing, which tenant, in a form any issuer can
  write, and only the issuer writes it.
- A scope per tenant, `tenant:acme`: rejected by the author. A scope says what may be
  done, not whose data; and choosing it because the dev issuer can emit it without a
  hook would let a tool outside Kura shape Kura's contract. Scopes stay free for
  operations (`ledger:read`), which come with writes.
- An audience per tenant, `kura:acme`: the audience would name two things, and the
  check every library does would no longer say "meant for Kura".
- Client metadata alone: Hydra does not put it in a token.
- The client id or subject, `acme`: a tenant by naming convention, one client per
  tenant, nothing to rotate to.

Decided by the author on 2026-12-12 after the prototype:

- A token that names no tenant, or two, is not a good credential: 401.
- RS256 is the one algorithm accepted, fixed in code, until an issuer needs another.
- An unknown path is 404 without a token, as before.
- A key set that cannot be fetched is 503, not 500, and the key set is not fetched at
  start.
- The dev Hydra writes the claim through a token hook in `demo/` and has its own compose
  file (below).

The dev issuer (`docker/hydra.yaml`, `kura.token-hook`): Hydra v26.2.0, in memory, plain
HTTP (`--dev`), JWT access tokens, ports 4444 (token, JWKS) and 4445 (admin) published on
127.0.0.1. No configuration of Hydra copies a client's metadata into a token, so a token
hook writes the claim (`oauth2.token_hook`; Hydra's docs at
https://www.ory.com/docs/hydra/guides/claims-at-refresh and its source at v26.2.0,
`oauth2/token_hook.go`, `oauth2/session.go`). Hydra posts each token request's
`client_id` to the hook; the hook reads that client from Hydra's admin API and answers
the claim from its `metadata.tenant`, which only the admin API sets (dynamic client
registration refuses `metadata`). Hydra puts the claim at the top level because it is
listed in `OAUTH2_ALLOWED_TOP_LEVEL_CLAIMS` (and also under `ext`, which Kura does not
read). It fails closed: no tenant that is one non-empty string, an unknown client, a
missing or wrong key, the admin API down or the hook not running, and Hydra issues no
token (`access_denied` for the hook's 403, `server_error` otherwise). The hook runs under
`clojure -M:serve` on the host; Hydra reaches it as `host.docker.internal`
(`extra_hosts: host-gateway`), and it listens on that address only: on Linux the
`docker0` bridge, looked up at start; where there is none, such as Docker Desktop,
127.0.0.1, where Desktop forwards that name. `KURA_HOOK_HOST` overrides the guess, which
a Linux host with both Docker Engine and Docker Desktop needs (tried 2026-12-12; macOS and
Windows untested). Hydra authenticates itself to
the hook with a header, `X-Hook-Key` (`oauth2.token_hook.auth`, type `api_key`), whose
value the reader draws per session into `KURA_HOOK_KEY`; compose stops without it, and
the hook compares it in constant time. Hydra has its own compose file because compose
checks a required variable for every service of a file, and the transactor's commands
should not need the key (author, 2026-12-12). Hydra's system secret is drawn at random
on each start, and each client's secret by Hydra; none is written down.

What a real deployment must supply: an authorization server reached over HTTPS, its
issuer and JWKS URL, the audience Kura's tokens name, the tenant claim's name, and the
means by which that server writes the claim from data only its admin controls (for
Hydra, a hook like the dev one or a registry it owns); one client per tenant backend;
key rotation, which the JWKS cache follows; TLS in front of Kura.

Revisit: roles as named sets of scopes, and managing who has which; another
algorithm (ES256) or the token type `at+jwt` (RFC 9068) when an issuer needs them;
OIDC discovery for the issuer's URLs.

### The tenant comes from the token alone (issue 19)

From issue 17 to 18 the path named the tenant, `/tenants/{tenant}/...`, and the token's
tenant had to match it, or 403. Since issue 19 no path names one (author, 2026-12-12,
reversing the path of issue 17): every route reads and writes the ledger of the tenant
the token names. A token could not open another tenant anyway, so the path only gave a
caller a way to be wrong, and the server a check (`core/may-read?`) and a 403 to keep
byte for byte the same whether the other tenant existed. Both are gone. A good token
whose tenant this service does not have is 403: the issuer's mistake, not a customer
that is not on record (404). If a caller that works on several tenants with one token
appears (an operator, support), it gets routes of its own under `/tenants/{tenant}/`.

### Scopes (issue 19)

What a caller may do within its tenant is the token's `scope` claim, a space-separated
string (RFC 8693, RFC 9068), read by `kura.adapter.jwt` into a set. A `scope` that is
missing, or not a string, grants nothing: such a token may still read `owed`. Five
scopes, each for one kind of write or for the audit read; none implies another:

| Scope | May | Cannot |
|---|---|---|
| (none) | read `owed` | write anything |
| `ledger:write` | sign a customer up, record a later fact about one | issue, record a rule |
| `ledger:issue` | issue a period | record anything else |
| `ledger:rules` | record a tenant-wide rule | sign up, record a customer's fact, issue |
| `ledger:backdate` | together with `ledger:write` or `ledger:rules`: a fact or rule reaching a day before today | anything alone |
| `ledger:audit` | read a customer's history | write anything |

- `ledger:write`: record a sign-up or a later fact.
- `ledger:backdate`, as well: record a fact that reaches a day before today, that is,
  whose `:from` is before today, or, for a move, whose `:from` or `:to` is (author,
  2026-12-13: moving a change out of the past rewrites the past as much as moving one
  into it). "Today" is the service's, in UTC.
- `ledger:issue` (issue 21, author, 2026-12-13): issue a period, and nothing else.
  Issuing fixes an amount for good, so a caller trusted to record plan changes is not
  thereby trusted to bill: `ledger:write` cannot issue, and `ledger:issue` cannot
  record a fact. `core/missing-scopes` takes the write, a fact or `:issue`; issuing is
  not a fact, and needs `ledger:issue` only, whatever its period's dates.
- `ledger:rules` (issue 22, author, 2026-12-13): record a tenant-wide rule, and
  `ledger:backdate` too for one that takes effect before today. A price corrected for
  a past day changes what every customer of the tenant owes for periods already
  issued: the ledger working as designed, and the most far-reaching write there is.
  Which kinds of fact are rules is the core's knowledge (`rule-kinds`), so the HTTP
  adapter names no scope; the 403 says "to record this rule".
- `ledger:audit` (author, 2026-12-13): read a customer's history, and nothing else. The
  history shows other callers' ids and the values a correction replaced, which `owed`
  never shows, so it is narrow first: no write scope grants it, and it grants no write.
  `core/missing-scopes` takes `:audit` beside `:issue`, so the scopes stay named in one
  place and the HTTP adapter still names none; the 403 says "to read a customer's
  history" without a day, since today does not bear on a read.

Reading `owed` needs no scope: any good token of the tenant reads, as in issue 18. The decision
is `core/missing-scopes`, a pure function of the caller's scopes, the fact and today,
which reads no ledger; the HTTP adapter asks it, through `core/check-scopes!`, before it
looks the tenant up, and answers 403 with the missing scope and today. One exception
(issue 20 follow-up, author, 2026-12-13): a sign-up under an `Idempotency-Key` that was
already recorded is answered as the first time even when its first day is now before
today, or a retry across UTC midnight would be 403. So for `POST /customers` with a key
the order is: the token (401); the body and the key's rule (400); `ledger:write` (403),
still before any storage call; the key looked up, under `port/alone`: recorded with the
same details, 201 with the first id and date, with other details, 409, neither asking
`ledger:backdate`; not recorded, the full check (`ledger:backdate` for a first day before
today, 403) and then the sign-up. `missing-scopes` stays pure: given a key, it leaves a
sign-up's backdate out, and `core/sign-up!`, which reads the key, asks the full check
before it records a new customer. A tenant that does not exist is 403 after the scope
check, as before. Without a key nothing changes. `ledger:backdate` does not open issued
periods: a fact that would change one is still 409, whatever the scopes, because that
rule reads the record and lives with the billing rules. A fact whose date does not read
as one is judged not backdated and is then refused as malformed (400).

The dev Hydra grants scopes as any client credentials issuer does: a client is
registered with the scopes it may have (`--scope ledger:write --scope ledger:backdate`),
asks for some of them in the token request (`scope=ledger:write`), and gets
`invalid_scope` for one it was not given. By default Hydra v26.2.0 writes the granted
scopes as a list under `scp`; `STRATEGIES_JWT_SCOPE_CLAIM: string` in
`docker/hydra.yaml` makes it write the `scope` string Kura reads (the setting
`strategies.jwt.scope_claim`, one of `list`, `string`, `both`, read from the
configuration schema inside the v26.2.0 binary and tried on 2026-12-13: the token
carried `"scope": "ledger:write ledger:backdate"` and no `scp`). The token hook does
not change for scopes.

## Rules over HTTP (issue 22)

Bounds. The fact shapes in `port/Fact` were written for callers that held the ledger; a
request needs bounds, and they are in `port/Fact` too, so `core/record!` holds every
caller to them, and the HTTP adapter adds none:

- A plan name (`port/Plan`) is a keyword without a namespace whose name is 1 to 32
  lowercase ASCII letters, digits and hyphens, starting with a letter: in a price, a
  policy, a sign-up and a plan change alike. Before, `fact-of` turned any string into a
  keyword, and "a/b", "Pro", " x", "" and a name of 300 characters were each signed up
  (201), stored and shown back (tried on 2026-12-13); now each is 400.
- A price is 0 to 1,000,000,000 whole yen a month (author, 2026-12-13). Before, a price
  of 9,223,372,036,854,775,807 yen was recorded and `owed` then failed with a long
  overflow (a 500). At the bound a period's total is at most about 2,000,000,000 yen
  (tax at 100%), far inside a long: amounts stay exact ratios until one rounding step,
  the largest product is a price times 31 days, and credit summed over periods would
  need billions of periods to overflow. `the-largest-price-stays-exact-and-inside-a-long`
  checks two plans at the bound split in a month, tax at 100%, a 1% discount, then the
  price corrected to 0 and the overpayment carried as credit: 1,980,000,000 and
  -1,085,806,452, exact.
- A tax rate is 0 to 100 whole percent.
- Every existing test, the demo and the dev data already fitted.

A missing rule. An invoice needs a price for every plan with a line, and a tax rate
when it has lines, in force on the period's first day. Before, either missing failed
with a NullPointerException (a 500, tried on 2026-12-13). Now `kura.core.owed/invoice`
refuses it, `:kura/refusal :conflict`, with a message naming the rule ("No price for
plan :basic is in force on 2026-11-20; record one taking effect on or before it
first"): 409 on `owed` and on issuing, as for a missing overpayment policy, since the
request is right and the ledger lacks something the caller can record (author,
2026-12-13; the alternative, 404, would say the customer is not there). The check lives
in the invoice because only it knows which plans get a line; `kura.core.owed` thereby
knows one convention of the service, the refusal mark, and nothing else (the boundary
test says so).

No customer on a plan without a price (issue 23, author, 2026-12-13: "a plan with no
price need not be usable"). A sign-up or a plan change to a plan with no price in force
on its first day, or a move of a plan change to a day on which its plan has none, is
refused when it is recorded (409, nothing recorded), not found when someone asks
`owed`. The rule chosen is "in force on the fact's first day", over "any price on
record", so a mistyped plan and a plan whose price starts later are both caught. It is
one more check against the record in `core/check-against-record`, after the customer's
own checks, so a plan change for a customer not on record is still 404. "In force" is
not stated a second time: the check asks `kura.core.owed/invoice` for a one-day period
from the fact's first day and keeps only its missing-price refusal, so the rule and the
message are the invoice's own (a missing tax rate is not this check's business). A
price in the same list counts, wherever it stands, since the list is one write (the one
fact a list's order does not bind): the
prices known before the list, with a listed price correcting one with its plan and day,
plus the listed ones. A retry of a keyed sign-up already recorded is answered before
the check (issue 20), so only what would be recorded is checked. `owed` and issuing
keep their refusal for a period whose first day has no price, which a period starting
before the customer's first day still meets.

Rules and issued periods. A rule may take effect on any day, so it may reach a period
already issued: a price corrected for that period changes the invoice as known now, and
the difference is an adjustment to issue, while what was issued stays as issued (its
amounts are values, its price and tax rate references read as of the issuing
transaction; tried on 2026-12-13 by correcting price, tax rate, rounding and policy
after an issue). A cancellation dated on or before the first day of an issued period,
or a discount that would change an issued period, is refused instead (409, by
`check-against-record`). The difference is what each fact is about. A rule states the
terms: when the terms were wrong, every customer under them was billed wrongly, and the
ledger's way to put that right is an adjustment, which is what it exists for. A
cancellation or a discount is about one customer's periods: the ledger keeps a paid
period whole when service stops (issue 9), and gives a discount only for periods not yet
issued, so either one reaching an issued period would contradict a rule of the record
rather than correct the terms. No rule write
is refused because of what is on record.

## Periods (issue 21)

A period is one month: `end` is `start` plus one month by `java.time`'s `plusMonths`,
so 12 March runs to 12 April, except from a day on the customer's anchor schedule
(below). `core/check-month!` refuses, before the scopes and storage, a period that is no
month for any customer; `core/issue!` and `core/owed-for-month` then read the
customer's knowledge and refuse one that is not its month. A period that overlaps one
already issued to the customer, other than that same period, is refused (409); an
issued period's end is `calendar/month-end` of its first day, read from
`port/issued-periods`. The same period again issues an adjustment, or is 409 when
nothing is left to settle.

### The anchor day (2026-12-14)

A customer signed up on the 29th to 31st returns to the month's end after a short
month, as Stripe, Chargebee, Recurly and Lago bill: 31 January, 28 February (29 in a
leap year), 31 March, 30 April. `calendar/month-end` is the one place the rule lives: from
the anchor day, or from a shorter month's last day, a month ends on the next such day;
from any other day, the same day of the next month. Anchors 1 to 28 are therefore
`plusMonths` exactly, and a period starting off the schedule (a backend restarting a
cycle on an upgrade, or billing by calendar month) is one month as before (author,
2026-12-14: kept, not refused).

The anchor is the day of the month of the customer's first day of service, its
earliest plan change, until the first issue, which writes it on the customer
(`:customer/anchor-day`, added to every tenant at start) in the issuing transaction;
from then on the recorded day stands. So a move of the sign-up before any issue moves
the anchor with no write of its own, and one after leaves it. The anchor was not
written at sign-up because a move would then have to rewrite it while nothing is
issued: a business rule the core could pass to the adapter only through a new fact
kind or by placing the rule in the adapter. `port/knowledge` carries `:anchor-day`,
read by finding the attribute by its ident, as `:tx/by` is, so a database as known
before the attribute was added answers nil.

A customer issued to before this change has no recorded anchor; its sign-up's day
stands for it and its next issue records it. A move of such a customer's sign-up
before that next issue still moves its anchor. `check-month!` lets through, before
storage, the ends an anchor of 29 to 31 can give from a month's last day, so 28
February to 31 March reaches the customer's check, and is 400 for an anchor of 1
(the message names 28 March).

Why (tried on 2026-12-13, Basic at 3,100 yen, tax 10%): `issue!` keeps what was issued
by the period's first day, and a period's length does not enter its price, only the
share of it each plan was in force. October issued, then 15 October to 15 November
issued, were 3,410 each: 6,820 for a month and a half. A period of one day was priced
as a month (3,100), and 1 October to 15 November, after October was issued, had
nothing left to settle: 45 days for 3,100. No test or demo issued anything but one
month, so the rules went into `issue!` itself, for every caller. The author chose a
month from any day, the way ChatGPT Plus, Claude Pro and Stripe bill on the same day
each month, over whole calendar months.

Limits, written down and not fixed:

- Gaps are not guarded: which day billing starts is the caller's, so a caller that
  issues 15 to 15 and then 20 to 20 leaves five days never billed.
- The anchor cannot be chosen at sign-up or changed after the first issue (Stripe's
  `billing_cycle_anchor`); both can be added on the recorded value.
- Thirty-day periods are not offered: prices are monthly.

## Who made each write, and the request log (issue 24)

The caller is the access token's `sub` claim: with the client credentials grant, the
client's id (RFC 9068), so in dev `acme-backend`. The verifier requires it, 1 to 255
printable ASCII characters, the space included, as for an `Idempotency-Key`; a token
without a good one is 401, like one without a tenant claim. It is whatever the issuer
writes for the client, not a person's name.

The caller travels on the ledger value (author, 2026-12-13): the HTTP adapter opens the
tenant's ledger and asks `core/acting-as` for the same ledger acting as the caller, one
more operation on `port/Ledger`. No write changes its arguments, so the hundred or so
call sites in the tests, the demo and the dev data stay as they are and record no one
(allowed below HTTP, by decision). The alternative, one more argument on every write as
the recorded date is, was plainer and about a hundred edits, each passing "nobody".
A ledger acting as someone shares the lock of issue 19 with every other ledger of the
same tenant, signed or not, since the lock is keyed by the connection
(`writes-by-anyone-and-no-one-share-one-lock`).

Storage: one attribute on the transaction entity, `:tx/by`, a string, added by
`transact!` in the same transaction as the write, beside Datomic's `:db/txInstant`: a
write cannot be on record without it, and it cannot be changed apart from the write.
Every write path carries it: `record!`, `record-issued!` and `record-sign-up!`. A
sign-up answered again under its key records nothing, so it shows the first caller.

Reading: each reader already took the transactions of an entity's current values for
their time; it now also returns who made the last of them, as `:recorded-by`, and none
when that transaction has no `:tx/by`. The last is the one with the greatest t; every
transaction of one date carries that date's midnight, so among several of the same date
the log is asked (`t-of`), as for the order of issued entries. So a correction shows who
corrected, even the same day; what was issued keeps who issued it, and the facts and
rules it was issued from as they stood then. The attribute is found by its ident, not
named in the query: as known on a day before the start that gave a database
`:tx/by`, Datomic refuses a clause or `get-else` naming it ("Unable to resolve entity",
seen on Local, 2026-12-13). Checked on Local and Pro. `kura.core.owed` did not change: it
passes each fact and rule through under `because` whole.

The request log: one line of JSON per request on standard output, written with
Cheshire, no log library (author, 2026-12-13). A process manager or a container collects
standard output; shipping, rotating and searching are theirs. Fields: `at` (when the
request came, a UTC instant), `method`, `route` (the route as written here, such as
`/customers/:customer-id/owed`, absent when none matches), `path` (as sent), `tenant`
and `caller` (only when the token was good), `status`, `ms` (how long the answer took).
Never a header, the query string or the body, so never the token, the
`Idempotency-Key`, a fact's values or any secret; a test sends a token and a body and
finds neither (`every-request-leaves-one-line-with-no-token-and-no-body`). A path no
route matches and a method no route answers are logged, since the log wraps the
router. A request Jetty refuses itself (an encoded slash, a URI too long) is logged by
the JSON error handler without its path, which Jetty found malformed; one Jetty cannot
parse at all leaves no line. The sink is an option (`:log`, a function of one string)
of the handler and the server key, standard output by default for the server and none
for the handler, so tests collect lines without printing them.

```
{"at":"2026-12-13T08:01:02.345Z","method":"POST","route":"/customers","path":"/customers","tenant":"acme","caller":"acme-backend","status":201,"ms":12}
```

## A customer's history (2026-12-13)

`GET /customers/{customer-id}/history` answers who recorded, corrected or withdrew what
about one customer, and when, read through the service instead of the database. One entry
per fact, in the words of the write that made it: the fact kinds of `port/Fact` without
`customer` (`sign-up`, `plan-change`, `plan-change-moved`, `cancellation`,
`cancellation-withdrawn`, `discount`), plus `issued` with the period's first day
(`start`), `subtotal`, `tax`, `total`, `settled-as` and `credit-applied`, no lines and no
reasons (`owed` shows those). Each entry has `recorded` and, when made by a caller,
`recorded-by`. A correction is the same kind of fact again with `before`, the fact as it
stood; a move and a withdrawal carry `before` too:

```
{"history": [
  {"fact": "sign-up", "plan": "basic", "from": "2026-10-01", "recorded": "2026-10-01", "recorded-by": "desk-a"},
  {"fact": "plan-change-moved", "from": "2026-10-15", "to": "2026-10-18",
   "before": {"plan": "pro", "from": "2026-10-15"}, "recorded": "2026-10-10", "recorded-by": "desk-a"},
  {"fact": "cancellation", "from": "2026-10-20", "reason": "policy-violation",
   "before": {"from": "2026-10-20", "reason": "customer-request"}, "recorded": "2026-10-12", "recorded-by": "desk-b"},
  {"fact": "cancellation-withdrawn", "from": "2026-10-20",
   "before": {"from": "2026-10-20", "reason": "policy-violation"}, "recorded": "2026-10-13", "recorded-by": "desk-b"},
  {"fact": "discount", "percent": 10, "from": "2026-10-01", "until": "2026-11-01", "recorded": "2026-10-13"}]}
```

(trimmed; the whole scenario is `a-customers-history-tells-every-write-about-it` in
`test/integration/kura/adapter/http_test.clj`). The port returns the same maps with
`LocalDate`s and keywords.

It cannot be composed from `knowledge`, which reads one date's values as they stand: two
writes of one date (a cancellation and its same-day correction) are one value to it, and
a withdrawn cancellation is absent. So the port has a ninth operation, `history`, and the
`Api` a sixth call, `history` (`datomic.client.api/history` on Local, `datomic.api/history`
on Pro, wrapped in `hiding-password` as `as-of` is). No schema change: the stored
shape and the answers of the other routes are as they were.

How it is read (`customer-history` in `kura.adapter.datomic`): one query of the history
database for every datom of every entity whose `:plan-change/customer`,
`:cancellation/customer`, `:discount/customer` or `:issued/customer` ever named the
customer, with its transaction and whether it was added; a second for the transaction
that asserted `:customer/id`. Only the told attributes are kept (plan, reason, percent,
the days, the issued amounts), not references (customer, lines, rules), so another
customer's facts and the rules never come in, even from the same list. Datoms are
grouped by entity and transaction, each group one write; `stamped` gives each its
recorded date and caller, as the readers do; writes are put in recording order (the
date, then the transaction's t, read once per transaction) and folded per entity, so
each write sees the entity's values before it:

| What the write did to the entity | Entry |
|---|---|
| created a plan change, in the transaction that brought the customer on record | `sign-up` |
| created a plan change, cancellation, discount or issued entry | `plan-change`, `cancellation`, `discount`, `issued` |
| changed the day (`effective-from`): only a move does, a natural key holding its day | `plan-change-moved`, `from` and `to` |
| changed another value: a correction by natural key | the same kind, the new values, `before` |
| retracted every told value: only a withdrawal does | `cancellation-withdrawn`, `from`, `before` |

What the history cannot tell:

- A sign-up and a first plan change are both stored as a plan change; the one written
  with the customer's `:customer/id` is the sign-up. A record made before the sign-up
  fact existed, whose first fact was sent as a plan change, shows a sign-up.
- A correction that changes nothing (the same values sent again) adds no datom, so it
  has no entry: its transaction, with its date and caller, names no entity of the
  customer.
- The order inside one list is not stored: a list is one transaction, so its facts come
  by kind (plan changes, cancellations, discounts, issued), then by `from`. Which entries
  came from one list is not marked either: they share a date and caller, as two writes
  of one caller on one date do. Over HTTP a write is one fact, so this is about code
  that holds the ledger.
- A same-day correction and a move are told apart by the attribute changed, not by the
  date. A list that both corrects and moves one plan change would give two entries, the
  move then the correction; such a list is refused as separate writes (the store would
  refuse it too: two days for one attribute in one transaction), so only a transaction
  written by hand has one
  (`a-plan-change-corrected-and-moved-in-one-write-is-two-entries`).
- A wrong cancellation day put right by withdrawing then cancelling shows as a
  withdrawal and a new cancellation, which is what was recorded; one recorded again
  after a withdrawal is a new entity, so it has no `before`.
- The idempotency key and what a sign-up sent are not told: the request log never holds
  the key, and the history does not show it either.

Cost: four queries (two on the history database, two for the stamps) and one t per
distinct transaction, then one pass. 402 entries (400 corrections of one discount) took
13 ms on Local in memory in the prototype. Query results are a vector on Local and a set
on Pro; nothing depends on their order. No paging. The rules are read apart, below.

## The rules' history (2026-12-14)

`GET /rules/history` answers who recorded or corrected each tenant-wide rule (a price,
tax rate, policy, rounding or renewal rule), and when, with the rule as it stood before a
correction. Same scope as a customer's history, `ledger:audit` and only it, refused
before any storage call with its own message ("to read the rules' history"). One entry
per rule, in the words of `POST /rules` (`price` with `plan`, `yen`, `tax-treatment`;
`tax-rate` with `percent`; `policy` with `plan`, `on-overpayment`; `rounding` with
`mode`, `tax-level`; each with `from`), plus `recorded`, `recorded-by` when made by a
caller, and `before` on a correction. A tenant with no rule on record answers 200 and an
empty list, not 404: the tenant is the token's, and an empty rule book is a state.

A rule is never moved or withdrawn, only recorded and corrected by its natural key, so an
entry is either new or a correction; a rule with another `from` is a new entity, not a
correction. Datomic keeps the value a correction replaced, which is what `before` reads.

How it is read: `rule-history` in `kura.adapter.datomic` takes the datoms of every entity
that ever held `:price/effective-from`, `:tax/effective-from`, `:policy/effective-from`
or `:rounding/effective-from` from the history database, and hands them to
`told-history`, the fold `customer-history` uses too (pulled out of it; only the query
differs). The told attributes gained the rules' (a reference never is told, so no
customer fact comes in), `:tax` entities are told as `tax-rate`, and one list comes by
kind (price, tax rate, policy, rounding, renewal), then by `from`, then by plan. The default
rounding, in force while no rounding rule is on record, is not a write and has no entry.
One new port operation, `rule-history`; no new `Api` call, no schema change.

Not done: filters and paging (a tenant's rules are few), a history of the tenant itself.

## Renewal (2026-12-14)

Stage 3's first issue. A tenant turns renewal on with a rule, `{"fact": "renewal", "on":
true, "from": day}` on `POST /rules` (`ledger:rules`, `ledger:backdate` for a day before
today), and off with `"on": false`; one per day, corrected by the same day, in the rules'
history. A month is renewed when the rule in force on its first day says on; no rule is
off (author, 2026-12-14: a tenant's choice, off unless set; a rule rather than a setting
in the configuration, which would need a restart and keep no record of who set it).

What renewing one customer on a day is, as data (`kura.core.renewal/renewal`), as first
built; the collection's steps that follow `done` here since are under "Collection" below:

```mermaid
flowchart LR
  F["find-next: next-month"] -->|"due"| I["issue: core/issue!"]
  F -->|"not-due"| D(["done"])
  I -->|"issued"| F
  I -->|"nothing-to-settle"| D
```

The next month is, on the customer's anchor schedule (`calendar/month-end`), the one after the
last month issued, or else the first from its first day of service; the first such month
that has begun by today and whose first day renewal is on for. Issuing it is `core/issue!`,
as by hand, recorded on today and by `renewal`. A refusal with nothing to settle (a month
after a cancellation) ends the run; any other refusal, such as an overpaid month with no
policy, is the customer's error, and the other customers still run. Issuing by hand goes
on beside it: either way the month is issued once, and the other finds it settled.

Why a workflow as data, and why it resumes. The engine (`kura.core.workflow`) keeps no
state, and neither does the renewal: each step reads what the ledger holds, and the one
step that writes is one Datomic transaction under the ledger's lock. So a run stopped at
any boundary between steps, or killed during one, is resumed by running it again, and a
run repeated on a day issues nothing twice. Checked in `kura.renewal-test` by stopping a
four-month run, the service up on five days of it (so 11 April catches up on two months),
before each of its steps in turn and running again from that day: every time, the same
months, on the same days. Since the retries issue the stop-anywhere tests run on the days
something happens, not every day, which took the suite from about 7 minutes to under one. A
step that talks to something outside the ledger (collecting a payment, the next issue)
cannot be resumed this way alone: it needs a key per attempt, recorded before the call.

The schedule. `:kura.adapter.schedule/renewal` runs at start and every hour (shortcut:
hourly, not at midnight; a month is issued up to an hour after it begins). Every tenant's
customers are read each run, renewal on or not (shortcut: the rule is read with a
customer's knowledge; a read of the tenant's rules alone when tenants grow large). One
Kura process per store, as for every write: a second process would renew too, and the
lock that keeps an issue once is inside one process.

Storage. `:renewal/on` (boolean) and `:renewal/effective-from`, added to every tenant at
start (`up-to-date!`). They are read by their idents, as the anchor day is, since a
database as known before the start that added them refuses a clause naming them. Checked
by `a-store-made-before-renewal-rules-reads-and-records-them`.

Limits: the schedule's clock is UTC midnight's day, as the service's is; nothing tells
anyone a month was issued; a month whose first day renewal was off for stays unissued,
by hand or not at all.

### Collection (2026-12-14)

Stage 3's second issue. After issuing, the same workflow collects, for a tenant whose
renewal is on, every amount issued as a charge with something due (the charge less credit
applied) on a day renewal was on, whoever issued it (author, 2026-12-14). Not a refund,
carried credit, a month with nothing due, or what was issued before renewal was on.

```mermaid
flowchart LR
  F["find-next"] -->|"due"| I["issue"]
  F -->|"not-due"| C["collect-next"]
  I -->|"issued"| F
  I -->|"nothing-to-settle"| C
  C -->|"none"| D(["done"])
  C -->|"new"| R["record-attempt"]
  C -->|"pending"| G["charge"]
  R -->|"recorded"| G
  G -->|"answered"| A["record-answer"]
  G -->|"no-answer"| D
  A -->|"recorded"| C
```

Why it resumes, now that a step talks to something outside the ledger. The attempt, with
its key, is one transaction before the port is asked; the answer is another after. A run
stopped between them, or a port that charged and gave no answer (a timeout), leaves an
attempt on record without an answer, and the next run asks again under the same key. That
holds only because the port answers a key it has seen with its first answer and charges
nothing more, as real gateways' idempotency keys do: the contract of `port/Payments`.
Checked in `kura.renewal-test` by stopping a run before each of its steps in turn, the
one after the port charged included, and by a gateway failing before and after charging:
one charge per amount due every time. A declined attempt is an answer: it is tried again
only as a retry, under a new key (below).

Storage: an attempt is an entity keyed by `:collection/key` (unique), pointing at the
issued entry, with the period's first day and the amount; its answer adds
`:collection/outcome` and `:collection/reference`. The customer's history tells the first
write as `collection` and the second as `collected`.

Limits: the simulated gateway is in memory, so after a restart an attempt left without an
answer is charged again in it (a real gateway keeps its keys); there is no real gateway,
and no payment details of any kind.

### Retries, and the last decline (2026-12-14)

Stage 3's third issue. A tenant-wide rule on `POST /rules`, `{"fact": "retries", "days":
[1, 3, 7], "from": day}`, lists the days after a payment's first decline on which to try
it again (author, 2026-12-14: counted from the first decline, so the rule reads as the
whole schedule). Each retry is a new attempt under a new key, by the first run on or after
its day; a paid answer ends them. When the rule's last attempt is declined, the customer
is cancelled from the end of its last issued period, by `renewal`, reason
`payment-failed`, through `core/record!` as any cancellation (author, stage 3: not
suspended, not left past due). With no rule, nothing is retried or cancelled.

`collect-next` decides each amount's step from its attempts and the rule
(`collection/step-for`, pure): `new` (a first attempt, or a retry whose day has come),
`pending` (an attempt not answered), `give-up` (the last declined), or nothing (paid, a
retry not due yet, or declined with no rule). `give-up` goes to `cancel`, then back to
`collect-next`, which passes the amount over once the customer is cancelled by that day.

Which rule a payment follows: the one in force on the day of its first decline, as known
now. A rule taking effect after the first decline does not change that payment's
schedule; a correction of the rule in force (the same `from`) does. A cancellation for a
failed payment that is withdrawn is not made again: giving up reads the customer's history
for one, the only read of a history in the workflow.

Storage: `:retries/days`, an edn vector as a string, one value a correction replaces whole
(a list of numbers would need its old values retracted on each correction), and
`:retries/effective-from`, read by their idents. Attempts are read in the order recorded
(their keys are random), each with the day it was answered.

Checked in `kura.renewal-test`: `[1, 3, 7]` retries on 1, 3 and 7 February a payment
declined on 31 January and cancels from 15 February on the 7th; `[2]` and `[]` change the
days with no code change; a paid retry; a withdrawn cancellation; stopped before each step
of a run with retries, the same attempts and one cancellation.

Limits: the declined amount stays due on record (no write-off); nothing tells the customer;
no suspension or past-due state.

## The operator's page (2026-12-14)

Stage 3's exit 5. A tenant's operator reads one customer's account in a browser: what it
owes for each of its months, why, and its history. The page is `kura.browser.operator`,
compiled to one script that Kura serves at `/operator` with the page and its style, when
the HTTP server is configured with `:operator`. The page's Content-Security-Policy lets
it reach Kura and the issuer only.

Sign-in, dev only: the page sends the browser to Hydra with an authorization code
request and a PKCE challenge, as client `<tenant>-operator`. Hydra sends it to
`kura.dev-login`, which accepts the login (the subject is the client's id) and the
consent (the scopes and audience asked for) at once. Back on `/operator`, the page trades
the code and its verifier for a token at Hydra's token endpoint, which allows Kura's
origin (CORS). The token hook writes the tenant claim from the client's metadata, as for
any client. The client is registered with `ledger:read ledger:audit` only, so Hydra
grants no write scope, and the API refuses the token on every write route (a test).

The page (reworked in the wrap-up, 2026-12-15, after the author found the first one poor for
a work tool): the customer and month are in the URL (`#/<customer>/<month's first day>`),
kept across the issuer's round trip, so a reload, the back button and a shared link work.
It reads the history once and draws from it, in `kura.browser.account`, where the account
stands (status, plan today, first day, credit balance, last payment, cancellation) and a
statement of a row a month up to the cancellation (issued, credit used, the collection's
outcome); it asks `owed` for the one month selected; and it lists the history, filtered
by kind, each entry linked to its month. Kura keeps no names, so the operator brings the
id; a list of customers would need a route of its own (not taken, option B).

Shared code: `kura.core.owed` and `kura.core.calendar` are `.cljc`. The page works out the
customer's months from the history's plan changes (`anchor-of`, `month-end`) and the
invoice again from the reasons `owed` returned (each line's plan change and price, the
tax rate, the rounding, the discount and the cancellation), and shows whether its total
agrees with the server's. Two things changed for it: an amount is an integer numerator
over a denominator, not a ratio, checked against the ratio version on 20,000 generated
invoices before that went and against `BigDecimal` by a test that stays; and a day is a
`LocalDate` on the JVM and an ISO string in JavaScript. `kura.calendar-test` and
`kura.owed-test` run on the JVM and on Node (`kura.shared-tests`), the same assertions;
the month ends from 1,200 days for every anchor give the JVM's figure.

Checked end to end in headless Chrome over the DevTools protocol: acme's operator signed
in and read the dev customer's months from July 2026 to January 2027, the browser's
invoice agreeing with the server's in each, the prorated ones included. Reviewed by the
author (2026-12-14). The reworked page, the same way in light and dark (2026-12-15): a
shared link opened before sign-in came back to its month after it, every month of the
statement agreed, a reload kept the month, and the history's filter held; the readings
of the history are tested on Node (`kura.account-test`: corrections, moves, withdrawals,
a paid retry, an unanswered one). Accepted by the author.

Limits: reads one customer by its id, no list; the dev sign-in only, which accepts anyone
who reaches 127.0.0.1; the token stays in the tab's `sessionStorage`. The anchor comes from
the history's plan changes, not from the anchor day the first issue recorded; they differ
only when a plan change earlier than all the others was recorded after it, and then the
API refuses the month (400) and the page shows its message. Tried in headless Chrome only.

## How a schema change reaches every tenant (issue 20)

When a store starts (`ig/init-key` of `kura.adapter.datomic-local/tenants` and
`kura.adapter.datomic-pro/tenants`), it lists its tenants and gives each database the
attributes of the current schema it lacks: `datomic/up-to-date!` transacts the whole
schema, recorded on the UTC day of the start, once per database that lacks an
attribute. A database that has them all gets no transaction, so a restart costs a query
per tenant. A tenant created later is created with the current schema.

The first change is issue 20's: two attributes on the customer entity, written once,
with the sign-up. `:customer/sign-up-key`, a string, `:db.unique/value`, the key the
customer was signed up under; and `:customer/sign-up-request`, a string, what that
sign-up sent: its plan and first day as an edn vector of two strings, such as
`["basic" "2026-12-13"]`. A retry is compared with this, not with the customer's plan
now. `port/Fact` and `kura.core.owed` did not change. The second is issue 24's: `:tx/by`
on the transaction entity, who made a write; a database made before it takes it at
start and shows its earlier writes as made by no one
(`a-tenant-made-before-callers-takes-them-once-a-store-starts`, Local and Pro).

- Why at start, and why in the bindings: the change must be in before a request could
  use it, and the start is the one moment every process passes. It lives where the
  tenants are known: `kura.adapter.datomic` may not know tenants, and the bindings'
  start is the store's start, so the tests, which start only the store, get it too. A
  separate Integrant key would be a second part with the store's purpose.
- Why the date of the start: a recorded date may not go back, and the first schema is
  recorded on 2026-01-01; a database's latest date is at most today.
- Asserting an attribute as it is changes nothing: tried on Local and Pro
  (`asserting-the-schema-again-changes-nothing`: the transaction holds only its own
  instant). The upgrade asserts nothing about the attributes that were there
  (`an-upgrade-recorded-on-a-day-hides-nothing-recorded-that-day`).
- The upgrade is stamped with a day's midnight, like every fact recorded that day. As
  of any earlier day it is not there, so what was known before is unchanged. As of that
  day, Datomic keeps every transaction stamped with the instant: a fact recorded the
  same day after the upgrade, and a sign-up under a key, are both known that day, and
  so is everything recorded that day before it. Checked on Local and Pro by the same
  test and by `a-tenant-made-before-the-key-takes-keys-once-a-store-starts`, and on
  Pro against a database made by `docker/durability.sh` before the change (2026-12-13).
- Limits. Only additions: an attribute removed, renamed or with another type needs its
  own means. Two processes starting at once may both transact the schema, harmless
  since it changes nothing. A tenant created by an older process after a newer one
  started gets the older schema until the next start. Starting takes one query per
  tenant, and the first start after a change one transaction per tenant; fine for tens
  of tenants, to revisit for thousands.

## Critical points

- The fact and rule schema in `kura.adapter.datomic`, and the fact shapes in
  `kura.port`. Everything depends on them; changing the schema later means migrating
  stored data, and changing a fact shape breaks every caller. Since issue 22 the shapes
  also hold the bounds a request needs (plan names, a price of 0 to 1,000,000,000 yen,
  a tax rate of 0 to 100): loosening one lets a request reach the arithmetic with what
  it cannot take.
- Recorded time is an argument of every write in `kura.core`, never the clock. It can
  only increase and never be in the future; the adapter refuses otherwise with a plain
  message. Over HTTP (issue 19) it is today by the server's clock, in UTC, and who may
  record a fact reaching before today is the scope `ledger:backdate`. A client cannot
  cause the adapter's date refusal: the server's today is never after the adapter's
  (both are UTC, read in that order), and never before the last recorded date unless
  the machine's clock steps back across midnight, or a recording was made outside the
  service with a later date. Such a refusal would be 500, as an unexpected failure.
- Every recording on a date is stamped with that date's midnight, and Datomic, asked
  as of an instant, keeps only the first transaction stamped with it. So `as-known`
  asks as of the day's last moment (found and fixed in issue 12; before that, a second
  recording on the same day was missing from that day's view). Datomic Pro behaves the
  same. It returns the current value for a date after the last transaction, which
  Datomic Local would reject and Pro accepts.
- Effective dates are calendar dates stored as UTC-midnight instants, and the
  service's day is UTC (author, 2026-12-13): no time zone is configured. Until 09:00
  Tokyo time the service's today is a Tokyo caller's yesterday, so a fact from the
  caller's today is not backdated, and one from the caller's yesterday is judged
  against UTC's today. A tenant with its own zone would need the zone in the ledger
  and in the adapter's date checks, which are UTC today.
- Money is whole yen. Amounts stay exact (an integer numerator over a denominator, since
  2026-12-14; ratios before) until one rounding step, set by
  the rounding rule in force on the first day of the period; with none recorded the
  default is half up, per line. A line's amount is what the price charges, so with a
  tax-inclusive price the subtotal is not the sum of the lines; `total = subtotal +
  tax` always holds.
- An adjustment needs the customer's credit entries from every period, not the period
  alone. The amount due is a record only once issued: two open periods asked on the
  same date each see the whole balance.
- `core/issue!` asks, computes and stores in one step, so a stale adjustment cannot
  be issued (issue 12). Since issue 21 the step also refuses a period that overlaps
  one already issued; checked by `a-month-issued-twice-at-once-is-issued-once`, which
  without `port/alone` gets 201 twice and two issued records for one period. The adapter's `record-issued!` still stores what it is given;
  only `kura.core` calls it.
- An issued explanation's values are those of the issuing moment, but it is assembled
  by today's reader code: changing the readers changes how old explanations look.
  Line order is restored by sorting on the plan change's start, not stored. Reading
  issued facts runs every rule reader once per fact; pull the references directly if
  reads get slow.
- Datomic Local fails a `:find` that names an entity both bare and inside a pull, and
  so does Pro; readers take the id through the pull.
- Query results are a vector on Datomic Local and a set on Pro, so no reader may
  depend on their order. Issued facts and credit entries are sorted by the date
  recorded, and the same day's by the transaction's t, which Datomic promises grows
  with each transaction (https://docs.datomic.com/glossary.html#t). Entity ids are not
  used for order: the same glossary calls them opaque. The client API has no `tx->t`,
  so on Local the t is read from the log (`tx-range`).
- A refused transaction throws an `ExceptionInfo` on Local but another exception type
  on Pro. Nothing catches Datomic's errors; whatever does must handle both. The HTTP
  adapter maps only `ex-info`s carrying `:kura/refusal` to a status; Datomic's, Local's
  included, are 500.
- The Pro password in `config/pro.edn` and `docker/transactor.properties` is a
  dev-only one, not a secret. A real deployment reads its secret from the environment:
  `:uri #kura/secret-from-env "KURA_DATOMIC_URI"` (`config/production.sample.edn`), which
  stops the start with a plain line when the variable is not set. Either reader gives a
  char array, which prints as an opaque object, so neither the tenants record nor an
  Integrant error that holds it or the options shows the secret. The Pro tenants turn the
  address into a string only to call the peer.
- A password the address cannot carry (issue 26). Tried on 1.0.7745 against a second
  transactor whose password held `&`, `#`, `%` and a space: no form connects. Raw, `&` and
  `#` cut the password and a space fails Java's URI parse, whose message quotes the whole
  URI; percent-encoded, the password reaches storage still encoded ("Wrong user name or
  password"), and `%20` fails the parse after Datomic decodes once; double encoding
  arrives encoded too. So with `:host`, `:port` and `:password` the adapter refuses at
  start, before any connection, a password outside `A-Z a-z 0-9 - . _ ~`, with one line
  that says to change it on both sides. With `:uri` the encoding is the operator's.
  Tried on PostgreSQL (issue 27, driver 42.7.11) with a throwaway role: a password
  percent-encoded once connects whatever it holds (`& # % + @ : / ? = ; ' " \ ! $ ~ *`,
  space); encoded twice, it arrives encoded; raw, `&` cuts it, `%` and `+` are decoded and
  `#` cuts the address (`No suitable driver`). So the rule is "encode once", in README.md;
  the adapter refuses only what it can know, a raw `#` in a `:uri`, which no address
  holds, with one line.
- Secrets in what is printed (issue 26). When a Pro store starts, it adds to one set for
  the JVM (the peer's connections are the JVM's) the part of its address after `*`, which
  holds every credential in each URI form Datomic documents, and each `password=` or
  `secret_key=` value in it, each as given, percent-encoded (`+` and `%20`) and decoded.
  An exception leaving the Pro adapter (`hiding-password`, around every peer call) whose
  printed form holds any of them, or a value after `password=`, is replaced by one
  carrying its chain's messages with them as `<hidden>`, longest first, and without the
  original's data or causes; others pass as they are, so Datomic's own exception types
  still reach the callers. A `:uri` store's first call at start is wrapped the same way
  into one line, `No Datomic storage reached at the configured :uri: ...`. Checked by
  `the-password-is-never-printed` and `a-secret-is-hidden-in-whatever-form-it-is-printed`
  (the secret raw and encoded in the address, in a message, in ex-data and in a cause,
  without `password=` before it), whose assertions never print what they compare.
  Not covered: libraries that log through `java.util.logging` (Datomic's JDBC pool
  printed connection failures to stderr, none with a secret in the cases tried: in issue
  27 on PostgreSQL, a wrong password, PostgreSQL stopped at start and while running, the
  transactor stopped, an unknown host and one that never answers, with a password holding
  `& # % +` and a space, grepped raw, encoded and cut); a cut-off
  piece of a secret printed without `password=` before it, as a raw `&` in a `:uri`
  password would cause; peer calls outside `hiding-password` (`release`, `tx->t`); a very
  short secret, hidden wherever its characters appear.
- Backup and restore are Datomic's, run in the container (`<db>` a database name):
  `docker exec kura-transactor bin/datomic backup-db "datomic:dev://localhost:4334/<db>?password=kura-dev" file:/backup/<db>`
  and `docker exec kura-transactor bin/datomic restore-db file:/backup/<db> "datomic:dev://localhost:4334/<new-db>?password=kura-dev"`.
  On PostgreSQL the same in `kura-transactor-sql`, with the address of README.md. Restore
  needs the peers stopped. It was checked only into emptied storage, under a new name,
  dev and PostgreSQL (`docker/durability.sh`, `docker/durability.sh sql`), not over a live
  database.
- A cancellation dated on or before the first day of a period already issued is
  refused, because it would empty that period and create an overpayment. In a record
  stored before a cancellation was final, a plan change after it may keep the period
  whole; the check refuses then too.
- The invoice still reads a plan change dated on or after a cancellation as a new
  sign-up (`owed/invoice`), so records stored before 2026-12-13 with one read as a
  return, as they did. No new one can be recorded: such a plan change, a move with
  either day on or after a cancellation, a cancellation on or before a plan change, and
  a sign-up for a customer already on record are refused (409); a customer returning
  after a gap signs up again under a new id. `:sign-up` is its own fact at the port but is stored
  as a plan change; if scheduled plan changes are added, it must become its own stored
  fact. A cancellation is withdrawn (`:cancellation-withdrawn`); the withdrawal itself,
  who made it and when, is read through the customer's history (`GET .../history`).
- The as-known date stays a required parameter of the read route, though the service
  has a clock since issue 19. A default of "today" is a small change, not made.
- Entity ids are not exposed over HTTP. If a route ever takes one, a public
  identifier is needed first, not Datomic's.
- Not handled over HTTP yet: reading the rules back; idempotency keys for later facts,
  for issuing and for rules; listing what was issued; voiding or
  reissuing (a later fact sent again is
  recorded again, harmless for its natural key; a move sent again is refused, 409, as no
  plan change is on its `:from` any more, unless one is there again by then, moved back or
  newly recorded, with its `:to` free and both days before any cancellation: that one is
  moved again; a withdrawal sent again is refused alike, unless a cancellation is on its
  day again); roles as named sets of scopes; creating a tenant; TLS; an OpenAPI
  document; listing customers or reading a customer's facts back as they stand (the
  history tells the writes, not the result); listing writes by caller or by day; the
  history of tenant-wide rules; paging a history.
- Who made a write (issue 24) is what the issuer wrote in `sub`, trusted as the tenant
  claim is: an issuer that gives two clients one `sub` makes them one caller. It is kept
  on the write's transaction and cannot be corrected; a write made below HTTP, by code
  that holds the ledger, names no one. The request log holds the caller and the tenant
  and is as sensitive as they are; it holds no token or body by construction (`log-line`
  names its fields). A request Jetty cannot parse at all leaves no line.
- The verifier decides who reads and writes which ledger. What it accepts: RS256 signatures by a
  key in the configured issuer's JWKS, that exact issuer, the configured audience among
  the token's, `exp` present and not past (with 60 seconds of skew), `nbf` not ahead,
  the tenant claim one non-empty string, and since issue 24 a `sub` claim of 1 to 255
  printable ASCII characters. Loosening any of these, or reading the tenant
  from anything but the checked claim, opens other tenants' ledgers; reading scopes from
  anything but the checked `scope` claim lets a reader write. Covered by
  `kura.adapter.jwt-test` (twenty kinds of bad token, five of them about `sub`, `alg: none` and HS256 keyed with
  the public key among them, and the scope claim's forms),
  `the-tenant-comes-from-the-token-alone` and
  `recording-needs-its-scopes-before-any-storage-call`.
- A token for a tenant this service does not have is 403 with one message, the same for
  a read and a write; the message does not name the tenant. Since no path names a
  tenant (issue 19), a caller cannot ask about another tenant at all, so there is no
  list of tenants to leak.
- A token stays good until it expires; Kura cannot revoke one. Hydra's default is one
  hour.
- Whether a tenant exists is asked of storage on every request: `ledger-of` lists
  every database (`tenant-names`), about 6 ms on Pro's dev storage, more than the
  question itself. Not cached, by decision; an issue candidate in PRODUCT.md.
- A tenant is listed only once its schema is in. On Pro, `create!` makes the database
  under a name outside every prefix, `creating-<uuid>-<prefix><tenant>`, records the
  schema there and renames it to `<prefix><tenant>` with `rename-database`. Datomic's
  documentation says only "Renames the database specified by uri to new-name. Returns
  true if rename succeeded" (https://docs.datomic.com/clojure/index.html); tried on dev
  storage, a rename onto a name that exists fails with
  `:db.error/rename-database-failed` and changes neither database, of eight renames onto
  one name at once exactly one succeeded (five rounds), and a connection open before
  the rename keeps working. A creator that loses the race, in this process or another,
  deletes its own database and opens the winner's, so the schema is recorded once in
  the tenant's database
  (`creators-in-two-processes-racing-for-a-tenant-leave-one-database-with-the-schema-once`,
  two records of one store standing for two processes). A creation that dies before
  its rename leaves its `creating-` database, never listed: a `:fresh` store deletes it
  at halt; on another store it is deleted by hand, because the next `create!` cannot
  tell it from another process's creation in progress. A `:prefix` that is the start of
  `creating-` (the empty one too), which would list such names, is refused at start. Within one process the lock on the tenants
  spares the other callers wasted work
  (`a-tenant-created-at-once-by-several-callers-gets-the-schema-once`).
- On Local, in memory, every caller is in one process and the client API has no rename.
  `create!` and `tenant-names` hold the same lock, so a request that asks for the
  tenants while one is being created waits until its schema is in. Local's
  `create-database` answers true whether or not the database existed, so the lock is
  also what keeps a second creator from recording the schema again. Checked on both by
  `a-tenant-is-never-listed-before-its-schema-is-in`.
- A schema change reaches every tenant's database when a store starts (issue 20; see
  "How a schema change reaches every tenant"). An upgrade that removes or changes an
  attribute is not covered: only additions are.
- A sign-up's idempotency key is unique in Datomic (`:db.unique/value`), so two
  customers under one key cannot both be stored, whatever the lock. Within one process
  the lock keeps a retry from reaching the write; a writer that the lock does not hold
  back, another process, gets Datomic's refusal, and `record-sign-up!` reads again and
  answers with what the other recorded, so the caller goes on as for a retry. Checked by
  `a-sign-up-sent-twice-at-once-under-one-key-is-one-customer` (fails without both the
  lock and the unique key: two customers) and `a-key-taken-by-another-writer-is-found-not-doubled`.
  Not tried with two JVMs: a Pro peer in another process might not see the winner yet
  when it reads again, and its refusal would then be a 500.
- A JVM that calls `shutdown-agents` before it exits would refuse the futures the Pro
  peer deletes through; the shutdown hook in `kura.service` gives Clojure a new pool
  first, so fresh databases are still deleted.
- Validation happens in `kura.core/record!` and `issue!`, before the transaction, and
  since issue 19 the check and the write run as one step: the core asks the port to
  run them alone (`port/alone`), and `kura.adapter.datomic` answers with a lock per
  connection (author, 2026-12-13: behind the port, not in the core). Both bindings
  hand out one connection per database, so two requests that each open the tenant share
  the lock; checked on Local and on Pro by
  `two-writers-at-once-cannot-both-pass-a-check-only-one-should-pass`, which fails
  without the lock (two moves onto one day both recorded). The limit: the lock is inside
  one process, so one Kura process per store. A second process would slip between a
  check and its write; the upgrade then is a transaction function that refuses a stale
  basis (the t the check read), which holds across processes and needs Kura's code on
  the Pro transactor (tried on Local only, 2026-12-12). The operator's command (issue
  25) is such a second process, but it writes to no existing tenant's ledger: it creates
  a database under a name of its own and renames it into place, which holds across
  processes, and a running service sees the tenant on its next request, since it lists
  the databases each time (`a-running-service-answers-for-a-tenant-the-command-created`,
  two stores on one prefix standing in for the two processes; tried by hand with two
  JVMs on Pro, 2026-12-13). One write it can make: its start brings every tenant's
  schema up to date (issue 20), so a command newer than the running service changes the
  service's databases under it; the README says to run the same version. Writes of one tenant wait on
  each other; reads do not take the lock. Within one list of facts,
  each fact is checked against the record as the facts ahead of it leave it (`after` in
  `core/record!`, a fold over the customer's plan changes, cancellations and discounts),
  so a list records what its facts sent one by one would, or nothing; the list's prices
  alone count wherever they stand. A fact naming a natural key an earlier fact of the
  list names is refused unless equal (the correction note above), since the adapter
  writes the whole list against the record before it. Issued periods are read from the
  record, a list of facts issuing none.
- Known limits from the review of issue 17, recorded in issue 18 and not fixed (the two
  about the Pro password were settled in issue 26, above):
  - On Local, `tenant-names` takes the creation lock on every request, so requests wait
    on each other and on a tenant being created.
  - `kura.service/start` merges its overrides into every key's options, so every key
    must be a map, and an override meant for one key reaches all of them.
