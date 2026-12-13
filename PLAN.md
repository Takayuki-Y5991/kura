# One list records what its facts sent one by one would

Status: converged, awaiting the author's acceptance (2026-12-13). Not committed.
Evidence: `clojure -M:test` ran 192 tests, 2624 assertions, 0 failures, exit 0 (committed
baseline 188/2536). `clojure -M:test:pro` on the dev transactor ran 192 tests, 2663
assertions, 0 failures, exit 0. Every check below went red under its mutation. `clojure
-M:demo` prints byte for byte what HEAD prints.
Follow-up (2026-12-13): `/customers//issued` (empty id) is now 400 with the id rule's
message, as `/owed`, `/facts` and `/history` are, for any method (it was 404); one word in
the not-found handler's pattern. `clojure -M:test` 192 tests, 2624 assertions, 0 failures,
exit 0; without the word, the empty-id check went red.

## Purpose

A list recorded at the core can never put on record what the same facts sent one by one
would have refused, and the record's natural keys stay unique. HTTP sends one fact per
request; the demo, the dev data, the tests and any future import call the core directly.

## Goals

1. `[cancellation from 20 Oct, plan change from 25 Oct]` is refused (409) with the
   refusal the plan change gets as a second write ("a cancellation is final").
   `[move 15→18 Oct, plan change from 18 Oct]` is refused (409); sent one by one it is
   recorded (the plan change corrects the moved one), so its refusal is the one of goal 5.
2. A list accepted by `record!` leaves the record its facts sent one by one, in order, on
   the same recorded date, would; a list is refused whenever that sequence refuses at some
   fact. Exception kept from before: the list's prices count wherever they stand.
3. All or nothing, one transaction per list; a refused list records nothing.
4. Lists valid today stay valid: listed prices count for the price check, `clojure -M:demo`
   prints the same as at HEAD, the dev data records as before.
5. A list whose facts the checks accept in sequence but which one transaction cannot hold
   as the sequence would is refused as a marked 409 telling the caller to send them as
   separate writes; never an unmarked error, never a different record.

## Not doing

Lists over HTTP; storing the order of a list; a transaction per fact; any port, adapter,
schema or HTTP change.

## Means

`record!` folds over the list. For each fact it reads the customer's knowledge once (the
first fact of that customer) and then keeps it as the list's earlier facts leave it
(`after`: a sign-up or plan change put by day, a move changes the day, a cancellation put
by day, a withdrawal removed, a discount put by day); `check-against-record` takes that
knowledge instead of reading it. Then the store's limit: the adapter writes every fact of
the list against the record before the list (`tx-data`, `entity`), so a fact naming a
natural key that an earlier fact of the list names (`natural-keys`: a move names both its
days) is refused unless the two facts are equal. Equal facts are one datom set, which the
store takes. This replaces the old one-case check (a withdrawal listed with a cancellation
of its day). Pure, in the core: +44 −18 lines in `src/kura/core.clj`.

```mermaid
flowchart LR
  subgraph before["before"]
    B1["check-shape each"] --> B2["withdrawal + cancellation of one day? 409"]
    B2 --> B3["each fact: check-against-record vs record before the list"]
    B3 --> B4["port/record! one transaction"]
  end
  subgraph after["after"]
    A1["check-shape each"] --> A2["fold over the list, in order"]
    A2 --> A3["check-against-record vs known as earlier facts leave it"]
    A3 --> A4["natural key named earlier, other fact? 409 send separately"]
    A4 --> A5["known := after(known, fact)"]
    A5 --> A2
    A2 --> A6["port/record! one transaction"]
  end
```

Alternatives rejected:

- One transaction per fact: loses all or nothing (a list could stop halfway) and changes
  the history (each fact its own write, with its own t).
- At most one fact per customer in a list: simpler, but refuses lists that are fine
  today. Measured by logging every core call with two facts of one customer over the
  suite: 8 such lists before this change (core tests 4, adapter tests 3, HTTP test 1;
  the demo and the dev data none). 4 of them are recorded today and would be refused
  (two discounts of different days, twice; a cancellation corrected beside one of another
  day; a withdrawal and a cancellation of another day), and a fifth is recorded after
  this change (a sign-up and a plan change).
- Folding prices too (a price counts only after it in the list): breaks a list valid
  today (`a-price-in-the-same-list-counts-wherever-it-stands`) and does not shorten the
  code.
- Telling the store's limit by case (a move of what the list created, a correction of a
  correction, ...): the natural key covers every case found and any new kind of fact.

## Lists refused as separate writes, found against the store

Found with a throwaway probe that sent each list one by one through the core, as one list
straight to the port, and as one list through the core; kept as `separate-writes` in
`kura.core-test`, where each case is also sent straight to the port so the test says why.
c1 on record (Basic from 1 Oct, Pro from 15 Oct, cancelled from 20 Oct), c2 not.

| List | Before (core, one list) | Store alone |
|---|---|---|
| plan change corrected, then moved | unmarked `datoms-conflict` | same |
| moved 15→18, then a plan change from 15 | unmarked `datoms-conflict` | same |
| moved 15→18, then a plan change from 18 | recorded: two plan changes from 18 | same |
| moved 15→18, then moved 18→19 | 409, "no plan change from 18 to move" | `not-an-entity` |
| a plan change of one day corrected twice | unmarked `datoms-conflict` | same |
| sign-up, then its plan corrected | 404, "no customer" | `datoms-conflict` |
| sign-up, then moved | 404, "no customer" | `not-an-entity` |
| cancellation, then withdrawn | 409, the old one-case check | `not-an-entity` |
| cancellation corrected, then withdrawn | 409, the old check | `datoms-conflict` |
| withdrawn, then cancelled again on its day | 409, the old check | `datoms-conflict` |
| cancellation corrected twice | unmarked `datoms-conflict` | same |
| discount corrected twice | unmarked `datoms-conflict` | same |
| price, policy, tax rate, rounding rule corrected twice | unmarked `datoms-conflict` | same |

Two equal facts in one list (a plan change sent twice, a price sent twice) are recorded,
as before, and leave the record one by one would. Not refused but storable, and refused
anyway: a sign-up and a plan change equal in plan and day (two facts, one datom set).

## Tests that relied on the hole, or on its message

- `a-price-in-the-same-list-counts-wherever-it-stands`: "a sign-up and a plan change in one
  list" expected 404 (the plan change found no customer); now recorded.
- `a-withdrawal-listed-with-a-cancellation-of-its-day-is-refused`: the refusal now names
  the later fact (the cancellation) and the general message; still 409, still nothing
  recorded.
- `a-plan-change-corrected-and-moved-in-one-write-is-two-entries` (adapter): unchanged
  assertions (`thrown?`), its label said the store refuses; now the core does.

## Checks: test, and the mutation that made it red

Each mutation applied to `src/kura/core.clj`, `kura.core-test` and `kura.adapter.http-test`
run, the file restored; `git diff -- src` byte-identical before and after the round.

| Check | Test | Mutation → red |
|---|---|---|
| Goal 1 | `a-list-is-checked-as-its-facts-sent-one-by-one` | no fold (known stays as recorded): it, the price test, the property, the table, the equal-facts test |
| Goals 2, 3 | `a-list-records-what-its-facts-sent-one-by-one-would` (property, 500 runs, short lists of c1/c2 facts of the six kinds) | no fold; separate-writes check off; move not folded |
| Goal 5 | `a-list-one-write-cannot-hold-is-refused-as-separate-writes` | separate-writes check off (with goal 1, the property, the withdrawal test); a move's `to` dropped from its keys (with goal 1); move not folded |
| Equal facts stay one write | `equal-facts-twice-in-one-list-are-one-write` | equality exemption off |
| Withdrawal folded | `a-list-is-checked-as-its-facts-sent-one-by-one` | withdrawal not folded |
| Goal 4 | the suite; `clojure -M:demo` against HEAD's output | (byte comparison) |

## Found on the way, not changed

- The Pro run's JVM halts its system at exit, deleting the test databases; the transactor
  was stopped before that finished once (delete timed out after the summary), so that
  run's test databases may remain in the dev transactor's storage.
