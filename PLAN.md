# An anchor day per customer

Status: purpose and goals agreed, open question answered (a) by the author (2026-12-14).
Means drawn before any prototype (the stored shape changes); Y accepted by the author on
2026-12-14 with the goals reworded for it (goal 1 at the first issue, goal 5, the history
goal dropped). Built as drawn, one change: below. Accepted by the author on 2026-12-14.
Not committed.
Background: the comparison page "基準日の持ち方" (option A, recording the anchor, chosen by
the author on 2026-12-14) and the market survey in the conversation of the same day:
Stripe, Chargebee, Recurly and Lago all bill a 29th to 31st customer on a short month's
last day and return to the anchor day the month after, and keep the anchor as a value of
the subscription.

## Purpose

A customer who signs up on the 29th, 30th or 31st is billed on the same day every month,
on the month's last day when the month is shorter, as Stripe does, instead of drifting to
the 28th for good after February. A tenant's backend that follows the customer's anchor
never has to leave days unbilled to get back to the month's end.

## Goals

1. The customer's anchor day is the day of the month of its first day of service (its
   earliest plan change, the sign-up unless a plan change was dated before it) until the
   first issue, which records it on the customer in the same write; from then on it stays.
2. One month from a day on the customer's anchor schedule (the anchor day, or a shorter
   month's last day) ends on the next such day. For an anchor of 31: 31 January to 28
   February, 28 February to 31 March, 31 March to 30 April are each one month; 28
   February to 28 March is refused (400), and the message names the end the anchor gives.
   In a leap year February's day is the 29th.
3. Anchors 1 to 28 answer exactly as today, as do periods starting off the anchor schedule
   (see the open question).
4. The rule holds wherever a period is one month: `owed`, issuing, and the overlap check,
   which takes an issued period's end from the same rule.
5. A customer on record without an anchor (issued before this change) gets one the same
   way, and its next issue records it; nothing else is written to old records. A move of
   such a customer's sign-up before that next issue still moves its anchor: only stores
   made before this change can hold that case.
6. Moving the sign-up's day moves the anchor while nothing is issued to the customer;
   after the first issue the anchor stays. Over HTTP and by code alike.
7. A month's charge stays the full monthly price whatever the period's length, and
   proration stays by the period's days. The test pinning the drift
   (`a-month-from-the-31st-drifts-to-the-28th-after-a-short-month`) is rewritten to the new
   behaviour; `clojure -M:test` and `clojure -M:test:pro` pass; README, walkthrough and
   ARCHITECTURE say the new rule and drop the drift from the known limits.

## Open question, answered

Periods that start off the anchor schedule (for a customer signed up on 15 September, a
period from 1 October) are kept, as today: (a), decided by the author on 2026-12-14. A
backend that restarts a customer's cycle on an upgrade, as Claude's plans are documented
to, can still bill it. Refusing them (b) was not taken.

## Not doing

- An anchor chosen by the caller at sign-up (Stripe's `billing_cycle_anchor`), or changing
  it after the first issue. Both can be added on the recorded value later.
- Kura computing or answering the next period by itself (a route, or `end` made optional).
  The 400 message naming the right end is the help given now.
- Guarding gaps between periods, and periods other than one month.

## Means (drawn before a prototype: the stored shape changes)

Two ways to keep goals 5 and 6. Recommended: Y.

- X, the anchor written at sign-up. A move of the sign-up must also rewrite the anchor
  while nothing is issued, and write it for an old customer: a business rule the core
  would have to pass to the adapter through `record!`, whose facts are the closed shapes
  of `port/Fact` that HTTP also accepts, so a new internal fact kind or the rule in the
  adapter.
- Y, the anchor pinned at the first issue. Until then the core reads it from the
  customer's first day of service (the earliest plan change, the sign-up unless a
  plan change was dated before it), so a move before any issue moves it with no extra
  write; the first issue writes it on the customer in the same transaction, and from then
  on it stays. No new fact kind, no rule in the adapter.

Y changes three goals' wording, not their effect for a new customer: goal 1 becomes "the
first issue records the anchor"; goal 5's old customers are pinned at their next issue
(a move of an old customer's sign-up between an earlier issue and the next one still
moves the anchor, which only stores made before this change can hold); goal 7 is
dropped, since the history's sign-up, moves and first issue already show which day it is.

```mermaid
flowchart LR
  req["owed / issue request"] --> shape["core/check-month! (shape only, before storage)"]
  shape --> known["port/knowledge (+ :anchor-day, the pinned value or nil)"]
  known --> anchor["core: anchor-day (new): pinned, else day of the first plan change"]
  anchor --> mend["core: month-end (new, pure): on the anchor schedule, next anchor day; else plusMonths"]
  mend --> chk["check the period's end (400 naming the right end) and the overlap (409)"]
  chk --> issue["port/record-issued! (+ the anchor day)"]
  issue --> pin[("datomic: :customer/anchor-day (new attribute), written once, with the first issued entry")]
```

Each part's purpose:

- `month-end` (core, pure): a start and an anchor to the month's end. The only place the
  rule lives; tested over every anchor and month.
- `anchor-day` (core): which anchor a customer has, as known on a date.
- `check-month!`: keeps the shape check before any storage call; the length check moves
  after the knowledge is read, so a period of the wrong length is answered after the
  scope check, not before it (an order change for `owed` and issuing).
- Overlap check: an issued period's end from `month-end`, not `plusMonths`.
- `:customer/anchor-day`: a new attribute, added to every tenant at start by the existing
  schema step (attribute additions only).

## As built (2026-12-14)

As drawn, with one change found on the way: `owed-as-known` stays a read of any period
(property tests ask it for one-day periods, and it never held the month rule); the
month rule is in a new `core/owed-for-month`, which `GET .../owed` now calls, and in
`issue!`. `src/` +94/−27 lines in four files: `core.clj` (`month-end`, `anchor-of`,
`check-anchored!`, `owed-for-month`, `check-month!` widened before storage, the overlap
check and `issue!`), `port.clj` (`:anchor-day` in `knowledge`, a sixth argument to
`record-issued!`), `adapter/datomic.clj` (the attribute, its reader, its write with the
issued entry), `adapter/http.clj` (one call).

## Evidence (2026-12-14)

- `clojure -M:test`: 199 tests, 2669 assertions, 0 failures (before: 195, 2640).
- `clojure -M:test:pro` on the dev transactor: 199 tests, 2708 assertions, 0 failures;
  the transactor stopped after the JVM exited.
- `clojure -M:demo`: output identical to HEAD's (82 lines), run from a worktree of HEAD.
- New and rewritten tests: `month-end` for anchors 29 to 31, a leap year, and every
  other anchor over 800 days against `plusMonths`; the 31st customer's periods, the 400
  naming the end, the overlap that only the anchor makes (29 March to 29 April);
  the anchor moving with the sign-up until the first issue, then staying; over HTTP,
  `owed` and issuing for an anchor of 31 and the 400 after storage for an anchor of 1;
  a store made before the attribute: read as known before it, then an issue without a
  recorded anchor re-recorded by the next. The drift test is gone.
- Mutations, each caught (failures or errors in core, HTTP and adapter tests): the
  reader naming the attribute in its clause; `month-end` ignoring the anchor; the
  recorded anchor ignored; the anchor not written with the issue; the overlap check
  back on `plusMonths`; `check-month!` back to `plusMonths` only.

## Not checked

- Live: `-M:serve` and the walkthrough (its steps start on today, rarely the 29th to
  31st; the 400 message for a wrong month before storage is unchanged).
- A move of an old customer's sign-up between an earlier issue and the next one (goal 5's
  accepted case), beyond reading the code.
