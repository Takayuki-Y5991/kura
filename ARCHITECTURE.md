# Kura (working title) architecture

Structure reviewed by the author on 2026-12-03. Covers stage 1 (core ledger) only.

## Purpose and users

See PRODUCT.md. One local user; readers of the repository are the second audience.

## Overall structure

```mermaid
flowchart LR
  C[caller or test] -->|record! facts and rules, with recorded-on date| L[kura.ledger]
  L -->|transact| D[(Datomic Local)]
  C -->|as-known date| L
  D -->|one database value as of that date| L
  L -->|plan changes, prices, tax rates, rounding rules as plain maps| O[kura.owed]
  L -->|issued amounts for the period; credit entries from every period| O
  O -->|invoice: lines, subtotal, tax, total; adjustment: difference, credit applied, amount due| C
```

The central idea: facts (what customers did) and rules (prices, tax rates) live in the
same database, so one database value taken as of a date holds everything that was
known then. An old invoice is reproduced by running the same pure function on the
old value. No query mentions recorded time.

## Purpose of each component

- `kura.ledger`: store facts and rules, and return them as they were known on a date.
  The only code that touches Datomic.
- `kura.owed`: turn facts and rules into an invoice. Pure; no database and no clock.

Explanations need no component of their own. `kura.ledger` returns each fact and rule
with the date it was last recorded, and `kura.owed` attaches the exact inputs it used
to each line and to the tax, under `:because`.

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
  after a use) rests on one seed, so check tag coverage after changing the generator.
- Schema validation at the boundaries: Malli. [hypothesis, not yet used]
- Property-based tests: test.check. [hypothesis, not yet used]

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
- Business logic is pure functions over data; storage stays in `kura.ledger`.
- Ports and adapters, decided by the author on 2026-12-03. Three layers: core (pure
  domain logic), ports (what the core needs from outside, stated in domain terms),
  adapters (Datomic, and HTTP from stage 2). Today `kura.owed` is core and
  `kura.ledger` is the Datomic adapter. The port is missing: reads already return
  plain maps, but writes still take Datomic transaction data. Defining the port and
  renaming the namespaces to match is done before stage 2 starts. The story fact
  vocabulary in the answer-key test is the first sketch of the write port and moves
  into the port when it is defined.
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

- The fact and rule schema in `kura.ledger`. Everything depends on it, and changing
  it later means migrating stored data.
- Recorded time can be set explicitly only in increasing order and never in the
  future. Tests and imports rely on this; live writes use the clock.
- Datomic Local rejects an as-of time later than the last transaction;
  `ledger/as-known` handles it by returning the current value.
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
- `:issued/credit-applied` is not checked when recorded; a wrong figure can drive the
  balance below zero. Validate at the write boundary with the port.
- Datomic Local fails a `:find` that names an entity both bare and inside a pull;
  readers take the id through the pull.
- An unknown rounding mode, tax level or tax treatment is not rejected when recorded
  and fails at calculation. Validate at the write boundary when Malli is introduced.
