# Issue 17: tenants, one database each

Status: implemented, pending the author's final check. Purpose and goals agreed by the
author on 2026-12-12; nothing is committed. `clojure -M:test` and `clojure -M:test:pro`
both pass 85 tests (1613 assertions). Issues 1 to 16 are done; their conclusions are in
ARCHITECTURE.md and PRODUCT.md.

## Purpose

A reader can see two companies use the same running service and never meet: each
tenant has its own Datomic database, a request names its tenant, and the question
"what does this customer owe" is answered from that tenant's ledger alone. The
decision of 2026-12-12 (a database per tenant) is built and its claim is tested:
no query carries a tenant condition, so none can be forgotten.

## Goals (each checked by `clojure -M:test` in `kura/`, and by `-M:test:pro`)

1. A tenant is created by one call, which makes its database with the schema. Asked
   again for the same tenant, it opens the same database and loses nothing.
2. The route of issue 16 names a tenant. Two tenants each have a customer `c1` with
   a different story; each request gets its own tenant's figures, on Datomic Local
   and on Datomic Pro.
3. A tenant that does not exist is answered with 404 and a plain message, and no
   database is created by asking. A tenant name that is not a short lowercase name
   (letters, digits, hyphens) is refused before it reaches storage, because the
   name becomes part of a database name. A customer id follows one rule too (1 to 64
   ASCII letters, digits, `-`, `_`, `.`, starting with a letter or digit; author,
   2026-12-12), refused when a fact is recorded and with 400 at the route.
4. The service started with `clojure -M:serve` has two dev tenants with different
   stories, so a reader can see the separation with two curl commands.
5. No query and no function of `kura.core.owed` mentions a tenant, and the `Ledger`
   protocol does not change: the tenant is resolved once, at the edge, into a
   ledger. Enforced where cheap (a test that the word does not appear there).
6. `kura.adapter.datomic` is split into what is common to Datomic, the Datomic Local
   binding and the Datomic Pro binding, as put off in issues 15 and 16.
7. The order of the credit entries under `because` is fixed (left from issue 16).
8. Tenth hypothesis, written in PRODUCT.md and read by the author: a database per
   tenant costs the core nothing, that is, `kura.core.owed` and the `Ledger`
   protocol do not change and `kura.core` changes at most by taking the ledger it
   is given. What had to change is listed with the reason.

## Not in this issue

- Authentication (the author favours OIDC; chosen later). Until then anyone who can
  reach the service can name any tenant; the README says so.
- Creating or deleting a tenant over HTTP, tenant settings, billing the tenants
  themselves, a question across all tenants.
- Bringing an existing tenant's database up to a newer schema. The schema does not
  change in this issue; the means is chosen in the first issue that changes it.
- Writes over HTTP, a real clock, time zones.

## Means

Decided before the prototype (author, 2026-12-12):

- The tenant is named in the path, `/tenants/:tenant/customers/:id/owed`, until
  authentication exists.
- No registry: a tenant exists when its database exists, and Datomic's list of
  databases is the list of tenants.

```mermaid
flowchart LR
  W[HTTP client] -->|GET /tenants/:tenant/customers/:id/owed| H[kura.adapter.http]
  H -->|ledger-of, on-record?, owed-as-known| A[kura.core: Tenant rule, use cases]
  A -->|Tenants: tenant-names, open, create!| P{{kura.port}}
  A -->|Ledger: unchanged| P
  P -.-> L[kura.adapter.datomic-local: client API]
  P -.-> R[kura.adapter.datomic-pro: peer API]
  L & R -.extend the Api of.-> M[kura.adapter.datomic: schema, readers, writes]
  L -->|database prefix + tenant| D[(Datomic Local, in memory)]
  R -->|database prefix + tenant| T[(Datomic Pro transactor)]
```

- A tenant's database is named by the store's prefix and the tenant's name. Local
  takes a new prefix per start; Pro takes `:prefix` from the config, `:fresh` for a new
  one whose databases are deleted at halt.
- `kura.core/ledger-of` checks the name against `Tenant`, asks `tenant-names` and opens
  the ledger, or answers nil; `create-tenant!` checks the name and calls `create!`.
  The HTTP coercion checks the name too, so a bad one is 400.
- The customer id rule is `kura.port/Customer`, part of every fact shape with a
  `:customer`; `kura.core/Customer` names it for the HTTP coercion. One regex.
- The handler checks the period before asking storage, then the tenant (404), then the
  customer (404).
- `create!` holds a lock on the tenants, and only the caller that made the database
  records the schema.
- Issued facts and credit entries are sorted by the date recorded and then by the
  transaction's t, which Datomic promises grows with each transaction.

How each goal is met:

1. `create-tenant!` makes the database with the schema; again, it opens the same one:
   `creating-a-tenant-again-keeps-its-ledger`, and, with eight callers at once,
   `a-tenant-created-at-once-by-several-callers-gets-the-schema-once`.
2. `two-tenants-each-answer-from-their-own-ledger`: acme's `c1` answers 0, birch's 5,280,
   on Local and on Pro.
3. `a-tenant-is-found-never-created-by-asking`: an unknown tenant is 404 and adds no
   database; bad names (encoded slash, newline, NUL, `..`, uppercase, look-alikes, too
   long) are 400 at the handler and refused by `kura.core` for every caller.
   `a-customer-id-follows-the-rule-in-every-fact` (`kura.core-test`) and
   `a-customer-id-that-breaks-the-rule-is-refused`: bad ids are refused by `record!` and
   answered 400. `a-hostile-customer-id-is-only-a-value` (ids that pass the rule, 404)
   and `a-malformed-period-costs-no-storage-call`
   cover the rest of the request. The audit is in ARCHITECTURE.md under "Storage".
4. `clojure -M:serve` starts `acme` and `birch`; the two curl commands are in README.md.
5. `no-billing-rule-and-no-query-mentions-a-tenant` (`kura.boundary-test`); the `Ledger`
   protocol and `kura.core.owed` are unchanged in the diff.
6. `kura.adapter.datomic` (common), `kura.adapter.datomic-local` and
   `kura.adapter.datomic-pro`; the boundary test lets only the bindings require Datomic
   and finds no query in them.
7. `credit-entries-recorded-on-one-day-come-in-the-order-recorded` (`kura.credit-test`),
   and the order check in `two-tenants-each-answer-from-their-own-ledger`.
8. The tenth hypothesis and its draft verdict are in PRODUCT.md, for the author to read.
