# Issue 7: carried credit

Status: done. Verdict and structure agreed by the author on 2026-12-05 and recorded
in PRODUCT.md and ARCHITECTURE.md. Next: PRODUCT.md candidate 1, and name the next
riskiest hypothesis.

## Purpose

A reader can follow money across periods: when a plan's policy carries an
overpayment forward, the credit shows up against the next invoice, and both the
amount due and the credit balance can be asked "as known on any date" with their
reasons. This checks the third riskiest hypothesis in PRODUCT.md: that the
one-database-value, pure-function design survives state that crosses periods.

## How credit behaves (agreed 2026-12-05)

Following the overseas services. Checked against the documentation of Stripe,
Chargebee, Recurly and Zuora on 2026-12-05: all four apply credit after tax like a
payment, cap it at the invoice amount, carry the rest, and record on the invoice how
much was applied; Stripe computes the balance from an immutable list of entries.

- A credit is created when an overpayment is settled under `:carry-credit`. It is a
  recorded fact, like an issued amount. A `:refund` creates no credit.
- Credit is applied to the invoice total, after tax. The invoice's lines, subtotal,
  tax and total do not change; a separate figure, the amount due, is the total less
  what was already issued and less the credit applied.
- Credit is one balance per customer, used up to the amount due. What is left carries
  on. The amount due is never negative. ("Oldest first" was dropped: with no expiry
  the order changes no figure, and no service documents one.)
- A later correction never edits a credit. If the corrected period now owes more or
  less, the difference is settled by a new adjustment, and that may create a further
  credit or a charge.

## Goals (each checked by `clojure -M:test` in `kura/`)

1. Settling an overpayment under `:carry-credit` records a credit; under `:refund`
   it does not. A hand-written test shows both.
2. The next period's amount due is reduced by the credit; a credit larger than the
   invoice leaves a balance that reduces the period after.
3. The credit balance and the amount due as known on an earlier date reproduce
   exactly after later credits, corrections and applications.
4. The amount due names, under `:because`, each credit entry behind the balance, with
   its period, recorded date and issued fact. Naming the policy and adjustment that
   made a credit is carried over to the next issue, because issued facts keep no
   reasons yet (agreed 2026-12-05).
5. A downgrade that created a credit is corrected after the credit was spent: the
   test shows a new adjustment, no edited fact, and totals that reconcile.
6. Generated stories issue and spend carried credits (tagged; a missing tag fails),
   the answer key computes them independently, and all seeds match. The "carried
   credit is never issued" shortcut in `kura.stories` is removed.
7. The verdict on the third hypothesis is written in PRODUCT.md and read by the
   author.

## Not in this issue

- Storing the lines and reasons of issued invoices; property-based tests with
  test.check. Both follow this issue (PRODUCT.md candidate 1).
- The ledger port, scenarios S4, S5, S8, usage pricing.
- Credit that expires, credit granted by hand, paying a credit out as a refund later.
- Payments. "Issued" stays the only record of what was charged.

## Means

```mermaid
flowchart LR
  C[caller or test] -->|record! issued amount, NEW with how it was settled and credit applied| L[kura.ledger]
  L --> D[(Datomic Local)]
  D -->|as known on a date| L
  L -->|issued for the period| A[kura.owed/adjustment]
  L -->|NEW credit entries: every issued fact that made or used credit| A
  A -->|difference, action, NEW credit balance, credit applied, amount due| C
```

No stored balance and no new entity. The balance is the sum of the credit entries in
one database value, so "as known on a date" needs nothing new.

Schema additions (the critical point; additive, on the existing issued fact):

| Attribute | Type | Meaning |
|---|---|---|
| `:issued/settled-as` | keyword | `:charge` `:refund` `:carry-credit`; how this amount was settled |
| `:issued/credit-applied` | long | credit used against this amount, 0 or more |

Every issued fact recorded from now on writes both. One without them predates the
attributes and is read as making and using no credit.

- Credit made: an issued fact settled as `:carry-credit` has a negative total; its
  size is the credit.
- Credit used: `:issued/credit-applied` on a later issued fact.
- Balance = credit made minus credit used.

Changed parts, each still with one purpose:

- `kura.ledger`: `issued` also returns the two attributes; one new reader, `credits`,
  returns the customer's credit entries across all periods, each with its period and
  recorded date.
- `kura.owed/adjustment`: takes `:credits`. When the difference is a charge, it
  applies the balance up to the difference and returns `:credit-balance` (before
  this adjustment), `:credit-applied` and `:due`; `:because` lists the credit entries behind the balance. The
  invoice function does not change.
- `kura.stories`: issue facts carry the two attributes; carried credits are issued
  and spent; the answer key keeps its own balance.

Decisions from the review (2026-12-05):

1. Credit is not its own entity. It is read off issued facts, which keeps "what was
   issued is the record" as the single source. The cost: a credit can only be made
   or used by issuing something, which matches "never granted by hand".
2. A correction after a credit was spent (goal 5) needs no special case: the period
   is recomputed, the difference against everything issued is settled again, and
   that issue makes or uses credit like any other.
3. The amount due is computed when asked and becomes a record only when issued, as
   with invoices today.
4. A promotion such as "next month free" (raised by the author) is not this
   credit. It is a discount: it must lower the taxable amount, where this credit is
   applied after tax like a payment (Chargebee draws the same line between
   promotional and refundable credits). It belongs to scenario S8. If a credit ever
   has to be granted without an overpayment, it is issued as a credit note, an
   issued fact with a new `:issued/settled-as` value, so the shape here still holds.
5. Expected verdict on the hypothesis, to be confirmed by building it: holds, because
   the balance is a sum over facts in one database value.
