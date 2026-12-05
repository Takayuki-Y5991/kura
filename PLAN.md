# Issue 14: a trial or discount that expires (S8)

Status: purpose, goals and a proposed behaviour drafted 2026-12-05, awaiting the
author's decisions. Nothing built. Issues 1 to 13 are done; their conclusions are in
ARCHITECTURE.md and PRODUCT.md.

## Purpose

A reader can follow a customer who is given a reduced or free period, for example
"next month free", and see it end: the discount is a fact with a start and an end,
the invoice shows what was taken off and why, and "as known on date Y" answers
correctly before and after the discount was recorded. This is the last open scenario
and the second check of the seventh riskiest hypothesis (that the rules of a
period's first day apply to the whole period).

## How it behaves (proposal; the author's billing judgement is needed on each point)

From memory of the overseas services (Stripe coupons and trials, Chargebee
coupons); to be confirmed against their documentation before the means are chosen.

1. A discount is a percentage off, recorded for one customer, with a first day and
   an end day. 100 percent is a free period. No fixed-amount discounts.
2. It applies to every period whose first day falls inside the discount's dates, and
   to the whole of that period. A discount never splits a period (same rule as
   prices and tax, S4).
3. It is taken off before tax: each line is reduced, then tax is computed on the
   reduced amount. The line shows the amount charged and names the discount under
   `:because`. Rounding stays a single step.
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
   free month has its lines at zero with the discount named, and nothing is due.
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

To be written after the behaviour is agreed. The schema gains a fact and issued
amounts gain a reference, so a diagram comes before code.
