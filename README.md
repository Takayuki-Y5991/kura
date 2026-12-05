# Kura

Kura is a subscription billing ledger written in Clojure on Datomic. Every fact and
every rule is immutable and dated twice: when it took effect, and when it was recorded.
Nothing is deleted: a correction adds a new value, and the old one stays readable. You
can ask what a customer should have been charged for any period, as the ledger knew it
on any date, and get the reasons with the answer.

It is two namespaces (`kura.owed` and `kura.ledger`), their tests and a demo, built to
show what Clojure and Datomic do well. It is not for real billing.

## Run it

Requires a JDK and the Clojure CLI; developed with JDK 21 and CLI 1.12. Datomic Local
runs in-process, in memory.

```sh
clojure -M:test    # all tests, about 10 seconds; it ends with:
                   # Ran 44 tests containing 1510 assertions.
                   # 0 failures, 0 errors.
clojure -M:demo    # one customer's story, about 80 lines
```

The demo records one customer's *story* (a list of dated recordings, June to October
2026) and prints what was recorded on which date and what the ledger then answers. To
*issue* is to record an amount as charged or credited. An *adjustment* is the invoice
as known now, minus all already issued for the period. *Credit* is an overpayment kept
for later invoices. An excerpt:

```
3. A backdated plan change
   2026-07-20  recorded: c1 moved to pro from 2026-07-11
   The same question about July, asked after that recording, of the ledger
   as it was on two dates:
               as known 2026-07-19     as known 2026-07-20
     basic     31 days     3,100       10 days     1,000
     pro                               21 days     4,200
     subtotal              3,100                   5,200
     tax                     310                     520
     total                 3,410                   5,720
   2026-07-21  adjustment issued: 5,720 - 3,410 already issued:
     2,310 yen charged. The 3,410 issued first is not rewritten.
```

Every printed figure is read from the ledger at run time;
`the-demo-story-keeps-its-figures` checks the figures `story` returns against
hand-computed ones.

## The central idea

If you do not know Datomic: its database is an accumulating set of facts, each
setting one attribute of one entity (a column of a row) and stamped with the
transaction that added it. `as-of` returns a snapshot: the whole database as it was at
a past moment, as an ordinary value.

Kura keeps facts (what customers did) and rules (prices, tax rates, rounding, policies)
in the same database. So one database value, taken as of a date, holds everything known
on that date, and an old invoice is reproduced by running the same pure function on it.

No Datalog query filters facts or rules by recorded time. The past is reached only by
taking a database value as of a date or a transaction.

Each invoice line, and the invoice, carries under `:because` the facts and rules that
produced it.

```mermaid
flowchart LR
  W["record! and issue!<br/>(each transaction stamped<br/>with its recorded date)"] --> D[("Datomic: facts and rules,<br/>each with an effective date")]
  D -->|"as-known: the database value<br/>as of date Y"| R["kura.ledger readers<br/>(plain maps)"]
  R --> O["kura.owed<br/>invoice, adjustment<br/>(pure functions)"]
  O --> A["the invoice as known on Y,<br/>each line with :because"]
```

## How you ask

No single function answers "what is left to settle for this month, as known on this
date"; the caller composes it. For customer `"c1"`, `inv` is the invoice as known then;
the result is what remains to settle against what was already issued. `start` and
`known-on` are `java.time.LocalDate`; `ledger` and `owed` are the two namespaces.

```clojure
(let [db (ledger/as-known conn known-on)        ; the ledger as known on that date
      inv (owed/invoice {:start start :end (.plusMonths start 1)
                         :changes (ledger/plan-changes db "c1") :prices (ledger/prices db)
                         :tax-rates (ledger/tax-rates db) :roundings (ledger/roundings db)
                         :cancellations (ledger/cancellations db "c1")})]
  (owed/adjustment {:start start :invoice inv :issued (ledger/issued db "c1" start)
                    :policies (ledger/policies db) :credits (ledger/credits db "c1")}))
```

No shared function does this yet, nor sets up a connection or installs the schema: the
demo and the integration tests do all three themselves.

An explanation, read back from an issued credit (demo step 7, lines elided):

```
   Issued 2026-09-13, settled as carry-credit:
     the invoice as known then 4,535 - 7,161 already issued = -2,626 yen
     ...
     pro     9 days   1,953
       plan change: pro from 2026-07-11, recorded 2026-07-20
       price: 6,510 a month (exclusive) from 2026-09-01, recorded 2026-08-20
     ...
     for the whole invoice:
       tax rate: 10% from 2026-01-01, recorded 2026-06-15
       rounding: half-up, per-line (the default: no rounding rule recorded)
       on overpayment (pro): carry-credit from 2026-01-01, recorded 2026-06-15
```

## The billing model

- Plans are paid in advance. A period is issued at its start.
- A mid-period plan change is prorated by day: monthly price × days ÷ days in the
  period.
- Prices, the tax rate and the rounding rule are those in force on the period's first
  day, so a price change applies from the next period.
- An upgrade yields the difference as a positive adjustment; issuing it charges it.
- Each plan has an overpayment policy: refund, or carry as credit to later invoices. An
  overpayment, as after a downgrade, follows the policy of the plan the period was
  paid under: the plan in force on its first day.
- A cancellation, for a customer request or a policy violation (both bill the same),
  keeps the paid period whole: no refund, no credit. Periods that start on or after it
  are not charged.

## Two kinds of change

- A **correction** gives an attribute of the same entity a new value. Datomic keeps the
  old one, so the ledger as known earlier still answers with it. In `one-customer-story`
  (`test/integration/kura/slice_test.clj`) the Pro price is corrected from 6,200 to
  5,890. Demo step 4 corrects a mis-entered price.
- A **new rule** is a new entity with a later effective date. In `one-customer-story`,
  a Pro price of 6,510 from 1 December leaves November alone.

## Design decisions

**1. Two time axes, effective time modelled by hand.** Recorded time is Datomic's
transaction time. Effective time is an ordinary attribute (`.../effective-from`). Datomic
suits this because "as known on date Y" is one `as-of` call. The costs:

- Choosing the rule in force on a date is our code, run over every row of a kind.
- The caller sets recorded time through `ledger/record!`. Datomic refuses a
  transaction time later than the machine's clock, or earlier than the previous
  transaction. Two recordings on the same date are accepted. So stories must be dated
  in the past, in increasing order. The demo and tests carry fixed 2026 dates, so they
  need a machine clock later than those.
- The schema must be installed through `record!` with an early date. A plain
  transaction stamps it with today, and every earlier recording is refused.
- Dates are UTC midnight. Time zones are not handled.

**2. A pure core and one storage namespace.** `kura.owed` turns plain maps into an
invoice or an adjustment, with no database and no clock. `kura.ledger` is the only
namespace that touches Datomic, and its readers return plain maps. So the core is
tested without a database, as in `credit-is-applied-after-tax-up-to-the-charge` in
`test/unit/kura/owed_test.clj`. The cost: there is no write API in domain terms yet.

**3. Rules as data, formulas as code chosen by data.** Prices, the tax rate and each
plan's overpayment policy are data with effective dates. So are three choices: the
rounding mode (one of four), the tax level (tax rounded per line or per invoice), and
each price's tax treatment (added on top, or included). A change needs no code change,
and a past period keeps the rule of its time. The formulas stayed code, selected by
data (the `modes` map and a `case` in `owed.clj`). The cost: a new formula needs a code
change, and choices are not validated on write. Look at
`test/integration/kura/rounding_test.clj`.

**4. What was issued is the record.** Recomputing reproduces an old invoice only while
the code is unchanged, so what was actually charged is stored. `issue!` stores the
amounts, the lines and the rounding mode and tax level used, as values. It stores
references to the facts and rules behind them (the policy, cancellation and rounding
rule only when one applied). `ledger/issued` reads the referenced facts back as of the
issuing transaction, so nothing is copied and the explanation survives later
corrections. The costs:

- A change in calculation logic shows up as adjustments on past periods, unless it is
  given an effective date.
- The explanation's facts are as issued, but shaped by today's reader code.

ARCHITECTURE.md, "Critical points", lists the rest. Look at
`an-issued-amount-reads-back-as-issued` in `test/integration/kura/issued_test.clj`.

**5. Credit is read off issued facts; no balance is stored.** An issued fact says how it
was settled (`:charge`, `:refund` or `:carry-credit`) and how much credit it used.
`ledger/credits` lists the entries and `owed/adjustment` sums them, so the balance
reproduces as known on any date. The costs:

- An adjustment needs the customer's credit entries from every period.
- Credit is used up only when an adjustment is issued; until then, two periods asked
  about on the same date are each offered the whole balance.
- `issue!` records what it is given unchecked, even an adjustment computed before a
  later recording. A wrong credit-applied figure can drive the balance below zero.

Look at `a-carried-credit-reduces-later-charges` in
`test/integration/kura/credit_test.clj`.

**6. A missing attribute only means "recorded before it existed".** New facts write
every attribute that applies. An old fact without one has a fixed reading: a price
without a tax treatment is exclusive; an issued fact without a settlement neither made
nor used credit. The deliberate exception: with no rounding rule recorded, a default in
code applies (half up, per line), and the invoice's `:because` says so. The cost:
readers carry the old shapes for good. Look at
`an-issued-fact-from-before-still-reads-back` in `issued_test.clj`.

**7. Testing in three layers.** Hand-written reference tests; seeded stories checked
against an answer key computed without `kura.owed` or `kura.ledger`
(`code-matches-the-answer-key` in `test/integration/kura/answer_key_test.clj`); and
test.check properties. The cost: every new rule needs answer-key logic too.

## Limits and what is not built

- Worked examples, not tax compliance. Money is whole yen. One tax rate per period.
- Synthetic data, in memory only. No HTTP API, tenants, authentication or payments.
- Not built yet: a mid-period tax change, usage reported late, expiring trials or
  discounts.
- A cancellation recorded late, dated before a period already issued, empties that
  period. Nothing forbids it.

## Where to read next

`PRODUCT.md`, `ARCHITECTURE.md`, then `src/kura/owed.clj`,
`src/kura/ledger.clj`, `test/integration/kura/slice_test.clj` and `demo/kura/demo.clj`.

"Kura" is a working title.
