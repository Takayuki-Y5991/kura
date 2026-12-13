# Undo a mistaken cancellation

Status: prototype, awaiting structure review (2026-12-13). Not committed.

## Purpose

When an operator records a cancellation by mistake (wrong customer, wrong day), they can
put it right while the customer keeps their id and history.

## Goals

1. A fact that withdraws a cancellation, sent to `POST /customers/{id}/facts`, makes that
   cancellation count for nothing in owed/issue from then on.
2. Asking what was known as of a day before the withdrawal still gives the answer with the
   cancellation, as before.
3. The existing adjustment flow applies after a withdrawal; an issued record keeps the
   cancellation it names. (Under today's rules no period after a cancellation can be
   issued, so the live case is a record stored before a cancellation was final: a return.)
4. Withdrawing a cancellation that is not on record is 409; so is a withdrawal sent again.
5. After the withdrawal, plan changes, moves and a new cancellation are accepted as for any
   uncancelled customer; a wrong day is fixed by "withdraw, then cancel on the right day",
   as two writes. The two in one list are refused (409, marked), not left to Datomic.
6. The withdrawal carries who made it, like every write: `:tx/by` and the recorded date on
   the retracting transaction, readable through the store's history only, not through
   the service (author, 2026-12-13; an audit read is a later candidate).
- Scopes: `ledger:write`, and `ledger:backdate` when its `:from` is before today. No new
  scope.

## Not doing

Moving a cancellation's date directly; customer-side "cancel at period end"; cleaning up
old records that hold a return; changes to `kura.core.owed`; new dependencies.

## Means

A new later fact, `{:fact :cancellation-withdrawn :customer :from}`, naming the
cancellation by its natural key, as `:plan-change-moved` names a plan change. The Datomic
adapter writes it as retractions of the cancellation's own three datoms. The read path is
unchanged: `as-known` is `as-of`, so a day before the withdrawal still sees the
cancellation, and an issued record reads its cancellation as of its issuing transaction.
`record!` refuses a withdrawal listed with a cancellation of the same customer and `:from`
(one transaction cannot retract and assert one datom). No schema change, no new port
operation, `owed.clj` untouched.

```mermaid
flowchart TD
  subgraph write["write: POST /customers/{id}/facts"]
    H["http fact-of: kind and :from coerced (unchanged)"] --> L["NEW kind in core/later-kinds: check-later! takes it"]
    L --> S["missing-scopes: :from before today needs ledger:backdate (unchanged)"]
    S --> D["NEW record!: a withdrawal listed with a cancellation of its customer and day, 409"]
    D --> R["record!, alone (unchanged)"]
    R --> C["check-against-record: customer on record (kind added)"]
    C --> W["NEW: a cancellation from :from on record, else 409"]
    W --> P["NEW port/Fact shape :cancellation-withdrawn"]
    P --> T["NEW tx-data: retract the cancellation's customer, effective-from, reason"]
    T --> X["transact!: recorded date and :tx/by on the transaction (unchanged)"]
  end
  subgraph read["read: owed, issue, checks (all unchanged)"]
    K["as-known: as-of the day's end"] --> Q["cancellations: query finds no withdrawn one"]
    Q --> O["owed/invoice: no cancellation in force"]
    I["issued: :issued/cancellation ref kept"] --> A["as-issued: cancellation read as of the issuing transaction"]
    Q --> F["final-for-its-id checks: see no withdrawn one"]
  end
```

### Stored shape

No schema change. A withdrawal is one transaction:
`[:db/retract e :cancellation/customer c]`, `[:db/retract e :cancellation/effective-from from]`,
`[:db/retract e :cancellation/reason reason]`, with `:db/txInstant` the recorded date and
`:tx/by` the caller. The entity id stays, and so does any `:issued/cancellation` that names
it. Not `:db/retractEntity`: it also retracts the references to the entity, so an issued
record would lose its cancellation. A cancellation recorded again on the same day is a new
entity.

### Alternatives rejected

- An additive attribute marking the cancellation withdrawn (`:cancellation/withdrawn`):
  readable back with `:recorded` and `:recorded-by` through `stamped`, but every
  cancellation read needs an exclusion clause on an attribute that a database as known
  before the attribute existed refuses (the `:tx/by` workaround again); a cancellation
  recorded again on the same day finds the withdrawn entity by its natural key, so it needs
  either a retraction of the mark or a lookup that skips it; and a schema change reaches
  every tenant at start. More code for the same billing answer.
- A withdrawal entity referring to the cancellation: an explicit reversal record, readable
  back, but the same exclusion on every read, and two cancellation entities with one
  natural key once one is recorded again, so the natural-key lookup in `tx-data` and the
  check have to skip withdrawn ones. The most code.
- `:db/retractEntity`: see above.

### Questions resolved by the author (2026-12-13)

1. Who withdrew, and when: stored on the retracting transaction, not readable through the
   service for now. An audit read is a separate candidate in PRODUCT.md.
2. Goal 3 restated as above; one test keeps the return case.
3. A withdrawal and a cancellation of the same customer and day in one list: refused in
   `record!` as `:conflict`, the message saying to send them as two writes.
4. Backdate: kept (`ledger:backdate` when `:from` is before today).
5. Sent again: 409, kept.
6. Export/re-import: noted in PRODUCT.md's decision record, not reopened.

## Status

Converged (2026-12-13), awaiting the author's acceptance. Not committed.

- Source: `kura.port/Fact` (shape, docstring), `kura.core` (`later-kinds`, the not-on-record
  check in `check-against-record`, the same-list check in `record!`, docstrings of
  `check-against-record`, `record!`, `check-later!`), `kura.adapter.datomic` (`tx-data`).
- Tests (final, beside their neighbours): `kura.cancellation-test`
  `a-withdrawn-cancellation-counts-for-nothing-from-the-withdrawal-on` (goals 1, 2),
  `a-withdrawal-is-settled-by-an-adjustment-and-an-issue-keeps-the-cancellation-it-names`
  (goal 3); `kura.core-test` `a-withdrawal-names-a-cancellation-on-record` (goal 4, sent
  twice, not found), `a-withdrawal-listed-with-a-cancellation-of-its-day-is-refused`,
  `after-a-withdrawal-the-id-goes-on` (goal 5), scopes in
  `which-scopes-a-fact-needs-is-decided-without-the-ledger`; `kura.adapter.datomic-test`
  `a-withdrawal-is-signed-by-its-maker-in-the-stores-history` (goal 6, Local and Pro),
  `a-withdrawal-retracts-its-own-cancellation-and-nothing-else` (two cancellations, a
  corrected reason, another customer on the same day); `kura.adapter.http-test`
  `a-withdrawn-cancellation-lets-the-same-id-go-on`, plus the 404 list and the backdate
  403; the scripted story `:withdrawn-cancellation` in `kura.stories`.
- Mutations, each red then restored (`git diff -- src` identical before and after): the
  not-on-record check off; the same-list check off; `:db/retractEntity`; the reason not
  retracted; the query ignoring `:from`; the kind out of `later-kinds`; the kind out of the
  not-found check; backdate ignored for a withdrawal; the stories ignoring a withdrawal;
  the withdrawal writing nothing.
- `clojure -M:test`: 181 tests, 2501 assertions, 0 failures, exit 0. `clojure -M:test:pro`
  on the dev transactor: 181 tests, 2540 assertions, 0 failures, exit 0 (the first Pro run
  of the previous item too). `clojure -M:demo`: output identical to HEAD's.
- Follow-up (author, 2026-12-13), wording only: a withdrawal is also for a no-gap return,
  a return after a gap is a new id. README, ARCHITECTURE, walkthrough, PRODUCT (one
  decision line) and the plan-change 409 message say so; tests pin the new message.
