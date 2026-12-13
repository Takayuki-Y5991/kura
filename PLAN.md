# A customer's history, readable through the service

Status: converged, awaiting the author's acceptance (2026-12-13). Not committed.
Evidence: `clojure -M:test` ran 188 tests, 2536 assertions, 0 failures, exit 0 (committed
baseline 181/2501). `clojure -M:test:pro` on the dev transactor ran 188 tests, 2575 assertions,
0 failures, exit 0. Every check below went red under its mutation. `clojure -M:demo` prints
the same as at HEAD. The walkthrough's new step was not run live (Hydra not started).

## Purpose

An operator or accountant can follow why a customer's billing changed without querying the
database: who recorded, corrected or withdrew what, and when, read through the service.

## Goals

1. `GET /customers/{id}/history` answers the writes made about that customer, in the order
   recorded. Each entry tells the recorded date, who made it, and which fact (sign-up, plan
   change, move, cancellation, withdrawal, discount, issued period).
2. A correction shows the value before and the value after (a cancellation's reason
   corrected; a plan corrected on the same day).
3. A move shows the day moved from and the day moved to.
4. A withdrawn cancellation appears as two entries: its recording and its withdrawal.
5. Writes made by no one (below HTTP) appear without a who.
6. The stored shape, the schema and the answers of existing routes do not change. An
   unknown customer is 404.

- Scope: a new scope, `ledger:audit`, needed for this route and granting nothing else
  (author, 2026-12-13: the history shows other callers' ids and values before correction).

## Not doing

History of tenant-wide rules (prices, tax rates, rounding, policies); filtering or paging;
joining with the request log; recording reads; new dependencies; schema changes.

## Means

One new port operation, `Ledger/history`, read from Datomic's history database by the
shared adapter. It cannot be composed from `knowledge`: that reads one date's values as they
stand, so two writes of one date (a cancellation and its same-day correction) are one value
to it, and a withdrawn cancellation is simply absent.

```mermaid
flowchart TD
  subgraph now["current read path (unchanged)"]
    O["GET .../owed"] --> K["core/on-record?, owed-as-known"]
    K --> PK["port/knowledge"]
    PK --> AK["as-known: as-of the day's end"]
    AK --> R["readers: values as they stand"]
    R --> ST["stamped: :recorded, :recorded-by of the last tx"]
  end
  subgraph added["added"]
    H["NEW GET .../history: path coercion (400), a read helper of its own"] --> S["core/check-scopes! :audit: ledger:audit (403), before storage"]
    S --> CH["NEW core/history: empty means never on record (404)"]
    CH --> PH["NEW port/history: the ninth Ledger operation"]
    PH --> HD["NEW Api/history: d/history, Local client and Pro peer"]
    HD --> Q["NEW one query: every datom of every entity that ever named the customer"]
    Q --> G["NEW group by entity and transaction; told attributes only"]
    G --> ST2["stamped (reused): recorded date and who, per transaction"]
    ST2 --> OR["NEW order: recorded date, then t (read once per transaction)"]
    OR --> F["NEW fold per entity: state before and after each write"]
    F --> T["NEW told-by: the write in the words of port/Fact, with :before"]
    T --> L["NEW within one list: by kind, then by the entry's from"]
  end
```

### How raw datoms become facts

The query runs on the history database: the customer by `:customer/id`, every entity whose
`:plan-change/customer`, `:cancellation/customer`, `:discount/customer` or
`:issued/customer` ever named it, and every datom of those entities with its transaction and
whether it was added. Only the told attributes are kept (plan, reason, percent, the dates,
the issued amounts); references (customer, lines, rules) are not. A second query finds the
transaction that asserted `:customer/id`. Datoms are grouped by entity and transaction, and
folded per entity in recording order:

| What the transaction did to the entity | Entry |
|---|---|
| created it, in the transaction that brought the customer on record | `sign-up` |
| created a plan change, cancellation, discount or issued entity | `plan-change`, `cancellation`, `discount`, `issued` |
| changed `effective-from` | `plan-change-moved {from, to}` |
| changed another value (a correction by natural key) | the same kind, the new values, `before` |
| retracted every told value (only a withdrawal does) | `cancellation-withdrawn {from}`, `before` |

Order: writes by recorded date, then by the transaction's t (`t-of`, once per transaction),
so two recordings on one date keep their order, and folded per entity in that order. Facts of
one list share a transaction and the order of a list is not stored, so after the fold the
entries are sorted once more: by date and t, then by kind (plan changes, cancellations,
discounts, issued), then by the entry's own `from`. Sorting on the entry, not on what the
write added, gives a correction that adds no `from` its day, so it does not jump ahead of
the list's other facts of its kind (the prototype sorted it first, as nil).

### Local and Pro

Both APIs have `history` with the same meaning: `datomic.client.api/history` (Local) and
`datomic.api/history` (Pro). It becomes the sixth `Api` call, so the shared adapter reaches it
without `requiring-resolve`. The query, `stamped` and the fold are shared. Differences: on
Local `t-of` reads the log once per transaction (`tx-range`), on Pro it is arithmetic
(`tx->t`); query results are a vector on Local and a set on Pro, and nothing depends on their
order. On Pro `history` is wrapped in `hiding-password`, as `as-of` is. Run on both: the suite passed on Pro with
no difference from Local (2026-12-13).

## Response shape

One entry per fact, in the words of the write that made it (`POST .../facts` bodies, the
fact kinds of `port/Fact`, plus `issued`); `before` is the fact as it stood on record when
the write changed or withdrew it; `recorded-by` absent when made by no one. A correction is
the same kind of fact again with `before`. The port returns the same maps with dates as
`LocalDate`s and keywords (`:fact :cancellation`).

The scenario (as the prototype answers it, keys reordered for reading): sign-up Basic from
1 October by desk-a, sent again under its key by desk-b on 5 October (nothing recorded); a
plan change to Pro from 15 October, moved to 18 October; a cancellation from 20 October,
its reason corrected the same day by desk-b, withdrawn by desk-b; two discounts in one list
by code (no one), beside a plan change of another customer; a price corrected by desk-b;
October issued by desk-b.

```json
{"history": [
  {"fact": "sign-up", "plan": "basic", "from": "2026-10-01", "recorded": "2026-10-01", "recorded-by": "desk-a"},
  {"fact": "plan-change", "plan": "pro", "from": "2026-10-15", "recorded": "2026-10-05", "recorded-by": "desk-a"},
  {"fact": "plan-change-moved", "from": "2026-10-15", "to": "2026-10-18",
   "before": {"plan": "pro", "from": "2026-10-15"}, "recorded": "2026-10-10", "recorded-by": "desk-a"},
  {"fact": "cancellation", "from": "2026-10-20", "reason": "customer-request", "recorded": "2026-10-12", "recorded-by": "desk-a"},
  {"fact": "cancellation", "from": "2026-10-20", "reason": "policy-violation",
   "before": {"from": "2026-10-20", "reason": "customer-request"}, "recorded": "2026-10-12", "recorded-by": "desk-b"},
  {"fact": "cancellation-withdrawn", "from": "2026-10-20",
   "before": {"from": "2026-10-20", "reason": "policy-violation"}, "recorded": "2026-10-13", "recorded-by": "desk-b"},
  {"fact": "discount", "percent": 10, "from": "2026-10-01", "until": "2026-11-01", "recorded": "2026-10-13"},
  {"fact": "discount", "percent": 5, "from": "2026-11-01", "until": "2026-12-01", "recorded": "2026-10-13"},
  {"fact": "issued", "start": "2026-10-01", "subtotal": 3969, "tax": 397, "total": 4366,
   "settled-as": "charge", "credit-applied": 0, "recorded": "2026-11-01", "recorded-by": "desk-b"}]}
```

### Alternatives rejected

- One entry per transaction with a list of changes
  (`{"recorded", "recorded-by", "changes": [...]}`): mirrors storage, shows which facts came
  in one list. But over HTTP every write is one fact, so the list nearly always holds one; a
  list written by code can hold other customers' facts, so the entry would show part of a
  write; one more level for every reader.
- Attribute changes (`{"attribute": "cancellation/reason", "before", "after"}`): the most
  direct from datoms, but makes the schema's names a public contract and leaves the reader
  to reassemble facts, moves and withdrawals.
- Whole before and after snapshots with a change kind (`{"fact": "cancellation", "change":
  "corrected", "before": {...}, "after": {...}}`): uniform, but a second vocabulary beside
  the fact kinds the writes already use, and a move becomes "a plan change corrected in its
  date". Close second; the chosen shape says the same with the words of the write.
- Composing from `knowledge` per recorded date: loses same-day writes and withdrawals (above).
- Scanning the transaction log (`tx-range`) for the customer: reads every write of the
  tenant; the history query reads only the customer's entities.

## What history alone cannot tell, and what is done

- A sign-up and a first plan change are both stored as a plan change. Told apart by the
  transaction that asserted `:customer/id`: its plan change is the sign-up. A record made
  before the sign-up fact existed, whose first fact was sent as a plan change, shows as a
  sign-up. If scheduled plan changes come, the sign-up must become its own stored fact
  (already in ARCHITECTURE.md).
- A correction that changes nothing (the same values sent again) adds no datom, so it has no
  entry: its transaction, with its date and caller, names no entity of the customer.
- The order of facts within one list is not stored: by kind, then by the entry's `from`.
- Which entries came from one list: they share a date and caller but nothing marks the
  write, so a list and two writes of one caller on one date look alike.
- A same-day correction and a move are told apart by the attribute changed (plan or
  `effective-from`), not by date, so being on the same day does not confuse them. A list that
  both corrects and moves one plan change is refused by the store (two values of
  `effective-from` in one transaction, `:db.error/datoms-conflict`), so it records nothing; a
  transaction written by hand that does both gives two entries, the move then the correction.
- A wrong cancellation day fixed by withdraw-then-cancel shows as a withdrawal and a new
  cancellation, which is what was recorded. A cancellation recorded again after its
  withdrawal is a new entity, so it has no `before`.
- The idempotency key and what the sign-up sent (on the customer entity) are not told, as the
  request log never holds the key.

## Checks: test, and the mutation that made it red

Each mutation was applied to `src`, the three namespaces run (`kura.adapter.datomic-test`,
`kura.core-test`, `kura.adapter.http-test`), and `src` restored; `git diff -- src` was
byte-identical before and after the round. Every mutation went red.

| Check | Test (namespace) | Mutation, and what went red |
|---|---|---|
| The scenario above, as JSON | `a-customers-history-tells-every-write-about-it` (http) | red under every adapter mutation below |
| 403 without `ledger:audit`, no storage call | `reading-a-history-needs-ledger-audit-before-any-storage-call` (http), `which-scopes-a-fact-needs-is-decided-without-the-ledger` (core) | scope check off (`:audit []`): both |
| 404 for a customer never on record | `a-history-is-read-only-for-a-customer-on-record` (core), the scenario's 404 (http) | 404 off (no `seq`): both |
| 400 for an id that breaks the rule, the empty id too | `a-customer-id-is-cus-and-a-ulid-on-every-route` (http) | not mutated (coercion and the not-found regex) |
| Sign-up, and a plan corrected on the sign-up day | `a-customers-history-tells-each-write-in-the-words-of-the-writes` (adapter) | sign-up classification off: it, the scenario, core 404, list, withdrawal, `:tx/by` tests |
| A move, and a discount corrected | the same | move vs correction (`false`): it, the scenario, the one-write test |
| One write that corrects and moves | `a-plan-change-corrected-and-moved-in-one-write-is-two-entries` (adapter) | move vs correction |
| Withdrawn, recorded again the same day, withdrawn again: four entries in order, signed | `a-withdrawal-is-signed-by-its-maker-in-the-customers-history` (adapter) | withdrawal classification off: it, the scenario. Ordering by t off: it, the scenario |
| A second issue of a period | `each-issue-of-a-period-is-an-entry-of-what-it-settled` (adapter) | `recorded-by` off |
| A list: by kind then `from`; a correction that adds no `from`; no leak; no rule | `a-list-is-told-by-kind-then-day-and-each-customer-sees-only-its-own` (adapter) | customer filter off (`?cid` to `_`): it, the scenario, core 404 |
| A store made before `:tx/by` | `a-tenant-made-before-callers-takes-them-once-a-store-starts` (adapter) | `recorded-by` off; sign-up off |
| `recorded-by` | the adapter tests above, the scenario | `recorded-by` off: five tests |

Not repeated from the prototype: 402 entries in 13 ms (Local, in memory).

## Resolved (author, 2026-12-13)

1. Shape: one entry per fact in the words of the write, `before` on corrections, moves and
   withdrawals. Taken.
2. Entries of one list are not marked. A correction that changes nothing has no entry.
   Facts of one list come by kind, then day. Said in README.md and ARCHITECTURE.md.
3. 404: an empty history means never on record (one read).
4. The issued entry: period start, amounts, settlement, credit applied; no lines or reasons.
5. The scope stays in `core/missing-scopes`, the one place scopes are named; its docstring
   speaks of a request; the 403 for the read names no day ("the caller lacks the scope
   ledger:audit to read a customer's history"); the write messages are unchanged. The route
   has a read helper of its own (`with-ledger`, as `owed`), not `recording`.
6. Dev issuer: `--scope ledger:audit` in the `hydra create client` commands of README.md and
   docs/walkthrough.md (three places).
7. Tests beside their neighbours; the throwaway namespace deleted;
   `a-withdrawal-is-signed-by-its-maker-in-the-stores-history` became
   `a-withdrawal-is-signed-by-its-maker-in-the-customers-history`, on `port/history`.

## Found on the way, not changed

- A list `[move 15→18, plan change from 18]` of one customer passes the checks (each fact is
  checked against the record before the list, a known shortcut in `core/record!`) and
  records two plan changes on 18 October, two entities under one natural key. The history
  tells both as written (a move, then a new plan change). Changing `record!` is outside this
  item.
- `/customers//issued` (empty id) is 404 "no such path", while `/customers//owed`,
  `/facts` and `/history` are 400 with the id rule's message. Existing answer, left as is.
