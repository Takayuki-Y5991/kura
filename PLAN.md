# Issue 24: who made each write, and a request log

Status: purpose, goals and means agreed by the author on 2026-12-13, the five points
under "Decided" each as proposed; built and checked on 2026-12-13 (see "Result"), not yet
accepted by the author. It is the first issue toward the stage 2 exit (PRODUCT.md, "Stage 2
exit", condition 2). The means are drawn before any code because the schema changes.
Issues 1 to 23 are done; their conclusions are in ARCHITECTURE.md and PRODUCT.md, and
the plan of issue 23 with its diagram and evidence is in commit `35f0270`.

## Purpose

A tenant that asks "who changed this price" or "who issued this invoice" gets an answer
from the ledger itself, and whoever runs the service can see from its log what was asked
of it and how it answered. Today a write keeps the day it was recorded and nothing about
its caller: the verifier hands on the tenant and the scopes and drops the rest, and a
transaction carries only its time. No request leaves a line anywhere.

## Goals (each checked by `clojure -M:test` in `kura/`, and by `-M:test:pro`)

1. Every write made over HTTP (a rule, a sign-up, a later fact, an issue) is on record
   with the caller the access token names. Kept with the write itself, in the same
   transaction, so there is no write without it and no way to change it afterwards.
2. It can be read back: in the answer of `owed`, each fact and rule under `because`, and
   each issued adjustment, shows who recorded it. A correction shows who made the
   correction; what was issued earlier keeps who issued it.
3. A token that names no caller is not a good token: 401, as for a missing tenant claim.
4. A sign-up answered again under its idempotency key records nothing, so it shows the
   first caller, not the one who retried.
5. Writes by code that holds the ledger (tests, the demo, the dev data) need not name
   anyone; they show as recorded by no one, and their call sites do not change.
6. A tenant database made before this issue takes the change at start, as in issue 20,
   and its earlier writes show as recorded by no one.
7. Every request leaves one line on standard output, as JSON: the time, the method, the
   route, the tenant and the caller when the token was good, the status, how long it
   took. No token, no body and no secret is in it; a test reads the lines of a request
   with a token and a body and finds neither.
8. The boundary test still holds; `kura.core.owed` and the fact shapes do not change.
9. ARCHITECTURE.md, README.md and PRODUCT.md describe it; the stage 2 exit's condition
   2 is marked met.

## Not in this issue

- A route that lists writes by caller or by day. Who recorded a fact is shown where
  the fact is shown.
- Shipping, rotating or searching the log; a log library. One line per request to
  standard output is what a process manager or a container collects.
- Logging reads of the ledger made by code that holds it; logging the dev token hook.
- Names of people. The caller is whatever the issuer puts in the token for its client.

## Means (agreed on 2026-12-13)

Green is new, yellow changed, white untouched.

```mermaid
flowchart TD
  T["access token"] --> V["kura.adapter.jwt/verifier: tenant, scopes and now the caller, from the sub claim (changed)"]
  V --> H["kura.adapter.http: opens the caller's ledger as that caller (changed)"]
  H --> A["core/ledger-of, then core/acting-as (ledger, who): the same ledger, its writes signed (new)"]
  A --> W["core/record!, issue!, sign-up!, record-rule!: arguments as today"]
  W --> D["kura.adapter.datomic transact!: adds :tx/by to the transaction when the ledger is signed (changed)"]
  D --> S["schema: one attribute on the transaction, :tx/by (changed)"]
  R["kura.adapter.datomic readers: return who recorded each fact, rule and issue, none when absent (changed)"] --> O["owed's answer: recorded-by under because and on what was issued"]
  L["kura.adapter.http request log: one JSON line per request (new)"]
  classDef new fill:#dfd,stroke:#393,color:#000
  classDef chg fill:#ffd,stroke:#993,color:#000
  class A,L new
  class V,H,D,S,R chg
```

One purpose per part:

- `kura.adapter.jwt/verifier` (changed): who sent the request, now with the caller.
- `core/acting-as` and one operation on `port/Ledger` behind it (new): a ledger whose
  writes are signed with a caller. The writes keep their arguments, so the hundred or so
  call sites in the tests and the demo do not change (69 of `core/record!` alone).
- `kura.adapter.datomic` `transact!` and schema (changed): the caller goes on the
  transaction entity, next to the recorded time, in the same transaction as the write.
- `kura.adapter.datomic` readers (changed): they already read each fact's transaction
  for its time; they also return who.
- Request log (new): what was asked and how it was answered, for whoever runs the
  service.
- `kura.core.owed` is untouched: it passes what it is given through under `because`.

## Decided (author, 2026-12-13: each as proposed)

1. Who the caller is. Proposed: the token's `sub` claim, required, 1 to 255 printable
   ASCII characters; with the client credentials grant it is the client's id. A token
   without it is 401.
2. How the caller reaches storage. Proposed: on the ledger value (`acting-as`), so no
   write changes its arguments. The alternative is one more argument on every write,
   as the recorded date is: plainer, and about a hundred call sites to edit, each of
   which would pass "nobody".
3. Where it is read. Proposed: in `owed`'s answer, where the facts already are
   (`recorded-by`). The alternative is the store only, read by an operator with a
   query, which would leave the tenant unable to ask.
4. Writes without a caller are allowed below HTTP (goal 5). The alternative, refusing
   them, makes the demo and every test name someone.
5. The log. Proposed: JSON lines on standard output, written with Cheshire, which is
   already a dependency; no log library.

## Result (2026-12-13; accepted by the author on 2026-12-13)

`clojure -M:test`: 154 tests, 2210 assertions (2212 before two duplicate assertions were removed at acceptance), 0 failures, exit 0. `clojure -M:test:pro`
(transactor in Docker): 154 tests, 2216 assertions, 0 failures, exit 0. Neither run
prints a request log line. The README was walked against the dev Hydra and
`clojure -M:serve`: the dev Hydra's token carries `"sub":"acme-backend"`, the client's id;
`owed` showed `recorded-by` `acme-backend` on the sign-up's plan change, the `team` price
and its correction and the issued period, and `null` (absent) on the dev data's prices;
the service printed one line per request (35 for the walk), none holding `eyJ` or the
Idempotency-Key.

Decided where the plan left room: the verifier's key is `:who`; `recorded-by` is absent,
not null, when no one is on record, as `tax-treatment` is when not recorded; the credit
entries under `because` carry it too, being issued entries; the readers take the
connection, to ask the log for the order of transactions of one date; the log's fields
are `at`, `method`, `route`, `path`, `tenant`, `caller`, `status`, `ms`.

What the plan had wrong: "`get-else` or the equivalent". `get-else` naming `:tx/by`, as
known on a day before the start that installed it, is refused by Datomic ("Unable to
resolve entity: :tx/by", Local); the readers find the attribute by its ident instead.

Tests that changed, and why: `kura.adapter.jwt-test` `a-good-token-names-its-tenant` and
`a-good-token-grants-the-words-of-its-scope-claim` (the verifier's answer has `:who`);
`kura.adapter.http-test` `a-failure-after-start-is-answered-500-without-its-cause` and
`slowed` (test doubles of `port/Ledger` need `acting-as`), and its `server` helper (takes a
sink, by default dropping lines). No write call site changed.

1. Met. `every-write-over-http-shows-its-caller-in-owed`: a rule, a sign-up, a later fact
   (a discount) and an issue, each by its own caller over HTTP. `:tx/by` is written by
   `transact!` in the write's own transaction, on all three write paths.
2. Met. The same test: each shows `recorded-by` beside `recorded` in `owed`; a price
   corrected by `auditor` shows `auditor`, the period issued before keeps `billing`
   and the price as it stood (`rules-desk`); a later issue by `billing-2` leaves the
   first with `billing`, and the credit it made shows `billing-2`. In
   `kura.adapter.datomic-test`
   `a-ledger-acting-as-someone-signs-its-writes-and-one-that-is-not-signs-none`, a price
   recorded and corrected three times on one day shows the last corrector.
3. Met. `jwt-test/bad-tokens` has five more kinds (no `sub`, empty, 256 characters, a line
   break, outside printable ASCII), each nil in `jwt-test` and 401 in
   `a-token-that-is-not-good-is-401-says-not-why-and-is-never-printed`.
4. Met. `a-sign-up-answered-again-under-its-key-shows-the-first-caller` (HTTP) and the
   datomic test above: the retry by another caller shows the first.
5. Met. The datomic test: an unsigned write has no `:recorded-by`;
   `a-write-by-code-that-holds-the-ledger-shows-no-one`: the dev data's answer names no one.
   No call site of a write changed.
6. Met. `a-tenant-made-before-callers-takes-them-once-a-store-starts`, Local and Pro: made
   without `:tx/by`, given it at the next start, its earlier writes show no one as known
   before and after the start, and a later signed write shows its caller.
7. Met. `every-request-leaves-one-line-with-no-token-and-no-body`: seven requests (201, 400,
   200, two 401, 404, 405), one line each with the fields above, none holding the token,
   `eyJ`, a body's value, the Idempotency-Key or the query string.
   `the-server-logs-to-its-sink-what-jetty-refuses-too`: a request Jetty refuses is
   logged without its path. A request Jetty cannot parse at all leaves no line.
8. Met. The boundary test passes; `kura.core.owed`, `port/Fact` and the fact shapes are
   unchanged (`git diff`). `writes-by-anyone-and-no-one-share-one-lock`: an unsigned and
   a signed ledger, and two callers, wait on one lock.
9. Met. ARCHITECTURE.md (the eight operations, the section "Who made each write, and the
   request log", the 401 row, the JSON form, the schema change, critical points; "a
   request log" is gone from the list of what is not handled), README.md (the `sub` in
   the token, `recorded-by` in the walk, the log line), PRODUCT.md (stage 2 exit
   condition 2 marked met, the candidate removed and the rest renumbered, the decision
   record).
