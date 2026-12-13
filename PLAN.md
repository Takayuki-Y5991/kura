# The history of tenant-wide rules

Status: purpose, goals and structure accepted by the author (2026-12-14). Built without a
separate prototype (the customer history's reader was known). ARCHITECTURE.md and
PRODUCT.md updated. Not committed.

## Purpose

Someone who answers for a tenant's invoices (an operator, an auditor, the tenant's own
support) can see who recorded or corrected each tenant-wide rule (a price, tax rate,
overpayment policy or rounding rule), when, and what it said before, so that when an
amount is questioned they can tell whether a rule change is behind it. A customer's
history (`GET /customers/{id}/history`) already does this for the customer's own facts and
leaves the rules out; `owed` shows only the rules as they stand.

## Goals

1. `GET /rules/history` answers every write of a rule in the caller's tenant, oldest
   first, one entry per rule, in the words of `POST /rules` (`fact`, and `plan`, `yen`,
   `tax-treatment`, `percent`, `on-overpayment`, `mode`, `tax-level`, `from` as the kind
   has them), with `recorded` and, when made by someone, `recorded-by`.
2. A write that corrects a rule on record (same natural key: plan and `from` for a price
   or policy, `from` for a tax rate or rounding rule) carries `before`, the rule as it
   stood. A correction that changes nothing has no entry, as in a customer's history.
3. It needs the scope `ledger:audit` and only it, as a customer's history does (it shows
   other callers' names and values before correction). Without it, 403 before the store
   is called.
4. A tenant with no rule on record answers 200 with an empty list, not 404: the tenant is
   the token's, and an empty rule book is a state, not a missing thing.
5. It holds no customer fact and no issued entry, and a customer's history still holds no
   rule. Another tenant's rules never come in.
6. The schema, the stored shape, and every existing answer and refusal are as they were;
   `clojure -M:test` and `clojure -M:test:pro` pass.
7. README and `docs/walkthrough.md` show one call; ARCHITECTURE.md names the new port
   operation.

## Not doing

- Filters (by kind, plan or date) and paging. A tenant's rules are few; add them when one
  is not.
- The default rounding, which is not a write and has no entity; it is in `owed` as before.
- Moving or withdrawing a rule: neither exists, so neither can appear.
- A history of the tenant itself (its creation by `kura.new-tenant`).

## Means

New parts are marked **new**; the rest was there and is unchanged unless said.

```mermaid
flowchart LR
  client["auditor (ledger:audit)"] -->|"GET /rules/history"| http["kura.adapter.http: rule-history (new)"]
  http -->|":audit-rules"| scopes["core/check-scopes! (one new request kind)"]
  http --> corefn["core/rule-history (new)"]
  corefn --> port["port/Ledger: rule-history, the tenth operation (new)"]
  port --> rh["datomic/rule-history (new): the rule entities' datoms"]
  port --> ch["datomic/customer-history: the customer's entities' datoms"]
  rh --> th["datomic/told-history (new, pulled out of customer-history)"]
  ch --> th
  th --> tb["told-by and stamped (unchanged)"]
  th --> hist[("the store's history: Api/history (unchanged)")]
```

Each part's purpose:

- `http/rule-history`: answer the route; the scope first (403 before any storage call),
  then the list.
- `core/check-scopes!` with `:audit-rules`: the same scope as a customer's history, with
  its own refusal message ("to read the rules' history").
- `core/rule-history`: the core's word for it; no refusal, as an empty list is a state.
- `port/rule-history`: what any store must answer; documented in the words of `Fact`.
- `datomic/rule-history`: pick the datoms of every entity that ever held a rule's day.
- `datomic/told-history`: one fold for both histories: datoms → one entry per write, with
  `before`, `recorded` and `recorded-by`, in recording order. Was the body of
  `customer-history`; only its query moved out.
- `told` gained the rule attributes, `kind-of` maps `:tax` to `:tax-rate`, `kind-rank`
  gained the rule kinds, and the last sort key gained `:plan` (two prices of one list on
  one day; a customer's list never ties there, as the core refuses one key twice in a list).

No schema, Api, adapter binding (Local, Pro) or stored shape changed. `src/` +60/−24 lines.

## Evidence (2026-12-14)

- `clojure -M:test`: 195 tests, 2640 assertions, 0 failures (before: 192, 2624).
- `clojure -M:test:pro` on the dev transactor: 195 tests, 2679 assertions, 0 failures;
  the transactor stopped after the JVM exited.
- New tests: the adapter (every kind, a list's order, a correction with `before`, a
  correction that changes nothing, an empty ledger, a customer's history still without
  rules); HTTP (the route's answer, another tenant's rule absent, the empty list, 403 with
  no storage call for three scope sets); the core (`:audit-rules` needs `ledger:audit` only).
- Mutation: without the `:plan` sort key the adapter test fails (two prices of one list).
- Live, `clojure -M:serve` with the dev Hydra: the walkthrough run from "Register acme's
  backend" through the new step; its output is in `docs/walkthrough.md`. The dev rules
  come back without `recorded-by`, the dev price correction of 2026-08-20 with `before`.
  The service log: 200, 201, 400, 403, 409 only, no exception. Service and Hydra stopped.
- `boundary_test` caught the word "tenant" in the Datomic adapter's docstring; reworded.

## Not checked

- `-M:serve:pro` live; PostgreSQL storage.
- A tenant with many rules (no paging, by goal).
