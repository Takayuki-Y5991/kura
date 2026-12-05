# Issue 12: the ledger port

Status: done. Verdict and structure agreed by the author on 2026-12-05 and recorded
in PRODUCT.md and ARCHITECTURE.md.

- "A protocol with three operations": it has four. Refusing a cancellation that would
  empty an issued period needs every period issued to the customer, and `knowledge`
  names one period, so a fourth read, `issued-periods`, was added.

## Purpose

Code that uses the ledger, today the tests and the demo and from stage 2 the HTTP
API, asks its question with one call and records facts in billing terms, and a wrong
or stale write is refused at the door. The ports-and-adapters structure the author
decided on 2026-12-03 becomes real, and the write-side critical points listed in
ARCHITECTURE.md are closed. This checks the sixth riskiest hypothesis in PRODUCT.md.

## Goals (each checked by `clojure -M:test` in `kura/`)

1. One call answers "what is owed by this customer for this period, as known on this
   date", with its reasons. The demo and the tests use it; no caller composes
   readers.
2. Facts and rules are recorded as plain data in billing terms. No caller outside
   the Datomic adapter writes transaction data or names an entity id.
3. A correction is recorded in the same terms as the fact it corrects, identified by
   what the business would say (this customer's plan change effective that day; the
   Pro price effective that day), not by an id.
4. Issuing is one call that computes and records in the same step, so a stale
   adjustment cannot be issued.
5. The port refuses, with a message a person can act on: an unknown rounding mode,
   tax level, tax treatment, cancellation reason or overpayment policy; a correction
   of a fact that does not exist; a cancellation dated before a period already
   issued; a recorded date earlier than the last one or in the future.
6. Only the adapter namespace requires Datomic. A test enforces it.
7. Every existing figure stays: hand-written tests, the 250 stories and the
   properties pass with unchanged expectations.
8. The verdict on the sixth hypothesis is written in PRODUCT.md and read by the
   author.

## Not in this issue

- HTTP, tenants, authentication, Integrant, Datomic Pro in Docker (stage 2 proper).
- A second storage adapter. The port is judged by what crosses it, not by swapping
  storage.
- Scenarios S4, S6, S8. New billing behaviour of any kind.

## Means

```mermaid
flowchart LR
  C[tests, demo, later HTTP] -->|owed-as-known, record!, issue!| A[kura.core: use cases]
  A -->|plain maps| O[kura.core.owed: pure arithmetic, unchanged]
  A -->|the four operations below| P{{kura.port: Ledger protocol and fact shapes}}
  P -.implemented by.-> D[kura.adapter.datomic: today's kura.ledger]
  D --> DB[(Datomic Local)]
```

Each part, one purpose:

- `kura.core.owed` (today `kura.owed`): the arithmetic. Not changed, only renamed.
- `kura.port`: what the core needs from storage, in billing terms. A protocol with
  four operations, and the shapes of the facts as data (validated with Malli, the
  dependency ARCHITECTURE.md already names for this):
  - `knowledge`: everything known on a date that bears on one customer and period,
    as one plain map (plan changes, prices, tax rates, rounding rules,
    cancellations, policies, issued amounts, credit entries).
  - `record!`: a recorded date and a list of facts as maps, for example
    `{:fact :plan-change :customer "c1" :plan :pro :from date}`.
  - `record-issued!`: store an adjustment as issued.
  - `issued-periods`: the first day of every period issued to a customer, as known on a
    date.
- `kura.core` (new): the use cases. `owed-as-known` (goal 1), `record!` (validate,
  then store), `issue!` (ask, compute, store in one step; goal 4).
- `kura.adapter.datomic` (today `kura.ledger`): the only code that knows Datomic.
  It gains the translation from fact maps to transaction data, which today sits in
  the answer-key test as the port's first sketch.

How a correction is said (goal 3): a fact has a natural key, and recording a fact
whose key already exists corrects it. Keys: a plan change is (customer, effective
date); a price is (plan, effective date); a policy is (plan, effective date); a tax
rate and a rounding rule are (effective date); a cancellation is (customer,
effective date). Moving a plan change to another day, which changes the key itself,
is its own fact: `{:fact :plan-change-moved :customer "c1" :from old :to new}`.

Decisions from the review (2026-12-05):

1. Facts become maps, not the positional vectors the stories use today. Maps name
   their fields, validate cleanly and extend without breaking; the stories and their
   answer key are converted.
2. "Record the same key again to correct" means a mistaken duplicate silently
   becomes a correction. It is how Datomic's own identity works and how the tests
   already correct prices; the alternative is a separate correction fact per kind,
   which doubles the vocabulary.
3. The ids in `:because` stay (they are how an issued amount points at its reasons),
   but as opaque values the caller never has to supply.
4. The recorded date stays an argument of every write, as today. A real clock, and
   who may backdate, belong to stage 2.
5. This is a refactoring across every test file. Figures must not move (goal 7); the
   old tests' expectations are the safety net, so they are converted, not rewritten.
6. One new dependency: Malli.
