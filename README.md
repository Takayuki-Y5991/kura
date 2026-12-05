# Kura

Kura is a subscription billing ledger written in Clojure on Datomic. Every fact and
every rule is immutable and dated twice: when it took effect, and when it was recorded.
You can ask what a customer should have been charged for any period, as the ledger knew
it on any date, and get the reasons with the answer.

It is two namespaces (`kura.owed` and `kura.ledger`), their tests and a demo, built to
show what Clojure and Datomic do well. It is not for real billing: there are no
payments, and the pricing and tax rules are worked examples.

## Run it

Prerequisites: a JDK (run with 21) and the Clojure CLI (run with 1.12). Datomic Local
runs in-process, in memory.

```sh
clojure -M:test    # all tests, about 10 seconds
clojure -M:demo    # one customer's story, about 80 lines
```

The demo records one customer's story (June to October 2026) and prints what was
recorded on which date and what the ledger then answers. An excerpt:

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

Every printed figure is read from the ledger at run time, and
`the-demo-story-keeps-its-figures` checks them against hand-computed values.

## The central idea

If you do not know Datomic: a Datomic database is an accumulating set of facts, each
stamped with the transaction that added it. `as-of` returns the whole database as it
was at a past moment, as an ordinary value.

Kura keeps facts (what customers did) and rules (prices, tax rates, rounding, policies)
in the same database. So one database value, taken as of a date, holds everything known
on that date, and an old invoice is reproduced by running the same pure function on it.

No Datalog query filters on recorded time. The past is reached only by taking a
database value as of a date or a transaction. Transaction times are read only to report
when each fact was recorded.

Each invoice line, and the invoice itself, carries the facts and rules that produced it
under the key `:because`.

```mermaid
flowchart LR
  W["record! and issue!<br/>(each transaction stamped<br/>with its recorded date)"] --> D[("Datomic: facts and rules,<br/>each with an effective date")]
  D -->|"as-known: the database value<br/>as of date Y"| R["kura.ledger readers<br/>(plain maps)"]
  R --> O["kura.owed<br/>invoice, adjustment<br/>(pure functions)"]
  O --> A["the invoice as known on Y,<br/>each line with :because"]
```

## How you ask

No single function answers "what should this customer have been charged for this
month, as known on this date". The caller composes it. For customer `"c1"`:

```clojure
(let [db (ledger/as-known conn known-on)        ; the ledger as known on that date
      inv (owed/invoice {:start start :end (.plusMonths start 1)
                         :changes (ledger/plan-changes db "c1") :prices (ledger/prices db)
                         :tax-rates (ledger/tax-rates db) :roundings (ledger/roundings db)
                         :cancellations (ledger/cancellations db "c1")})]
  (owed/adjustment {:start start :invoice inv :issued (ledger/issued db "c1" start)
                    :policies (ledger/policies db) :credits (ledger/credits db "c1")}))
```

This composing function, the connection setup and the schema install live in
the tests and the demo today (`adjustment` and `fresh-conn` in `demo/kura/demo.clj`).

An explanation, read back from an issued credit (demo step 7, lines elided):

```
     pro     9 days   1,953
       plan change: pro from 2026-07-11, recorded 2026-07-20
       price: 6,510 a month (exclusive) from 2026-09-01, recorded 2026-08-20
     ...
   tax rate: 10% from 2026-01-01, recorded 2026-06-15
   overpayment policy (pro): carry-credit from 2026-01-01, recorded 2026-06-15
```

## The billing model

To *issue* an amount is to record it as charged or credited to the customer. An
*adjustment* is the invoice as known now, minus everything already issued for the
period.

- Plans are paid in advance. A period is issued at its start.
- A mid-period plan change is prorated by day: monthly price × days ÷ days in the
  period.
- Prices, the tax rate and the rounding rule are those in force on the period's first
  day, so a price change applies from the next period.
- An upgrade is charged the difference at once.
- Each plan has an overpayment policy: refund, or carry as credit to later invoices. An
  overpayment follows the policy of the plan the period was paid under: the plan in
  force on its first day.
- A cancellation keeps the paid period whole: no refund, no credit. Periods that start
  on or after it are not charged.
- A cancellation is for a customer request or a policy violation. Both bill the same.

## Two kinds of change

- A **correction** overwrites an attribute on the same entity. Datomic keeps what was
  there before, so the ledger as known on earlier dates still answers with it. In
  `one-customer-story` (`test/integration/kura/slice_test.clj`) the Pro price is
  corrected from 6,200 to 5,890. Demo step 4 corrects a mis-entered price.
- A **new rule** is a new entity with a later effective date. In `one-customer-story`,
  a Pro price of 6,510 from 1 December leaves November alone.

## Design decisions

**1. Two time axes, effective time modelled by hand.** Recorded time is Datomic's
transaction time. Effective time is an ordinary attribute (`.../effective-from`). Datomic
suits this because "as known on date Y" is one `as-of` call. Datomic was the author's
preference. XTDB has both axes built in, and is the thing to try if effective-time
handling spreads through the code. The costs:

- Choosing the rule in force on a date is our code.
- The caller sets recorded time explicitly through `ledger/record!`. Datomic refuses a
  transaction time later than the machine's clock, or earlier than the previous
  transaction. Two recordings on the same date are accepted. So stories must be dated
  in the past, in increasing order.
- The schema itself must be installed through `record!` with an early date. Installed
  by a plain transaction, it is stamped with today, and every earlier recording is
  refused.
- Dates are UTC midnight. Time zones are not handled.

**2. A pure core and one storage namespace.** `kura.owed` turns plain maps into an
invoice or an adjustment, with no database and no clock. `kura.ledger` is the only
namespace that touches Datomic, and its readers return plain maps. So the core is
tested without a database. The cost: there is no write API in domain terms yet. Look at
`credit-is-applied-after-tax-up-to-the-charge` in `test/unit/kura/owed_test.clj`.

**3. Rules as data, formulas as code chosen by data.** Prices, the tax rate and each
plan's overpayment policy are data with effective dates. So are three choices: the
rounding mode (one of four), when tax is rounded (per line or per invoice), and each
price's tax treatment (added on top, or included). A change needs no code change, and a
past period keeps the rule of its time. An attempt to make the formulas themselves data
was dropped. They stayed code, selected by data: the rounding mode is a key into the
`modes` map in `owed.clj`, the tax level picks a branch of a `case`, and a price is
tax-inclusive only if its treatment is `:inclusive`. The cost: a new formula needs a
code change, and choices are not validated on write. Look at
`test/integration/kura/rounding_test.clj`.

**4. What was issued is the record.** Recomputing as known on a date reproduces an old
invoice only while the calculation code is unchanged. What was actually charged must
stand even if the code changes, so it is stored. `issue!` stores the amounts, the lines
and the rounding mode and tax level used, as values. It stores references to the plan
changes, prices and tax rate behind them, and to the policy, cancellation and rounding
rule only when one applied. `ledger/issued` reads the referenced facts back as of the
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
- Credit is used up only when an adjustment is issued. Until then, two periods asked
  about on the same date are each offered the whole balance.
- `issue!` does not check the credit-applied figure it is given. A wrong figure can
  drive the balance below zero.

Look at `a-carried-credit-reduces-later-charges` in
`test/integration/kura/credit_test.clj`.

**6. Absence is never given a business meaning.** Once an attribute exists, every new
fact writes it. A fact without it predates the attribute and has one fixed reading. A
price without a tax treatment adds tax on top. An issued fact without a settlement
neither made nor used credit. The cost: readers carry the old shapes for good. Look at
`an-issued-fact-from-before-still-reads-back` in `issued_test.clj`.

**7. Testing in three layers.** Hand-written reference tests. Seeded stories:
`test/unit/kura/stories.clj` generates a story from a seed, with an answer key from a
day-by-day walk that calls neither `kura.owed` nor `kura.ledger`. The 250 seeds are
set in `test/unit/kura/stories_test.clj`, and `code-matches-the-answer-key` loads each
story into a ledger and compares. Properties with test.check, such as
`total-is-subtotal-plus-tax`. The cost: every new rule needs answer-key logic too.

## Limits and what is not built

- Worked examples, not tax compliance. Money is whole yen. One tax rate per period.
- Synthetic data, in memory only. No HTTP API, tenants, authentication or payments.
- `issue!` records whatever adjustment it is given, even one computed before a later
  recording.
- Readers load every row of a kind (all prices, all of a customer's plan changes) for
  every question, and the rule in force is picked in Clojure.
- Not built yet: a mid-period tax change, usage reported late, expiring trials or
  discounts.
- A cancellation recorded late, dated before a period already issued, empties that
  period. Nothing forbids it.

## Where to read next

`PRODUCT.md`, `ARCHITECTURE.md`, then `src/kura/owed.clj`,
`src/kura/ledger.clj`, `test/integration/kura/slice_test.clj` and `demo/kura/demo.clj`.

"Kura" is a working title.
