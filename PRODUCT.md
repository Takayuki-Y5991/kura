# Kura

Status: stage 1 (the MVP) met its exit on 2026-12-05. Stage 2 has its storage, tenants
with a database each, authentication by an OAuth 2.0 access token that names one tenant,
and every route the billing cycle needs: rules, sign-up, later facts, what is owed,
issuing (issues 15 to 23, 2026-12-11 to 2026-12-13, each accepted by the author). What
is left of stage 2 is under "Stage 2 exit"; condition 3 was met in issue 26 (2026-12-13,
accepted by the author on 2026-12-13) and condition 4 was walked on 2026-12-13 (accepted by the author): all four conditions of the stage 2 exit are met.
Stage 3, the last of the stages planned, met its exit on 2026-12-14 (each issue accepted
by the author; see "Stage 3", "Exit met"). On 2026-12-15 the author chose to start no
stage 4 and to wrap the project up as a finished piece: the candidates left below are not
planned. With the remaining risks in front of them (PLAN.md of the wrap-up), the author
judged it presentable on 2026-12-15.
Items marked [hypothesis] are guesses, not decisions. Verdicts on past hypotheses name
the namespaces of their time (`kura.owed` and `kura.ledger` are now `kura.core.owed`
and `kura.adapter.datomic`).

## Theme

A subscription billing ledger in which every fact is immutable and dated twice (when
it took effect, and when we recorded it), the price plans and tax rates are stored as
data, and every invoice line can explain how it was produced.

In one sentence: "Ask what a customer should have been charged for any period, as we
knew it on any date, and get the reasoning with the answer."

## Purpose and audience (and who it is not for)

- The author, as a learner: reach working fluency in the things Clojure does
  unusually well (immutable facts, time-travel queries, rules as data, REPL-driven
  development).
- An engineer reading the repository as a portfolio piece: see, from the code, tests
  and documents together, why this design suits Clojure and what trade-offs were
  made. It is a proof of ability; being judged from the README alone in ten minutes
  is not a requirement (author, 2026-12-05).

Not for: real billing, payment processing, tax compliance. The pricing and tax rules
in it are worked examples.

## Stages

1. Core ledger (the MVP below): the billing engine as a library with tests and a demo.
2. Service: an HTTP API with multiple tenants and authentication, so it stands as a
   small billing SaaS.
3. Product surface: browser view, renewal and payment-retry workflows.

The complexity is meant to come from the billing domain itself (mid-cycle changes,
backdated corrections, proration, discounts, rule changes over time), because
that is where Clojure has something to show. The service shell in stage 2 is
ordinary web work and is kept thin.

## MVP exit (conditions for calling it presentable)

1. Sign-ups, plan changes, cancellations and corrections are recorded as immutable
   facts, each with an effective time and a recorded time.
2. A query returns what a customer owes for a period "as known on date Y". A test
   shows that a backdated plan change alters today's answer for last month and yields
   an adjustment line, while the "as known before the correction" answer still equals
   the original invoice.
3. Price plans and the consumption tax rate are stored as data with their own
   effective dates. A test shows that changing the rule data changes the result with
   no code change, and that a past period still uses the rule in force then.
4. Every invoice line can return a trace listing the facts and rules that produced it.
5. Property-based tests hold for the ledger invariants (for example: lines sum to the
   total; original invoice plus adjustments equals the recomputed invoice).
6. Minimum safety and operations: customers are synthetic and no personal data or
   secrets are in the repository; tests and the demo run in memory (agreed 2026-12-05); a
   persistent ledger is Datomic Pro behind one transactor (chosen in issue 15, 2026-12-11,
   replacing the earlier "one Datomic Local directory"). No export and
   re-import is built: the data is synthetic and regenerated from seeds, and from
   stage 2 backup and restore are the storage's own (Datomic's), not hand-built.
7. A clean clone runs the tests and a demo with one command each, and the README
   walks through the design decisions.

## Stage 2 exit (conditions for calling it a small billing service)

Agreed with the author on 2026-12-13, after an inventory of what the documents and the
`shortcut:` comments leave open. Until then stage 2 had no exit, and a service can gain
routes without end.

1. An operator can create a tenant without touching the code: one command or one
   request, refused for a name that breaks the rule, harmless when repeated. Met on
   2026-12-13 in issue 25, as built (`clojure -M:tenant <name>`, on the lasting store
   of `config/pro-kept.edn`); accepted by the author on 2026-12-13.
2. Every write keeps who made it: the caller the access token names is on record with
   each recorded fact, rule and issue, and can be read back with it. Every request
   leaves one log line (who, what, the answer's status), with no token and no secret
   in it. Met on 2026-12-13 in issue 24, as built; accepted by the author on 2026-12-13.
3. How the service is placed is written down and what it needs is built: TLS ends at a
   proxy in front of it; one Kura process per store; the production storage and its
   backup and restore are named, and the Pro adapter takes that storage's address from
   the configuration, not only the dev transactor's. With this, the two secret-handling
   limits left from issue 17 are fixed (a password with `&` or `#`; a password printed
   in another form than `password=`). Open from issue 25: what production runs, the
   service (`kura.system/-main`), the operator's command (`kura.new-tenant`) and the
   reading of the configuration, lives in `demo/` beside the tests' fixture; it moves to
   `src/` with this condition. Met on 2026-12-13 in issue 26, as built; accepted
   by the author. "Running Kura" in README.md says how the service sits; the Pro adapter
   takes the storage's whole address (`:uri`); `kura.service` and `kura.new-tenant` are in
   `src/`, run with `-M:pro:service` and `-M:pro:tenant`; a sample production
   configuration is `config/production.sample.edn`. Caveats: PostgreSQL storage was named
   and its address configurable, but not yet run with Kura (run since issue 27,
   2026-12-13); a password the dev address cannot carry is refused at start,
   while with `:uri` its encoding is the operator's; hiding secrets has known holes
   (logging through `java.util.logging`, a cut-off piece of a secret, a very short
   secret), listed in ARCHITECTURE.md.
4. The whole cycle is walked once on the configuration nearest to production that this
   machine offers (`clojure -M:serve:pro`, the dev Hydra): create a tenant, record its
   rules, sign a customer up, ask what is owed, issue, correct a past fact, issue the
   adjustment, and read who did each. Run and read by the assistant itself, not only
   reported by an agent. Walked on 2026-12-13 on `config/pro-kept.edn` (the kept store on
   the dev transactor, `-M:pro:serve`) with the dev Hydra, and accepted by the
   author: a token for a tenant not yet created is answered 403; the `tenant` command
   creates it (exit 0; again, exit 0; a bad name, exit 1) and the running service then
   answers; three clients, one per duty, record the rules (pricing), sign a customer up
   from ten days ago (backend) and issue (billing): 3,410 yen; a plan change from five
   days ago is recorded and the adjustment issued: 2,860 yen (6,270 as known now less
   3,410 issued), then 409, nothing left; a caller without the scope is 403 for rules and
   for issuing; `owed` names who recorded each price, the tax rate, each plan change and
   each issue; after the service restarts the period is still settled (0 owed); the
   request log's 15 lines name tenant, caller and status and hold no token or secret.
   Not walked: a second tenant's token against this one's customer (covered by tests
   only), PostgreSQL storage (run since, in issue 27), the production sample configuration
   with a real issuer.

Not in stage 2, each its own issue if it is ever wanted: reading back (customers,
rules, what was issued) and an OpenAPI document; a `Location` header; idempotency keys
beyond the sign-up; more than one Kura process on a store; guarding gaps between
periods (an anchor day per customer was done on 2026-12-14); a time zone other than UTC for the service's day;
tuning the tenant existence check and the scan for the last recorded date; an issuer
other than the dev Hydra, including one that writes scopes as a list; Docker Desktop,
macOS and Windows.

## Stage 3 (agreed with the author on 2026-12-14)

Started by the author on 2026-12-14. The purpose, the riskiest hypothesis, the exit and
the order were agreed on 2026-12-14; the four choices marked "author" were made the same
day.

Purpose. The billing cycle runs without a caller asking for each step: when a
customer's month ends, Kura renews it, collects the charge from a payment port, and
retries a declined payment on a schedule that is data, then settles the customer as the
tenant's terms say. A tenant's operator sees a customer's account in a browser. For the
learner, the Clojure to show is a workflow defined as data, resumable after a crash
from facts in the ledger, and code shared between the server and the browser (`.cljc`).

Still not for: real payment processing. Payments go to a payment port whose only
adapter is a simulated gateway that answers as a test scripts it (author: not a real
provider's test mode, so no external service, no key, no test depending on a network).

Riskiest hypothesis [hypothesis]: that a renewal and retry workflow can be data (states,
transitions, the retry schedule) and still be resumed exactly after the process dies at
any step: no period issued twice, no charge attempted twice, none skipped. If resuming
needs per-step code beside the data, the workflow stays code and the claim "workflows
as data" is weaker. How to check: kill the process between each pair of steps in a test
and restart it on the same store; compare the ledger with an uninterrupted run.

Exit draft:

1. Renewal: on a customer's period end (by its anchor day), the service issues the next
   period with no request, once, on the service's own clock; a tenant that issues by hand
   today keeps doing so (author: renewal is a tenant's choice, off unless set).
2. Collection: an issued charge (less credit applied) is collected through the payment
   port; each attempt and its outcome is a fact with its two dates, shown in the
   customer's history, and a key per attempt keeps a resumed attempt from charging twice.
3. Retry: the retry schedule is tenant data (for example days 1, 3 and 7 after a
   decline); changing it changes the schedule with no code change. After the last
   decline the customer is cancelled at the period's end, with Kura's cancellation as it
   is (author: not suspended until paid, not left past due, not a tenant's choice).
4. Resumable: the process killed at any step and restarted resumes as in the riskiest
   hypothesis's check, in a test.
5. Browser view: an operator of a tenant reads a customer's owed with its reasons and
   its history in a ClojureScript page that runs the core's pure code (`month-end`, the
   invoice) from the same `.cljc` source the server runs, checked by one test run on
   both (author: a tenant's operator, reading only, signed in through the dev Hydra;
   writes stay on the API; not the end customer).

Order: the riskiest first, so the workflow (1 to 4) before the browser (5), as the
issue candidates below list it.

Exit met (2026-12-14, each issue accepted by the author; written up on 2026-12-15):

1. Renewal: `218dc16`. A tenant turns it on with a rule on `POST /rules`; the schedule
   issues each customer's next month on its anchor day, once, at start and hourly.
2. Collection: `adec3e0`. Every amount issued as a charge while renewal is on is
   collected through `port/Payments`; each attempt and its answer are in the history,
   under a key recorded before the gateway is asked.
3. Retry: `7048809`. The days are a rule (`[1, 3, 7]`, counted from the first decline);
   after the last decline the customer is cancelled from the end of its last issued
   period, for `payment-failed`.
4. Resumable: the renewal, collection and retries were stopped before each of their
   steps in turn, the charge's answer not yet recorded included, and run again on the
   same store: the same ledger as a run never stopped (`kura.renewal-test`).
5. Browser view: `d708801`. The operator's read-only page; `kura.core.owed` and
   `kura.core.calendar` are `.cljc`, the same tests on the JVM and on Node, and the page
   works out the invoice again and shows that it agrees.

Verdict on the riskiest hypothesis: held. The workflow is a value (`kura.core.renewal`),
the engine keeps no state, and resuming needed no code per step: each action reads where
things stand from the ledger. What it needed beside the data was one rule for any step
that talks to the outside: a key per attempt, recorded before the call, which the port
answers as the first time. How it was checked differs from the plan: a run was stopped
between steps inside one process (a budget), not by killing the process. A kill inside a
step is covered by Datomic's transaction being whole, by reasoning, not by a test.

What stays open after stage 3:

- The simulated gateway keeps its keys in memory, so after a real restart an attempt
  left unanswered would be charged again; a real gateway keeps them (ARCHITECTURE.md,
  "Collection").
- A retry rule that takes effect after a first decline does not apply to that payment;
  a correction of the rule in force does.
- One Kura process per store, renewal hourly, and nothing tells anyone that a month was
  issued, collected or cancelled. A declined amount stays due: no write-off, no
  suspension.
- The operator's page: the dev sign-in only, one customer by its id, and a visual
  design the author found poor (deferred, candidate 7).

## Riskiest hypothesis

The first one is settled. The worry was that this would be ordinary record-keeping in
an unusual language. The design answers it: facts and rules share one database, so
an invoice as issued on any date is reproduced from one database value with no time
condition in any query (scenarios S2 and S7, covered by tests).

The second one, settled by issue 6: that rule logic can be data too. Before it, only
rule parameters (prices, tax rates) were data; how to prorate, how to round and which
date selects a price were code. If expressing those as data produces a private programming language nobody can
read, "rules as data" stays at parameters and the project's second claim is weaker.

- How to check: express two real variations as data (daily proration versus none;
  price applies at renewal versus immediately) and see whether the rule data stays
  readable beside the equivalent code.
- What changes with the result: if it does not, keep logic in code, select between
  named strategies by data, and say so plainly in the README.

Verdict (agreed by the author, issue 6, 2026-12-05). The check used
two other variations, rounding and tax-inclusive prices, because the two above were
dropped (see PLAN.md). One price and the rounding rule, as recorded:

```clojure
{:price/plan :basic :price/monthly-yen 1000 :price/tax-treatment :inclusive
 :price/effective-from #inst "2026-11-01"}
{:rounding/mode :down :rounding/tax-level :per-invoice
 :rounding/effective-from #inst "2026-11-01"}
```

The lines of `kura.owed` they select between:

```clojure
(def ^:private modes
  {:half-up RoundingMode/HALF_UP :half-even RoundingMode/HALF_EVEN
   :down RoundingMode/DOWN :up RoundingMode/UP})

exact-tax #(/ (* (:amount %) percent) (if (inclusive? %) (+ 100 percent) 100))
tax-on (fn [lines] (case (:tax-level rounding)
                     :per-line (reduce + (map (comp round exact-tax) lines))
                     :per-invoice (round (reduce + (map exact-tax lines)))))
```

- Became data: which named strategy applies (one of four rounding modes, one of two
  tax levels, and per price one of two tax treatments), each with its own effective
  date and full history. A past period keeps the choice of its time, and an invoice
  as known on any date reproduces (covered by tests and generated stories).
- Stayed code: the formulas. Carving tax out of a price, when tax is rounded, and the
  rounding itself (Java's `RoundingMode`). A fifth way to round or a different tax
  formula still needs a code change.
- So the hypothesis did not hold in its strong form: rule logic did not become data.
  What holds is "strategies in code, chosen by data", and the rule data reads as
  plainly as a price. Per the line above, keep logic in code and say so in the README.

The third one [hypothesis, agreed as the thing to check on 2026-12-05]: that the design
survives money that carries across periods. So far a period's invoice depends on that
period alone, which is why one database value and one pure function reproduce it. A
carried credit makes what is due in one period depend on how earlier periods were
settled, and a later correction can reach back into a credit already spent.

- How to check: build carried credit (issue 7) and see whether "as known on any date"
  and the trace still come from one database value and pure functions, with no
  stored running balance to keep in step.
- What changes with the result: if a stored balance or a time condition in a query
  turns out to be needed, say so in ARCHITECTURE.md and treat credit as its own
  small ledger of entries instead of a derived figure.

Verdict (agreed by the author, issue 7, 2026-12-05). Held as built. Credit is
read off issued facts (`:issued/settled-as`, `:issued/credit-applied`) by one new
reader, `ledger/credits`, from the same database value as everything else; the
balance, credit applied and amount due are computed by `owed/adjustment`, a pure
function. No balance is stored, no entity was added, and no query has a time
condition (recorded time is only read, to report when each entry was recorded). Tests show the balance and amount due as known on earlier dates reproducing
after later credits, uses and a correction to a spent credit, and `:because` naming
each credit entry with its period, recording date and the issued fact behind it.
What weakens it:

- A period's adjustment now needs the customer's credit entries from every period,
  not that period alone. Reproduction still holds, but the input grows with the
  customer's history.
- The amount due is not additive across periods asked on one date: until one is
  issued, two open periods each see the whole balance. Only issuing records a use
  (as agreed: the amount due is a record only once issued).
- The trace stops at the issued fact. It does not name the policy or the reasons
  that made a credit, because issued facts keep no reasons (the next candidate).
- The balance is only as right as the `:issued/credit-applied` written by whoever
  issues; nothing checks it on write, so a wrong figure can drive it below zero.

The fourth one [hypothesis, agreed as the thing to check on 2026-12-05]: that an issued
invoice can keep its explanation without copying it. Today an issued fact holds three
numbers; the lines and reasons exist only while the invoice is being computed. The
claim "every invoice line can explain itself" must hold for what was actually issued,
after the facts and rules behind it have been corrected, and after the calculation
code has changed.

- How to check: store each issued line with references to the facts and rules that
  produced it, and read the explanation back as of the moment of issue (issue 8). See
  whether it reads back exactly after a later correction.
- What changes with the result: if references are not enough (a reason with no
  entity behind it, or a read that needs a time condition per line), copy the reasons
  into the issued fact as values and say in ARCHITECTURE.md what is duplicated.

Verdict (agreed by the author, issue 8, 2026-12-05). Held as built.
References were enough for every fact and rule: each issued line points at its plan
change and price, and the issued fact at its tax rate, rounding rule and policy.
`ledger/issued` reads them back by running the existing readers on the database value
as of the issuing transaction (`d/as-of` on the value it was given, which works when
that value is itself as known on a date) and picking by id. No query gained a time
condition. Values were needed only for what was computed (the amounts, and each line's
plan, days and amount) and for the one reason with no entity, the default rounding: the
mode and tax level used are always written. A test corrects a plan change and a price
after issue; the issued fact reads back its lines and reasons as issued, today and as
known in between, while today's invoice differs. A credit entry's id leads to the issued
fact that made it, and from there to its policy and lines as they stood. What weakens it:

- Read cost: every issued fact runs three to five whole-table readers on its own
  as-of value. The full test run went from 6 to about 8 seconds. Pulling the referenced
  entities directly is the fix if it grows.
- A stale adjustment: `issue!` records what it is given. If something was recorded
  between computing and issuing, the reasons read back as they stood at issue, not as
  they were used. Closed only when computing and issuing become one step in the port.
- The explanation is read through today's readers. The facts are as issued, but their
  shape (keys such as `:recorded`) is whatever the reader code produces now.
- Line order is not stored. It is restored by sorting on each plan change's effective
  date as of issue, which holds because two lines never start on the same day.
- The earlier issued amounts and credit entries behind an adjustment are not part of
  the read-back; a caller gets them by reading the period as of the issuing transaction.

The fifth one [hypothesis, agreed as the thing to check on 2026-12-05]: that a reader
gets it in ten minutes. The four above were about whether the design works. The
product's purpose is that an engineer reading the repository understands why this
design suits Clojure and what was traded away, and nothing has tested that yet: the
repository has no README and no demo.

- How to check: write the README and the one-command demo (MVP exit 7), then have a
  reader with no context (the author after a break, and a fresh AI session as a cheap
  first pass) read for ten minutes and restate the design decisions and trade-offs.
- What changes with the result: what the reader could not restate is cut or moved up;
  if the code itself is what confuses, that part is restructured before stage 2.

Verdict (issue 11, decided by the author on 2026-12-05). Not held as stated, and the
bar is withdrawn. Two readers with no context (fresh AI sessions) each restated the
central idea, the billing model and the difference between a correction and a new
rule after one reading of the README; the one who did not know Datomic needed 12 to
15 minutes, not ten, and kept the later design decisions only as titles. The author
decided that this is a portfolio, a proof of ability, and that being judged from the
README alone in ten minutes is not a requirement: the README is an honest entry
point and the repository is the evidence. The author did not do the timed reading.

The sixth one [hypothesis, agreed as the thing to check on 2026-12-05]: that the ledger
can be put behind a port stated in domain terms, with nothing of Datomic showing
through. Today callers hand Datomic transaction data to `record!`, corrections name
entity ids, and each caller composes the question itself. Stage 2 puts an HTTP API on
top; if the port cannot hide storage, the API inherits Datomic's shapes.

- How to check: define the port (issue 12), move every test and the demo onto it, and
  see whether any Datomic concept (entity id, transaction data, transaction time)
  still has to cross it, and whether the open write-side critical points can be
  refused at the port without the pure core learning about storage.
- What changes with the result: whatever must leak is named in ARCHITECTURE.md as
  part of the port on purpose, and the HTTP API is designed around it.

Verdict (agreed by the author, issue 12, 2026-12-05). Held, with two things
crossing on purpose. Every test and the demo now ask with `core/owed-as-known`, write
facts as maps in billing terms, correct by natural key and issue with `core/issue!`; only
`kura.adapter.datomic` requires Datomic, and a test enforces it. What still crosses:

- Entity ids, as opaque `:id` values in what is read back (the reasons under `:because`,
  issued facts, credit entries). Callers compare them; none supplies one.
- The recorded date, an argument of every write and the `known-on` of every read. It is
  the domain's own second time axis, but its rule (in increasing order, never after today)
  is Datomic's transaction time showing through; the port now states and refuses it.
- One more Datomic behaviour had to be absorbed: as of an instant, Datomic Local keeps only
  the first of several transactions stamped with it, so "as known on a date" missed later
  recordings that day until the adapter asked as of the day's last moment.

The write-side critical points were closed at the port, and `kura.core.owed` changed only
its name: unknown choices and fact shapes are refused by Malli, a stale adjustment cannot be
issued because `issue!` computes it, a cancellation that would empty an issued period is
refused, and recorded dates out of order or in the future are refused with a plain message.
What weakens it:

- The port grew a fourth read (`issued-periods`) for one check; each check also reads the
  customer's whole knowledge, so a write costs several queries.
- Checks run before the transaction, not inside it: two writers could race past them. Fine
  for one local user; stage 2 needs them inside the transaction.
- Each fact is checked against what was recorded before its list, not earlier facts in it,
  and the cancellation check refuses even when a later sign-up keeps the period whole.
- Not checked: that a plan has a price, or that a moved plan change stays on its side of a
  cancellation.

The seventh one [hypothesis, agreed as the thing to check on 2026-12-05]: that "the
rules in force on the first day of the period apply to the whole period" survives the
remaining scenarios. Prices, the tax rate and rounding are all chosen that way today,
and it is what keeps an invoice a function of one date. A tax rate that changes
mid-period (S4) and a discount that expires mid-period (S8) are the two cases that
could force a period to be split.

- How to check: decide and build S4, then S8 (issues 13 and 14), and see whether
  either needs more than one rule of a kind inside a period.
- What changes with the result: if a period must be split, the invoice gains
  segments by rule as well as by plan change, and ARCHITECTURE.md says which rules
  split a period and which do not.
- Verdict (issue 14, read and accepted by the author on 2026-12-08): holds. Neither S4 nor
  S8 needed a period to be split. The tax rate and the discount are both chosen on the
  period's first day, like prices and rounding, so an invoice is still a function of
  one date and the only segments inside a period are those of plan changes; `adjustment`
  did not change. The price of not splitting is that a rule changing mid-period waits
  for the next period: a tax rate effective on the 16th applies from the next period,
  and a discount counts only through the periods whose first day it covers. For
  discounts that price is paid by counting periods and discounts from the same day,
  the contract date: with calendar-month periods, a customer who signs up on
  15 October with "one month free" (15 October to 15 November) would pay for 15 to 31
  October and get all of November free instead. What weakens it: both rules were
  decided to follow the first day, so the result shows the rule can be kept, not that
  billing forces it (Stripe, Chargebee and Recurly also discount whole invoices, but
  decide by the invoice's date, which is the same day only when paid in advance); a
  trial counted in days and a fixed-amount discount, the cases most likely to need a
  split, are not built; the generated stories start every period on the 1st, so
  periods counted from another contract day are checked by the hand-written tests
  only.

The eighth one [hypothesis, agreed as the thing to check on 2026-12-11]: that the port
holds: a second storage needs no change in `kura.core`, `kura.core.owed` or
`kura.port`. Stage 2 runs on production storage, not on Datomic Local in memory. If the
core has to change to move, the port of issue 12 did not hide storage after all.

- How to check: choose the storage and run `test/integration` a second time, unchanged,
  against it (issue 15); list everything that changed outside the adapters, with why.
- What changes with the result: whatever had to change in the core is named in
  ARCHITECTURE.md as storage showing through, and the port is fixed before the HTTP
  API is built on it.

Verdict (issue 15, read and accepted by the author on 2026-12-11). Held, for a second
Datomic API. `kura.core`, `kura.core.owed` and `kura.port` did not change. The same 67
tests (1431 assertions) pass on Datomic Local in memory (`clojure -M:test`) and on
Datomic Pro through the peer API (`clojure -M:test:pro`), and the demo's answers are the
same after a restart and after backup and restore (`docker/durability.sh`). Inside the
adapters, four Datomic calls moved behind an `Api` protocol. What changed outside them:

- `deps.edn`: Integrant, and the `:pro` alias that adds the peer library, so the default
  classpath does without it.
- The boundary test: the second adapter may require Datomic.
- Every test file and the demo take their ledger from `kura.system` instead of
  `kura.adapter.datomic/fresh-ledger`, one line each, so that a configuration file can
  choose the storage.
- Wiring, new: Integrant and the two files in `config/`.

What weakens it:

- Both adapters are Datomic and share the schema, the readers and Datalog. This shows the
  port survives a second Datomic API, not a different kind of database.
- Pro differs from Local where no test looks: a refused transaction throws another
  exception type, and query results come back as a set, not a vector. Nothing depends on
  either today.
- Pro ran on dev storage, one transactor and one peer on one machine; on PostgreSQL
  storage too since issue 27. More than one peer is untried.

The ninth one [hypothesis, agreed as the thing to check on 2026-12-12]: that the core's
use cases are enough for an HTTP caller, that is, `kura.core`, `kura.core.owed` and
`kura.port` do not change when a service is put in front of them. The port of issue 12
was meant to be what an HTTP API is built on; if the HTTP layer has to reach past
`kura.core`, the use cases are not the API they were meant to be.

- How to check: answer the central question over one read-only route (issue 16), with
  the HTTP layer as an adapter that may require `kura.core` only, and list whatever had
  to change in the core, with the reason.
- What changes with the result: whatever the HTTP caller needed is added to `kura.core`
  as a use case, not reached through the port, and named here.

Verdict (issue 16, read and accepted by the author on 2026-12-12). Did not fully hold. One
question was missing: whether a customer is on record. `owed-as-known` answers a
customer nobody recorded with an empty invoice, the same as a customer with nothing to
bill in the period, so the route could not tell 404 from 200 without it.
`kura.core/on-record?` was added (a customer is on record when it has a plan change
known on the date, which a sign-up always gives). `kura.core.owed` and `kura.port` did
not change, and `kura.core` changed only by that addition. The route returns `owed-as-known` unchanged, with the figures of
the hand-computed test of `kura.slice-test`; the boundary test now keeps the HTTP
adapter off `kura.port` and the Datomic adapters. What weakens it:

- Only one read-only route was built. Writes (`record!`, `issue!`) are untested over
  HTTP; they need a clock, a rule for who may backdate, and the core's refusals mapped
  to statuses, and the refusals today are only messages.
- A request reads the customer's knowledge twice, once per question; reading once would
  change what `owed-as-known` returns.
- The JSON form had to drop entity ids, so the ids that cross the port on purpose
  (issue 12) stop at the HTTP adapter.

The tenth one [hypothesis, agreed as the thing to check on 2026-12-12]: that a database
per tenant costs the core nothing, that is, `kura.core.owed` and the `Ledger` protocol do
not change, and `kura.core` changes at most by taking the ledger it is given. If tenants
had to reach the billing rules or the queries, the decision of 2026-12-12 would not keep
its promise that no query carries a tenant condition.

- How to check: give each tenant a database of its own (issue 17), name the tenant in
  the route, answer two tenants with a customer `c1` each from their own ledger, and
  list whatever had to change outside the adapters, with the reason.
- What changes with the result: whatever the core had to gain is named here, and the
  boundary test keeps tenants out of the billing rules and the queries.

Verdict (issue 17, read and accepted by the author on 2026-12-12). Held for the
billing rules and the queries, not for `kura.core` as a whole. `kura.core.owed` and the
`Ledger` protocol did not change, and no query mentions a tenant; a test keeps the word
out of `kura.core.owed` and `kura.adapter.datomic`. Two dev tenants, each with a customer
`c1`, answer 0 and 5,280 for the same question, on Datomic Local and on Pro. What
changed outside the adapters, with why:

- `kura.core` gained two tenant use cases, `create-tenant!` and `ledger-of`, and the
  tenant name rule (`Tenant`). The HTTP adapter may reach storage only through the
  core, so turning a name into a ledger had to be a use case; and the name becomes part
  of a database name, so the core checks it for every caller.
- `kura.port` gained a second protocol, `Tenants` (`tenant-names`, `open`, `create!`),
  for the same reason: the core reaches storage only through the port.
- The customer id rule added one definition to `kura.port` (`Customer`, part of every
  fact shape with a `:customer`) and one name for it in `kura.core` (`Customer`), for
  the HTTP adapter, which reaches only the core.
- `kura.adapter.datomic` was split into what is common and a binding for each API, as
  put off in issue 15; it now holds every query and no Datomic require.
- Tests and the demo get a store from `kura.system/tenants`; `kura.system/ledger` is
  the tenant "default" in a new store, so the older tests did not change.

What weakens it:

- No authentication, so the separation rests on the path alone: anyone who can reach
  the service can name any tenant. Separate databases stop a forgotten query
  condition, not a caller asking for the wrong tenant.
- Two dev tenants on one transactor say nothing about hundreds: memory shared by every
  database, the cost of listing databases on each request, and the transactor's limits
  were not measured.
- The cost of a schema change per tenant was not exercised, because the schema did not
  change. How a change reaches every tenant's database is not chosen.

Result on that open point (issue 20, 2026-12-13; accepted by the author on 2026-12-13). The
first schema change, two attributes for a sign-up's idempotency key, reaches every
tenant's database when a store starts: each database lacking an attribute gets the whole
schema in one transaction recorded on the UTC day of the start, and one that has them
all gets none. What it cost: one function in `kura.adapter.datomic` (`up-to-date!`), a
call in each binding's start, and one query per tenant at every start. `kura.core.owed`,
`port/Fact` and the existing attributes did not change; the `Ledger` protocol gained two
operations for the key itself, not for the schema change. Checked on Local and Pro that
asserting the schema again changes nothing and that what was known before the day of
the upgrade reads the same, and on Pro with a database made by `docker/durability.sh`
before the change: same answers to 32 questions, then a sign-up under a key, sent twice,
one customer. What weakens it: only additions are covered; a tenant created by an older
process after a newer one started waits for the next start; one query per tenant at
start was not measured for hundreds.

The eleventh one [hypothesis, agreed as the thing to check on 2026-12-12]: that
authentication costs the core nothing, that is, `kura.core` changes at most by a function
that says whether a caller may read a tenant. If checking who calls had to reach the
billing rules, the port or the tenants, the edge would not be where the core's rules end.

- How to check: let a request prove who sent it with a credential that names one tenant
  (issue 18), answer another tenant's path with 403 before the tenant is looked up, and
  list whatever had to change outside the adapters, with the reason.
- What changes with the result: whatever the core had to gain is named here, and the
  boundary test keeps the token library at the edge.

Verdict (issue 18, accepted by the author on 2026-12-12). Held. `kura.core` gained one function,
`may-read?`: a caller whose credential names a tenant may read that tenant's ledger and no
other. It is a plain equality today; it is in the core because who may read which ledger
is a rule of the service, the place roles will go when writes come, and the HTTP adapter
asks it before `ledger-of`. `kura.core.owed`, `kura.port` (the `Ledger` and `Tenants`
protocols) and the Datomic adapters did not change, and every test of issue 17 passes
with only a token added to its requests. What changed outside the core, with why:

- `kura.adapter.jwt` is new: checking a token needs a library (Nimbus JOSE+JWT) and an
  outside issuer's keys, both edge concerns. It gives a tenant or nil and names no
  issuer; the boundary test keeps Nimbus in it alone.
- `kura.adapter.http` takes the verifier as a function and answers 401, 403 and 503; it
  requires neither Nimbus nor the token adapter, so it can be tested with tokens signed
  in the test.
- The configuration gained the verifier (issuer, audience, key set URL, timeout) and
  the tenant claim's name, held once in a key of its own; that key is a map only because
  `kura.system/start` merges overrides into every key.
- Dev tooling outside the service: Ory Hydra in its own compose file and a token hook in
  `demo/`, because Hydra writes no claim from a client's metadata without one.
- The boundary test now reads `:import` as well as `:require`, since Nimbus is Java.

What weakens it:

- Read only, one credential for one tenant. Writes will need roles and operation
  scopes (who may record, who may backdate), which may ask more of the core than an
  equality.

`may-read?` and the 403 for another tenant's path were removed in issue 19 (author,
2026-12-12): the tenant now comes from the token alone and no path names one, so a
caller cannot ask for another tenant, and there is nothing left for `may-read?` to
compare. A good token whose tenant does not exist is 403 instead. The verdict above
stands for what was checked then.
- One issuer tried, Hydra, in dev, over plain HTTP, with RS256 and the token type
  `JWT`; a real identity provider writing the claim was not tried.
- A token cannot be revoked before it expires (an hour in the dev Hydra).

The twelfth one [hypothesis, agreed as the thing to check on 2026-12-12]: that operation
scopes cost the core no more than pure functions where `may-read?` was: "may this caller
record this fact today" is decided from the caller's scopes, the fact and today's date,
without reading the ledger, and `kura.core.owed`, `kura.port` and the Datomic adapters do
not change for it. If deciding who may backdate had to read the record (for example
"before the last issued period"), authorization would no longer sit beside the billing
rules but inside them.

- How to check: record facts over HTTP (issue 19) with two scopes, `ledger:write` and
  `ledger:backdate`, answer a caller without them with 403 before any storage call, and
  list whatever had to change outside the adapters, with the reason.
- What changes with the result: whatever the core had to gain is named here, and the
  boundary test keeps the clock and the scope names out of the places they do not
  belong.

Verdict (issue 19, accepted by the author on 2026-12-13). Held for the decision
itself. `kura.core` gained one function for it, `missing-scopes`: given the caller's
scopes, the fact and today, the scopes it lacks, `ledger:write` always and
`ledger:backdate` for a fact reaching before today. It reads no ledger, and the HTTP
adapter asks it before the tenant is looked up (a test counts no storage call).
`kura.core.owed`, the fact shapes, the schema and the Datomic adapters' readers and
writes did not change for scopes. `ledger:backdate` does not open issued periods: the
rules that protect them read the record and stay with the billing rules, answering 409
whatever the scopes. What changed outside the adapters, with why:

- `kura.core` gained what writes over HTTP need, besides the scope decision:
  `sign-up!` and `record-later!` (each refusing what is not the caller's to give: an
  id, a tenant-wide rule), `new-customer-id` and `CustomerId` (`cus_` + ULID, written by
  hand), and a namespaced kind on every refusal (`:kura/refusal`), which the HTTP
  adapter maps to 400, 404 or 409. The core takes today and the id generator as
  arguments and reads no clock.
- `kura.port` gained one operation, `Ledger/alone`, so that a check against the record
  and its write are one step (goal 8). That is not for scopes but for two writers at
  once; the author chose to put it behind the port (2026-12-13), and the Datomic
  adapter answers it with a lock per connection.
- `may-read?` is gone, not replaced: with the tenant taken from the token alone there is
  no other tenant to ask about.
- `kura.adapter.jwt` gives the scopes with the tenant; the dev Hydra writes them as one
  `scope` string (a configuration line, not code).

What weakens it:

- The decision is pure only because the check runs in a fixed order. A fact whose date
  does not read as one is judged "not backdated" and left to the shape check, which runs
  later, inside `core/record!`, after the tenant lookup. A caller lacking scopes gets
  403 before a malformed body gets 400.
- "Backdated" is a rule of the core, not of the record, and needed a choice the
  hypothesis did not name: a move counts when either its `:from` or its `:to` is
  before today (author, 2026-12-13).
- Only two scopes, given per client by the issuer; no roles, and nothing like "may
  backdate up to the last issued period", which would read the record and break the
  hypothesis.
- One issuer tried, Hydra in dev, which needed a setting to write `scope` as a string;
  an issuer that can write only a list (`scp`) grants nothing to Kura today.
- The service's day is UTC, so "before today" is judged in UTC, not in the caller's
  zone.
- [issue 20 follow-up; accepted by the author on 2026-12-13] For a
  sign-up under an `Idempotency-Key`, the backdate decision now waits for one read of the
  ledger: a sign-up already recorded under the key is answered as the first time without
  `ledger:backdate`, so whether the caller needs it depends on what is on record. The scope
  decision itself is still a pure function (`missing-scopes`, which leaves a keyed
  sign-up's backdate out, then `sign-up!` asks the full check once it has read the key);
  `ledger:write` is still decided before any storage call.

The thirteenth one [hypothesis, proposed for issue 21 on 2026-12-13]: that a second kind
of write costs only the edge: a route, a scope and a mapping of the core's refusals to
statuses. `core/issue!`, `kura.port` and the Datomic adapters do not change. If issuing
over HTTP needs a rule the core does not have (which periods may be issued), that rule
was missing from the core all along and is named as such, not counted as a cost of HTTP.

- How to check: issue over HTTP (issue 21) and list whatever had to change outside the
  HTTP adapter, with the reason.
- What changes with the result: a later write over HTTP (tenant-wide rules) is planned
  as an edge, or with the core's gaps looked for first.

Verdict (issue 21, accepted by the author on 2026-12-13). It held for
the port and storage, not for the core: the edge was not the only cost. `kura.port`, the
Datomic adapters, the schema, the fact shapes and `kura.core.owed` did not change. What
changed outside the HTTP adapter, with why:

- `kura.core` lacked a period rule. `issue!` took any `[start, end)` and kept what was
  issued by the period's first day, while a period's length does not enter its price:
  October and then 15 October to 15 November were 3,410 yen each, and a period of one
  day was priced as a month. Code that held the ledger was trusted not to do that; a
  request is not. `check-month!` now holds every period to one whole month from any day,
  and `issue!` checks it for every caller, since no test or demo issued anything else.
- `issue!` now reads the issued periods (`port/issued-periods`, an operation the port
  already had) inside its one step, to refuse a period that overlaps one already
  issued. An issued period's end is its first day plus one month, which is what let the
  schema stay as it was; a rule that allowed other lengths would need the stored end.
- `missing-scopes` takes the write, a fact or `:issue`, so one pure function still
  decides every scope, and the HTTP adapter names none. Its 403 message names the write.
- The issuing refusals already carried `:kura/refusal :conflict`; nothing was missing.

What weakens it:

- The rule closes the overlap, not the gap: which day billing starts is the caller's,
  and the ledger stores no billing day, so a customer signed up on the 29th to 31st
  drifts to the 28th after a short month and stays there.
- `owed` over HTTP was narrowed to the same one-month periods, which changed a read
  route of issue 16; one earlier test changed.
- One kind of write checked; tenant-wide rules, the next, may meet other gaps.

The fourteenth one [hypothesis, proposed for issue 22 on 2026-12-13]: that the core's fact
shapes were written for callers who were trusted, and that a request needs bounds they do
not state (a price below zero, a tax rate of 1,000 percent, a plan named anything). The
claim to check is that every such bound can be stated in the one place facts are already
checked (`port/Fact` and `core/record!`), so that the HTTP adapter gains a route and
nothing else. If a bound has to live at the edge, or the storage has to change, it is
named.

- How to check: record tenant-wide rules over HTTP (issue 22), try requests out of
  bounds against the code as it stood, and list whatever had to change outside the HTTP
  adapter, with the reason.
- What changes with the result: whether a later route can trust the core's shapes as
  its only check.

Verdict (issue 22, accepted by the author on 2026-12-13). The bounds
held in one place; the edge was not all that changed.

- Every bound fitted in `port/Fact` and is checked by `core/record!` for every caller:
  a plan name (`port/Plan`: a keyword without a namespace, 1 to 32 lowercase letters,
  digits and hyphens, starting with a letter), a price of 0 to 1,000,000,000 whole yen,
  a tax rate of 0 to 100 whole percent. The HTTP adapter checks none. Every existing
  test, the demo and the dev data already fitted. The storage did not change.
- What the shapes let through, found on the way by running the code as it stood: "a/b",
  "Pro", " x", "" and a name of 300 characters were each signed up as a plan through
  the routes of issue 19 (201), stored as keywords and shown back; a price of
  9,223,372,036,854,775,807 yen was recorded and `owed` then failed with a long
  overflow, a 500. The price's upper bound was not in the first list of bounds.
- What changed outside the HTTP adapter, with why:
  - `kura.core.owed`: an invoice that needs a price or a tax rate not in force on the
    period's first day failed with a NullPointerException, a 500. It now refuses with a
    message naming the rule, marked `:kura/refusal :conflict` (409), because only the
    invoice knows which plans get a line; the billing rules now know one convention of
    the service.
  - `kura.core`: which kinds of fact are rules (`rule-kinds`); `missing-scopes` gained a
    branch for `ledger:rules`; `record-rule!`; and `check-rule!` and `check-later!`, pure
    checks of a route's kind asked before the scopes, so a rule sent to the
    customer-fact route is 400, not a 403 for a scope that route never needs.
  - `kura.port`: the bounds above, in the fact shapes; no operation changed.

What weakens it:

- The bounds were found by trying things, not derived: the upper price bound came from
  an overflow nobody had listed. Other numbers have no upper bound but their arithmetic
  is bounded by these (a discount is 1 to 100 percent, days by the month).
- The shapes check one fact at a time: nothing says a plan that customers are on keeps
  a price, so a missing rule is found when asked, not when recorded.
- Issue 22 left a gap it did not name: a customer could be signed up on a plan with no
  price, and the 409 came only when someone asked `owed`. Issue 23 closed it as a check
  against the record, not a shape.
- One more kind of write checked; a list of rules read back, or rules with a scope per
  plan, would ask new questions.

## Scenarios

| Scenario | State |
|---|---|
| S1 backdated plan change | covered by test |
| S2 correction of a correction | covered by test |
| S3 future price change | covered by test |
| S4 tax rate changes mid-period | covered by test and generated stories |
| S5 cancellation at the end of the paid period (no reversal) | covered by test and generated stories |
| S6 usage reported late | not built: fixed-price plans only (author, 2026-12-08) |
| S7 reproduce an invoice as issued | covered by test |
| S8 trial or discount that expires, including "next month free" | covered by test and generated stories |
| S9 changes recorded out of order | covered by generated stories |
| S10 termination by the company for a policy violation, mid-period | covered by test and generated stories |

Prepaid adjustments (upgrade charged at once, downgrade refunded or carried per the
paid plan's policy) are covered by test since issue 4 on 2026-12-03.

## Issue candidates (in order; delete when done)

Stage 1 (the MVP) met all seven exit conditions on 2026-12-05. Release is the
author's decision.

1. Stage 2: HTTP API, tenants and authentication.
   Done in issue 15 (2026-12-11): the storage is chosen, and `test/integration` runs a
   second time against Datomic Pro in Docker (`clojure -M:test:pro`). In-memory
   Datomic Local stays the default for a clean clone and for CI (agreed 2026-12-05).
   Done in issue 16 (2026-12-12): one read-only route answers the central question as
   JSON, with the server in the same Integrant system (`clojure -M:serve`).
   Done in issue 17 (2026-12-12): a database per tenant, the tenant named in the path,
   two dev tenants. Done in issue 18 (2026-12-12; accepted by the author): authentication by an OAuth 2.0 access token whose
   tenant claim names one tenant, another tenant's path 403. Done in issue 19
   (2026-12-13; accepted by the author): writes of customer facts over HTTP (a
   sign-up under a `cus_` + ULID the server makes, plan changes, moves, cancellations,
   discounts and their corrections), the tenant from the token alone, the scopes
   `ledger:write` and `ledger:backdate`. Done in issue 20 (2026-12-13; accepted by the author on 2026-12-13):
   an idempotency key for the sign-up. Done in issue 21 (2026-12-13; accepted by the author): issuing over HTTP, a period being one month from any day, the scope
   `ledger:issue`. Done in issue 22 (2026-12-13; accepted by the author):
   tenant-wide rules over HTTP (price, tax rate, policy, rounding), the scope
   `ledger:rules`, the bounds in the fact shapes. Stage 2's routes are all done.
   Done in issue 24 (2026-12-13; accepted by the author): who made each
   write, from the token's `sub`, read back in `owed`; a request log.
   Done in issue 25 (2026-12-13; accepted by the author): an operator creates a
   tenant with a command, on a store that lasts (`config/pro-kept.edn`).
   Done in issue 26 (2026-12-13; accepted by the author): stage 2 exit 3, how
   the service is placed ("Running Kura"), the storage's address from the configuration,
   the two secret-handling limits, the entry points in `src/`.
   Done in issue 27 (2026-12-13; accepted by the author): Kura run on
   PostgreSQL storage in Docker (`docker/sql.yaml`, PostgreSQL 18.7, the JDBC driver
   42.7.11 under `:pro`): the suite, a kept store across restarts, backup and restore;
   the password rule on PostgreSQL (percent-encode once; a raw `#` refused at start).
   Stage 2 exit 4 was walked on 2026-12-13 (accepted by the author); the stage is met.
   The candidates below are not in stage 2 (see "Stage 2 exit").
2. Tune the tenant existence check (a listing per request, about 6 ms on Datomic Pro):
   keep the names for a short time or ask for one database. Not planned (2026-12-15).
3. Stage 3, first: renewal as a workflow defined as data, resumed exactly after a stop
   at any step (exit 1, and 4 for renewal). No collection yet. Built and accepted by the
   author on 2026-12-14.
4. Stage 3: the payment port with a simulated gateway, and collection (exit 2). Built and
   accepted by the author on 2026-12-14.
5. Stage 3: the retry schedule as tenant data, and cancellation at the period's end
   after the last decline (exit 3). Built and accepted by the author on
   2026-12-14.
6. Stage 3: the operator's read-only browser view in ClojureScript, sharing `.cljc`
   code with the server (exit 5). Built; structure and screen accepted by the author on
   2026-12-14.
7. The operator's page's visual design. The author checked the page in a browser on
   2026-12-14: it works, but the UI design is poor; deferred by the author. Done in the
   wrap-up (2026-12-15): restyled after Apple's design principles, then, as the author
   found the flow poor for a work tool, rebuilt around the customer: where the account
   stands, a statement of a row a month, one month's detail, the history filtered and
   linked, the customer and month in the URL (option A, within the API as it is; a
   customer list over a new route, option B, was not taken). Accepted by the author.

## Decision record

- Domain: subscription billing, agreed. The author has worked with billing, so can
  judge correctness; every reviewer recognises the problem; and it needs both
  distinctive Clojure patterns (immutable temporal facts, rules as data). Stocks were
  dropped because the author has no trading knowledge and could not verify the results.
- Scope: grows into a small billing SaaS in stages, on the author's wish to build a
  SaaS from scratch in Clojure. Multi-tenancy and the HTTP API wait for stage 2 so
  that the riskiest hypothesis is tested before any shell is built.
- Storage: Datomic, on the author's preference. Recorded time is Datomic's own
  transaction time; effective time is modelled as an ordinary attribute, because
  Datomic tracks only one time axis. Revisit after issue 1: if modelling effective
  time by hand makes the as-of query convoluted, try XTDB, which has both axes
  built in.
- Storage for stage 2, decided by the author on 2026-12-11: Datomic Pro through the peer
  API (option C in ARCHITECTURE.md), on dev storage first and on PostgreSQL later, moved
  there by Datomic's backup and restore. The transactor runs in Docker, built from the
  official zip. This names the storage-level backup the export decision below asked for.
- Integrant introduced early, by the author on 2026-12-11: in issue 15, when the second
  adapter appeared, not with the HTTP server. It only chooses and starts the storage from
  an edn file. The Datomic adapter is not split into common, Local and Pro parts until
  stage 2 wires the service.
- Billing model, from the author on 2026-12-03: plans are paid in advance, and
  proration is always by day. An upgrade is charged the difference at once; a
  downgrade gives a refund or a credit carried to the next invoice. A "no
  proration" option is not built.
- Credit, from the author on 2026-12-05: a subscription bills the next month's amount
  less any credit, so an overpayment is normally carried, not refunded. Refunds are
  avoided because the refund fee is a loss to the business; credit is never granted
  by hand; credit needs no expiry because it is used on the next invoice. The
  existing `:refund` policy choice stays as built and is not extended.
- Export and re-import dropped by the author on 2026-12-05: the ledger has no
  reversing or destructive operation, so there is nothing an import must undo.
  Note (2026-12-13): withdrawing a cancellation, below, is a reversing operation. It
  retracts datoms and Datomic keeps them in history, so nothing is destroyed; an export,
  were it taken up again, would have to carry withdrawals. The decision is not reopened.
  Assistant's note: immutability does not cover losing the storage itself; stage 1
  accepts that because every story regenerates from its seed, and stage 2 must name
  the storage-level backup when production storage is chosen.
- Cancellation, from the author on 2026-12-05: a customer may cancel on any day and
  keeps the service to the end of the paid period. The period is charged in full:
  no refund and no credit arise from a cancellation. A cancellation cannot be
  reversed (the product flow prevents cancelling by mistake); a customer who wants
  back signs up again. Since 2026-12-13 an operator's mistaken cancellation is withdrawn
  (below); a customer who wants back still signs up again.
- A cancellation is final for its customer id, decided by the author on 2026-12-13. A
  customer who returns signs up again and gets a new id, as with Stripe subscriptions; a
  plan change, or either day of a move, on or after a cancellation is refused (409), and
  so is a cancellation on or before a plan change of the customer. Until then a plan change
  dated on or after a cancellation read as a return, so a date correction across the
  cancellation's day started or stopped billing with no one meaning it; an operator's
  correction now never changes whether a customer is under contract. Records already
  stored with a plan change after a cancellation still read as a return; the invoice is
  unchanged. Rejected: a stored re-sign-up fact on the same id, which changes the stored
  shape. Known costs: a returning customer's history is split across two ids, and a
  mistaken cancellation could not be undone, until its withdrawal (below).
- A mistaken cancellation is withdrawn, decided by the author on 2026-12-13. The later
  fact `:cancellation-withdrawn {:customer :from}` names the cancellation by its natural
  key; the adapter retracts the cancellation's own datoms, so from then on it counts for
  nothing, the ledger as known before still has it, and an issued record keeps the
  cancellation it names. It needs `ledger:write`, and `ledger:backdate` when its day is
  before today; sent again it is 409, as a move sent again is. A wrong day is put right
  by withdrawing, then cancelling on the right day, as two writes; the two in one list
  are refused (409). No schema change, no new port operation. Rejected: a withdrawn mark
  on the cancellation, since every cancellation read needs an exclusion clause on an
  attribute older databases lack, and a cancellation recorded again on its day finds the
  marked one by its key; a withdrawal entity referring to the cancellation, the same
  exclusion on every read and two cancellations with one key once one is recorded again.
  Who withdrew it, and when, is stored on the retracting transaction; since 2026-12-13
  it is read through the customer's history (below).
- Two ways back, decided by the author on 2026-12-13: a withdrawal also serves a customer
  who changes their mind before any unbilled time has passed (no gap); a customer back
  after a gap signs up again under a new id, since a withdrawal would bill the gap
  (cancelled 20 October, back 5 December: November owed). Linking the old and new id is
  the caller's job; Kura stores no link. Rejected for now: a "previous id" on the sign-up,
  which changes the stored shape (add it when a caller needs it); a cancellation taking
  effect at period end, since a cancellation stays as decided: dated the day it is made,
  the paid period kept whole.
- A customer's history, decided by the author on 2026-12-13:
  `GET /customers/{id}/history` answers every write made about one customer, one entry
  per fact in the words of the writes (the fact kinds of `port/Fact`, plus `issued` with
  the period's first day, amounts, settlement and credit applied, no lines or reasons),
  `before` on a correction, a move or a withdrawal, `recorded`, and `recorded-by` when
  made by a caller. A customer never on record is 404 (its history is empty). One new
  port operation and one new `Api` call, read from Datomic's history database; no schema
  change, the stored shape and the other routes' answers unchanged. Rejected: one entry
  per transaction with its list of changes, which mirrors storage but over HTTP nearly
  always holds one fact, and for a list written by code would show only part of the
  write; one entry per attribute with its value before and after, which makes the
  schema's names a public contract and leaves the reader to reassemble facts, moves and
  withdrawals. A scope of its own, `ledger:audit`, granting nothing else and granted by
  no write scope: the history shows other callers' ids and the values a correction
  replaced, so it is narrow first and can be widened later, not the other way. Entries
  of one list are not marked; a correction that changes nothing has no entry; facts of
  one list come by kind, then by day. Not done: paging.
- The rules' history, agreed by the author on 2026-12-14: `GET /rules/history` answers
  every write of a tenant-wide rule, one entry per rule in the words of `POST /rules`,
  `before` on a correction, `recorded` and `recorded-by`, under `ledger:audit` as a
  customer's history. A tenant with no rule answers an empty list, not 404. The customer
  history's fold is shared; one new port operation; no schema change. Not done: filters,
  paging, the default rounding (not a write), a history of the tenant itself.
- The anchor day, decided by the author on 2026-12-14 after a survey of Stripe,
  Chargebee, Recurly, Lago and Netflix, which all bill a 29th to 31st customer on a short
  month's last day and return to the anchor day after: Kura does the same. The anchor
  is recorded (option A of the comparison), not derived from the sign-up each time
  (option B), because a move of the sign-up after an issue would otherwise shift it and
  leave the next period overlapping or off the schedule. It is recorded at the first
  issue (means Y), not at sign-up (X), so a move before any issue moves it with no rule
  in the adapter. Periods starting off the anchor's schedule stay one month by
  `plusMonths` (a), not refused (b), so a backend can restart a cycle on an upgrade, as
  Claude's plans are documented to, or bill by calendar month. Not done: choosing the
  anchor at sign-up, changing it after the first issue, Kura answering the next period.
- Renewal as a workflow defined as data, stage 3's first issue (2026-12-14). The author
  chose renewal as a tenant's choice, off unless set, turned on by a dated rule on
  `POST /rules` rather than a setting in the configuration (a restart to change, no record
  of who set it). Built: a workflow engine that keeps no state (`kura.core.workflow`),
  the renewal as a value of two steps whose actions read the ledger
  (`kura.core.renewal`), and a schedule in the service at start and hourly
  (`kura.adapter.schedule`); one new port operation (`customers`) and two attributes. The
  riskiest hypothesis of stage 3 holds for renewal: stopped before each step of a
  four-month run in turn and run again, the ledger was the same every time. It holds
  because no step but the issue writes, and the issue is one transaction; collection will
  call outside the ledger, so the next issue tests the hypothesis where it is harder.
  Not done: midnight exactly, more than one process, telling anyone a month was issued.
- Collection through a payment port, stage 3's second issue (2026-12-14). The author
  chose to collect every amount issued as a charge on a day renewal is on, whoever issued
  it, not only what renewal issued. Built: `port/Payments` with one adapter, a simulated
  gateway that keeps each key's first answer; four steps more in the renewal workflow, their
  actions in `kura.core.collection`; an attempt on record under a random key before the
  port is asked, its answer after, told in the customer's history as `collection` and
  `collected`. The riskiest hypothesis holds where it is harder: stopped before each step
  in turn, the one after the gateway charged included, and with a gateway failing before
  or after charging, every amount was charged once. It rests on the port's contract, a
  key answered as the first time, which a real gateway must keep. Not done: retries, a
  real gateway, refunds through the port.
- Retries as tenant data and cancellation after the last decline, stage 3's third issue
  (2026-12-14). The author chose the days to count from the first decline. A retry rule on
  `POST /rules` lists them; when its last attempt is declined, the customer is cancelled
  from the end of its last issued period for `payment-failed`. Changing the rule changes
  the days with no code change (exit 3). The stop-anywhere tests now run on the days
  something happens, which brought the suite from about 7 minutes to under one. Not done:
  write-off, notices, suspension or past due.
- The operator's read-only page, stage 3's last issue (2026-12-14; structure and screen
  accepted by the author). The author agreed the three recommendations: a sign-in through
  the dev Hydra with a dev-only login and consent app in `demo/` that accepts at once;
  ClojureScript as the one new dependency, nothing from npm; the money arithmetic in
  integers, since ClojureScript has no ratios. The operator's token carries `ledger:read`
  and `ledger:audit`, both reading scopes, since the history needs the second (the goal
  had said `ledger:read` alone). `kura.core.owed` and `kura.core.calendar` are `.cljc`,
  tested on the JVM and on Node; the page works out the invoice again from the server's
  reasons and shows that it agrees (exit 5). Not done: a customer list, a production
  sign-in, any write from the browser.
- Termination for a policy violation, added by the author on 2026-12-05 as a
  scenario: the company ends the subscription mid-period and the service stops that
  day. Confirmed by the author: it bills like a
  cancellation: the paid period is kept in full, no refund and no credit.
- Kept as they are, by the author on 2026-12-05: the default rounding stays a constant
  in code (the one exception to "absence has no business meaning"), and no single
  entry-point function is added before the port; the demo and tests compose the
  question themselves.
- Tax rate change mid-period (S4), decided by the author on 2026-12-05: the rate in
  force on the first day of a period applies to the whole period, as with prices. A
  period is not split.
- Discounts (S8), decided by the author on 2026-12-05: a percentage for one customer
  with a first and a last-plus-one day, counted from the contract date like the
  billing period; whole periods only; before tax; one at a time; never on a period
  already issued; a free period is issued as a record of zero.
- Fixed-price plans only, decided by the author on 2026-12-08: Kura is a subscription
  ledger with plans paid in advance, and usage-based (metered) pricing is not built.
  S6 is closed without being built. A proposal that followed Stripe (late usage kept
  but not billed, lateness judged once at the write) was drawn and withdrawn; it is
  in the history of PLAN.md at commit 2134a93 if metering is ever wanted.
- Tenants, decided by the author on 2026-12-12 after comparing the usual patterns
  (shared tables with a tenant column, a schema per tenant, a database per tenant):
  one Datomic database per tenant. A billing ledger must not show one company's
  invoices to another, and with separate databases a missing query condition cannot
  do that. Details and accepted costs in ARCHITECTURE.md.
- HTTP libraries, decided by the author on 2026-12-12 (issue 16): Ring with its Jetty
  adapter, and reitit's routing and Malli coercion modules. For JSON the assistant first
  proposed `clojure.data.json`, for having no dependencies; the author chose Cheshire,
  accepting the Jackson it brings.
- A customer not on record as known on the as-known date is answered with 404, decided by
  the author on 2026-12-12, rather than an invoice with no lines.
- Entity ids are not exposed over HTTP: proposed by the assistant and accepted by the author
  on 2026-12-12. They are opaque, no route takes one, and Datomic's can exceed what a
  JavaScript number holds exactly.
- Result values for refusals (railway-oriented programming, with the author's own
  dependency-free library railway-clj) are considered when they are needed, not
  before; decided by the author on 2026-12-12. The likely moment is writes over
  HTTP, where each kind of refusal needs its own status. Until then `kura.core`
  refuses by throwing `ex-info`. Issue 19 kept `ex-info` (below).
- Authentication comes after tenants (author, 2026-12-12). The author favours OIDC;
  the method is chosen when that issue starts.
- Authentication, decided by the author on 2026-12-12 (issue 18): the callers are
  machines, so Kura checks a credential on each request and keeps no session. OAuth 2.0
  client credentials; Kura is a resource server that checks a JWT access token against
  the issuer's published keys, with Nimbus JOSE+JWT. Ory Hydra in Docker is the dev
  issuer; Keycloak was not taken. Options and reasons in ARCHITECTURE.md under
  "Authentication".
- The tenant rides in one dedicated claim of the token, its name in the configuration
  (author, 2026-12-12, after a prototype that used the scope). A scope says what may be
  done, and Kura's contract must not bend to what the dev issuer emits without a hook.
  The dev Hydra writes the claim through a token hook in `demo/` and has its own compose
  file.
- After the prototype (author, 2026-12-12): a token naming no tenant or two is 401; RS256
  is fixed until an issuer needs another; an unknown path is 404 without a token; a key
  set that cannot be fetched is 503, and it is not fetched at start.
- The tenant is named in the path, `/tenants/{tenant}/...` (author, 2026-12-12), and
  since issue 18 the token's tenant must match it. Another tenant's path is 403, not
  404, with the same answer whether that tenant exists or not. Reversed in issue 19,
  below.
- The tenant comes from the token alone (author, 2026-12-12, for issue 19): no path names
  one, and `may-read?` and the 403 for another tenant's path are gone. A good token
  whose tenant does not exist is 403, the issuer's mistake. A caller that works on
  several tenants with one token, if one appears, gets routes of its own under
  `/tenants/{tenant}/`.
- The service's day is UTC (author, 2026-12-13): the recorded date of a write over HTTP
  is today in UTC by the server's clock, as the storage's day already was; no time
  zone is configured. Until 09:00 Tokyo time that is a Tokyo caller's yesterday.
- Two writers are kept apart behind the port (author, 2026-12-13): `Ledger/alone`, which
  the core asks for and the Datomic adapter answers with a lock per connection inside
  the process. Limit: one Kura process per store. The upgrade, when a second process
  comes, is a transaction function that refuses a stale basis, which needs Kura's code
  on the Pro transactor.
- Refusals stay `ex-info` (author, 2026-12-13, after the prototype of issue 19), with a
  namespaced kind, `:kura/refusal` (`:invalid`, `:not-found`, `:conflict`), which the
  HTTP adapter maps to 400, 404 and 409. Result values were not needed: the mapping is
  one table, and the core already refused by throwing. A move whose source is not on
  record is 409. A move is backdated when its `:from` or its `:to` is before today.
- No registry of tenants beyond Datomic's own list of databases (author, 2026-12-12). A
  catalogue database comes only when a tenant has settings.
- The tenant name rule, 2 to 32 lowercase letters, digits and hyphens, starting with a
  letter and not ending with a hyphen, with 400 for a name that breaks it: proposed by
  the assistant and accepted by the author on 2026-12-12, with a request to mind
  injection (audit in ARCHITECTURE.md under "Storage").
- Customer ids, decided by the author on 2026-12-12: a customer id is `cus_` followed by
  a ULID (26 characters, Crockford base32, uppercase), such as
  `cus_01ARZ3NDEKTSV4RRFFQ69G5FAV`, issued by the server, not chosen by the caller. The id
  is stored as it is, and time-ordered ids suit Datomic's sorted indexes, the same
  reasoning as Datomic's own squuid. Known property: a ULID reveals when it was made.
  Since issue 19 the server makes the id at sign-up and every HTTP route takes that
  form only (400 otherwise). The core keeps the looser rule for its own callers and
  stored data: 1 to 64 ASCII letters, digits, hyphens, underscores and dots, starting
  with a letter or digit (ARCHITECTURE.md under "Storage").
- The tenant existence check stays uncached: a listing of databases per request
  (author, 2026-12-12). Tuning it is an issue candidate for later.
- The party that is billed is called a customer, not an account (author, 2026-12-12,
  after weighing both). "Account" would collide with an accounting account in a
  ledger, a person's login account if people ever sign in (issue 18 authenticates
  machine callers only), and a tenant's own account.
  Stripe and Chargebee say customer; Recurly and Zuora say account because they have
  hierarchies of billing accounts, which Kura does not.
- A sign-up's idempotency key (issue 20, structure accepted by the author on
  2026-12-13): an optional `Idempotency-Key` header, 1 to 255 printable ASCII
  characters (400 otherwise). Sent again with the same plan and first day, the answer is
  the first one, 201 with the same id and recorded date; with other details, 409 and
  nothing recorded, compared with what was first sent, so a later plan correction does
  not make a late retry a 409. The key is stored on the customer entity, unique, so a
  key belongs to one tenant and Datomic itself refuses a second customer under it. The
  schema reaches every tenant's database at start. A retry already recorded needs no
  `ledger:backdate` (author, 2026-12-13). Keys for later facts and expiry are not done.
- Who made each write, and a request log (issue 24, the plan agreed by the author on
  2026-12-13; built, accepted by the author on 2026-12-13). The caller is the access token's `sub` claim,
  required, 1 to 255 printable ASCII characters; with the client credentials grant it
  is the client's id. It travels on the ledger value (`core/acting-as`, one more
  operation on `port/Ledger`), so no write changes its arguments; the alternative, one
  more argument on every write, meant about a hundred call sites each passing "nobody".
  Writes without a caller are allowed below HTTP: the tests, the demo and the dev data
  record no one, and show so. It is kept on the write's transaction (`:tx/by`) and read
  back in `owed` as `recorded-by`, where the facts already are, so a tenant can ask; the
  alternative, the store only, would leave the tenant unable to. The request log is
  JSON lines on standard output, written with Cheshire, already a dependency; no log
  library.
- No customer on a plan without a price (issue 23, chosen by the author on 2026-12-13
  over "any price on record": a plan with no price need not be usable). A sign-up or a
  plan change needs its plan's price in force on its first day, and a moved plan change
  on the day it moves to; otherwise 409, naming the plan and the day, and nothing is
  recorded. A price in the same list counts. Accepted by the author on 2026-12-13.
- Tenant-wide rules over HTTP (issue 22, author, 2026-12-13): one route, `POST /rules`,
  answering 200 like the customer-fact route, since a rule may be a correction. A scope
  of its own, `ledger:rules`, with `ledger:backdate` for a rule taking effect before
  today: a price corrected for a past day changes what every customer owes. The bounds
  are in the core's fact shapes, binding every caller: a plan name of 1 to 32 lowercase
  letters, digits and hyphens starting with a letter (sign-ups and plan changes too), a
  price of 0 to 1,000,000,000 whole yen a month, a tax rate of 0 to 100 whole percent. A
  missing price or tax rate is 409 on `owed` and on issuing, as a missing overpayment
  policy is, with a message naming the rule. Rules are not read back.
- Periods (issue 21, author, 2026-12-13): a period, for `owed` and for issuing, is one
  whole month from any day, its end the same day of the next month (31 January runs to
  28 February), else 400; a period that overlaps one already issued to the customer,
  other than the same period, is 409. Chosen over whole calendar months because the
  author's picture of a subscription is a month from the day of sign-up, which is also
  how ChatGPT Plus, Claude Pro and Stripe bill, on the same day each month (the author
  asked for this comparison on 2026-12-13). Thirty-day periods were rejected: prices
  are monthly. Issuing has a scope of its own, `ledger:issue`, and no idempotency key:
  a repeat meets "nothing to issue", 409.
- README for a first-time reader (author, 2026-12-13): the service's rules stay in the
  README, not beside the routes in ARCHITECTURE.md, since a caller looks there first; the
  full curl walk is in `docs/walkthrough.md`. Not checked after the move: how the pages
  render on GitHub.
- A list of facts written by code is checked in order, as its facts sent one by one would
  be (its prices still count wherever they stand); a fact naming the natural key of an
  earlier fact in the list, unless equal, is refused (409) to be sent as a separate write
  (2026-12-13; accepted by the author on 2026-12-15).
- Data on the dev transactor is disposable (author, 2026-12-14). Its storage growth is
  bounded by emptying the volume (README), not by `gc-deleted-dbs` (it halves growth at
  11–28 s a run, measured) or by a cleanup command (names cannot tell a live service's
  databases from a test run's). The two generated-story tests share each loaded story,
  about 250 fewer databases a run. Halting each test's stores as it ends is deferred until
  cut-short runs recur.
- Policies attach per pricing plan. An overpayment follows the policy of the plan
  the period was paid under.
- Rule logic as data starts with named choices picked by data (first one: refund or
  carry credit on overpayment). Tables and formulas as data are used only when a
  scenario forces them.
- Documents are in English.
- No comparison with Gleam or other languages. The project stands on showing
  Clojure's strengths in its own territory.
- The name is Kura (author, 2026-12-15), no longer a working title.
