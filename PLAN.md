# Issue 9: cancellation (S5) and termination for a policy violation (S10)

Status: purpose, behaviour and goals follow the author's decisions of 2026-12-05. The
shape below was reviewed and agreed by the author on 2026-12-05; implemented, pending the
author's final check. Issues 1 to 8 are done; their conclusions are in
ARCHITECTURE.md and PRODUCT.md. The property-test plan is kept in git (d6a626c) and
follows this issue.

## Purpose

A reader can follow a customer who leaves: the cancellation is an immutable fact, the
paid period is kept in full, later periods have nothing to invoice, and "what did we
believe on date Y" answers correctly before and after it was recorded. This closes
the last gap in MVP exit 1.

## How cancellation behaves (decided by the author, 2026-12-05)

- A customer may cancel on any day. The service continues to the end of the paid
  period, and that period is charged in full.
- A cancellation never produces a refund or a credit.
- Periods that start on or after the cancellation date are not charged.
- A cancellation cannot be reversed. A customer who wants back signs up again, and is
  charged from the new start like any sign-up.
- Termination for a policy violation (added by the author as a scenario): the company
  ends the subscription mid-period and the service stops that day. Confirmed: it bills exactly like a cancellation, so the paid period is kept in full
  with no refund and no credit, and later periods are not charged. What differs is
  the recorded reason and the day the service stops.

## Goals (each checked by `clojure -M:test` in `kura/`)

1. A cancellation recorded mid-period: that period's invoice is unchanged (full
   charge, no adjustment, no credit), and the next period's invoice has no lines and
   nothing due.
2. As known on a date before the cancellation was recorded, the next period still
   shows its charge; as known after, it is empty.
3. A sign-up after a cancellation is charged from its own start date. A sign-up
   inside the period already paid behaves as a plan change within that period.
4. An invoice emptied by a cancellation names it under `:because`.
5. A termination for a policy violation gives the same figures as a cancellation on
   the same day, and `:because` shows its reason.
6. Generated stories include cancellations, terminations and later sign-ups (tagged
   S5 and S10; a missing tag fails), the answer key computes them independently, and all seeds match.
   PRODUCT.md marks S5 and S10 covered.

## Not in this issue

- Reversing a cancellation; cancellation fees, minimum terms, notice periods, pauses.
- Property-based tests, S4, S8, the README and demo.

## Means

```mermaid
flowchart LR
  C[caller or test] -->|record! NEW cancellation fact, effective on the day it is made| L[kura.ledger]
  L --> D[(Datomic Local)]
  D -->|as known on a date| L
  L -->|plan changes, rules, NEW cancellations| O[kura.owed/invoice]
  O -->|invoice; no lines when a cancellation ended the plan before the period; :because names it| C
```

Schema additions (the critical point; additive):

| Attribute | Type | Meaning |
|---|---|---|
| `:cancellation/customer` | ref | who cancelled |
| `:cancellation/effective-from` | instant | the day it was cancelled or terminated |
| `:cancellation/reason` | keyword | `:customer-request` `:policy-violation`; always written |
| `:issued/cancellation` | ref | the cancellation behind an issued amount, when one decided it |

The rule, in `kura.owed/invoice`: for a period starting on `start`, take the latest
cancellation dated on or before `start`. Plan changes dated before that cancellation
no longer count; those dated on or after it do (a new sign-up). A cancellation dated
inside the period is ignored for that period, which is what keeps the paid period
whole. The ledger needs no notion of a billing cycle for this.

Changed parts, each still with one purpose:

- `kura.ledger`: the four attributes and one reader, `cancellations`; `issue!` and
  `issued` write and read `:issued/cancellation` like the other references.
- `kura.owed/invoice`: takes `:cancellations` and applies the rule above. The
  adjustment and credit code does not change: an empty invoice with nothing issued
  is simply `:none`.
- `kura.stories`: a cancellation fact and event, the S5, S10 and `:returned` tags, and
  the same rule in the answer key. A correction (`:amend`) never moves a plan change
  across a cancellation, which would turn it into a sign-up or back.

Decisions from the review (2026-12-05):

1. The cancellation date is the day the customer cancelled, not the day service
   ends. Service end is derived (the end of the period containing the date), so no
   second date has to be kept in step.
2. A cancellation recorded late, dated before a period that was already issued,
   would empty that period and create an overpayment under the existing rules, which
   contradicts "no credit from a cancellation". The customer flow always records a
   cancellation on the day it is made, and the stories do the same. The ledger does
   not forbid a backdated one in this issue; that check belongs to the write port.
3. "Cannot be reversed" means no operation is built. The ledger's general ability to
   correct a fact is not removed.
4. One fact with a reason, not two kinds of fact: both end the subscription and bill
   the same way. The day the service stops is not a billing figure, so the ledger
   does not compute it: for `:customer-request` it is the end of the period
   containing the date, for `:policy-violation` the date itself. If the ledger should
   answer "until when may this customer use the service", that is a small pure
   function to add, not built unless asked.
5. A plan change dated on or after a cancellation counts as a new sign-up even if it
   was recorded before the cancellation. The product has no scheduled future plan
   change (changes apply at once), so this cannot arise today; if scheduling is
   added, sign-up must become its own fact. Added by the assistant after the review.
6. A downgrade still prorates and can create a credit, as decided on 2026-12-03 and
   in issue 7. Only cancellation keeps the whole period.
