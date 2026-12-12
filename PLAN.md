# Issue 17: tenants, one database each

Status: purpose and goals agreed by the author on 2026-12-12, with the tenant named in
the path and no registry beyond Datomic's own list of databases. A prototype is being
built; nothing of it is committed. Issues 1 to 16 are done; their conclusions are in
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
   name becomes part of a database name.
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

To be written after the two points below are decided and a throwaway prototype runs.

Points to decide before the prototype:

1. How a request names its tenant until authentication exists.
   Recommended: in the path, `/tenants/:tenant/customers/:id/owed`. It is visible in
   every log line and curl command, and needs no header convention. When
   authentication comes, the token must match the path. Alternative: a header
   (`X-Tenant`), closer to how a token will carry it, but invisible in a URL.
2. Where the list of tenants lives.
   Recommended: nowhere of its own. A tenant exists when its database exists, under
   a fixed prefix; Datomic's own list of databases is the registry. No second store
   to keep in step. Alternative: a catalogue database with one entity per tenant,
   needed only once a tenant has settings (a display name, a status, an OIDC issuer),
   which is likely when authentication is built.
