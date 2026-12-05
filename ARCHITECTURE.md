# Kura (working title) architecture

Structure reviewed by the author on 2026-12-03; ports and adapters built and agreed
on 2026-12-05. Covers stage 1 (core ledger) and the port in front of it.

## Purpose and users

See PRODUCT.md. One local user; readers of the repository are the second audience.

## Overall structure

```mermaid
flowchart LR
  C[tests, demo, later HTTP] -->|owed-as-known, record!, issue!| A[kura.core]
  A -->|plain maps| O[kura.core.owed]
  A -->|knowledge, record!, record-issued!, issued-periods| P{{kura.port}}
  P -.implemented by.-> L[kura.adapter.datomic]
  L -->|transact; one database value as of a date| D[(Datomic Local)]
  O -->|invoice and adjustment, with :because| A
```

The central idea: facts (what customers did) and rules (prices, tax rates) live in the
same database, so one database value taken as of a date holds everything that was
known then. An old invoice is reproduced by running the same pure function on the
old value. No query mentions recorded time.

## Purpose of each component

- `kura.core`: the use cases. Ask what is owed as known on a date, record facts,
  issue an adjustment. The only namespace callers use.
- `kura.core.owed`: turn facts and rules into an invoice and an adjustment. Pure; no
  database and no clock.
- `kura.port`: what the core needs from storage, in billing terms.
- `kura.adapter.datomic`: store facts and rules, and return them as they were known
  on a date. The only code that touches Datomic.

Explanations need no component of their own. The adapter returns each fact and rule
with the date it was last recorded, and `kura.core.owed` attaches the exact inputs it
used to each line and to the tax, under `:because`.

## Tools and frameworks (do not hand-build what these already do)

- Clojure 1.12 on the JVM, Clojure CLI with deps.edn.
- Datomic Local (`com.datomic/local` 1.0.301), in-process; in memory for tests.
- Tests: clojure.test through cognitect test-runner. `test/unit` needs no database;
  `test/integration` uses Datomic in memory. `clojure -M:test` runs both;
  `clojure -M:test -d test/unit` or `-d test/integration` runs one.
- Seeded story generator with an answer key (`kura.stories`, test/unit):
  `java.util.Random`, no new dependency.
  The answer key is a second implementation of the billing rules (a day-by-day
  walk), so it catches the two disagreeing, not both being wrong the same way; the
  hand-written tests stay as the fixed reference. Each new rule or fact adds its
  stories and its answer-key logic. 250 seeds; the rarest tag (credit left over
  after a use) rests on five seeds and on tuned event weights, so check tag coverage
  after changing the generator. To be replaced by a story built on purpose (issue 14).
- Malli 0.20.4 validates facts at the write boundary (`kura.core/record!`); the
  schemas are plain data in `kura.port`.
- Property-based tests: test.check 1.1.3, test-only (issue 10). Properties of
  `owed/invoice` and `owed/adjustment` run on small generated maps and shrink; ledger
  properties run over the seeded stories and name the seed. The adjustment properties
  assume credit used never exceeds credit made.

## Constraints and things we will not do

- Two time axes. Recorded time is Datomic's transaction time. Effective time is an
  ordinary attribute (`.../effective-from`) on every fact and rule, because Datomic
  tracks only one axis. Revisit by trying XTDB if effective-time handling spreads
  through the code.
- History is never destroyed. A correction is an ordinary update or a new fact;
  Datomic keeps what was there before. No excision.
- What was issued is the record. Issued amounts are stored as facts and never
  recomputed; if today's logic would give a different figure for an old invoice, the
  stored one stands, because it reflects the logic of its time. Decided by the author
  on 2026-12-03. Consequence to keep in mind: an adjustment compares today's
  calculation with stored amounts, so a change in calculation logic shows up as an
  adjustment on past periods unless it is given an effective date.
- Credit rides on issued facts (issue 7, agreed 2026-12-05). An issued fact says how
  it was settled and how much credit it used; the balance is credit made minus credit
  used, summed from one database value. No stored balance and no credit entity, so
  credit moves only when something is issued: no manual grant, no expiry, no later
  refund. Revisit by making credit its own entity if any of those is wanted. A
  promotion such as "next month free" is a discount before tax (scenario S8), not
  this credit.
- What was issued keeps its explanation (issue 8, agreed 2026-12-05). `core/issue!`
  is the only way to record an issued amount. Computed figures (amounts, lines) are
  stored as values; facts and rules behind them are stored as references and read
  back from the database value as of the issuing transaction, so nothing is copied
  and no query has a time condition. The one copy is the rounding used, because the
  default rounding has no entity. An issued fact from before issue 8 has amounts only.
- Cancellation keeps the paid period (issue 9, author's decisions of 2026-12-05). A
  cancellation is a fact with the day it was made and a reason (`:customer-request`
  or `:policy-violation`); both bill the same. For a period, the latest cancellation
  dated on or before its first day ends every earlier plan change; one dated inside
  the period is ignored. No refund or credit arises, there is no reversal, and the
  ledger has no notion of a billing cycle. The day service stops is not computed.
  A downgrade still prorates; only cancellation keeps the whole period.
- The rules in force on the first day of a period apply to the whole period: prices,
  the tax rate and rounding alike. A period is never split by a rule change; a tax
  rate effective mid-period applies from the next period (S4, decided by the author
  on 2026-12-05). This is what keeps an invoice a function of one date.
- Business logic is pure functions over data; storage stays in the adapter.
- Ports and adapters (decided 2026-12-03, built in issue 12, 2026-12-05).
  `kura.port` states what the core needs from storage in billing terms: a protocol of
  four operations and the shapes of the facts as closed maps. Callers use
  `kura.core` only. Only `kura.adapter.datomic` and its own test require Datomic;
  `kura.boundary-test` enforces it. What still crosses the port on purpose: opaque
  ids inside `:because` (how an issued amount points at its reasons; no caller
  supplies one) and the recorded date as an argument.
- A correction is said in the fact's own terms. A fact has a natural key (plan
  change and cancellation: customer and effective date; price and policy: plan and
  effective date; tax rate and rounding rule: effective date), and recording a fact
  whose key is on record corrects it. Moving a plan change to another day is its own
  fact. Accepted cost: a mistaken duplicate is taken as a correction.
- Wiring: Integrant, introduced when a second stateful component appears (the HTTP
  server in stage 2). Not before; one connection needs no wiring library.
- Strategies in code, chosen by data (settled by issue 6, 2026-12-05; verdict in
  PRODUCT.md). Rule parameters and the choice between named strategies (rounding
  mode, tax rounding level, tax treatment of a price) are data with effective dates.
  The formulas themselves stay code; no rule language is built.
- Absence is never given a business meaning. A new choice is written explicitly on
  every new fact; a fact without it predates the attribute and keeps one fixed
  reading (a price without a tax treatment is exclusive).
- No personal data or secrets in the repository; customers are synthetic.
- No web interface, no multiple tenants, no payment processing and no network
  service in stage 1.
- Not a tax-compliant billing system.

## Critical points

- The fact and rule schema in `kura.adapter.datomic`, and the fact shapes in
  `kura.port`. Everything depends on them; changing the schema later means migrating
  stored data, and changing a fact shape breaks every caller.
- Recorded time is an argument of every write, never the clock. It can only increase
  and never be in the future; the adapter refuses otherwise with a plain message. A
  real clock, and who may backdate, belong to stage 2.
- Every recording on a date is stamped with that date's midnight, and Datomic, asked
  as of an instant, keeps only the first transaction stamped with it. So `as-known`
  asks as of the day's last moment (found and fixed in issue 12; before that, a second
  recording on the same day was missing from that day's view). It returns the current
  value for a date after the last transaction, which Datomic Local would reject.
- Effective dates are calendar dates stored as UTC-midnight instants. A real rule
  for time zones is needed before stage 2.
- Money is whole yen. Amounts stay exact (ratios) until one rounding step, set by
  the rounding rule in force on the first day of the period; with none recorded the
  default is half up, per line. A line's amount is what the price charges, so with a
  tax-inclusive price the subtotal is not the sum of the lines; `total = subtotal +
  tax` always holds.
- An adjustment needs the customer's credit entries from every period, not the period
  alone. The amount due is a record only once issued: two open periods asked on the
  same date each see the whole balance.
- `core/issue!` asks, computes and stores in one step, so a stale adjustment cannot
  be issued (issue 12). The adapter's `record-issued!` still stores what it is given;
  only `kura.core` calls it.
- An issued explanation's values are those of the issuing moment, but it is assembled
  by today's reader code: changing the readers changes how old explanations look.
  Line order is restored by sorting on the plan change's start, not stored. Reading
  issued facts runs every rule reader once per fact; pull the references directly if
  reads get slow.
- Datomic Local fails a `:find` that names an entity both bare and inside a pull;
  readers take the id through the pull.
- A cancellation dated on or before the first day of a period already issued is
  refused, because it would empty that period and create an overpayment. The check
  also refuses when a later sign-up would have kept the period whole.
- A plan change dated on or after a cancellation counts as a new sign-up even if
  recorded before it. Harmless while plan changes apply at once. `:sign-up` is its
  own fact at the port but is stored as a plan change; if scheduled plan changes are
  added, it must become its own stored fact.
- Validation happens in `kura.core/record!` and `issue!`, before the transaction. A
  second writer could slip in between the check and the write; move the checks into
  the transaction when stage 2 has more than one writer. Within one list of facts,
  each fact is checked against what was recorded before the list, not against the
  facts ahead of it. Not checked at all: that a plan has a price; that a moved plan
  change stays on its side of a cancellation; the same key twice in one list with
  different values (Datomic's own conflict error comes through).
