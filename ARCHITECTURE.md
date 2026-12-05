# Kura (working title) architecture

Structure reviewed by the author on 2026-12-03. Covers stage 1 (core ledger) only.

## Purpose and users

See PRODUCT.md. One local user; readers of the repository are the second audience.

## Overall structure

```mermaid
flowchart LR
  C[caller or test] -->|record! facts and rules, with recorded-on date| L[kura.ledger]
  C -->|issue! a computed adjustment| L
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
  after a use) rests on three seeds, so check tag coverage after changing the generator.
- Schema validation at the boundaries: Malli. [hypothesis, not yet used]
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
- What was issued keeps its explanation (issue 8, agreed 2026-12-05). `ledger/issue!`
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
  future. Tests rely on this; every write goes through `ledger/record!`, which always
  sets the recorded time from its date argument, never from the clock.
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
- `issue!` records the adjustment it is given. One computed from a database that has
  since changed is recorded as is, and its credit applied can then exceed the
  balance. Computing and issuing in one step comes with the port, before stage 2.
- An issued explanation's values are those of the issuing moment, but it is assembled
  by today's reader code: changing the readers changes how old explanations look.
  Line order is restored by sorting on the plan change's start, not stored. Reading
  issued facts runs every rule reader once per fact; pull the references directly if
  reads get slow.
- Datomic Local fails a `:find` that names an entity both bare and inside a pull;
  readers take the id through the pull.
- A cancellation is meant to be recorded on the day it is made. One recorded late,
  dated before a period already issued, empties that period and creates an
  overpayment; so does amending a returning sign-up to before the cancellation. The
  ledger does not forbid either; the stories avoid them. Check at the write port.
- A plan change dated on or after a cancellation counts as a new sign-up even if
  recorded before it. Harmless while plan changes apply at once; if scheduled plan
  changes are added, sign-up must become its own fact.
- Choices are not validated when recorded. An unknown rounding mode fails only in a
  calculation that actually rounds a fraction; an unknown tax level always fails; an
  unknown tax treatment is silently read as exclusive. Validate at the write boundary
  when Malli is introduced.
