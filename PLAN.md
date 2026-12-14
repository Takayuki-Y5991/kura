# Retries as tenant data, and cancellation after the last decline

Status: purpose and goals agreed by the author, days counted from the first decline
(2026-12-14). Structure agreed (2026-12-14). Built; accepted by the author on 2026-12-14.
Not committed.
Stage 3's third issue (PRODUCT.md, "Stage 3", exit 3). Collection (`adec3e0`) leaves a
declined payment declined; this issue retries it on a schedule the tenant sets, and
settles the customer when the last retry is declined too.

## Purpose

A tenant decides, as data, how hard Kura tries to collect a declined payment and what
happens when it gives up: retries on the days it lists, then the customer cancelled at
the end of its current period, as the author chose for stage 3. For the reader, the
claim "rules as data" reaches the workflow: changing the tenant's retry rule changes when
Kura retries, with no code change, and the retries resume after a stop as exactly as the
first attempt does.

## Goals

1. A retry rule, tenant-wide and dated like the others, on `POST /rules`
   (`ledger:rules`): `{"fact": "retries", "days": [1, 3, 7], "from": day}`, the days after
   the first decline on which to try again, 0 to 10 of them, each 1 to 60, rising; in the
   rules' history. The rule in force on the day of the first decline is the one followed.
2. A declined amount is tried again, as a new attempt under a new key, on each listed day
   after its first decline, by the first run on or after that day; a paid answer ends
   the retries. A tenant with no retry rule retries nothing, as today.
3. When the last attempt the rule allows is declined, the customer is cancelled from the
   end of its last issued period, a cancellation recorded by `renewal` with the reason
   `payment-failed`, through the cancellation as it is (no service after the period it
   has, nothing more issued), unless it is already cancelled from that day or earlier.
   With no retry rule, nothing is cancelled, as today. `payment-failed` is a reason a
   caller may send too.
4. Each retry and its answer, and the cancellation, show in the customer's history; a
   declined amount stays owed on record (no write-off).
5. Changing the rule's days changes the days retried, with no code change (a test).
6. Resumable as before: a run stopped before each step and run again leaves the same
   ledger and one charge per attempt; a cancellation is recorded once.
7. The suite stays quick: the stop-anywhere tests use a shorter story, so `clojure -M:test`
   in CI takes under 10 minutes again (15 at `adec3e0`).
8. `-M:test` and `-M:test:pro` pass; README, walkthrough and ARCHITECTURE say how retries
   are set and what the last decline does.

## Not doing

- Suspending a customer until paid, leaving one past due, or a tenant choosing among
  these (the author chose cancellation for stage 3).
- Writing off the declined amount, dunning emails or any notice, smart retry timing.
- Retrying an attempt the gateway did not answer: that is asked again under its own key
  on every run, as now, and is not a decline.

## Open question for the author

When the retry days count from. Recommended: from the first decline, so the rule reads as
the whole schedule at once (`[1, 3, 7]` is one day, three days and a week after it). The
alternative, each from the previous attempt, makes `[1, 3, 7]` mean days 1, 4 and 11.

## Means (drawn from the prototype, 2026-12-14; agreed by the author the same day)

The prototype is built with its tests (217 tests, 0 failures on Local, the suite in 48
seconds, down from about 7 minutes: the stop-anywhere tests now run on the days something
happens, not every day). With `[1, 3, 7]`, a payment declined on 31 January was tried on 1,
3 and 7 February, and on the 7th, declined again, the customer was cancelled from 15
February, the end of its last issued period, by `renewal` for `payment-failed`; nothing
was issued after. `[2]` gives 2 February instead, `[]` cancels at the first decline, a paid
retry ends the retries. Stopped before each step of a run with retries and run again: the
same attempts, one cancellation.

The renewal workflow, as data; new: `give-up` and `cancel`.

```mermaid
flowchart LR
  F["find-next"] -->|"due"| I["issue"]
  F -->|"not-due"| C["collect-next"]
  I -->|"issued"| F
  I -->|"nothing-to-settle"| C
  C -->|"none"| D(["done"])
  C -->|"new: a first attempt, or a retry whose day has come"| R["record-attempt"]
  C -->|"pending"| G["charge"]
  C -->|"give-up: the rule's last attempt declined"| X["cancel"]
  X -->|"cancelled"| C
  R -->|"recorded"| G
  G -->|"answered"| A["record-answer"]
  G -->|"no-answer"| D
  A -->|"recorded"| C
```

Parts and their one purpose each (changed only; nothing new):

- `kura.core.collection` (changed): decide the next step for each amount due from its
  attempts and the retry rule in force on its first decline (`step-for`, pure), and the
  `cancel` action, which records the cancellation through `core/record!`. It reads the
  customer's history only when giving up, to leave alone a cancellation for a failed
  payment that was made and withdrawn.
- `port/Fact` (changed): the retry rule `{:fact :retries :days [...] :from}`, and the reason
  `:payment-failed`.
- `kura.adapter.datomic` (changed): the retry rule stored as an edn string, one value the
  rule corrects whole, read by its idents; attempts read in the order recorded (their keys
  are random, so the key no longer orders them) with the day each was answered.

Under review:

- The days are stored as a string, not as a list of numbers: a list would need its old
  values retracted on a correction. Reads back as the vector sent.
- Which rule a payment follows: the one in force on the day of its first decline, as known
  now (goal 1). So a rule taking effect after the first decline does not change that
  payment's schedule, but a correction of the rule in force (the same `from`) does.

## As built

As drawn.

## Evidence (run by this session, 2026-12-14)

- `clojure -M:test`: 217 tests, 3045 assertions, 0 failures, in 48 seconds (about 7
  minutes before; CI took 15 at `adec3e0`). `clojure -M:test:pro`: 217 tests, 3084
  assertions, 0 failures, in 205 seconds (about 20 minutes before).
- `kura.renewal-test`: retries on the rule's days and the cancellation from 15 February
  (goals 1 to 4); `[2]` and `[]` (goal 5); a paid retry; a withdrawn cancellation not made
  again; stopped before each step of a run with retries, the same attempts, one charge per
  paid attempt and one cancellation (goal 6). The stop-anywhere tests on sparse days
  (goal 7).
- HTTP: a retry rule and its correction in the rules' history; days falling, repeated, 0,
  61, eleven of them or not a list are 400; `payment-failed` is a reason a caller may send.
- Live, `-M:pro:serve` on `pro-kept`: a retry rule recorded for hazel, a falling one 400,
  the rules' history (walkthrough, "Retries").
- Docs: README ("Retries, and the last decline"), walkthrough, ARCHITECTURE ("Retries, and
  the last decline"), PRODUCT (decision record).

## Not checked

- A decline in the live service: the dev gateway pays everything (tests only).
- CI's time for this change: to be seen when it is pushed.
