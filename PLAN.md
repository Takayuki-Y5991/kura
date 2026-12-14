# Collection through a payment port

Status: purpose and goals agreed by the author, every issued amount collected (2026-12-14).
Structure agreed (2026-12-14), with both changes under review taken. Built; accepted by the
author on 2026-12-14.
Stage 3's second issue (PRODUCT.md, "Stage 3", exit 2). Renewal (the first issue,
`218dc16`) resumed exactly because its one writing step was a transaction in the ledger;
collection calls something outside the ledger, which is where the stage's riskiest
hypothesis is really tested.

## Purpose

A tenant whose renewal is on has what it issued collected, not only issued: Kura asks a
payment port for the amount due and records what came back. For the learner and the
reader: the renewal workflow, still data, gains a step that talks to the outside, and a
run stopped at any point, even between asking the gateway and recording its answer,
resumes without charging anyone twice or skipping a charge.

## Goals

1. A payment port: `charge` of an amount to a customer under a key, answered paid or
   declined (or failing, as a timeout). Its one adapter is a simulated gateway, in
   memory, answering as a test scripts it, and answering a key it has seen with its first
   answer, without charging again, as real gateways do with idempotency keys.
2. For a tenant whose renewal rule is on, every amount issued with something due (the
   charge less credit applied) on a day renewal is on is collected once, so turning it on
   does not collect what was issued before: the attempt, with its key, is recorded
   before the call, and its outcome (paid or declined, with the gateway's reference)
   after it. Nothing is collected for a month settled with nothing due, a refund or
   carried credit.
3. Each attempt and its outcome is a fact with its two dates, in the customer's history
   (`GET /customers/:id/history`), and recorded by `renewal`.
4. An attempt recorded with no outcome (the process stopped, or the gateway failed or
   timed out) is asked again under the same key on the next run, so the gateway charges
   once whatever happened.
5. Resumable: in a test, a run stopped before every step and also at the point after
   the gateway charged and before its answer was recorded, then run again, leaves the
   same ledger as a run never stopped, and the gateway holds one charge per amount due.
6. A declined attempt stays declined: no retry yet (the next issue), and the customer's
   renewal goes on.
7. The service starts the simulated gateway from its configuration, paying everything
   (dev); `-M:test` and `-M:test:pro` pass; README, walkthrough and ARCHITECTURE say what
   is collected and how it shows.

## Not doing

- Retries and cancellation after the last decline (the next issue).
- Refunds paid out through the port, a real gateway, card or payment method data, a
  customer's payment details of any kind.
- Collection for a tenant whose renewal is off; collecting over HTTP on request.
- A gateway that remembers keys across a restart: the simulated one is in memory, so after
  a restart an attempt left without an outcome is charged again in it. A real gateway keeps
  its keys; the test keeps one gateway across the stop.

## Open question for the author

Which amounts are collected for a tenant with renewal on. Recommended: every issued amount
with something due, whoever issued it, so an adjustment issued by hand after a backdated
plan change is collected too. The alternative, only what renewal issued, leaves
hand-issued charges for the tenant to collect elsewhere.

## Means (drawn from the prototype, 2026-12-14; agreed by the author the same day)

The prototype is built with its tests (`kura.renewal-test`, 212 tests in the suite, 0
failures on Local). From 31 January to 31 May 2026 with the service down six weeks, each of
the eight amounts issued was charged once and recorded paid; stopped before each step of
the run in turn, including after the gateway charged and before its answer was recorded,
and run again, the ledger and the gateway's charges were the same every time. A gateway
that failed before or after charging was asked again on the next run under the same key
and charged once.

New parts are marked (new); changed ones (changed).

```mermaid
flowchart LR
  Q["(changed) kura.adapter.schedule: a random key per attempt"] -->|"renew! with payments and new-key"| RN["(changed) kura.core.renewal: the workflow value, now with collection, and its actions"]
  RN -->|"run"| WF["kura.core.workflow"]
  RN -->|"collections, record-attempt!"| P{{"(changed) kura.port: Ledger, and Payments (new)"}}
  RN -->|"charge!"| P
  P -.->|"Payments implemented by"| SP["(new) kura.adapter.simulated-payments: answers as scripted, keeps each key's first answer"]
  P -.->|"Ledger implemented by"| M["(changed) kura.adapter.datomic: collection attempts"]
  F["config files"] -.->|"start the simulated gateway, given to the schedule"| SP
```

The renewal workflow, as data (new steps after `collect-next`):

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

Parts and their one purpose each:

- `port/Payments` (new protocol): ask a payment port for an amount under a key; a key
  asked again is answered as the first time.
- `kura.adapter.simulated-payments` (new): a gateway that moves no money, answering as a
  script says (paid, declined, failing before or after charging), in memory; the service
  starts it paying everything.
- `port/collections` and `port/record-attempt!` (new, 13 operations): what was issued as
  a charge with its attempts, and an attempt or its answer on record.
- `kura.adapter.datomic` (changed): an attempt is an entity keyed by its key (unique),
  pointing at the issued entry; its answer is a second write to it. In the customer's
  history: `{"fact": "collection", "start", "amount", "key"}`, then the same with
  `outcome` and `reference` and, under `before`, the attempt as it stood.
- `kura.core.renewal` (changed): four steps more, and their actions.
- `kura.adapter.schedule` (changed): makes the keys (random, `kura_` and a UUID, so two
  tenants sharing a gateway never share one: the core reads no randomness), passes the
  gateway, and logs `collected=` and `unanswered=` beside `issued=`.

Under review:

- `kura.core.renewal` now has two purposes, issuing and collecting, which change for
  different reasons (the next issue, retries, touches collection only). Proposed: the
  collection's actions move to `kura.core.collection`, the workflow value stays in
  `kura.core.renewal` and joins the two sets of actions.
- The answer shows in the history as a correction of the attempt (with `before`). A fact
  of its own (`collected`) would read better; it needs a case in the history's fold.

## As built

As drawn, with the two changes taken at the review: the collection's actions are in
`kura.core.collection` (the workflow value stays in `kura.core.renewal`, which merges both
sets of actions; `renewing?` moved to `kura.core`, public), and the answer is told in the
history as a fact of its own, `collected`, with `start`, `key`, `outcome` and `reference`.

## Evidence (run by this session, 2026-12-14)

- `clojure -M:test`: 212 tests, 3962 assertions, 0 failures. `clojure -M:test:pro`: 212
  tests, 4002 assertions, 0 failures (it took about 20 minutes: the stop-anywhere tests
  make a fresh Pro database for each step).
- `kura.renewal-test`: eight amounts collected once each from 31 January to 31 May 2026;
  stopped before each step in turn and run again, the ledger and the gateway's charges
  the same (goals 2, 5); a gateway failing before and after charging asked again under the
  same key, charged once (goal 4); a declined attempt left declined (goal 6); a refund and
  a charge issued before renewal was on not collected; the history's `collection` and
  `collected` (goal 3); the schedule's counts, random keys, and its log line (goal 7).
- Live, `-M:pro:serve` on `pro-kept` with the dev Hydra: hazel's December, issued by
  renewal before this change, was collected at start (`collected=1`), and the history over
  HTTP showed the attempt and its answer, recorded by `renewal` (walkthrough, "Collection").
- Docs: README ("Collection", limits), walkthrough, ARCHITECTURE (diagram, parts,
  "Collection"), PRODUCT (decision record).

## Not checked

- A declined payment or a gateway failure in the live service (the dev gateway pays
  everything); covered by tests only.
- The Pro suite's time: about 20 minutes now; CI runs Local only.
