# A cancellation is final for its customer id

Status: built on 2026-12-13, for the author's review. Not committed.

## Purpose

An operator's date correction never changes whether a customer is under contract.
Billing starts only when someone explicitly signs a customer up.

## Goals

1. A plan change dated on or after a cancellation of that customer is refused, 409, with
   a message that says the customer is cancelled from that day and to sign up again as a
   new customer.
2. A move of a plan change whose `:to`, or whose `:from` (records stored before this
   rule), is on or after a cancellation is refused, 409: either direction across the
   cancellation's day.
3. A cancellation dated on or before any plan change of the customer, the sign-up
   included, is refused, 409. Same day counts: a plan change on the cancellation's day
   would stay in force.
4. A `:sign-up` for a customer id already on record is refused, 409, at the core. Over
   HTTP every sign-up gets a new id; the replay under an `Idempotency-Key` is unchanged.
5. After a cancellation, `POST /customers` signs the person up again under a new id,
   billed normally, while the old id owes nothing for later periods.
6. Records already stored with a plan change after a cancellation still read as a
   return: `kura.core.owed` is unchanged.
- A backdated plan change dated before a cancellation stays allowed.

## Not doing

A return under the same id, un-cancelling, a stored sign-up fact, a schema or data
migration, changes to `kura.core.owed`, new dependencies.

## Means

Four more refusals in the existing write check, `check-against-record`, under the same
lock and in the same style; no new component, no change to the port.

```mermaid
flowchart TD
  A["record!: check each fact's shape"] --> B["alone: no other writer of the ledger"]
  B --> C["check-against-record: what is on record for the customer"]
  C --> D["sign-up: a day taken; NEW: a customer already on record"]
  C --> E["later fact: customer not on record"]
  E --> F["move: plan change not on record, or day taken"]
  F --> G["NEW: plan change or a move's day on or after a cancellation"]
  G --> H["cancellation: an issued period it would empty"]
  H --> I["NEW: cancellation on or before a plan change"]
  I --> J["discount; prices in force"]
  D --> J
  J --> K["port/record!: write the list"]
```

## Status

- Built: `src/kura/core.clj`, `check-against-record` only (its docstring and about 25
  lines). Tests: `kura.core-test` (`a-plan-change-on-or-after-a-cancellation-is-refused`,
  `a-plan-change-moved-across-a-cancellation-is-refused`, which replaces the pinned known
  limit with the same scenario and dates, `a-cancellation-on-or-before-a-plan-change-is-refused`,
  `a-sign-up-for-a-customer-on-record-is-refused`), `kura.adapter.http-test`
  (`a-cancelled-customer-returns-by-a-new-sign-up-under-a-new-id`).
- Adapted: `kura.cancellation-test`, whose same-id return is now written past the core,
  as a record stored before the rule, and still reads as a return; `kura.stories`, whose
  generator no longer makes a plan change on or after a cancellation, or a cancellation
  on a plan change's day, and no longer has the `:returned` tag.
- Kept: `kura.owed-test/a-sign-up-after-a-cancellation`, the invoice's reading of a return.
- Each new check was removed or weakened in turn and its test went red; restored.
- `clojure -M:test`: 173 tests, 0 failures. `clojure -M:demo`: output unchanged.
  `clojure -M:test:pro` not run (its containers were stopped).
