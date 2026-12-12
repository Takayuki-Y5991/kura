# Kura (working title) architecture

Structure reviewed by the author on 2026-12-03; ports and adapters built and agreed
on 2026-12-05. Covers stage 1 (core ledger), the port in front of it, the storage
chosen for stage 2 in issue 15 (2026-12-11), the one read-only HTTP route of
issue 16 (2026-12-12), and tenants as a database each (issue 17, 2026-12-12).

## Purpose and users

See PRODUCT.md. One local user; readers of the repository are the second audience.

## Overall structure

```mermaid
flowchart LR
  C[tests, demo] -->|create-tenant!, ledger-of, owed-as-known, on-record?, record!, issue!| A[kura.core]
  H[kura.adapter.http: Ring on Jetty, reitit, Cheshire] -->|ledger-of, on-record?, owed-as-known| A
  W[HTTP client] -->|GET /tenants/:tenant/customers/:id/owed| H
  A -->|plain maps| O[kura.core.owed]
  A -->|Ledger: knowledge, record!, record-issued!, issued-periods| P{{kura.port}}
  A -->|Tenants: tenant-names, open, create!| P
  P -.Ledger implemented by.-> M[kura.adapter.datomic: schema, readers, writes, Api]
  P -.Tenants implemented by.-> L[kura.adapter.datomic-local]
  P -.Tenants implemented by.-> R[kura.adapter.datomic-pro]
  L -.extends the Api of.-> M
  R -.extends the Api of.-> M
  L -->|client API, a database per tenant| D[(Datomic Local, in memory)]
  R -->|peer API, a database per tenant| T[(Datomic Pro: transactor in Docker, dev storage)]
  O -->|invoice and adjustment, with :because| A
  F[config/local.edn or config/pro.edn] -.Integrant starts the tenants as :kura/tenants.-> L
  F -.-> R
  F -.with -M:serve, also the dev tenants and the server.-> H
```

A tenant is a Datomic database. `kura.core` turns a tenant's name into that tenant's
ledger once, at the edge; from there on a ledger is one connection to one database, and
no billing rule or query knows tenants exist. Both bindings share one ledger record with
one schema, one set of readers and one set of writes; they differ only in five calls
(current database, transact, query, as-of, the t of a transaction), which go through the
`Api` protocol, and in how they list, open and create databases. The configuration file,
not code, says which one runs.

The central idea: facts (what customers did) and rules (prices, tax rates) live in the
same database, so one database value taken as of a date holds everything that was
known then. An old invoice is reproduced by running the same pure function on the
old value. No query mentions recorded time.

## Purpose of each component

- `kura.core`: the use cases. Ask what is owed as known on a date, ask whether a
  customer is on record as known on a date, record facts, issue an adjustment; create a
  tenant (`create-tenant!`) and find a tenant's ledger (`ledger-of`). Holds the tenant
  name rule (`Tenant`) and checks every name against it before storage sees it. The
  only namespace callers use.
- `kura.core.owed`: turn facts and rules into an invoice and an adjustment. Pure; no
  database and no clock.
- `kura.port`: what the core needs from storage, in billing terms: the `Ledger`
  protocol, the fact shapes with the customer id rule (`Customer`), and the `Tenants` protocol (`tenant-names`, `open`,
  `create!`), which gives each tenant its ledger.
- `kura.adapter.datomic`: store facts and rules, and return them as they were known
  on a date, common to both bindings: the ledger record, the schema, the readers, the
  writes and the `Api` protocol of five calls. Requires no Datomic library; it reaches
  Datomic only through `Api`. Knows nothing of tenants.
- `kura.adapter.datomic-local`: the `Api` calls on Datomic Local's client API, and
  `Tenants` on an in-memory Local system. May require the client API.
- `kura.adapter.datomic-pro`: the `Api` calls on Datomic Pro's peer API, and `Tenants`
  on the transactor. May require the peer API, which only the `:pro` alias puts on the
  classpath; loaded only when the configuration names it. The two bindings hold no
  query: every query is in `kura.adapter.datomic`.
- `kura.adapter.http`: the ledger's central question over HTTP, read-only, as JSON.
  Reads the request, asks `kura.core` and writes the answer; it holds no billing rule
  and requires `kura.core` only, not `kura.port`. Its Integrant key
  `:kura.adapter.http/server` starts Jetty on the tenants it is given.
- `config/local.edn`, `config/pro.edn`: which storage to start, with its options, and the
  service around it. Integrant reads them and starts each key (`ig/init-key` lives with
  each adapter). The files sit at the repository root, outside the classpath: they
  describe this machine's two setups, not the library, and a deployment brings its own.
  The shape is under "HTTP" below.
- `kura.system` (in `demo/`): the one place tests and the demo get their tenants
  (`tenants`) or a ledger (`ledger`, the tenant "default" in a new store), and the entry
  point of `clojure -M:serve`. It reads `config/local.edn`, or the file the
  system property `kura.config` names (the `:pro` alias sets it), and halts every
  system it started when the JVM exits.
- `docker/`: one Datomic Pro transactor on dev storage, built from the official zip,
  and `durability.sh`, the restart and backup/restore check.

Explanations need no component of their own. The adapter returns each fact and rule
with the date it was last recorded, and `kura.core.owed` attaches the exact inputs it
used to each line and to the tax, under `:because`.

## Tools and frameworks (do not hand-build what these already do)

- Clojure 1.12 on the JVM, Clojure CLI with deps.edn.
- Datomic Local (`com.datomic/local` 1.0.301), in-process; in memory for tests.
- Datomic Pro peer library (`com.datomic/peer` 1.0.7745), only behind the `:pro` alias;
  the default classpath does without it. The transactor of the same version runs in
  Docker (`docker/compose.yaml`).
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
- Tests: clojure.test through cognitect test-runner. `test/unit` needs no database;
  `test/integration` uses Datomic in memory. `clojure -M:test` runs both;
  `clojure -M:test -d test/unit` or `-d test/integration` runs one. The HTTP route is
  tested through its Ring handler, and once through a real socket.
  `clojure -M:test:pro` runs the same tests on the transactor, each store under a new
  prefix whose databases are deleted when the run ends.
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
  development". PostgreSQL storage is the later production path, reached by backup
  and restore. Datomic does not support a single-host installation, for reliability;
  that is accepted while the only user is local.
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
  Datomic only as a query input. Ids are chosen by the caller today; the server will
  issue them as `cus_` followed by a ULID when writes over HTTP exist, and the rule
  will narrow to that form.
- Injection audit (issue 17): every other caller-controlled value reaches Datomic only
  as a query input (`:in`), never as part of a query, a database name or a URI. The
  customer id is a string bound to `?cid`, now also bounded by the customer id rule; the three dates are parsed into
  `LocalDate`s and reach Datomic as an instant for `as-of` or a query input. The
  writes build `:where` clauses from a fact's values (`entity`, `:plan-change-moved`),
  but no HTTP route writes, and `record!` checks each fact against `port/Fact` first: a
  customer is a string, a plan a keyword, a date a `LocalDate`. A Datomic query is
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
  cancellation is a fact with the day it was made and a reason (`:customer-request`
  or `:policy-violation`); both bill the same. For a period, the latest cancellation
  dated on or before its first day ends every earlier plan change; one dated inside
  the period is ignored. No refund or credit arises, there is no reversal, and the
  ledger has no notion of a billing cycle. The day service stops is not computed.
  A downgrade still prorates; only cancellation keeps the whole period.
- The rules in force on the first day of a period apply to the whole period: prices,
  the tax rate and rounding alike. A period is never split by a rule change; a tax
  rate effective mid-period applies from the next period (S4, decided by the author
  on 2026-12-05). This is what keeps an invoice a function of one date.
- Business logic is pure functions over data; storage stays in the adapter.
- Ports and adapters (decided 2026-12-03, built in issue 12, 2026-12-05).
  `kura.port` states what the core needs from storage in billing terms: the `Ledger`
  protocol of four operations, the shapes of the facts as closed maps, and since
  issue 17 the `Tenants` protocol of three. Callers use `kura.core` only. Only the two
  Datomic bindings and `kura.adapter.datomic-test` require Datomic;
  `kura.boundary-test` enforces it. It also enforces, for the HTTP adapter, that it may
  require `kura.core` but not `kura.port` or the Datomic adapters, and that only it and
  its own test require Ring, reitit or Cheshire; and that neither `kura.core.owed` nor
  `kura.adapter.datomic` mentions a tenant. What still crosses the port on purpose: opaque
  ids inside `:because` (how an issued amount points at its reasons; no caller
  supplies one) and the recorded date as an argument.
- A correction is said in the fact's own terms. A fact has a natural key (plan
  change and cancellation: customer and effective date; price and policy: plan and
  effective date; tax rate and rounding rule: effective date), and recording a fact
  whose key is on record corrects it. Moving a plan change to another day is its own
  fact. Accepted cost: a mistaken duplicate is taken as a correction.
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
- No web interface and no payment processing. The one network service is the
  read-only route of issues 16 and 17, for one local user: no authentication, no TLS,
  no writes, no tenant settings or catalogue.
- Not a tax-compliant billing system.

## HTTP (issues 16 and 17, 2026-12-12)

One read-only route, the ledger's central question, asked of one tenant:

```
GET /tenants/{tenant}/customers/{customer-id}/owed?start=YYYY-MM-DD&end=YYYY-MM-DD&known-on=YYYY-MM-DD
```

`end` is the first day after the period. The answer is what `core/owed-as-known`
returns, from the ledger `core/ledger-of` gives for the tenant, as JSON. Errors are JSON
too, `{"error": "<plain message>"}`. The route of issue 16 without a tenant is gone.

| Status | When |
|---|---|
| 200 | The tenant exists and the customer is on record as known on `known-on`. |
| 400 | A parameter missing or not a date (the message names it), a tenant name or a customer id that breaks its rule (an empty one too), `end` not after `start`, or a request Jetty refuses as malformed. |
| 404 | No tenant of that name, the customer not on record as known on `known-on` (`core/on-record?`), or an unknown path. |
| 405 | A method other than GET. |
| 414 | A URI longer than Jetty takes. |
| 500 | Anything thrown after start, an `Error` too, such as the storage going away. The message says only that the service failed; the exception and its stack trace go to stderr. |

The checks run in that order: parameters, the tenant name and the customer id
(coercion), then the period, then whether the tenant exists, then the customer. A malformed request costs
no storage call. Path parameters are percent-decoded before the name rule, so
`%62irch` is `birch`. An empty tenant or customer id matches no route, so the
not-found handler answers the route's own path with an empty segment as 400 with the
rule's message, and any other path as 404.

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

The adapter asks `core/on-record?` first and then `core/owed-as-known`, so a request
reads the customer's knowledge twice. Reading once would mean `owed-as-known`
returning the knowledge, or a nil for an unknown customer, which gives absence a
meaning; two reads are cheaper to explain.

The JSON form: dates as ISO strings, keywords as their names (`"pro"`, `"charge"`),
`because` nested in full. Entity `:id` keys are dropped: they are opaque, no route
takes one, and Datomic's can exceed what a JavaScript number holds exactly. A ratio
reaching the writer fails the request with 500: money leaves the core in whole yen, and
Cheshire would write a ratio as a decimal without a word.

The configuration shape, the same in both files:

```clojure
{[:kura/tenants :kura.adapter.datomic-local/tenants] {}              ; or the Pro tenants
 :kura.demo/tenants {:tenants #ig/ref :kura/tenants}                 ; dev data
 :kura.adapter.http/server {:tenants #ig/ref :kura.demo/tenants :port 8080}}
```

- `:kura/tenants` is the shared name of whichever storage the file starts; its value is
  the tenants (`port/Tenants`). Local takes a new prefix on each start. Pro takes
  `:host`, `:port`, `:password` and `:prefix`; the password is read with
  `#kura/secret "..."` (the dev one) or `#kura/secret-from-env "VARIABLE"`, readers that
  `kura.system/config` passes to Integrant; `:prefix :fresh` makes a new one,
  `kura-<uuid>-`, whose databases are deleted when the system halts. Tests and the demo
  start only that key (`kura.system/tenants`), so they get a store with no tenant and no
  server.
- `clojure -M:serve` (or `-M:serve:pro`) starts every key: the store, the dev tenants
  and the server.
- `:kura.demo/tenants` is dev data, so the service has answers to give: `acme` with the
  demo's story and `birch` with S1 of `kura.slice-test`, each with a customer id in the
  planned `cus_` + ULID form (`kura.demo/customer`, bound at start; tests keep `c1`). Its
  key returns the tenants, and the server takes them from it, so the server starts only
  once both stories are on record. Referring to the dev data was chosen over folding it
  into the store's start, which would also put it in every test's store.

## Critical points

- The fact and rule schema in `kura.adapter.datomic`, and the fact shapes in
  `kura.port`. Everything depends on them; changing the schema later means migrating
  stored data, and changing a fact shape breaks every caller.
- Recorded time is an argument of every write, never the clock. It can only increase
  and never be in the future; the adapter refuses otherwise with a plain message. A
  real clock, and who may backdate, belong to stage 2.
- Every recording on a date is stamped with that date's midnight, and Datomic, asked
  as of an instant, keeps only the first transaction stamped with it. So `as-known`
  asks as of the day's last moment (found and fixed in issue 12; before that, a second
  recording on the same day was missing from that day's view). Datomic Pro behaves the
  same. It returns the current value for a date after the last transaction, which
  Datomic Local would reject and Pro accepts.
- Effective dates are calendar dates stored as UTC-midnight instants. A real rule
  for time zones is needed before stage 2.
- Money is whole yen. Amounts stay exact (ratios) until one rounding step, set by
  the rounding rule in force on the first day of the period; with none recorded the
  default is half up, per line. A line's amount is what the price charges, so with a
  tax-inclusive price the subtotal is not the sum of the lines; `total = subtotal +
  tax` always holds.
- An adjustment needs the customer's credit entries from every period, not the period
  alone. The amount due is a record only once issued: two open periods asked on the
  same date each see the whole balance.
- `core/issue!` asks, computes and stores in one step, so a stale adjustment cannot
  be issued (issue 12). The adapter's `record-issued!` still stores what it is given;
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
  on Pro. Nothing catches Datomic's errors today; whatever does must handle both.
- The Pro password in `config/pro.edn` and `docker/transactor.properties` is a
  dev-only one, not a secret. A real deployment reads it from the environment:
  `:password #kura/secret-from-env "KURA_DATOMIC_PASSWORD"`, which stops the start with
  a plain line when the variable is not set. Either reader gives a char array, which
  prints as an opaque object, so neither the tenants record nor an Integrant error that
  holds it or the options shows the password. The Pro tenants turn it into a string
  only to build a URI. An exception leaving the Pro adapter (`hiding-password`, around
  every peer call) that names `password=` anywhere in its printed form is replaced by
  one carrying its chain's messages with the password as `<hidden>`, and without the
  original's data or causes; others pass as they are. Checked by
  `the-password-is-never-printed`: a failed start, a refused transaction and a peer
  error naming the URI. Not covered: Datomic's own logging, which prints nothing with
  the password in the cases tried, and a password held in an exception's data without
  `password=` before it.
- Backup and restore are Datomic's, run in the container (`<db>` a database name):
  `docker exec kura-transactor bin/datomic backup-db "datomic:dev://localhost:4334/<db>?password=kura-dev" file:/backup/<db>`
  and `docker exec kura-transactor bin/datomic restore-db file:/backup/<db> "datomic:dev://localhost:4334/<new-db>?password=kura-dev"`.
  Restore needs the peers stopped. It was checked only into emptied
  storage, under a new name (`docker/durability.sh`), not over a live database.
- A cancellation dated on or before the first day of a period already issued is
  refused, because it would empty that period and create an overpayment. The check
  also refuses when a later sign-up would have kept the period whole.
- A plan change dated on or after a cancellation counts as a new sign-up even if
  recorded before it. Harmless while plan changes apply at once. `:sign-up` is its
  own fact at the port but is stored as a plan change; if scheduled plan changes are
  added, it must become its own stored fact.
- The as-known date is a required parameter of the route, so the service has no
  clock. A default of "today" comes with a real clock and a time-zone rule.
- Entity ids are not exposed over HTTP. If a route ever takes one, a public
  identifier is needed first, not Datomic's.
- Not handled over HTTP yet: writes (`record!`, `issue!`), which need a clock and
  refusals mapped to statuses; authentication; creating a tenant; TLS; an OpenAPI
  document; a request log.
- No authentication yet, so anyone who can reach the service can name any tenant and
  read its ledger. The separation between tenants rests on the path alone until a
  token is checked against it.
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
- A schema change must be applied to every tenant's database. The means (at start, on
  first use, or by a command) is not chosen; the schema has not changed since tenants
  were built.
- A JVM that calls `shutdown-agents` before it exits would refuse the futures the Pro
  peer deletes through; the shutdown hook in `kura.system` gives Clojure a new pool
  first, so fresh databases are still deleted.
- Validation happens in `kura.core/record!` and `issue!`, before the transaction. A
  second writer could slip in between the check and the write; move the checks into
  the transaction when stage 2 has more than one writer. Within one list of facts,
  each fact is checked against what was recorded before the list, not against the
  facts ahead of it. Not checked at all: that a plan has a price; that a moved plan
  change stays on its side of a cancellation; the same key twice in one list with
  different values (Datomic's own conflict error comes through).
