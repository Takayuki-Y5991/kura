# Issue 20: a sign-up can be sent again safely

Status: purpose and goals agreed by the author on 2026-12-13 (the header is optional; the
same key with other content is 409). The means below were drawn before any
code, because the schema changes, and accepted by the author in the structure review of
2026-12-13 (all four proposals as proposed). Done: the result was accepted by the
author on 2026-12-13, with one follow-up decided the same day and built (a keyed retry
already recorded needs no `ledger:backdate`; see "Follow-up" under "Result"). Issues 1 to
19 are done; their conclusions are in ARCHITECTURE.md and PRODUCT.md, and the plan of
issue 19 with its diagram and evidence is in commit `c13f07b`.

## Purpose

A tenant's backend that sent a sign-up and lost the answer can send it again without
fear: the customer exists once, and the caller learns the id it missed. Today a second
`POST /customers` makes a second customer, who would be billed.

Decided by the author on 2026-12-13 ("an idempotency key is needed").

## Goals (each checked by `clojure -M:test` in `kura/`, and by `-M:test:pro`)

1. `POST /customers` with an `Idempotency-Key` header, sent twice with the same body,
   answers the second time as the first: 201, the same customer id, the same
   `recorded-on`. One customer is on record.
2. The same, sent twice at once: one customer.
3. The same key with another plan or first day is 409, with a message that says the key
   was used for another sign-up. Nothing is recorded.
4. A later correction of the customer's plan does not turn a late retry of the
   original sign-up into a 409: the retry is compared with what was first sent, not
   with what the ledger says now.
5. A key belongs to one tenant: the same key under another tenant's token is a new
   sign-up there.
6. The header is optional. Without it a sign-up behaves as in issue 19. A key that
   breaks its rule (proposed: 1 to 255 printable ASCII characters) is 400.
7. A tenant database made before this issue takes keys too. This is the first schema
   change since tenants got databases of their own, so the means of reaching every
   tenant's database is chosen here and written in ARCHITECTURE.md (the open point of
   the tenth hypothesis in PRODUCT.md).
8. The boundary test still holds; `kura.core.owed` and the fact shapes do not change.
9. ARCHITECTURE.md, README.md and PRODUCT.md describe the key, the schema change and
   what was learned about its cost.

## Not in this issue

- Keys for later facts. Sending the same plan change, move, cancellation or discount
  again corrects the fact with the same values, so nothing doubles.
- Expiring or deleting keys. A key is kept as long as its customer.
- Replaying the answer of a refused request. Only a sign-up that was recorded is
  remembered.
- A `Location` header (author, 2026-12-13: with the route that reads a customer back).
- Issuing and tenant-wide rules over HTTP.

## Means (agreed on 2026-12-13)

Green is new, yellow changed, white untouched.

```mermaid
flowchart TD
  C["caller: POST /customers, Idempotency-Key: K"] --> H["kura.adapter.http sign-up: reads the header, checks the key's rule (changed)"]
  H --> S["core/sign-up! (ledger, today, new-id, details, key) (changed)"]
  S --> AL["port/alone: the steps below are one step"]
  AL --> Q["port/sign-up-under (ledger, key): the id, details and date first recorded under K, or nil (new)"]
  Q -->|"found, same details"| R1["return the first id and date: 201 again"]
  Q -->|"found, other details"| R2["refuse :conflict: 409"]
  Q -->|"none"| W["port/record-sign-up! (ledger, today, fact, key, details): the sign-up and its key in one transaction (new)"]
  W --> D["kura.adapter.datomic: the customer entity gains :customer/sign-up-key (unique) and :customer/sign-up-request (changed)"]
  U["at start: every tenant's database is given the current schema (new)"] --> D
  classDef new fill:#dfd,stroke:#393,color:#000
  classDef chg fill:#ffd,stroke:#993,color:#000
  class Q,W,U new
  class H,S,D chg
```

One purpose per part:

- `kura.adapter.http` sign-up (changed): reads the header and hands the key on. It
  does not compare or remember anything.
- `core/sign-up!` (changed): decides what a repeated key means: the first answer
  again, or a refusal. With no key it is as in issue 19.
- `port/sign-up-under` (new): what was first recorded under a key, read from the
  database as it is now, not as known on a date.
- `port/record-sign-up!` (new): the sign-up and its key together or not at all. If
  they were two writes, a failure between them would leave a customer no retry finds.
- `kura.adapter.datomic` schema (changed): two attributes on the customer. The key is
  `:db.unique/value`, so Datomic itself refuses a second customer under one key, also
  from a second Kura process, where the in-process lock of issue 19 does not reach.
- Schema at start (new): every existing tenant's database gets the attributes it lacks.

Decided in the review (author, 2026-12-13: each as proposed):

1. How the key reaches storage. Proposed: the two new operations on `port/Ledger`
   above (seven in all). The alternative is a new kind in `port/Fact` carried by the
   existing `record!`, with no new write; but a key says something about a request,
   not about what a customer owes, and `Fact` is what every caller of the ledger must
   understand.
2. Where the key is stored. Proposed: on the customer entity, with what was first sent
   (plan and first day, as a string). The alternative is an entity of its own per
   request, which is wanted only if keys later cover more than sign-ups.
3. How the schema change reaches databases that exist. Proposed: at start, once per
   tenant, Kura transacts the schema; adding attributes that exist changes nothing.
   Two things to know. The adapter stamps every transaction with a recorded date that
   may not go back, and today the schema is stamped 2026-01-01, so the upgrade is
   stamped with the UTC day of the start instead. And a tenant made by another process
   after this one started is made with the current schema already. Alternatives: on
   every `open` (a transaction per request), or a command run by hand (one more thing
   to forget).
4. The answer to a retry is 201 again, not 200: the caller cannot tell which of its
   attempts was first, and should not need to.

## Result (2026-12-13; accepted by the author on 2026-12-13)

`clojure -M:test`: 124 tests, 1914 assertions, 0 failures, exit 0. `clojure -M:test:pro`
(transactor in Docker): 124 tests, 1918 assertions, 0 failures, exit 0. The README was
walked against the dev Hydra and `clojure -M:serve`: a sign-up under a key, 201; the same
again, 201 with the same id and date; the same key with plan `pro`, 409.

1. Met. `a-sign-up-sent-again-under-its-key-is-answered-as-the-first-time`: the same
   answer, and the id made for the second request is not on record. The next UTC day the
   retry still answers with the first day's date (since the follow-up, with
   `ledger:write` alone).
2. Met. `a-sign-up-sent-twice-at-once-under-one-key-is-one-customer` (core, two ledgers
   opened apart, the key's question slowed): one customer, one answer. Without
   `port/alone` it still passes, because Datomic refuses the second customer under the
   unique key and `record-sign-up!` reads again; without both, it fails with two
   customers. Without `alone` but with the unique key and no re-read, the loser gets
   Datomic's unique-conflict error (a 500). `a-key-taken-by-another-writer-is-found-not-doubled`
   checks the re-read at the port.
3. Met. `the-same-key-with-another-sign-up-is-409-and-records-nothing`: another plan,
   and another first day, are 409 with "the idempotency key was used for another
   sign-up, {:plan :basic, :from 2026-11-20}", and nothing new is on record.
4. Met. `a-retry-is-compared-with-what-was-first-sent-not-with-the-ledger-now`: the plan
   corrected to `pro` by a plan change with the sign-up's natural key, then the original
   sign-up sent again: 201 with the first id, and the correction stands.
5. Met. `a-key-belongs-to-one-tenant`: the same key under acme's token is a new
   customer there.
6. Met. `the-key-is-optional-and-follows-its-rule`: without it two sign-ups are two
   customers; 1 and 255 characters, a space and every ASCII sign pass; empty, 256
   characters, Cyrillic, a tab, NUL and `é` are 400 before any storage call.
7. Met. The means is a schema upgrade when a store starts, in each binding's start
   (ARCHITECTURE.md, "How a schema change reaches every tenant").
   `a-tenant-made-before-the-key-takes-keys-once-a-store-starts`, on Local and Pro: a
   tenant made with the old schema fails a key before, and after a store starts on the
   same storage has both attributes in one transaction stamped with the day of the
   start, knows what it knew on five dates before, and takes a key; a second start
   transacts nothing. `asserting-the-schema-again-changes-nothing` and
   `an-upgrade-recorded-on-a-day-hides-nothing-recorded-that-day` (a plan change and a
   sign-up recorded on the day of the upgrade are both known that day). On Pro, the
   database left by `docker/durability.sh` (`kura-durability-1797072759-restored-default`,
   made before this issue, kept): 32 questions answered by commit `c13f07b`, and by this
   code after it upgraded the database, gave identical answers; then a sign-up under a key,
   sent twice, gave one id, the second id not on record.
8. Met. The boundary test passes; `kura.core.owed` and `port/Fact` are unchanged. The
   `Ledger` protocol has seven operations.
9. Met. ARCHITECTURE.md (port, schema attributes, the HTTP section and status table, the
   schema change section, critical points), README.md (the header in the sign-up
   example) and PRODUCT.md (the tenth hypothesis's open point, the issue candidates, the
   decision record).

Left open: the re-read after Datomic's refusal was tried with two writers in one
process only (`shortcut:` comment in `kura.adapter.datomic`); a Pro peer in another
JVM might not see the winner yet and answer 500.

### Follow-up (author, 2026-12-13): a keyed retry needs no `ledger:backdate`

A sign-up already recorded under its key is answered as the first time even when its
first day is now before today. Order for `POST /customers` with a key: token (401); body
and key rule (400); `ledger:write` (403, before any storage call); the key looked up
under `port/alone`: same details 201 with the first id and date, other details 409,
neither asking `ledger:backdate`; not recorded, the full check (403) and the sign-up.

Shape: `core/missing-scopes` stays pure and gains a key argument: with a key it leaves a
sign-up's backdate out. `core/check-scopes!` turns what is missing into a `:forbidden`
refusal (403) with the message the HTTP adapter used to build, so the message and the
rule are in the core and the adapter maps one more refusal. `core/sign-up!` takes the
caller's scopes and asks the full check once the key is found unused (also after a
race's re-read), before it records. The port keeps seven operations; no change to fact
shapes, the schema or `kura.core.owed`.

`clojure -M:test`: 125 tests, 1926 assertions, 0 failures, exit 0. `clojure -M:test:pro`:
125 tests, 1930 assertions, 0 failures, exit 0.
`a-key-spares-the-backdate-scope-only-for-a-sign-up-already-recorded`: on the next UTC
day a caller with only `ledger:write` retrying gets 201 with the first id and date; its
new backdated sign-up under an unused key is 403 and records nothing (the key stays
unused); other details under the used key are 409 (another plan, another first day);
without `ledger:write`, 403 with no storage call, with a used key, an unused one or none;
a tenant that does not exist is 403. The concurrent test still runs under `port/alone`.
