# Issue 16: one question answered over HTTP

Status: purpose and goals agreed by the author on 2026-12-12, with the libraries (Ring
with Jetty, reitit, clojure.data.json) and 404 for a customer not on record. A prototype
is being built; nothing is committed of it.
ARCHITECTURE.md and PRODUCT.md.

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

To be written after the libraries are chosen and a throwaway prototype runs.
