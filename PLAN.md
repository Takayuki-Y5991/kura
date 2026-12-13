# Issue 23: no customer on a plan without a price

Status: purpose and the rule agreed by the author on 2026-12-13 ("a plan with no price
need not be usable"; the price must be in force on the fact's first day). Small and its
answer in view, so no separate prototype: built to the goals, then shown to the author
with the structure and the evidence together. Built and checked on 2026-12-13 (see
"Result"); accepted by the author the same day. Issues 1 to 22 are done; their conclusions
are in ARCHITECTURE.md and PRODUCT.md, and the plan of issue 22 with its diagram and
evidence is in commit `667faf9`.

## Purpose

Whoever records a customer's plan learns at once when the plan cannot be billed: a
mistyped plan name, or a plan whose price starts later, is refused when it is recorded,
with the missing price named, and not discovered when someone asks what the customer
owes. Since issue 22 such a customer is recorded and `owed` answers 409 until a price
appears.

## Goals (each checked by `clojure -M:test` in `kura/`, and by `-M:test:pro`)

1. A sign-up or a plan change to a plan with no price in force on its first day is
   refused as a conflict (409 over HTTP), the message naming the plan and the day and
   saying to record a price taking effect on or before it. Nothing is recorded.
2. The same for a move: a plan change moved to a day on which its plan has no price in
   force is refused.
3. With the price on record first, the same request is recorded. A price that takes
   effect on the very day counts.
4. A price and a sign-up recorded in one list count together, whatever their order in
   the list: the list is one write, and after it both are on record. (Over HTTP a
   request holds one fact, so this is for callers that hold the ledger: tests, the
   demo, the dev data.)
5. An idempotent retry of a sign-up already recorded under its key is answered as the
   first time, as in issue 20; the new check concerns only what would be recorded.
6. `owed` and issuing still refuse plainly when the period's first day has no price in
   force (a period that starts before the customer's first day, for example): that
   refusal of issue 22 stays.
7. Every existing test and the demo pass; those that had to change are counted and
   named, with why.
8. `kura.port`'s operations, the fact shapes, the Datomic schema and `kura.core.owed` do
   not change; the boundary test still holds.
9. ARCHITECTURE.md, README.md and PRODUCT.md say it; the issue candidate is removed.

## Not in this issue

- A list of plans as a thing of its own, or a way to retire a plan.
- Refusing a price change because customers are on the plan. A price is never removed,
  only corrected or superseded, so a plan once priced from a day stays priced from it.
- Checking a list's facts against one another in general (a sign-up and its move in
  one list): only prices in the same list are counted. The shortcut noted in
  `core/record!` stays.

## Means

The check is one more refusal in `core/check-against-record`, which every write of a
customer's fact passes through; yellow is changed, white untouched.

```mermaid
flowchart TD
  R["core/record! (a list of facts, one write)"] -->|"the list's prices"| C["core/check-against-record: the customer's own checks first (404, day taken), then the price"]
  S["core/sign-up! under a key"] -->|"only when the key is unused (issue 20)"| C
  C -->|":sign-up, :plan-change: plan on :from; :plan-change-moved: the moved change's plan on :to"| P["core/check-priced: asks the invoice for one day from that day, keeps only a missing price"]
  P --> O["kura.core.owed/invoice: its refusal of issue 22, the rule and the message"]
  C -->|"prices known before the list"| K["port/knowledge :prices"]
  classDef chg fill:#ffd,stroke:#993,color:#000
  class R,C,P chg
```

One purpose per part:

- `core/check-against-record` (changed): refuse what contradicts the record; now also a
  plan with no price in force on the fact's first day. The prices it counts are those
  known before the list, a listed price correcting one with its plan and day, plus the
  list's own.
- `core/check-priced` (new, private): say whether a plan has a price in force on a day,
  by the invoice's own rule. It asks `kura.core.owed/invoice` for a one-day period with
  the one plan and keeps only the missing-price refusal, so "in force" and its message
  are stated once, in the invoice, and `kura.core.owed` did not change.
- `core/record!` (changed): passes the list's prices to the check; its shortcut comment
  now says what of the list is counted.
- `kura.port`, the fact shapes, the schema, `kura.core.owed`, the HTTP adapter:
  unchanged.

## Result (2026-12-13; accepted by the author the same day)

`clojure -M:test`: 146 tests, 2126 assertions, 0 failures, exit 0. `clojure -M:test:pro` (transactor in Docker): 146 tests, 2131 assertions, 0 failures, exit 0 (run before one redundant HTTP assertion was dropped).
The changed README commands were walked against the dev Hydra and `clojure -M:serve` on
2026-12-13: a sign-up to the plan `unpriced`, 409 "No price for plan :unpriced is in
force on 2026-12-13; record one taking effect on or before it first"; `owed` for the
`team` customer over a month starting five days before `team`'s price, 409 "No price
for plan :team is in force on 2026-11-28 ..."; the rest of the walk as before (`team`
9,900, the rise, the adjustment of 220). The dev tenants start at `-M:serve` as before:
the demo records its prices before its customers.

With the check in, the suite found three tests in two namespaces that record a customer
on a plan with no price; none in the demo, the dev data or `docker/durability.clj`:

- `kura.core-test/two-writers-at-once-cannot-both-pass-a-check-only-one-should-pass`
  (issue 19) and `kura.core-test/a-sign-up-sent-twice-at-once-under-one-key-is-one-customer`
  (issue 20): they test the lock and the key, and prices were irrelevant to them; each
  now records its plans' prices first.
- `kura.adapter.http-test/a-ledger-that-lacks-a-rule-answers-plainly` (issue 22): it
  signed a customer up on an unpriced plan to reach `owed`'s 409, which this issue
  forbids; it now records the price from the customer's first day and meets the missing
  price with a period that starts before it (goal 6).

The generated stories (`kura.owed-properties-test`) call `kura.core.owed` directly, not
`core/record!`, and did not change.

1. Met. `kura.core-test/a-plan-without-a-price-on-the-first-day-takes-no-customer`: a
   sign-up to a plan with no price, and to one whose price starts the day after, are
   `:conflict` with "Refused {...}: No price for plan :team is in force on 2026-10-01;
   record one taking effect on or before it first", nothing recorded; a plan change
   likewise. Over HTTP, `kura.adapter.http-test/a-plan-without-a-price-takes-no-customer-over-http`:
   409 on the sign-up and plan-change routes, the message naming plan and day.
2. Met. The same tests: a move of a plan change to a day before its plan's price is
   `:conflict` (409 over HTTP), and the change stays where it was.
3. Met. The same tests: with a price from the very day, the sign-up, the plan change and
   the move are recorded (201 and 200 over HTTP); a plan change for a customer not on
   record is still `:not-found`, the customer checked first.
4. Met. `a-price-in-the-same-list-counts-wherever-it-stands`: a sign-up before its price
   in one list, and after it, are recorded; a listed price from a later day does not
   count; a sign-up and a plan change of one customer in one list still fail as before
   (`:not-found`): only prices are counted.
5. Met. `a-retry-under-its-key-is-answered-before-the-price-is-asked`: through a ledger
   that knows no price, a retry under the key is answered as the first time, and a new
   sign-up under another key is `:conflict`.
6. Met. `a-ledger-that-lacks-a-rule-answers-plainly`: `owed` and issuing for a period
   starting before the plan's price are 409 naming the price; with no tax rate, 409
   naming it; with both, 200.
7. Met. Every test and the demo pass; three tests changed, named above with why.
8. Met. `kura.port`, the fact shapes, the schema and `kura.core.owed` are unchanged; the
   boundary test passes. The HTTP adapter did not change.
9. Met. ARCHITECTURE.md (the 409 row, the section on the check and same-list prices,
   the critical point on what a list checks), README.md (the terms paragraph, the
   `unpriced` sign-up refused, a period before the price for `owed`'s 409), PRODUCT.md
   (issue candidate removed and the rest renumbered, the decision record, a line under
   the fourteenth hypothesis's "What weakens it").
