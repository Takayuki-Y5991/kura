# Issue 21: issuing over HTTP

Status: purpose and goals agreed by the author on 2026-12-13, with the three proposals
under "Decided before the prototype" as proposed. Structure reviewed by the author on 2026-12-13 (the period rule changed, see Means). Built and checked on 2026-12-13 (see "Result"); done, the result and the thirteenth hypothesis's verdict accepted by the author the same day. Issues 1 to 20 are
done; their conclusions are in ARCHITECTURE.md and PRODUCT.md, and the plan of issue 20
with its diagram and evidence is in commit `848fd92`.

## Purpose

A tenant's backend runs a customer's whole billing cycle through HTTP alone: it signs
the customer up, asks what is owed for a period, issues it, and when a fact about that
period is corrected later, asks again and issues the adjustment. What was issued stays
as issued. Until now the last step exists only for code that holds the ledger.

Inferred from PRODUCT.md (stage 2, "Remaining: ... issuing over HTTP") and chosen by the
author on 2026-12-13 over tenant-wide rules.

## The hypothesis this issue checks (the thirteenth, proposed)

That a second kind of write costs only the edge: a route, a scope and a mapping of the
core's refusals to statuses. `core/issue!`, `kura.port` and the Datomic adapters do not
change. If issuing over HTTP needs a rule the core does not have (which periods may be
issued), that rule was missing from the core all along and is named as such, not counted
as a cost of HTTP.

## Goals (each checked by `clojure -M:test` in `kura/`, and by `-M:test:pro`)

1. One route issues a period for a customer: the body names the period, the answer is
   201 with what was issued (the adjustment, as `owed` shows it) and `recorded-on`,
   the server's UTC day.
2. After it, `owed` for that period as known today has nothing to settle and shows
   what was issued; asked as known on the day of issue at any later time, it gives the
   same invoice (S7 over HTTP).
3. The central story end to end over HTTP: sign up, issue a period, record a backdated
   plan change, `owed` shows an adjustment, issue again and the adjustment is on
   record. The README walks it.
4. Issuing needs the scope `ledger:issue` and no other; without it 403 before any
   storage call. `ledger:write` alone cannot issue, and `ledger:issue` alone cannot
   record a fact.
5. Refusals: a period with nothing to settle, which is also what a repeated request
   meets, 409, and nothing is recorded twice; an overpayment with no policy in force
   409; a customer not on record 404; a body that names no valid period 400.
6. Which periods may be issued is a stated rule, checked before anything is recorded
   (author, 2026-12-13, replacing whole calendar months): a period is one whole month
   from any day, its end the same day of the next month, else 400; and a period that
   overlaps one already issued to the customer, other than that same period, is 409.
   `owed` over HTTP takes the same one-month periods, else 400.
7. Two requests at once for the same period: one is issued, the other is 409.
8. The boundary test still holds; `kura.core.owed` and the fact shapes do not change.
9. PRODUCT.md holds the thirteenth hypothesis and its verdict with what weakens it;
   ARCHITECTURE.md and README.md describe the route, the scope and the period rule.

## Not in this issue

- An idempotency key for issuing. A repeat is refused and nothing doubles; the caller
  that lost the answer reads what was issued with `owed`.
- Listing what was issued, or reading one issued invoice back by an id of its own.
- Voiding or reissuing. A mistake is corrected by a fact and settled by an adjustment.
- Payment, delivery of an invoice, numbering invoices.
- Tenant-wide rules over HTTP (price, tax rate, policy, rounding).

## Decided before the prototype (author, 2026-12-13: each as proposed)

Item 2, whole calendar months, was replaced in the structure review: see goal 6 and Means.

1. The scope. Proposed: `ledger:issue`, apart from `ledger:write`. Issuing fixes an
   amount for good; a caller trusted to record plan changes is not thereby trusted to
   bill. The alternative is to let `ledger:write` cover it.
2. The periods. The core takes any `[start, end)` and keeps what was issued by the
   period's first day (read from `port/record-issued!` and `core/issue!`; to be
   confirmed in the prototype). So two overlapping periods with different first days,
   say October and 15 October to 15 November, would each be billed in full. Code that
   held the ledger was trusted not to do that; a request is not. Proposed: over HTTP
   only whole calendar months, the rule living in the core. Alternatives: any period,
   with the limit written down; or refusing a period that overlaps one already issued,
   which needs the stored end of each issued period and so a look at the schema.
3. No idempotency key here (see "Not in this issue").

## Means

From the prototype (2026-12-13; `clojure -M:test` passes 131 tests, 1971 assertions; not
run against Datomic Pro or Hydra). For the structure review; details are rough and are
fixed after it. Green is new, yellow changed, white untouched.

```mermaid
flowchart TD
  C["caller: POST /customers/{id}/issued, body start and end"] --> H["kura.adapter.http issue: reads the period, asks the core in order, maps the answer"]
  H -->|"1"| M["core/check-month!: one whole month from any day, else 400. Pure"]
  H -->|"2"| S["core/missing-scopes: issuing needs ledger:issue and only it, else 403. Pure"]
  H -->|"3"| R["core/on-record?: else 404"]
  H -->|"4"| I["core/issue!: refuses an overlap with an issued period, then computes and records in one step, under port/alone"]
  I --> P["kura.port, kura.core.owed, Datomic adapters, schema"]
  classDef new fill:#dfd,stroke:#393,color:#000
  classDef chg fill:#ffd,stroke:#993,color:#000
  class H,M new
  class S,I chg
```

One purpose per part:

- `kura.adapter.http` issue (new): read the period, ask the core, write the answer:
  201 with `recorded-on` and what was issued.
- `core/check-month!` (new): which periods a caller that does not hold the ledger may
  issue. The rule the core lacked.
- `core/missing-scopes` (changed): one more branch, issuing needs `ledger:issue`.
- `core/issue!`, `kura.core.owed`, `kura.port`, the Datomic adapters, the schema:
  unchanged. The thirteenth hypothesis held in the prototype.

What the prototype showed about periods (Basic at 3,100 yen, tax 10%, run for real):
October issued, then 15 October to 15 November issued, are 3,410 each, 6,820 for a month
and a half. A period of one day is priced as a month: the length of a period does not
enter the price, only the share of it a plan was in force. 

Decided in the structure review (author, 2026-12-13):

1. Whole calendar months are dropped: the author's picture of a subscription is a month
   from the day of sign-up, which is also how ChatGPT Plus, Claude Pro and Stripe's
   default bill (same day each month; looked up on 2026-12-13). The rule is goal 6: one
   whole month from any day, and no overlap with an issued period. An issued period's
   end is its first day plus one month, so the schema and the port do not change, but
   `core/issue!` now reads the issued periods: the thirteenth hypothesis's verdict says
   so. Not guarded: a gap between periods (which day billing starts is the caller's).
   Known limit: a customer signed up on the 29th to 31st drifts to the 28th after a
   short month (31 January to 28 February, then 28 February to 28 March), where Stripe
   returns to the month's end; fixing it needs the ledger to remember an anchor day,
   which is another issue. Thirty-day periods are not offered: prices are monthly.
2. `GET .../owed` takes one-month periods only, 400 otherwise (narrowing issue 16's
   route).
3. The checks run in the order period (400), scope (403), customer (404).
4. A period with lines and nothing issued yet that comes to zero is issued as a
   record of zero, 201.
5. Smaller, fixed after the review unless objected to: `missing-scopes` is handed
   `{:fact :issue}` though issuing is not a fact (it becomes an operation); the 403
   message says "to record this fact" for issuing; the dev clients need
   `--scope ledger:issue` in README.

## Result (2026-12-13; accepted by the author the same day)

`clojure -M:test`: 134 tests, 2005 assertions, 0 failures, exit 0. `clojure -M:test:pro`
(transactor in Docker): 134 tests, 2009 assertions, 0 failures, exit 0. The README was
walked against the dev Hydra and `clojure -M:serve` on 2026-12-13: a customer signed up
from 3 December; its month 3 December to 3 January issued, 201, 3,410; Pro from 8
December recorded with `ledger:backdate`; `owed` showed a charge of 2,860 + 286 = 3,146;
the same month issued again, 201, 3,146; once more, 409 "Nothing to issue"; 8 December
to 8 January, 409, overlapping; 3 December to 17 January (45 days), 400; issuing with
`ledger:write ledger:backdate` but not `ledger:issue`, 403.

Where the rules live: no test and no demo issued through `core/issue!` a period other
than one month or one overlapping an issued period (checked by putting both rules in
`issue!` and running the suite: only the prototype's own test of whole calendar months
failed). So both rules are in `core/issue!`, for every caller: `check-month!`
(public, pure) before the step, and the overlap check inside the same `port/alone` step.
The HTTP adapter asks `check-month!` first, for the order period, scope, customer, and
holds no rule. `owed` over HTTP asks the same `check-month!`; one earlier test changed
(`a-request-it-cannot-read-is-refused-with-the-parameter-named`: end equal to start was
"end ... should be after start ...", now the one-month message).

1. Met. `issuing-a-month-answers-what-was-issued-and-owed-then-shows-it`: 201,
   `recorded-on` today, `issued` equal to what `owed` showed (charge, 5,280).
2. Met. The same test: afterwards `owed` has nothing to settle and lists the issued
   5,280; asked as known on the day of issue after a later correction (on 25 November),
   the same invoice, while as known on 25 November it differs.
3. Met. `the-central-story-over-http` (Ring handler, November: sign-up from the 1st,
   issued 3,410 on the 11th, Pro from the 15th recorded on the 20th, `owed` charge
   1,654 + tax = 1,820, issued, nothing left, issued totals 3,410 and 1,820) and
   `the-central-story-on-a-socket` (the server's own clock, this month). The README walks it.
4. Met. `issuing-needs-ledger-issue-and-no-other`: no scope, `ledger:write`, or
   `ledger:write ledger:backdate` is 403 "the caller lacks the scope ledger:issue to
   issue on ...", with no storage call; `ledger:issue` alone cannot sign up or record a
   fact (403).
5. Met. `issuing-refusals`: a repeat 409 "Nothing to issue" and nothing recorded twice;
   a customer not on record 404, after the scope (403 first); a body naming no
   one-month period 400. `issuing-refusals-of-the-core`: an overpayment with no policy
   409, nothing recorded. `a-period-with-lines-that-comes-to-zero-is-issued-as-a-record-of-zero`:
   October fully discounted is 201 with a total of 0, on record, then 409.
6. Met. `issuing-refusals`: 400 for no period, a missing end, 45 days, 30 days, two
   months, 31 January to 3 March, a date that is not one, an extra key and a non-object,
   all before any storage call; 15 October to 15 November is issued; 1 October to 1
   November, 1 to 30 November and 14 November to 14 December then overlap it (409, the
   message names 15 October); 15 September and 15 November next to it are issued; the
   same period again is "Nothing to issue". `owed`: five periods that are not one month
   are 400 with no storage call; 15 October to 15 November and 31 January to 28
   February are 200. The month-end drift is pinned in `kura.core-test`
   (`a-month-from-the-31st-drifts-to-the-28th-after-a-short-month`: 31 January to 28
   February, then 28 February to 28 March; 28 February to 31 March 400; 15 March to 15
   April 409 against 28 February; a gap, 31 March to 30 April, is issued).
7. Met. `a-month-issued-twice-at-once-is-issued-once` (each request's ledger answers
   200 ms late): 201 and 409, one issued period. Without `port/alone` in `issue!`: 201
   and 201, two issued records for one period.
8. Met. The boundary test passes; `kura.core.owed`, `kura.port`, the fact shapes, the
   schema and the Datomic adapters are unchanged. `missing-scopes` takes the write, a
   fact or `:issue`.
9. Met. PRODUCT.md (the thirteenth hypothesis and its proposed verdict, the issue
   candidates, the decision record), ARCHITECTURE.md (the route, status table, check
   order, scopes, a section on periods with the overlap figures and the limits, the
   billing cycle sentence), README.md (the billing cycle in plain words, the walk,
   `--scope ledger:issue`).
