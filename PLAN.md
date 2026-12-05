# Issue 10: property-based tests for the ledger invariants

Status: purpose and goals shown to the author on 2026-12-05 and taken as agreed when
the author put S5 first and then said to continue; implementation is in progress.
Issues 1 to 9 are done; their conclusions are in ARCHITECTURE.md and
PRODUCT.md.

## Purpose

The author and a reader can trust the figures beyond the cases someone thought of:
the rules every invoice, adjustment and credit must obey are stated once as
properties and checked against inputs nobody wrote by hand. This meets MVP exit 5,
and it is done before the README so that the README claims only what has been
checked. It does not test the fifth riskiest hypothesis; the README issue does.

## Goals (each checked by `clojure -M:test` in `kura/`)

1. Invoice properties, on generated inputs to the pure `owed/invoice`:
   - total = subtotal + tax;
   - the lines sum to the total less the tax added on tax-exclusive lines (so with
     only exclusive prices the lines sum to the subtotal, and with only inclusive
     prices to the total);
   - the lines' days sum to the days of the period on which a plan was in force;
   - every line amount is within one yen of the exact amount, and for the same input
     rounding down never exceeds half up or half even, which never exceed rounding up;
   - a cancellation dated inside the period never changes that period's invoice, and
     a period that starts on or after a cancellation, with no plan change dated on or
     after it, has no lines.
2. Adjustment properties, on generated inputs to the pure `owed/adjustment`: the
   amount due is never negative; the credit applied never exceeds the balance or the
   charge; subtotal + tax = total.
3. Ledger properties, on the generated stories: straight after any issue, everything
   issued for that period sums to the period's invoice as then known (subtotal, tax
   and total each); the credit balance is never negative on any recorded date.
4. A failing property names an input that reproduces it: a shrunk input for the pure
   properties, the seed for the stories.
5. Each property is shown able to fail: a deliberately broken rule is caught.
6. If a property fails on today's code, work stops and the finding is reported
   before any fix; whether the code or the property is wrong is the author's call.

## Not in this issue

- Rewriting the story generator on test.check, or shrinking a story. The stories keep
  their seeds; shrinking applies to the pure functions, where inputs are small maps.
- Export and re-import (dropped on 2026-12-05).
- Scenarios S4, S8; the README and demo.

## Means

Tests only; nothing under `src/` changes and there is no schema change, so the
structure is reported with the result instead of reviewed first.

- test.check as a test-only dependency (named in ARCHITECTURE.md as planned).
- `test/unit`: properties of `owed/invoice` and `owed/adjustment` on small generated
  maps, with shrinking.
- `test/integration`: properties over the seeded stories, replayed through the
  ledger; a failure names the seed.
