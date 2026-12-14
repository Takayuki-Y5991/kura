# Renewal as a workflow defined as data

Status: purpose, goals and the renewal rule on `POST /rules` agreed by the author
(2026-12-14); structure agreed (2026-12-14). Built; accepted by the author on 2026-12-14.
Not committed.
Stage 3's first issue (PRODUCT.md, "Stage 3"): it tests the stage's riskiest hypothesis
on renewal alone, before collection and retries add steps.

## Purpose

A tenant that turns renewal on no longer asks Kura to issue each customer's month: when
a customer's month ends, Kura issues the next one by itself, on the service's own clock.
For the learner and the reader, the renewal is a workflow written as data (its steps and
what follows each), run by a small engine that resumes from what the ledger holds, so a
process that dies at any step and starts again issues every month once: none twice,
none skipped.

## Goals

1. A tenant turns renewal on, and off, from a date, as tenant data; a tenant that never
   does is answered exactly as today, and issuing by hand (`POST .../issued`) stays.
2. For a tenant with renewal on, on each day of the service's clock (UTC), every customer
   whose next month has begun is issued it, recorded on that day and by the renewal (a
   `recorded-by` of its own). The next month is the one after the last issued, by the
   customer's anchor day (`month-end`), or, when none is issued, the first from the
   customer's first day of service; only months that start on or after the day renewal
   was turned on.
3. Months missed while the service was down are issued in order when it is up again,
   each recorded on the day it is issued.
4. A customer with nothing to settle for its next month (cancelled before it) is not
   issued it, with no error; its renewal ends.
5. The workflow is data: the renewal's steps and transitions are one plain value, and
   the engine runs any such value. The engine is also tested with a workflow of several
   steps, made for the test, since renewal has few steps until collection comes.
6. Resumable: in a test, the run stopped at every boundary between steps and started
   again on the same store leaves the same ledger as a run never stopped.
7. The renewal runs inside the service (`-M:serve`, `-M:service`); a test drives it with
   a fixed clock moved across days. One Kura process per store, as today.
8. `clojure -M:test` and `clojure -M:test:pro` pass; README, walkthrough and ARCHITECTURE
   say how to turn renewal on and what it does.

## Not doing

- Collection, the payment port and retries (the next issues).
- The browser view.
- More than one process renewing one store, a time of day or zone other than UTC
  midnight, telling anyone that a month was issued.

## Open question for the author

How a tenant turns renewal on. Recommended: a tenant-wide rule like a price, `{"fact":
"renewal", "on": true, "from": "2027-01-01"}` on `POST /rules` (`ledger:rules`), dated,
corrected by its `from`, in the rules' history. The alternative, a setting in the
service's configuration file per tenant, needs a restart to change and keeps no record
of who turned it on.

## Means (drawn from the prototype, 2026-12-14; agreed by the author the same day)

The prototype (`src/kura/core/workflow.clj`, `src/kura/core/renewal.clj`, a script in the
scratchpad) took the day renewal is on from as an argument and the customers as a list. Run
daily from 31 January to 1 June 2026 with the service down from 1 March to 10 April: a
customer signed up on the 31st was issued 31 Jan, 28 Feb, 31 Mar (on 11 April), 30 Apr,
31 May; one cancelled from 15 April was issued 15 Jan, 15 Feb, 15 Mar and nothing after,
with no error; every issue recorded by `renewal`. Stopped before each of the run's 226
steps in turn and run again from that day, the issued periods were the same every time.

New parts are marked (new); the rest is as today.

```mermaid
flowchart LR
  rules["POST /rules: a renewal rule"] --> core["kura.core: check-rule!, record-rule!"]
  core --> port["kura.port: Ledger"]
  sched["(new) kura.adapter.schedule: daily tick"] --> renewal["(new) kura.core.renewal: the renewal as data, its actions"]
  renewal --> engine["(new) kura.core.workflow: runs any workflow value"]
  renewal --> core
  renewal --> port
  port --> datomic["kura.adapter.datomic: renewal rule attributes, customers"]
```

Parts and their one purpose each:

- `kura.core.workflow` (new): run a workflow value step by step; no state of its own, a budget
  to stop it at a boundary in tests.
- `kura.core.renewal` (new): say what renewing one customer is, as data, and the two actions
  (find the next month, issue it), both reading the ledger, so a rerun resumes.
- `kura.adapter.schedule` (new): call the renewal for every tenant whose renewal rule is on,
  for every customer, once at start and every hour after on the UTC clock (each run is
  harmless repeated; shortcut: hourly, not at midnight exactly). A test calls its tick
  with a fixed day. Started from the configuration like the server; `:kura/tenants` only
  (tests, demo) starts no schedule.
- The renewal rule: `{"fact": "renewal", "on": true|false, "from": date}`, one per `from`,
  stored like the rounding rule (`:renewal/on`, `:renewal/effective-from`), added to every
  tenant at start, read in `knowledge` under `:renewals`, in the rules' history. Renewal is
  on from the `from` of the latest rule in force when it says on.
- `port/customers` (new, the 11th operation): every customer id on record as known on a date,
  for the schedule; refused by nothing, empty for an empty ledger.

Under review: none of the parts has two purposes. One thing to watch: `next-month` reads
`anchor-of`, private in `kura.core`; it becomes public (or `next-month` moves into
`kura.core`) when built.

## As built

As drawn, with these changes from the prototype:

- Renewal reads the rule, not an argument: a month is renewed when the renewal rule in
  force on its first day says on (`renewing?`), so turning it off and on again skips the
  months between. `next-month` moved into `kura.core.renewal` and `core/anchor-of` is
  public.
- A refusal ends the run as "nothing to settle" only when the adjustment is `:none`; an
  overpaid month with no policy stays an error.
- `renew!` lists the customers itself (`port/customers`) and catches one customer's
  refusal, so the others run; `tick!` catches one tenant's failure.
- The schedule takes `:log` and `:clock` for tests.

## Evidence (run by this session, 2026-12-14)

- `clojure -M:test`: 208 tests, 2955 assertions, 0 failures (the suite before: 199).
  `clojure -M:test:pro`: 208 tests, 2994 assertions, 0 failures. `-M:demo`: the same
  output as HEAD (the demo starts no schedule).
- `kura.workflow-test`: a workflow of four steps with a loop and a branch, made for the
  test, ends the same however it is stopped (goal 5).
- `kura.renewal-test`: from 31 January to 31 May 2026 with the service down from 1 March
  to 10 April, a 31st customer is issued 31 Jan, 28 Feb, 31 Mar (on 11 April), 30 Apr and
  31 May, a customer cancelled from 15 April through 15 March; stopped before each of the
  run's steps in turn and run again from that day, the same every time (goals 2, 3, 4, 6);
  no rule, on from 1 March, off for April's months; by hand beside renewal; the schedule
  over two tenants, a failing customer, and its Integrant key on a fixed clock (goal 7).
- `datomic_test`: a store made before the attributes reads and records the rule. HTTP:
  the rules' history shows a renewal rule and its correction.
- Live, `-M:pro:serve` on `pro-kept` with the dev Hydra: tenant `hazel`, renewal on from 1
  December, a customer signed up from 1 December; after a restart the service printed
  `renewal 2026-12-14 tenant=hazel issued=1`, the history showed the issue recorded by
  `renewal`, and issuing it by hand was 409 (docs/walkthrough.md, "Renewal").
- Docs: README (a "Renewal" item, the limits), walkthrough, ARCHITECTURE ("Renewal", the
  diagram, the parts), PRODUCT (decision record).

## Not checked

- An hour passing in the live service: the hourly run is the same `tick!`, checked at
  start only. A day turning over while the service runs.
- A tenant with many customers: every run reads each one.
- Tenant `hazel` stays in the kept store on the dev transactor and is renewed at every
  start until its database is deleted.
