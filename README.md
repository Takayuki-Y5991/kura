# Kura

Kura (a working title) is a subscription billing ledger written in Clojure on Datomic.
Every fact and every rule is immutable and dated twice: when it took effect, and when it
was recorded. You can ask what a customer should have been charged for any period, as
the ledger knew it on any date, and get the reasons with the answer.

It is a library with tests and a demo, built to show what Clojure and Datomic do well.
It is not for real billing: there are no payments, and the pricing and tax rules are
worked examples, not tax compliance.

## Run it

Prerequisites: a JDK and the Clojure CLI. The project was run with OpenJDK 21.0.13.1 and
Clojure CLI 1.12.4.1602; `deps.edn` pins Clojure 1.12.8 and Datomic Local 1.0.301. The
first run downloads dependencies from Maven Central, and the test runner from GitHub.
Datomic runs in-process.

```sh
clojure -M:test    # all tests, about 10 seconds
clojure -M:demo    # one customer's story, about 75 lines
```

`clojure -M:test -d test/unit` runs only the tests that need no database.

The demo records one customer's story (June to October 2026) and prints, step by step,
what was recorded on which date and what the ledger then answers. An excerpt:

```
3. A backdated plan change
   2026-07-20  recorded: c1 moved to pro from 2026-07-11
   July, both columns asked after that recording:
               as known 2026-07-19     as known 2026-07-20
     basic     31 days     3,100       10 days     1,000
     pro                               21 days     4,200
     subtotal              3,100                   5,200
     tax                     310                     520
     total                 3,410                   5,720
   2026-07-21  adjustment issued: 5,720 - 3,410 already issued:
     2,310 yen charged. The 3,410 issued first is not rewritten.
```

Every printed figure is read from the ledger at run time; `kura.demo-test` checks them
against hand-computed values.

## The central idea

Facts (what customers did) and rules (prices, tax rates, rounding, policies) live in the
same database. Datomic keeps every past value of a database, so one database value taken
as of a date holds everything known then. An old invoice is reproduced by running
the same pure function on the old value. No query that reads facts or rules
has a time condition: recorded time is only read, to report when each fact was recorded.

```mermaid
flowchart LR
  W["record! and issue!<br/>(each transaction stamped<br/>with its recorded date)"] --> D[("Datomic: facts and rules,<br/>each with an effective date")]
  D -->|"as-known: the database value<br/>as of date Y"| R["kura.ledger readers<br/>(plain maps)"]
  R --> O["kura.owed<br/>invoice, adjustment<br/>(pure functions)"]
  O --> A["the invoice as known on Y,<br/>each line with :because"]
```

## Design decisions

**Two time axes, effective time modelled by hand.** Recorded time is Datomic's
transaction time; effective time is an ordinary attribute (`.../effective-from`) on every
fact and rule. Datomic suits this because `as-of` returns a whole past database as a
value, so "as known on date Y" needs no code. The cost: Datomic tracks only one axis, so
choosing the rule in force on a date is our code; recorded dates must increase and never
be in the future; an as-of later than the last transaction is refused, which
`ledger/as-known` works around. Dates are UTC midnight; time zones are not handled. Look
at `as-known` in `src/kura/ledger.clj` and `one-customer-story` in
`test/integration/kura/slice_test.clj`.

**A pure core and one storage namespace.** `kura.owed` turns plain maps into an invoice
or an adjustment, with no database and no clock. `kura.ledger` is the only namespace in
`src` that touches Datomic; its readers return plain maps. In Clojure the boundary is
just data, so the core is tested without a database. The cost: writes have no such
boundary yet (see Limits). Look at `src/kura/owed.clj` and `credit-is-applied-after-tax-up-to-the-charge` in
`test/unit/kura/owed_test.clj`.

**Rules as data, but strategies in code, chosen by data.** Prices, the tax rate, each
plan's overpayment policy, the rounding mode (one of four), the tax rounding level (per line or per invoice) and each price's tax treatment (exclusive
or inclusive) are data with effective dates: a change needs no code change, and a past
period keeps the rule of its time. The stronger hypothesis, that rule *logic* could
become data too, did not hold. The formulas stayed code, and a fifth way to round or a
different tax formula still needs a code change. A keyword selects one of a few named
strategies (the `modes` map in `owed.clj`), which reads as plainly as a price; no rule
language was built. Choices are not validated on write: an unknown rounding mode or tax
level fails only in a calculation that reaches it; an unknown tax treatment reads as
exclusive. Look at `the-rounding-rule-is-data` and
`the-tax-treatment-is-data` in `test/integration/kura/rounding_test.clj`.

**What was issued is the record.** An issued amount is stored and never recomputed; an
adjustment is today's invoice minus everything already issued for the period. `issue!`
stores the invoice's lines as values, and references to the plan changes, prices, tax
rate, rounding rule, policy and cancellation behind them. `ledger/issued` reads those
back from the database as of the issuing transaction, so facts and rules are not copied and the
explanation survives later corrections: a reference plus `as-of` is the whole
mechanism. The costs: each issued fact read runs several whole-table readers; the
explanation is assembled by today's reader code; line order is restored by sorting, not
stored; the default rounding has no entity, so its mode and tax level are copied; and a
change in calculation logic shows up as adjustments on past periods unless it is given
an effective date. Look at `issue!` and `issued` in `ledger.clj`, and
`an-issued-amount-reads-back-as-issued` in `test/integration/kura/issued_test.clj`.

**Credit is read off issued facts; no balance is stored.** An issued fact says how it was
settled (`:charge`, `:refund` or `:carry-credit`) and how much credit it used.
`ledger/credits` lists the entries; `owed/adjustment` sums them and applies credit after
tax, up to the charge. The balance is a sum over one database value, so it reproduces as
known on any date with nothing to keep in step. The costs: an adjustment needs credit
entries from every period; two open periods asked on one date each see the whole
balance, since only issuing records a use; there is no manual grant, expiry or refund of
credit; and nothing checks the credit applied given to `issue!`, so a wrong figure can
drive the balance below zero. Look at `credits` in `ledger.clj` and
`a-carried-credit-reduces-later-charges` in `test/integration/kura/credit_test.clj`.

**Absence is never given a business meaning.** A new choice is written explicitly on
every new fact. A fact without it predates the attribute and has one fixed reading: a
price without a tax treatment is exclusive; an issued fact without a settlement made and
used no credit, and one without lines has amounts only. Datomic adds an attribute
without migrating old entities, which makes this workable; the cost is that readers
carry the old shapes for good. Look at the schema comments in `ledger.clj` and
`an-issued-fact-from-before-still-reads-back` in `issued_test.clj`.

**Testing in three layers.** Hand-written reference tests, with the arithmetic in their
`testing` strings. Seeded stories: `test/unit/kura/stories.clj` generates 250 stories
as plain data, each with an answer key from an independent day-by-day walk that calls
neither `kura.owed` nor `kura.ledger`; `code-matches-the-answer-key` loads each story
into a ledger and compares. Properties with test.check: invariants of the pure functions
on generated maps (such as `total-is-subtotal-plus-tax`), and
`every-story-keeps-the-ledger-rules` over the stories. Stories and answers are plain
data, so a failing seed replays exactly. The cost: every new
rule needs answer-key logic too; the rarest story tag rests on three seeds; and the
adjustment properties assume credit used never exceeds credit made.

## Limits and what is not built

- Worked examples, not tax compliance. Money is whole yen; one tax rate applies to a
  whole period.
- Synthetic data only.
- In memory only; a persistent ledger (one Datomic Local directory) comes in stage 2.
- No HTTP API, tenants, authentication or payments.
- The write port is missing. Callers hand Datomic transaction data to `ledger/record!`,
  and `ledger/issue!` records whatever adjustment it is given, even one computed from a
  database that has since changed.
- Open scenarios: S4 (tax rate changes mid-period), S6 (usage reported late) and S8 (a
  trial or discount that expires).
- A cancellation recorded late, dated before a period already issued, empties that
  period and creates an overpayment; nothing forbids it. A plan change dated on or after
  a cancellation counts as a new sign-up.
- There is no billing cycle: the caller names the period.

## Where to read next

- `PRODUCT.md`: goals, hypotheses and verdicts, scenarios, decisions.
- `ARCHITECTURE.md`: structure, constraints and critical points.
- Then, in this order: `src/kura/owed.clj` (the pure core, about 100 lines),
  `src/kura/ledger.clj` (schema and readers), `test/integration/kura/slice_test.clj`
  (one story, as known on several dates), and `demo/kura/demo.clj`.
