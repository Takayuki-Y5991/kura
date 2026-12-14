# The operator's read-only browser view, on code shared with the server

Status: purpose and goals agreed by the author, with the three decisions as recommended
(2026-12-14). Built; structure and screen accepted by the author on 2026-12-14.
Stage 3's last issue (PRODUCT.md, "Stage 3", exit 5). Renewal, collection and retries
(`218dc16`, `adec3e0`, `7048809`) settled exits 1 to 4.

## Purpose

A tenant's operator reads a customer's account in a browser, without curl and a token
by hand: what the customer owes for a month and why, and its history. For the learner,
the Clojure to show is one source of billing arithmetic that the server and the browser
both run (`.cljc`), shown to agree by the same tests on the JVM and in JavaScript.

## Goals

1. Shared source: `kura.core.owed` (`invoice`, `adjustment`) and `month-end` live in
   `.cljc` files. On the JVM every existing test passes unchanged (217 tests, Local and
   Pro). One test namespace of their examples runs on the JVM and on Node, with the
   same assertions and the same results.
2. Sign-in: the operator signs in through the dev Hydra in the browser and gets a token
   for its tenant with `ledger:read` alone, read by Kura as any caller's token is today.
3. The page, served by Kura itself: the operator enters a customer id and sees the
   customer's owed for a month with its lines, tax and reasons (`because`), moves to the
   previous or next month by the customer's anchor day (`month-end`, run in the
   browser), and sees the customer's history. The page runs `invoice` from the shared
   source on the inputs the API returned under `because`, and shows that its total
   agrees with the server's.
4. Reading only: the page sends no write, and the operator's token is refused on every
   write route (a test).
5. Looks and feel: reviewed by the author with the steps to reproduce; no answer is not
   approval.

## Not doing

- Any write from the browser; writes stay on the API.
- The end customer's view, and a production sign-in (the dev Hydra only).
- A customer list or search: the operator enters an id.
- Styling beyond plain and readable; no CSS framework.

## Decisions (agreed 2026-12-14)

1. Sign-in: an authorization code with PKCE through the dev Hydra, with a dev-only login
   and consent app in `demo/` that accepts at once, no password.
2. `org.clojure/clojurescript` 1.12.145, in its own aliases; nothing from npm.
3. The money arithmetic in integers (numerator and denominator), checked against the old
   ratio version before it went.

## Means (drawn from the prototype, 2026-12-14)

```mermaid
flowchart LR
  subgraph shared[".cljc: the server and the browser run one source"]
    CAL["kura.core.calendar<br/>days, month-end, anchor-of"]
    OWED["kura.core.owed<br/>invoice, adjustment, to-yen"]
    OWED --> CAL
  end
  subgraph jvm["JVM (unchanged callers)"]
    CORE["kura.core, renewal, collection"] --> CAL
    CORE --> OWED
    HTTP["kura.adapter.http<br/>+ GET /operator, .js, .css"]
  end
  subgraph browser["Browser"]
    PAGE["kura.browser.operator<br/>sign-in, months, owed, history"] --> CAL
    PAGE --> OWED
  end
  subgraph dev["dev only (demo/, docker/)"]
    HYDRA["Ory Hydra<br/>+ login, consent URLs, CORS"]
    LOGIN["kura.dev-login<br/>accepts at once"]
  end
  PAGE -- "1 authorize (PKCE)" --> HYDRA
  HYDRA -- "2 login, consent" --> LOGIN
  LOGIN -- "accept (admin API)" --> HYDRA
  PAGE -- "3 code for token" --> HYDRA
  PAGE -- "4 GET history, owed (Bearer)" --> HTTP
  HTTP -- "serves the page" --> PAGE
```

New parts, one purpose each:

- `kura.core.calendar` (.cljc): the only date arithmetic of the shared code. A day is a
  `LocalDate` on the JVM and an ISO string in JavaScript, which compare in date order on
  both. `month-end` and `anchor-of` moved here from `kura.core`, unchanged.
- `kura.core.owed` (.cljc, was .clj): the same functions; an exact amount is now an
  integer numerator over a denominator, rounded once by `to-yen`, which does what
  `BigDecimal` did for each mode.
- `kura.browser.operator` (.cljs): the page. It signs in, works out the customer's months
  from its history (`anchor-of`, `month-end`), shows what is owed with the reasons, and
  works out the invoice again from those reasons (`owed/invoice`) to show it agrees.
- `kura.adapter.http`: serves the page, its script and its style when configured with
  `:operator {:issuer :audience}` (the dev configurations only), with no token, and with a
  Content-Security-Policy that lets it reach its own origin and the issuer only.
- `kura.dev-login` (demo/): Hydra's login and consent app for the dev setup, on
  127.0.0.1:4447. The subject is the client's id (`acme-operator`).
- Aliases: `:cljs` (the dependency), `:shared` (the shared tests for Node) and `:operator`
  (the page, `-O advanced`, to `target/operator`, which `:serve` puts on the classpath).
  CI runs the shared tests on Node and compiles the page.

Evidence so far:

- JVM, Local: 223 tests, 3069 assertions, 0 failures (was 217: the calendar's shared
  tests, the rounding test, and the HTTP tests of the page and of the operator's token,
  refused on every write route). Pro: 223 tests, 3108 assertions, 0 failures.
- Old against new `invoice` on 20,000 generated inputs, refusals included: identical.
  `to-yen` against `BigDecimal` on 100,000 cases of either sign: identical (now a test).
- Shared tests on Node: 18 tests, 55 assertions, 0 failures. One assertion broken on
  purpose gives exit code 1. The month-end figure over 1,200 days and every anchor
  matches the JVM's.
- End to end in headless Chrome, driven over the DevTools protocol: acme's operator
  signed in through Hydra and the dev login, read acme's customer, and stepped through
  every month from July 2026 to January 2027. The browser's invoice agreed with the
  server's in each, the prorated July (¥5,720) and September (¥4,535) included. No
  console or CSP error; one 404, for `/favicon.ico`.

Open for review:

- The anchor comes from the history's plan changes, not the anchor day recorded at the
  first issue. They differ only when a plan change earlier than all the others was
  recorded after the first issue; the API then refuses the month (400, naming the
  anchor), and the page shows that message.
- The operator client is registered by hand per tenant (`<tenant>-operator`), as the
  backend's is in the walkthrough.
- The token is kept in the tab's `sessionStorage` until the tab closes or the operator
  signs out.
