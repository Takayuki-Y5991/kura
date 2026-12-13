# Issue 25: an operator creates a tenant

Status: purpose and goals agreed by the author on 2026-12-13; the two proposals and the
structure of the prototype accepted on 2026-12-13, with the four points under "Decided";
built and checked on 2026-12-13 (see "Result"), accepted by the author on 2026-12-13. It is the second issue toward the stage 2 exit (PRODUCT.md, "Stage 2
exit", condition 1). Issues 1 to 24 are done; their conclusions are in ARCHITECTURE.md
and PRODUCT.md, and the plan of issue 24 with its diagram and evidence is in commit
`2e20abf`.

## Purpose

Whoever runs the service can take on a new tenant without touching the code. Today a
tenant exists only because code created it: the tests, or the dev data that
`clojure -M:serve` records at start (acme and birch). A token for any other tenant is
answered 403, and nothing an operator can run or send changes that. The rule and the
operation are already there (`core/create-tenant!`, refusing a bad name, harmless when
repeated, safe when two creators race on Pro); what is missing is a way to reach them
from outside the code.

## Goals (each checked by `clojure -M:test` in `kura/`, and by `-M:test:pro`)

1. One command creates a tenant in the store the configuration names, and says so in
   one line. It exits 0.
2. Repeating it for a tenant that exists changes nothing in that tenant's ledger, says
   that the tenant already exists, and exits 0.
3. A name that breaks the tenant rule is refused with the rule's own message and a
   non-zero exit; nothing is created.
4. A service already running on the same store answers for the new tenant on its next
   request, without a restart (on Pro; the in-memory store lives in one process, so
   there the command is only checked for 1 to 3).
5. If the store cannot be reached, one plain line and a non-zero exit; the password
   is not printed.
6. README shows the operator's steps for a new tenant end to end: create the tenant,
   register its client with the issuer (the tenant in the client's metadata), record
   its first rules.

## Not in this issue

- A request (`POST /tenants`) instead of a command. It needs a caller that belongs to no
  tenant, which the verifier refuses today by design; a command needs no new way in.
- Listing, renaming or deleting tenants.
- Recording who created a tenant, beyond the command's own line of output.
- Registering the client with the issuer from Kura; that stays the issuer's own tool.
- The production storage address and backup (condition 3). This issue only needs a
  store that outlasts the command: see "Decided".

## Decided (author, 2026-12-13)

- Command or request: a command (`clojure -M:tenant <name>`), because the
  operator already holds the store's password, and a request would add a second kind of
  caller to the part that decides who may do what.
- A store that lasts. Both configuration files ask for a new store on every start
  (`:prefix :fresh`), deleted when the process stops, so a tenant created by a command
  would vanish with it. Decided: the command and `-M:serve:pro` read the store's name
  from the configuration, and a new file `config/pro-kept.edn` names a lasting one on
  the dev transactor; `config/pro.edn` stays as it is for the tests.
- After the prototype's review: on a store that does not last (`config/local.edn`, in
  memory; `config/pro.edn`, `:prefix :fresh`) the command refuses, in one line saying
  why and how to name a lasting store, with a non-zero exit, creating nothing.
- The command stays in `demo/` beside `kura.system` for this issue; moving it and the
  service's entry point to `src/` belongs to stage 2 exit condition 3 (PRODUCT.md).
- The schema update at the command's start gets no mechanism: README says to run the
  command with the same version as the running service, and why.
- Two commands racing for one new name both say "Created": kept, as a `shortcut:`
  comment, with no change to the port.

## Means

New parts are drawn thick. Each box has one purpose; the two points where that does
not hold are listed under the diagram.

```mermaid
flowchart LR
  OP([operator]) -->|"clojure -J-Dkura.config=pro-kept -M:pro:tenant name"| N
  subgraph cmd [command process]
    N["kura.new-tenant, demo/ (new): refuses a store that does not last; one name in, one line out, exit code"]
  end
  subgraph srv [service process, already running]
    H[kura.adapter.http: ledger-of on every request]
  end
  N -->|"tenants: start only :kura/tenants"| S["kura.system, demo/: reads the config file, starts keys, halts at exit"]
  N -->|"reads :kura/kept, then ledger-of (exists?), then create-tenant!"| C[kura.core]
  S -.reads.-> K["config/pro-kept.edn (new): fixed prefix kura-kept-, no dev data, server on :kura/tenants"]
  K -.Integrant.-> R["kura.adapter.datomic-pro Tenants: marks a fixed prefix :kura/kept (changed); up-to-date! at start; create! by rename"]
  C -->|"Tenants: tenant-names, create!"| R
  H -->|ledger-of| C
  R -->|"peer API: a database per tenant, kura-kept-name"| T[(Datomic Pro transactor, dev storage: the databases outlast both processes)]
  classDef new stroke-width:3px
  class N,K new
```

- New: `kura.new-tenant` (`demo/kura/new_tenant.clj`), `-main` behind the `:tenant`
  alias; `create` returns `[exit-code line]`, so the tests call it without `System/exit`.
  New: `config/pro-kept.edn`, chosen by the existing system property `kura.config`
  (`-J-Dkura.config=pro-kept` wins over the `:pro` alias's `-Dkura.config=pro`; tried).
- Changed: the Pro adapter's `init-key` puts `:kura/kept true` on the tenants value for a
  fixed prefix, where it put `::delete-on-halt` for `:fresh` only. Local never does: in
  memory, nothing outlasts the process. Only the command reads it; the core and the port
  do not. Why there: the adapter is the one part that knows whether its databases
  outlast the process; the command reading the configuration file instead would have to
  know which key names which adapter and what `:fresh` means.
- Changed flow: under `pro-kept.edn` the server takes its tenants from `:kura/tenants`
  directly, not from `:kura.demo/tenants`, whose story a lasting store refuses at its
  second start ("Recorded date 2026-06-15 is earlier than 2026-10-14, the last date
  recorded"; tried).
- Two purposes in one box, accepted: `kura.system` is the tests' fixture and also reads
  the configuration for the two commands production runs; both sit in `demo/` until
  condition 3. And starting the store, in the Pro and Local bindings, also brings every
  tenant's schema up to date, so the command can write to existing databases when it is
  newer than the service (README: run the same version).
- One purpose scattered, accepted: whether the tenant exists is asked by the command,
  for its line, and again inside `create!` (the race `shortcut:`).

## Result (2026-12-13; accepted by the author on 2026-12-13)

- Goal 1: `a-new-tenant-is-created-and-said-so` (`test/integration/kura/new_tenant_test.clj`,
  Local and Pro). By hand on Pro: `Created tenant fern`, exit 0.
- Goal 2: `a-tenant-that-exists-is-left-as-it-is`: the same line for "already exists",
  exit 0, the ledger's rules and identity unchanged. By hand: `Tenant fern already exists`, exit 0.
- Goal 3: `a-name-that-breaks-the-rule-is-refused-and-nothing-is-created` (four names, nil
  among them). By hand: `Refused tenant "Fern": a tenant's name should be ...` on stderr, exit 1.
  And the decided refusal of a store that does not last:
  `a-store-that-does-not-last-is-refused-and-nothing-is-created`, which also checks that
  only Pro on a fixed prefix is marked kept; by hand `clojure -M:tenant fern` refused, exit 1.
- Goal 4: `a-running-service-answers-for-a-tenant-the-command-created`: the HTTP handler
  on one store answers 403, the command creates the tenant through a second store on the
  same prefix, and the handler's next answer is 404 (the tenant is there; its customer is
  not). Two stores in one JVM stand in for the two processes (own locks, a shared peer),
  and their databases are deleted with the fresh prefix at exit. By hand with two JVMs on
  Pro: `POST /rules` with a token for `dune` was 403, the command printed
  `Created tenant dune`, the same request on the running service was 200.
- Goal 5: `a-store-lost-after-start-is-one-line-and-exit-1` (a store failing after
  start). At start, by hand with the transactor stopped: `No Datomic transactor at
  localhost:4334. Start it first; ...` on stderr, exit 1. No password in any output.
- Goal 6: README, "A new tenant, on a store that lasts", walked once on Pro with the dev
  Hydra: the four command lines above; the price and the tax rate 200; the sign-up 201;
  owed `{"subtotal":3100,"tax":310,"total":3410,"action":"charge"}`; after a restart of
  the service on the same file, the same answer.
- `clojure -M:test`: exit 0, 160 tests, 2234 assertions. `clojure -M:test:pro`: exit 0,
  160 tests, 2238 assertions. No database left on the transactor by either.
