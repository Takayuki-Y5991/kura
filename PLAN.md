# Issue 19: recording facts over HTTP

Status: purpose and goals agreed by the author on 2026-12-12 (goal 1, the tenant leaving
the path, is the author's own decision of the same day). Structure reviewed by the author on 2026-12-13; converged
the same day, every goal checked (under "Result"). Done; the result and the twelfth
hypothesis's verdict accepted by the author on 2026-12-13. Issues 1 to 18 are done; their conclusions are in ARCHITECTURE.md
and PRODUCT.md (the means of issue 18 are under "HTTP" and "Authentication" there).

## Purpose

A tenant's backend keeps its customers' side of the ledger through HTTP alone: it signs
a customer up, changes or cancels the plan, gives a discount and corrects any of these,
and the answer to "what does this customer owe" reflects it at once. What a caller may
do is limited by its token: a caller that may only read cannot record, and one that may
record cannot rewrite the past unless it was given that too.

Inferred from PRODUCT.md (stage 2, "Remaining: writes over HTTP, with roles and
operation scopes within a tenant") and from what weakens the eleventh hypothesis.

## The hypothesis this issue checks (the twelfth, proposed)

That operation scopes cost the core no more than pure functions where `may-read?` was:
"may this caller record this fact today" is decided from the caller's scopes, the fact
and today's date, without reading the ledger. `kura.core.owed`, `kura.port` and the
Datomic adapters do not change for it. If deciding who may backdate had to read the
record (for example "before the last issued period"), authorization would no longer
sit beside the billing rules but inside them.

## Goals (each checked by `clojure -M:test` in `kura/`, and by `-M:test:pro`)

1. The tenant comes from the token alone; no path names one (author, 2026-12-12,
   reversing the path of issue 17). The read route becomes
   `GET /customers/{customer-id}/owed`. A token cannot point at another tenant, so the
   403 of issue 18 for "another tenant's path" and `core/may-read?` are gone. A good
   token whose tenant does not exist is 403: the issuer's mistake, and not to be
   confused with a customer that is not on record (404). The tests of issues 17 and
   18 are rewritten to the new routes and still pass.
2. Sign-up: `POST /customers` with a plan and a first day answers 201
   with a customer id the server made, `cus_` + ULID. A `GET .../owed` for that id then
   answers 200 with the plan's charge.
3. Later facts: one route records a plan change, a moved plan change, a cancellation
   or a discount for a customer on record, and the next `owed` reflects it. A fact
   with the natural key of one on record corrects it, as `core/record!` already does.
4. The recorded date is the server's clock, never the request's: today in UTC (author,
   2026-12-13: the server's time is UTC), with no zone to configure. Tests pass a fixed clock.
5. Scopes, read from the token's `scope` claim: recording needs `ledger:write`;
   recording a fact whose first day is before today needs `ledger:backdate` as well.
   Without the scope the answer is 403, before any storage call. Reading stays as
   issue 18 left it: any good token of the tenant may read.
6. Refusals have their own statuses, with the core's plain message: a body that is not
   a fact of the allowed kinds 400; a customer not on record 404; a fact that
   contradicts the record (a sign-up day already taken, a cancellation that would
   empty an issued period, a discount that would change one) 409. The table in
   ARCHITECTURE.md lists every one, and a test covers every row.
7. A customer id over HTTP is `cus_` + ULID and nothing else; another form is 400 on
   every route.
8. Two requests at once cannot both pass a check that only one of them should pass
   (two sign-ups cannot break a rule that one refusal protects): the check and the
   write are one step, or a test shows the race is refused. This closes the shortcut
   noted in `core/record!` "when stage 2 has more than one writer".
9. The boundary test still holds: the HTTP adapter holds no billing rule, and the
   clock and the id generator reach the core as arguments.
10. PRODUCT.md holds the twelfth hypothesis and its verdict with what weakens it;
   ARCHITECTURE.md and README.md describe the routes, the scopes and the clock.

## Not in this issue

- Tenant-wide rules over HTTP (price, tax rate, overpayment policy, rounding). They
  are set by someone other than the caller who signs customers up; the dev tenants
  keep the rules their stories record at start.
- Issuing over HTTP (`core/issue!`). It is the next write, with its own refusals.
- Idempotency keys. A sign-up that is retried after a lost answer makes a second
  customer; noted as a known limit.
- Roles as named sets of scopes, managing who has which scope, revoking a token.
- A caller that works on several tenants with one token (an operator, support). If one
  appears, it gets routes of its own under `/tenants/{tenant}/`.
- Creating a tenant over HTTP, TLS, an OpenAPI document, a request log.
- Listing customers or reading a customer's facts back.

## Means

From the prototype (2026-12-12; `clojure -M:test` passes 114 tests, 1856 assertions; not
run against Datomic Pro or a real Hydra). For the structure review: details are rough and
are fixed after it. Green is new, yellow changed, white untouched.

```mermaid
flowchart TD
  C["caller: POST /customers or POST /customers/{id}/facts, Bearer token"] --> H
  subgraph H["kura.adapter.http (changed)"]
    A["authenticated: asks caller-of"] --> B["json-body, fact-of: JSON to a fact"]
    B --> R["recording: today from the clock, asks the core for missing scopes"]
    R --> W["with-ledger: the caller's tenant, none is 403"]
    E["errors: a refusal's kind to 400 / 404 / 409"]
  end
  A -.token.-> V["kura.adapter.jwt/verifier: tenant claim and scope claim"]
  R --> S["core/missing-scopes (scopes, fact, today): pure"]
  W --> L["core/sign-up! (new id) or core/record-later!"]
  L --> K["core/record!: shape, then lock, check against the record, write"]
  K --> P["kura.port Ledger, kura.adapter.datomic"]
  N["core/new-customer-id (clock, random): cus_ + ULID"] -.given as new-id.-> L
  classDef new fill:#dfd,stroke:#393,color:#000
  classDef chg fill:#ffd,stroke:#993,color:#000
  class B,R,W,S,L,N new
  class A,E,V,K chg
```

One purpose per part:

- `kura.adapter.jwt/verifier` (changed): who sent the request, now `{:tenant :scopes}`;
  scopes are the token's `scope` claim split on spaces.
- `kura.adapter.http` (changed): read the request, ask the core, write the answer. It
  owns the clock (`:zone` in the configuration) and the random source, and hands the
  core `today` and an id generator. It names no scope and holds no billing rule.
- `core/missing-scopes` (new): which scopes a caller lacks to record this fact today.
  Pure; reads no ledger. Replaces `may-read?`, which is gone.
- `core/sign-up!`, `core/record-later!` (new): the two things a tenant's backend may
  record, each refusing what is not its to give (an id, a tenant-wide rule).
- `core/new-customer-id`, `core/CustomerId` (new): make and recognise `cus_` + ULID.
- `core/record!`, `core/issue!` (changed): the check and the write under one lock per
  ledger; every refusal carries `:kind` (`:invalid`, `:not-found`, `:conflict`).
- `kura.core.owed`, `kura.port`, the Datomic adapters, the schema: unchanged.

Routes: `GET /customers/{id}/owed`, `POST /customers` (201, the new id),
`POST /customers/{id}/facts` (the fact as JSON in the shape of `port/Fact` without the
customer; sending a fact with the same natural key again is the correction).

Decided in the structure review (2026-12-13):

1. Decided (author, 2026-12-13): the service's day is UTC, as the storage's already
   is. `:zone` leaves the configuration and the Datomic adapter does not change. Known
   consequence, to be stated in README: until 09:00 Tokyo time the service's today is
   the caller's yesterday, so "before today" for `ledger:backdate` is judged in UTC.
2. Decided (author, 2026-12-13): keeping writers apart goes behind the port (`Ledger`
   gains "do this alone"; the core only asks), and both adapters answer with a lock
   per ledger inside the process. The limit is written down: one Kura process per
   store. A transaction function that refuses a stale basis (holds across processes,
   needs Kura's code on the Pro transactor) is the upgrade when a second process comes.
3. Decided (author, 2026-12-13): a move is "backdated" when its `:from` or its `:to` is
   before today.
4. Smaller, fixed after the review unless objected to: `:kind` gets a namespace; a
   move whose source is not on record is 409; a malformed fact costs one tenant
   lookup before its 400; no body size limit yet; the dev Hydra needs scopes on its
   clients (`docker/hydra.yaml`, the token hook; not tried).

## Result

Converged on 2026-12-13 after the structure review, with the review's decisions 1 to 4
applied: the clock is `Clock/systemUTC` and `:zone` is gone; the lock left `kura.core`
for `port/Ledger`'s fifth operation, `alone`, answered in `kura.adapter.datomic` by a lock
per connection; refusals carry `:kura/refusal`. Also since the prototype: a body limit
of 16384 bytes (413); query parameters read from the query string alone, because Ring's
`wrap-params` emptied a form-encoded body (`curl -d`), found walking the README; the dev
Hydra writes the `scope` claim as a string. Evidence, per goal:

1. `the-tenant-comes-from-the-token-alone`, `a-good-token-for-a-tenant-not-here-is-403-and-creates-none`
   and the rewritten tests of issues 17 and 18 in `kura.adapter.http-test`; `may-read?`
   is gone from `kura.core`.
2. `a-sign-up-makes-a-customer-under-a-new-id`; over a socket in
   `the-server-answers-on-a-socket-and-frees-it-when-halted`; and against the dev Hydra
   (201, then 200 with 3,410).
3. `a-later-fact-is-recorded-and-owed-reflects-it-at-once` (the four kinds and a
   correction); against the dev Hydra a plan change took the owed from 3,410 to 7,161.
4. `the-recorded-date-is-today-in-utc` (fixed clock at 23:30 UTC); the socket test
   records on the system clock's UTC day.
5. `recording-needs-its-scopes-before-any-storage-call`, `which-scopes-a-fact-needs-is-decided-without-the-ledger`,
   `a-good-token-grants-the-words-of-its-scope-claim`; against the dev Hydra, 403
   without `ledger:write` and 403 for yesterday without `ledger:backdate`, and the token
   carried `"scope": "ledger:write"` with no `scp`.
6. `a-body-that-is-not-a-fact-of-the-allowed-kinds-is-400`,
   `a-fact-about-a-customer-not-on-record-is-404`, `a-fact-that-contradicts-the-record-is-409`,
   and a foreign `ex-info` answered 500; against the dev Hydra, 409 for a cancellation
   of acme's issued July. The table is in ARCHITECTURE.md under "HTTP".
7. `a-customer-id-is-cus-and-a-ulid-on-every-route`, `a-new-customer-id-is-cus-and-a-ulid`.
8. `two-writers-at-once-cannot-both-pass-a-check-only-one-should-pass`, each writer
   opening the tenant apart: passes on Local and on Pro, and fails on both with
   `alone` answering without the lock (two moves onto one day both recorded). Holds
   within one process only; the limit and the upgrade are in ARCHITECTURE.md.
9. `kura.boundary-test`, with `the-core-reads-no-clock-and-the-http-adapter-names-no-scope`
   added.
10. PRODUCT.md holds the twelfth hypothesis with its verdict (accepted on 2026-12-13) and what weakens
   it; ARCHITECTURE.md and README.md describe the routes, the scopes and the clock. The
   README's command block was run as written against the dev Hydra and
   `clojure -M:serve` on 2026-12-13, with the answers it shows.

`clojure -M:test`: 114 tests, 1,860 assertions, 0 failures. `clojure -M:test:pro`: 114
tests, 1,864 assertions, 0 failures.
