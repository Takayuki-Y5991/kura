# Issue 14: a trial or discount that expires (S8)

Status: done. Behaviour and shape agreed on 2026-12-05; result and the verdict on the
seventh hypothesis accepted by the author on 2026-12-08. Issues 1 to 13 are done too;
conclusions are in ARCHITECTURE.md and PRODUCT.md. Next issue not chosen: S6 or stage 2.

## Purpose

A reader can follow a customer who is given a reduced or free period, for example
"next month free", and see it end: the discount is a fact with a start and an end,
the invoice shows what was taken off and why, and "as known on date Y" answers
correctly before and after the discount was recorded. This is the last open scenario
and the second check of the seventh riskiest hypothesis (that the rules of a
period's first day apply to the whole period).

## How it behaves (agreed 2026-12-05)

Checked against the documentation of Stripe, Chargebee and Recurly on 2026-12-05: all
three take a percentage discount off before tax, apply it invoice by invoice and
never to part of a period, discount proration lines at the active percentage, and
do not re-discount an issued invoice (a credit note or refund is the only way).
Stacking is a setting at Chargebee and Recurly, off by default at Recurly. They
decide by the invoice's creation date; Kura decides by the period's first day, which
is the same day when plans are paid in advance. Trials are a separate concept there;
a 100 percent coupon for one period is Stripe's own documented example.

1. A discount is a percentage off, recorded for one customer, with a first day and
   an end day. 100 percent is a free period. No fixed-amount discounts.
2. It applies to every period whose first day falls inside the discount's dates, and
   to the whole of that period. A discount never splits a period (same rule as
   prices and tax, S4).
3. It is taken off before tax: each line is reduced, then tax is computed on the
   reduced amount. The line shows the amount charged, and the invoice names the
   discount under `:because`. Rounding stays a single step.
4. A trial is a discount of 100 percent on the first period or periods. A trial
   counted in days (14 days free) is not built.
5. One discount at a time: if two cover the same period, the one that started later
   applies. Discounts do not add up.
6. A discount cannot be given for a period already issued. That would be a credit
   granted by hand, which was decided against on 2026-12-05. The port refuses it.
7. A discount is corrected like any fact (same customer and first day), and never
   reversed by deletion.
8. Other rules are unchanged: a plan change in a discounted period is prorated and
   adjusted on the discounted amounts; a cancellation keeps the paid period whole.

## Goals (each checked by `clojure -M:test` in `kura/`)

1. "Next month free": the month before and the month after are charged in full, the
   free month has its lines at zero with the discount named, nothing is due, and
   it is issued as a record of zero that reads back with its discount.
2. A partial discount (for example 20 percent for three months): each line and the
   tax are reduced, the figures are hand-computed in the test, and the fourth month
   is back to full.
3. As known before the discount was recorded, the period shows its full charge.
4. A plan change inside a discounted period is settled on discounted amounts, and
   everything issued sums to the invoice.
5. The port refuses a discount for an issued period, an end day not after the first
   day, and a percentage outside 1 to 100.
6. An issued amount reads back with its discount as it stood when issued.
7. Generated stories include discounts and free periods (tagged S8; a missing tag
   fails); the answer key computes them independently; the properties that describe
   an invoice still hold or are restated. All seeds match.
8. The rare "credit left over after a use" case is produced by a story built on
   purpose, not by tuning random weights (carried over from issue 13).
9. The verdict on the seventh hypothesis is written in PRODUCT.md and read by the
   author. PRODUCT.md marks S8 covered.

## Not in this issue

- Fixed-amount discounts, coupon codes, discounts on a plan instead of a customer,
  trials counted in days, discounts that add up.
- Usage pricing (S6), stage 2.

## Means

```mermaid
flowchart LR
  C[caller] -->|record! NEW discount fact| A[kura.core]
  A -->|NEW checks: percent 1 to 100, end after start, no issued period covered| A
  A --> P{{kura.port: NEW fact shape, knowledge gains :discounts}}
  P -.-> L[kura.adapter.datomic: NEW discount entity, issued fact references it]
  A -->|plain maps, NEW :discounts| O[kura.core.owed/invoice]
  O -->|each line reduced before rounding and before tax; :because names the discount| A
```

Schema additions (the critical point; additive):

| Attribute | Type | Meaning |
|---|---|---|
| `:discount/customer` | ref | who it is for |
| `:discount/percent` | long | 1 to 100 |
| `:discount/effective-from` | instant | first day covered |
| `:discount/until` | instant | first day no longer covered |
| `:issued/discount` | ref | the discount behind an issued amount, when one applied |

The fact at the port: `{:fact :discount :customer "c1" :percent 100 :from d :until d}`.
Its natural key is customer and first day, like a plan change.

The rule, in `kura.core.owed/invoice`: take the discounts whose dates cover the
period's first day (`from` on or before it, `until` after it); the one that started
latest applies. Each line's exact amount is multiplied by (100 - percent) / 100
before the single rounding step, so a line still rounds once; tax is then computed
on the reduced lines as today, exclusive or inclusive. The invoice's `:because`
gains `:discount`. With 100 percent the lines stay, at zero.

Changed parts, each still with one purpose:

- `kura.port`: one fact shape; `knowledge` returns `:discounts`.
- `kura.core`: the three refusals of goal 5, and a discount for a customer not on
  record; `issue!` issues a record of zero (decision 3).
- `kura.core.owed/invoice`: the rule above. `adjustment` does not change.
- `kura.adapter.datomic`: the entity, its reader, the reference on issued facts.
- Stories: a discount event and its answer-key logic; a story built on purpose for
  "credit left over after a use" replaces the tuned weights (goal 8).

Decisions from the review (2026-12-05):

1. The end is stored as the first day no longer covered, the same half-open
   convention as a period. A discount's dates are counted from the contract date,
   and so are the billing periods it meets (author's decision): a customer who
   signs up on 15 October with one month free has the discount, and the first
   period, from 15 October until 15 November. The caller already supplies the
   period, so nothing changes in the calculation; the S8 tests use periods counted
   from the contract date. With calendar-month periods the rule is unchanged: the
   period whose first day is covered gets the discount.
2. The line shows only the amount charged. What was taken off is not stored; it can
   be read from the price and the percentage under `:because`. Showing a separate
   "discount" figure per line would be a second amount to keep consistent.
3. A free period is issued as a record of zero (author's decision, 2026-12-05), as
   the overseas services issue a zero invoice. `core/issue!` accepts an adjustment
   with nothing to settle when the period has lines and nothing has been issued for
   it yet; it is stored with its lines at zero, settled as `:none`, and names the
   discount. Any other "nothing to settle" is still refused.
4. The discount check covers a correction too: a discount cannot be changed so that
   it covers, or stops covering, a period already issued.
5. Expected verdict on the seventh hypothesis, to be confirmed by building it:
   holds. Neither S4 nor S8 needed a period to be split, because both were decided
   to follow the first day of the period.
