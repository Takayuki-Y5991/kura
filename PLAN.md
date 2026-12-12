# Issue 16: one question answered over HTTP

Status: done; result and the verdict on the ninth hypothesis accepted by the author on
2026-12-12. Next issue not chosen. Purpose and goals agreed by the
author on 2026-12-12, with the libraries (Ring with Jetty, reitit, Cheshire) and 404 for
a customer not on record. The design is in ARCHITECTURE.md
under "HTTP"; the ninth hypothesis and its verdict are in PRODUCT.md. Left for the next issue: fix
the order of the credit entries under `because`, which varies between runs.

## Purpose

A reader can start the service and ask it, over HTTP, the ledger's central question:
what does this customer owe for this period, as known on this date, and why. It is
the thinnest path from a socket to the core, so that the HTTP library, the JSON form
of an answer and the place of the server in the Integrant system are settled before
tenants and authentication are built on them.

## Goals (each checked by `clojure -M:test` in `kura/`, and by `-M:test:pro`)

1. `GET` on one route, with the customer, the period's start and end and the
   as-known date, returns as JSON what `core/owed-as-known` returns: the amounts,
   the action, the invoice lines and the reasons under `because`. The figures equal
   those of an existing hand-computed test.
2. The same question with an earlier as-known date returns the earlier answer.
3. A request the service cannot read is answered with status 400 and a plain
   message naming the parameter: a missing parameter, a date that is not a date, an
   end not after the start. A customer not on record gets a defined answer, chosen
   in the review (404, or an invoice with no lines).
4. The server is a key in the same Integrant configuration and takes the ledger
   from it. One command starts the service on the configured storage; halting the
   system stops the server and frees the port.
5. The HTTP layer is an adapter: only it requires the HTTP libraries, enforced by
   the boundary test. The route is tested without a socket, and once through a real
   socket.
6. Ninth hypothesis, written in PRODUCT.md and read by the author: the core's use
   cases are enough for an HTTP caller, that is, `kura.core`, `kura.core.owed` and
   `kura.port` do not change. Whatever had to change is listed with the reason.

## Not in this issue

- Writing over HTTP (`record!`, `issue!`). They need a real clock and a rule for who
  may backdate, which come with authentication.
- Tenants and authentication; the decided database per tenant is not built here.
- A default for the as-known date (it is required, so the service needs no clock),
  time zones, TLS, an OpenAPI document, deployment.
- Splitting `kura.adapter.datomic`; it waits for the tenant wiring.

## Means

```mermaid
flowchart LR
  W[HTTP client] -->|GET /customers/:customer-id/owed| H[kura.adapter.http]
  H -->|on-record?, then owed-as-known| A[kura.core]
  A --> P{{kura.port}} -.-> L[Datomic Local or Pro adapter]
  F[config/*.edn] -.:kura/ledger.-> L
  F -.:kura.demo/story, after the ledger.-> S[demo story]
  F -.:kura.adapter.http/server, after the story.-> H
```

`kura.adapter.http` is Ring on Jetty with reitit's routing and Malli coercion, and
Cheshire for JSON. It reads the three dates with Malli, asks `core/on-record?` and then
`core/owed-as-known`, and writes the answer as JSON: dates as ISO strings, keywords as
names, `because` in full, entity ids dropped, a ratio refused. Anything thrown after
start is answered 500 with a plain message, the stack trace on stderr. `kura.core` gained
`on-record?`; `kura.core.owed` and `kura.port` did not change. Both config files name the
ledger `:kura/ledger`; tests start only that key, `clojure -M:serve` starts all three.
`slf4j-nop` silences SLF4J's warnings at start.

How each goal is met (`clojure -M:test` and `clojure -M:test:pro`: 75 tests, 1464
assertions, on 2026-12-12):

1. `the-route-answers-with-the-hand-computed-figures` (`kura.adapter.http-test`): as
   known on 10 November, the figures of `issued-10-nov` in `kura.slice-test` (total 5280),
   with the reasons under `because`. Live: `clojure -M:serve`, then the curl in the README
   answers 200 with total 2310.
2. The same test: as known on 31 October, the earlier answer, `issued-31-oct` (3410).
3. `a-request-it-cannot-read-is-refused-with-the-parameter-named`: 400 for a missing
   parameter, a date that is not a date and an end not after the start, each named; 404
   for a customer not on record, or not yet on record on the as-known date; 404 for an
   unknown path; 405 for a write. `a-failure-after-start-is-answered-500-without-its-cause`
   and `a-ratio-is-never-written-as-a-decimal` cover the 500.
4. `:kura.adapter.http/server` in `config/local.edn` and `config/pro.edn` takes its ledger
   from the dev story, which takes it from `:kura/ledger`. `clojure -M:serve[:pro]` starts
   the service. `the-server-answers-on-a-socket-and-frees-it-when-halted`: halting the
   system stops the server and the port refuses connections.
5. `kura.boundary-test`: `only-the-http-adapter-requires-the-http-libraries` (Ring,
   reitit, Cheshire; nothing requires data.json) and `the-http-adapter-uses-kura-core-only`
   (not `kura.port`, not the Datomic adapters). The route is tested through its Ring
   handler, and once through a real socket (goal 4's test).
6. PRODUCT.md, the ninth hypothesis, verdict accepted: did not fully hold; one use
   case, `core/on-record?`, was added, tested by
   `a-customer-is-on-record-from-the-day-its-sign-up-is-recorded` (`kura.core-test`).
