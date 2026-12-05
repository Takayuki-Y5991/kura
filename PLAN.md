# Issue 9: cancellation, later reversed (S5)

Status: purpose and goals drafted 2026-12-05, awaiting the author's agreement. Means
not chosen yet. Issues 1 to 8 are done; their conclusions are in ARCHITECTURE.md and
PRODUCT.md. The property-test plan drafted before this is kept in git (d6a626c) and
follows this issue.

## Purpose

A reader can follow a customer who leaves and comes back: a cancellation stops the
charges from its effective date, a reversal restores them, and "what did we believe
on date Y" still answers correctly on both sides of each. This closes the last gap in
MVP exit 1 (cancellations recorded as immutable facts).

## How cancellation behaves (proposal; the author's billing judgement is needed here)

From memory of the overseas services (Stripe and Chargebee both offer "at period
end" and "immediately"); to be confirmed against their documentation before the
means are chosen.

- A cancellation is a fact with an effective date. No day on or after that date is
  charged, until a later sign-up or plan change starts a plan again.
- The normal case is cancellation at the end of the paid period: the effective date
  is the next period's first day, nothing is refunded or credited, and later periods
  simply have nothing to invoice.
- A cancellation effective mid-period is not forbidden. The unused days are an
  overpayment and follow the plan's overpayment policy, exactly like a downgrade.
  Under `:carry-credit` the credit stays on the balance and is used if the customer
  returns.
- A reversal is a new fact, never a deletion. From the day it is recorded the
  customer is treated as never having cancelled; the view as known before it still
  shows the cancellation.
- A reversal recorded after uncharged periods have passed makes those periods owed,
  and they are settled as adjustments like any backdated change.

## Goals (each checked by `clojure -M:test` in `kura/`)

1. A cancellation at period end: the period is charged in full, the next period's
   invoice has no lines and nothing is due.
2. A mid-period cancellation: the period's invoice stops at the effective date, and
   the overpayment is settled by the paid plan's policy.
3. A reversal recorded before the effective date: the next period is invoiced as if
   never cancelled; as known before the reversal it is still empty.
4. A reversal recorded after an uncharged period: that period now shows a charge as
   an adjustment; nothing issued earlier is edited.
5. A customer who cancels and later signs up again is charged from the new start;
   a carried credit from the cancellation reduces the first new charge.
6. `:because` shows the cancellation, or its reversal, wherever it decided a figure.
7. Generated stories include cancellations and reversals (tagged S5; a missing tag
   fails), the answer key computes them independently, and all seeds match.
   PRODUCT.md marks S5 covered.

## Not in this issue

- Cancellation fees, minimum terms, notice periods, pausing a subscription.
- Paying a stranded credit out as a refund (refunds stay as decided on 2026-12-05).
- Property-based tests, S4, S8, the README and demo.

## Means

To be written after the behaviour is agreed. The schema gains a fact, so a diagram
comes before code.
