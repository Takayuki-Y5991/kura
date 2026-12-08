# Issue 15: usage-based pricing, with usage reported late (S6)

Status: behaviour agreed by the author on 2026-12-08 (follow Stripe); the shape under
"Means" is a PROPOSAL awaiting the author, and nothing is built. Issues 1 to 14 are
done; their conclusions are in ARCHITECTURE.md and PRODUCT.md.

## Purpose

A reader can follow a customer who pays a fixed plan in advance and is charged for
what they used afterwards, and see what happens when a usage report arrives after the
period's usage was billed: the report is a fact dated twice (when it was used, when we
learned of it), it is kept and shown but not billed, and the invoice says so. "Used"
and "billed" can differ, and the ledger explains the difference. This is the last
open scenario.

## What the large services do (official documentation, read 2026-12-08)

- All three (Stripe Billing Meters, Chargebee, Recurly) bill usage in arrears and keep
  the time of use apart from the time of the report.
- Usage that arrives after the invoice is final: Stripe accepts it and never bills it;
  Chargebee stores it and bills it only if the invoice is regenerated; Recurly bills it
  on the next invoice as a "usage correction", grouped by the cycle it corrects.
- Stripe and Chargebee hold the invoice open for a short while to catch late reports
  (1 hour and 2 hours by default). Recurly has no such window.
- No service changes a final invoice. Recurly is the closest to Kura's "a correction
  becomes a later adjustment". Recurly refuses corrections under volume and stairstep
  pricing, because the old cycle cannot be re-priced.
- Coupons apply to usage lines like other lines (Stripe, Recurly). Duplicates are
  caught by an identifier the sender supplies (Stripe, Chargebee).
- Not confirmed from official pages: how Stripe and Chargebee treat a correction to
  usage already invoiced; Chargebee's tax and discount rules for usage.

## How it behaves (agreed 2026-12-08: follow Stripe)

1. A usage report is a fact: customer, meter (what was used, for example
   `:api-calls`), quantity (a whole number, zero or more), the day it was used, and an
   id supplied by the sender.
2. A usage price is a rule: meter, whole yen per unit, tax treatment, effective date.
   The price in force on the first day of a period prices all usage of that period.
   Usage prices do not depend on the plan.
3. The invoice of a period gains one line per meter: the total quantity of the
   billable reports dated inside the period, times the unit price. Plan lines come
   first and are unchanged.
4. Charged in arrears, with no new settlement mechanism. A period is issued at its
   start as today (plan only). Issued again on or after its last day, the existing
   adjustment (invoice as now known, minus what was issued) is the usage charge.
5. Closing. Issuing a period on or after its end day closes its usage, as Stripe's
   invoice finalisation does. A period with nothing left to settle can still be
   closed, once, as a record of zero. Stripe's grace period (1 hour by default) is
   simply when the caller chooses to issue; the ledger has no timer.
6. Late usage (decision A, Stripe). A report dated inside a closed period is accepted
   and kept, marked not billable when it is recorded, and never billed: not on that
   period, not on the next. The period's invoice names it under `:because`.
7. Duplicates and withdrawal (Stripe; ASSUMED from the author's "follow Stripe", to be
   confirmed with the shape). A report cannot be edited. A second report with the same
   customer and id is refused as a duplicate. A report is withdrawn by a separate
   cancellation fact naming its id; a changed quantity is a withdrawal and a new
   report. Withdrawing a report of a closed period is refused: Stripe's documentation
   does not say what happens, and Kura gives no refund or hand-made credit.
8. Discounts (decision B, Stripe): a discount on a period reduces its usage lines
   like its plan lines. In a free month the usage is free too.
9. Tax and rounding as for plan lines: the rate and rounding of the period's first
   day; each usage line is rounded once.
10. No plan, no usage charge (decision C, Stripe). A period with no plan line has no
    usage line; its reports are kept and named as not billed. Usage inside the paid
    period after a cancellation is billed, because the period still has its plan.
11. A report for a customer not on record, or for a meter with no price on record, is
    refused at the port.

## Goals (each checked by `clojure -M:test` in `kura/`)

1. A customer on a plan uses a meter during October: as known on 1 October the
   invoice is the plan alone; issued again on 1 November, the adjustment is exactly
   the usage charge with tax, and October is closed. Figures hand-computed.
2. Late report: usage dated 30 October is recorded on 10 November, after October was
   closed. It is accepted; October's invoice and what is owed do not change; the
   invoice names the report as not billed; November does not carry it. The same
   report recorded on 31 October, before closing, is billed.
3. A period with no usage is closed with a record of zero; a second closing is
   refused; a report arriving after that is not billed.
4. A duplicate id is refused; a withdrawn report leaves the line; withdrawing a
   report of a closed period is refused.
5. A usage price change effective mid-period applies from the next period. A
   discounted period reduces its usage line.
6. A period with no plan has no usage line, and its reports are named as not billed.
7. The port refuses a report for an unknown customer, a meter without a price, and a
   negative quantity.
8. An issued amount reads back with its usage lines and the reports behind them as
   they stood when issued.
9. Generated stories include usage, late usage and withdrawals (tagged S6; a missing
   tag fails); the answer key computes them independently; the invoice properties
   hold or are restated. All seeds match.
10. Eighth hypothesis, written in PRODUCT.md and read by the author: a rule that
    depends on when we learned something ("late, so not billed") can be decided once
    at the write and stored as a fact, so that no query or calculation mentions
    recorded time, and `owed/adjustment` does not change. PRODUCT.md marks S6 covered.

## Not in this issue

- Tiered, volume, package and percentage pricing; an allowance included in a plan;
  prices of a fraction of a yen per unit. (Re-pricing a whole period on a late report
  is what would let tiers work where Recurly refuses them; worth a later issue.)
- Usage with a time of day; a stream or queue of events; limits on how far back a
  report may be dated; invoices that bill at a usage threshold.
- Stage 2.

## Means (PROPOSAL, for the author's review before anything is built)

```mermaid
flowchart LR
  C[caller] -->|record! NEW usage, usage-price, usage-cancelled| A[kura.core]
  A -->|NEW at the write: is the report's period closed? then billable false| A
  A -->|issue! NEW: on or after the end day it closes the period| A
  A --> P{{kura.port: NEW fact shapes, knowledge gains :usage :usage-prices, NEW closed-periods}}
  P -.-> L[kura.adapter.datomic: NEW usage and usage-price entities, period end on issued facts, usage lines]
  A -->|plain maps| O[kura.core.owed/invoice]
  O -->|NEW usage lines after plan lines; reports not billed named under :because| A
```

Facts at the port (what a caller writes):

- `{:fact :usage :customer "c1" :id "evt-1" :meter :api-calls :quantity 120 :on d}`
- `{:fact :usage-cancelled :customer "c1" :id "evt-1"}`
- `{:fact :usage-price :meter :api-calls :yen 2 :tax-treatment :exclusive :from d}`

Natural keys: a usage report (customer, id), never corrected; a usage price (meter,
from), corrected like any price.

Schema additions (the critical point; additive):

| Attribute | Type | Meaning |
|---|---|---|
| `:usage/customer` | ref | who used it |
| `:usage/id` | string | the sender's id, unique per customer |
| `:usage/meter` | keyword | what was used |
| `:usage/quantity` | long | zero or more |
| `:usage/on` | instant | the day it was used |
| `:usage/billable` | boolean | false when its period was closed at recording; always written |
| `:usage/cancelled` | boolean | true once withdrawn; always written |
| `:usage-price/meter`, `/yen`, `/tax-treatment`, `/effective-from` | | the unit price rule |
| `:issued/period-end` | instant | the period's end day, written on every new issued fact |
| `:issued/closes-usage` | boolean | true when issued on or after the end day; always written |
| `:issued-line/meter`, `/quantity`, `/usage-price`, `/reports` | keyword, long, ref, refs | a usage line and what is behind it |

An issued fact from before this issue has no end and closes nothing.

Changed parts, each still with one purpose:

- `kura.port`: three fact shapes; `knowledge` returns `:usage` (all of the customer's
  reports; the invoice keeps those dated in the period) and `:usage-prices`; one new
  read, `closed-periods`, the start and end of every closed period of a customer.
- `kura.core/record!`: decides `billable` for a new report from `closed-periods`
  (the one place lateness is judged); the refusals of goals 4 and 7.
- `kura.core/issue!`: writes the period end; closes when recorded on or after it;
  allows one closing record of zero.
- `kura.core.owed/invoice`: usage lines (billable, not cancelled, dated in the
  period, only when the period has a plan line), discounted and taxed like plan
  lines; the reports left out are named under `:because :usage-not-billed` with the
  reason (`:late` or `:no-plan`). `adjustment` does not change.
- `kura.adapter.datomic`: the entities, their readers, the new issued attributes.
- Stories: usage, late usage and withdrawal events, and their answer-key logic.

Points to check in the review:

1. Lateness is stored on the report (`:usage/billable`), judged once when it is
   recorded, instead of comparing recorded dates in the calculation. This keeps "no
   query mentions recorded time", and it is exact when a report and a closing are
   recorded on the same day.
2. "Closed" is a property of an issued fact, so `issue!` remains the only way a
   period becomes final; there is no separate closing fact.
3. Which period a report belongs to is not stored. A report is late when its day
   falls inside any closed period; the caller's periods are trusted not to overlap.
4. Item 7 above (duplicates refused, withdrawal as its own fact, no withdrawal after
   closing) is assumed, not yet confirmed by the author.
