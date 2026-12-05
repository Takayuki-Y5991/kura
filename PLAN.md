# Issue 8: issued invoices keep their lines and reasons

Status: purpose and goals agreed by the author on 2026-12-05. The shape below was
reviewed and agreed by the author on 2026-12-05; implementation is in progress. Issues 1 to 7 are done; their conclusions are in ARCHITECTURE.md and
PRODUCT.md.

## Purpose

A reader can pick any amount that was actually issued, months later, and see the
lines it was made of and why: which plan change, price, tax rate, rounding rule and
policy produced it, as they stood when it was issued. Today that explanation exists
only at the moment of calculation, and an issued fact is three numbers typed in by
the caller. This checks the fourth riskiest hypothesis in PRODUCT.md.

## Goals (each checked by `clojure -M:test` in `kura/`)

1. Issuing is one ledger operation that takes a computed adjustment and records it:
   amounts, how it was settled, credit applied, its lines, and what produced each.
   The caller no longer types figures, so the credit applied cannot exceed the
   balance (closes a critical point in ARCHITECTURE.md).
2. An issued amount reads back with its lines and reasons exactly as issued. A test
   corrects a plan change and a price afterwards and shows the issued explanation
   unchanged, while today's recomputed invoice differs.
3. A credit's trace reaches the adjustment and the policy that made it (carried over
   from issue 7).
4. An issued fact recorded before this issue (amounts only) still reads back, with
   no lines; nothing is migrated.
5. Generated stories issue through the same operation, the answer key checks what
   reads back, and all seeds match.
6. The verdict on the fourth hypothesis is written in PRODUCT.md and read by the
   author.

## Not in this issue

- Property-based tests with test.check (the next issue).
- Export and re-import, invoice numbers, rendering an invoice as a document.
- The full ledger port. Only the one write operation above is defined in domain
  terms; the rest of the port waits as planned.

## Means

```mermaid
flowchart LR
  C[caller or test] -->|as-known date| L[kura.ledger]
  L -->|facts, rules, issued, credits| O[kura.owed]
  O -->|adjustment with its invoice and reasons| C
  C -->|NEW issue! the adjustment as computed| L
  L -->|one transaction: amounts, settlement, lines as values; reasons as references| D[(Datomic Local)]
  D -->|NEW read back: the issued fact, its lines, and each referenced fact and rule as of the issuing transaction| L
  L -->|issued amount with lines and reasons, in the invoice's shape| C
```

What is stored as a value and what as a reference:

- Values: what was computed. The amounts (as today), and the lines of the invoice the
  amount was measured from (plan, days, amount). A computed figure has no entity to
  point at, and it must survive a change of calculation code.
- References: what already exists as a fact or rule. Each line points at its plan
  change and its price; the issued fact points at the tax rate, the rounding rule and
  the policy. Nothing is copied.
- Read back "as issued": a referenced fact may be corrected later, so the reader
  pulls each reference from the database value as of the issuing transaction. This
  is the same mechanism as "as known on a date"; no query gains a time condition.
- Not stored, because the same read gives them: the earlier issued amounts the
  difference was measured against, and the credit entries behind the balance.

Schema additions (the critical point; additive):

| Attribute | Type | Meaning |
|---|---|---|
| `:issued/lines` | ref, many, component | the lines of the invoice as known at issue |
| `:issued-line/plan` `/days` `/amount` | keyword, long, long | the line as computed |
| `:issued-line/plan-change` `/price` | ref | the fact and the rule behind the line |
| `:issued/tax-rate` `:issued/policy` | ref | the rules behind the tax and the settlement |
| `:issued/rounding` | ref | the rounding rule, when one was in force |
| `:issued/rounding-mode` `/tax-level` | keyword | the rounding actually used, always written |

Changed parts, each still with one purpose:

- `kura.ledger`: new `issue!` records a computed adjustment; `issued` reads each fact
  back with its lines and reasons. Tests stop writing issued transactions by hand.
- `kura.owed`: unchanged.
- `kura.stories` and the answer-key test: an issue fact is recorded through `issue!`
  from the adjustment the code computes, and the answer key checks what reads back.

Decisions from the review (2026-12-05):

1. The default rounding has no entity to point at. So the rounding used is always
   written as two values, with a reference added when a rule existed. This is a
   small, deliberate copy. The alternative is to record the default as a real rule
   when a ledger is created and drop the default from code; cleaner, but it reverses
   a decision of issue 6 and changes existing expectations, so it is not proposed.
2. `issue!` records what it is given. It cannot know that the adjustment was computed
   from the current database, so a stale one would be recorded as is. Computing and
   issuing in one step belongs to the layer above the ledger, which comes with the
   port before stage 2.
3. `issue!` refuses an adjustment with nothing to settle (`:none`).
4. Expected verdict, to be confirmed by building it: references are enough for facts
   and rules; values are needed for computed figures and for the one reason with no
   entity (the default rounding).
