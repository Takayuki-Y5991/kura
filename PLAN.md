# Issue 22: tenant-wide rules over HTTP

Status: purpose and goals agreed by the author on 2026-12-13, with the three proposals
under "Decided before the prototype" as proposed. Structure reviewed by the author on 2026-12-13. Built and checked on 2026-12-13 (see "Result"); done, the result and the fourteenth hypothesis's verdict accepted by the author the same day (who then asked whether a plan with no price should be usable at all: see PRODUCT.md, issue candidates). Issues 1 to 21 are
done; their conclusions are in ARCHITECTURE.md and PRODUCT.md, and the plan of issue 21
with its diagram and evidence is in commit `a0d3a4a`.

## Purpose

A tenant whose ledger is empty reaches its first invoice through HTTP alone: whoever
sets the tenant's terms records its prices, tax rate, overpayment policy and rounding,
and corrects them later, each with the day it takes effect; the tenant's backend then
signs customers up and bills them as in issues 19 to 21. Until now the rules of a
tenant exist only because the dev data records them at start.

Inferred from PRODUCT.md (stage 2, "Remaining: tenant-wide rules over HTTP") and chosen
by the author on 2026-12-13.

## The hypothesis this issue checks (the fourteenth, proposed)

That the core's fact shapes were written for callers who were trusted, and that a
request needs bounds they do not state (a price below zero, a tax rate of 1,000 percent,
a plan named anything). The claim to check is that every such bound can be stated in
the one place facts are already checked (`port/Fact` and `core/record!`), so that the
HTTP adapter gains a route and nothing else. If a bound has to live at the edge, or
the storage has to change, it is named.

## Goals (each checked by `clojure -M:test` in `kura/`, and by `-M:test:pro`)

1. One route records a tenant-wide rule: a price, a tax rate, an overpayment policy or
   a rounding rule, as JSON in the shape of `port/Fact`, with the day it takes effect.
   The answer is 200 with `recorded-on` and the rule as recorded, as the customer-fact
   route answers (changed from 201 in the structure review: a rule may be a correction). A rule with the
   natural key of one on record corrects it.
2. From empty to an invoice over HTTP: in a tenant with an empty ledger, record a
   price and a tax rate, sign a customer up, ask `owed`, issue. The README walks it.
3. A rule change reaches what is owed without anything else being done: a price that
   rises from a future day leaves earlier periods as they were (S3), and a price
   corrected for a past day shows as an adjustment on a period already issued, which
   can then be issued.
4. Recording a rule needs the scope `ledger:rules` and no other, and `ledger:backdate`
   too when the rule takes effect before today; without them 403 before any storage
   call. `ledger:write` and `ledger:issue` cannot record a rule, and `ledger:rules`
   cannot record a customer's fact or issue.
5. A rule out of bounds is 400 with a plain message, and nothing is recorded: a price
   below zero, a tax rate outside 0 to 100, a plan name that breaks its rule (proposed:
   as a tenant's name, lowercase letters, digits and hyphens), a value of the wrong
   kind, a key the rule does not have. The same bounds hold for every caller of the
   core, not only for HTTP.
6. A ledger that lacks a rule answers plainly, not with a 500: `owed` and issuing for a
   customer whose plan has no price in force on the period's first day, or with no
   tax rate in force, are refused with a message that names the missing rule. (Read
   from `kura.core.owed`: a missing price looks like a failure today; to be confirmed
   in the prototype.)
7. The customer-fact route of issue 19 still refuses rules, and the rule route refuses
   customer facts.
8. The boundary test still holds; the Datomic schema and `kura.port`'s operations do
   not change.
9. PRODUCT.md holds the fourteenth hypothesis and its verdict with what weakens it;
   ARCHITECTURE.md and README.md describe the route, the scope and the bounds.

## Not in this issue

- Reading the rules back (a list of prices in force). The answer to a write shows what
  was recorded, and `owed` shows under `because` the rules it used.
- Removing a rule. A rule is corrected by another with the same key, or superseded by
  one that takes effect later.
- A list of plans as a thing of its own. A plan exists when it has a price.
- Refusing a sign-up to a plan with no price. The plan may be priced later; goal 6
  covers asking too early.
- Creating a tenant over HTTP; who is given which scope.
- An anchor day per customer; tuning the tenant existence check.

## Decided before the prototype (author, 2026-12-13: each as proposed)

1. The scope. Proposed: `ledger:rules`, apart from the others, plus `ledger:backdate`
   for a rule that takes effect before today. A price corrected for a past day changes
   what every customer of the tenant owes for periods already issued, which is the
   ledger working as designed, and also the most far-reaching thing a caller can do.
2. The bounds. Proposed: in the core's fact shapes, so they bind every caller: a price
   of zero or more whole yen, a tax rate of 0 to 100 whole percent, a plan name of 1 to
   32 lowercase letters, digits and hyphens starting with a letter. This tightens
   `port/Fact`, a critical point; existing tests and the demo must already fit, or the
   bound is wrong.
3. Reading rules back is left out (see "Not in this issue").

## Means

From the prototype (2026-12-13; `clojure -M:test` passes 140 tests, 2076 assertions; not
run against Datomic Pro or Hydra). For the structure review; details are rough and are
fixed after it. Green is new, yellow changed, white untouched.

```mermaid
flowchart TD
  C["caller: POST /rules, the rule as JSON in the shape of port/Fact"] --> H["kura.adapter.http record-rule: reads the rule, asks the core in order, maps the answer"]
  H -->|"1"| K1["core/check-rule!: one of the four kinds of rule, else 400. Pure"]
  H -->|"2"| S["core/missing-scopes: a rule needs ledger:rules, and ledger:backdate before today, else 403. Pure"]
  H -->|"3"| R["core/record-rule!, then core/record!"]
  R --> F["port/Fact: a plan's name, yen of 0 or more, percent 0 to 100"]
  R --> P["kura.port's operations, Datomic adapters, schema"]
  O["kura.core.owed invoice: refuses, naming the rule, when a price or the tax rate it needs is not in force"]
  HF["kura.adapter.http record-fact: asks core/check-later! first"]
  classDef new fill:#dfd,stroke:#393,color:#000
  classDef chg fill:#ffd,stroke:#993,color:#000
  class H,K1,R new
  class S,F,O,HF chg
```

One purpose per part:

- `kura.adapter.http` record-rule (new): read the rule, ask the core, write the answer.
- `core/check-rule!`, `core/check-later!` (new): which kinds a route takes; which kinds
  are rules is the core's knowledge (`rule-kinds`).
- `core/missing-scopes` (changed): one more branch, a rule needs `ledger:rules`.
- `core/record-rule!` (new): record one rule.
- `port/Fact` (changed): the bounds, for every caller: a plan's name (also in sign-ups
  and plan changes), a price of zero or more, a tax rate of 0 to 100.
- `kura.core.owed` (changed): an invoice that needs a rule not in force is refused with
  the rule named, instead of failing.
- `kura.port`'s operations, the Datomic adapters, the schema: unchanged.

What the prototype showed, run for real:

- Without a price for the plan, or without a tax rate, `owed` and issuing failed with a
  NullPointerException, a 500 over HTTP; four cases tried, all the same.
- Through the routes of issue 19 a plan could be named "a/b", "Pro", " x", the empty
  string or 300 characters, each a 201. Not an injection, but nonsense on record.
- Every existing test, the demo and the dev data fit the bounds unchanged.
- After a month was issued, correcting the price, tax rate, rounding and policy left
  what `owed` shows as issued exactly as issued; the change appeared only as an
  adjustment. No rule write needs refusing because of what is on record.
- The fourteenth hypothesis: every bound fitted in `port/Fact`. But the edge was not
  all that changed: the core gained the kinds and the scope branch, and
  `kura.core.owed` gained the refusal for a missing rule.

Decided in the structure review (author, 2026-12-13: each as proposed):

1. A missing rule is 409 on `GET .../owed` and on issuing, as the missing overpayment
   policy already is: the request is right, the ledger lacks something the caller can
   record. A 409 on a GET is unusual; the alternative is 404, which would say the
   customer is not there.
2. A price has no upper bound, and a huge one overflows in the invoice and fails
   (read, not run). Proposed: at most 1,000,000,000 yen a month, in `port/Fact`.
3. `kura.core.owed` now throws with the service's refusal mark (`:kura/refusal`).
   Proposed: it stays there, since only the invoice knows which plans get a line; the
   alternative, `kura.core` translating a plain exception, keeps the calculation free
   of the convention at the cost of a second place that knows about missing rules.
4. The plan-name rule also binds the sign-up and plan-change routes of issue 19: a
   plan named "Pro" is now 400 there.
5. Smaller, fixed after the review unless objected to: the rule route answers 200 like
   the customer-fact route, not 201 (a rule may be a correction; goal 1 changes); the
   403 message says "to record this fact"; ARCHITECTURE.md explains why a price
   corrected into an issued period becomes an adjustment while a cancellation or a
   discount that reaches one is refused.

## Result (2026-12-13; accepted by the author the same day)

`clojure -M:test`: 142 tests, 2096 assertions, 0 failures, exit 0. `clojure -M:test:pro`
(transactor in Docker): 142 tests, 2100 assertions, 0 failures, exit 0. The README was walked against the dev Hydra and
`clojure -M:serve` on 2026-12-13, on the dev tenant acme with a new plan, since the dev
tenants start with rules and an empty one would need tooling (the from-empty story is in
the tests): `team` priced at 9,000 from 3 December with `ledger:rules ledger:backdate`,
200; a customer signed up on it; `owed` charge 9,900; issued, 9,900; a rise to 9,500 from
3 January, 200; the issued month then has nothing to settle and the next is 10,450; the
price corrected to 9,200 from 3 December, `owed` an adjustment of 220; the rule with
`ledger:write` only, 403 "lacks the scope ledger:backdate and ledger:rules to record this
rule"; a price of -1, 400; `owed` for a customer on a plan with no price, 409 naming it.

Found by running the code as it stood, before building: `owed` and issuing with no price
in force for a plan with a line, or with no tax rate, failed with a NullPointerException
(four cases, each a 500 over HTTP); the plan names "a/b", "Pro", " x", "", "x y", "日本",
":k", "a/" and one of 300 characters were each signed up (201), stored and shown back
through the routes of issue 19; a price of 9,223,372,036,854,775,807 yen was recorded and
`owed` failed with a long overflow.

1. Met. `from-an-empty-ledger-to-an-invoice`: a price and a tax rate recorded, 200 with
   `recorded-on` and the rule as sent; a correction (same plan and day) is 200 too.
2. Met. The same test, from a tenant made empty with `core/create-tenant!`: rules,
   sign-up, `owed` 3,410, issued; and `from-an-empty-ledger-to-an-invoice-on-a-socket`
   on the server's own clock. The README walks it on a new plan of a dev tenant.
3. Met. The same test: a rise from 20 December leaves the issued period with nothing to
   settle and prices the next at 3,850; a correction to 3,200 for 20 November, recorded
   on 25 November, is 403 without `ledger:backdate`, then 200, `owed` shows an
   adjustment of 100 + 10, which is issued; as known on the day of the first issue the
   invoice is still 3,410.
4. Met. `recording-a-rule-needs-ledger-rules-and-no-other`: no scope, `ledger:write`,
   `ledger:issue`, and `ledger:write ledger:backdate ledger:issue` together are 403 "lacks the scope ledger:rules to record
   this rule", a rule for a past day without `ledger:backdate` 403, with no storage
   call; `ledger:rules` alone cannot sign up, record a customer's fact or issue.
5. Met. `a-rule-out-of-bounds-is-400-and-nothing-is-recorded`: sixteen rules out of
   bounds are 400 with the field and its rule named (a price of -1, 1,000,000,001, the
   largest long, 3100.5 or "3100"; a tax rate of 101 or -1; the plan names "Pro", "a/b",
   "", " x" and 33 characters; another tax treatment or policy; an unknown key; a
   missing one), and only the rules in bounds are on record; 0 yen, 1,000,000,000 yen, 0
   and 100 percent are rules. The plan-name rule is 400 on the sign-up route ("Pro",
   "a/b", "", " x") and the plan-change route ("Pro", "a/b"), and `core/record!` refuses
   a price of -1 for any caller. `the-largest-price-stays-exact-and-inside-a-long`: two
   plans at the bound, tax at 100%, a 1% discount, then the price corrected to 0 and
   the overpayment carried as credit: 2,000,000,000, 1,980,000,000 and -1,085,806,452,
   exact; 1,000,000,001 refused.
6. Met. `a-ledger-that-lacks-a-rule-answers-plainly`: no price, 409 "No price for plan
   :basic is in force on 2026-11-20; record one taking effect on or before it first", on
   `owed` and on issuing; then no tax rate, 409 "No tax rate ..."; with both, 200.
7. Met. `each-route-refuses-the-others-kinds`: a rule on the customer-fact route and a
   customer's fact, a sign-up or an issue on the rule route are 400 with the route's
   message, the kind checked before the scopes; the issue 19 test that sends a price to
   the customer-fact route passes unchanged.
8. Met. The boundary test passes, and states what `kura.core.owed` may know
   (`the-billing-rules-know-one-convention-of-the-service`: it requires nothing, reads
   no clock, and names `:kura/refusal :conflict` only). The schema and `kura.port`'s
   operations are unchanged; the fact shapes gained the bounds.
9. Met. PRODUCT.md (the fourteenth hypothesis and its proposed verdict, the issue
   candidates, the decision record), ARCHITECTURE.md (the route, status table, check
   order, a table of the four scopes, the bounds, the missing-rule refusal, why a
   corrected price is an adjustment while a cancellation or a discount reaching an
   issued period is refused, critical points), README.md (the terms in plain words, a
   client that may get `ledger:rules`, the walk).
