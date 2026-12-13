# README for a first-time reader

Status: built and accepted by the author on 2026-12-13 (purpose, goals and outline; then
the corrections of fact; then the finished structure). Not committed. The plan of issue 27
with its evidence is in commit `427a246`.

## Purpose

Someone who opens the repository for the first time, knowing Clojure but not Kura,
learns within the first screen or two what Kura is and why it is worth a look, can try
it with a few commands, and finds the long material when they want it instead of
having to pass through it.

## Goals

1. The opening says what Kura is today. Every route in `kura.adapter.http` and the
   tenant command are named or counted correctly; tenants, tokens and the two storages
   are mentioned; `grep "three HTTP routes"` finds nothing.
2. "The central idea" and the demo excerpt come before any curl command, within about
   the first 80 lines.
3. Trying it from the README takes at most about 60 lines: tests, demo, and one short
   example against the running service. The full walk (about 200 lines of curl, the new
   tenant) lives in `docs/walkthrough.md`, linked from the README.
4. Nothing is lost in the move: every command line and every stated rule of today's
   README is in the new README or the walkthrough (checked by comparing command lines,
   and by reading for the rules).
5. The service's rules now packed into paragraphs (terms, who recorded, billing cycle,
   UTC, body limit, token errors, what the service trusts, the hook's address) are a
   list or table, one topic per item.
6. No internal names in either file: `grep -i "stage [0-9]\|issue [0-9]"` finds nothing.
7. Numbers and links are true: test counts match a run, relative links resolve.

## Not in this plan

- Rewording the sections from "How you ask" to "Limits and what is not built"; they
  keep their text and order.
- Any change to code, tests, configuration, or to `ARCHITECTURE.md` and `PRODUCT.md`
  beyond a link that moved.
- Making the repository public: the author does that on GitHub.

## Means (an outline to review; no prototype, a document is cheap to redo)

The README's order after the change:

```mermaid
flowchart TD
  A["Kura: what it is, today (rewritten)"] --> B["The central idea (moved up, same text)"]
  B --> C["The demo excerpt (moved up)"]
  C --> D["Try it: tests, demo, one short service example (new, short)"]
  D --> E["The service's rules: a list or table (same facts, split)"]
  E --> F["Running Kura (unchanged)"]
  F --> G["How you ask ... Limits, Where to read next, License (unchanged)"]
  D -. link .-> W["docs/walkthrough.md (new file): the full curl walk, a new tenant, Hydra and hook details"]
```

Each part has one purpose: the opening orients, the central idea and excerpt show why,
"Try it" gets a first answer, the rules are for looking things up, the walkthrough is
for following the whole cycle by hand.

To consider: whether the service's rules belong in the README at all or beside the
routes in `ARCHITECTURE.md` under "HTTP". Proposed: keep them in the README, since a
caller looks there first.

## Result (accepted by the author on 2026-12-13)

- `README.md` 698 to about 510 lines in the order above; `docs/walkthrough.md` new, about
  290 lines. Goal 4: every line inside a code fence of the old README is in one of the
  two; the sections from "How you ask" on were unchanged by the move.
- Beyond the plan, each approved by the author: statements the code contradicted were
  corrected ("Limits and what is not built": what is over HTTP, the idempotency key, the
  price check; the walkthrough's opening; which `config/` files hold what the service
  trusts); "Where to read next" names the walkthrough; internal names ("issue N") were
  removed from comments and docstrings under `src/`, `config/production.sample.edn` and
  the message in `demo/kura/token_hook.clj`.
- Checked: `clojure -M:test`, 164 tests, 2240 assertions, no failures, after the last
  change; the `src/` diff is comments and docstrings only.
- Not checked: the Docker, Hydra and curl steps were not run again (their command lines
  are those of the old README); how the pages render on GitHub.
- Left: "issue N" in `test/` (28, some in `testing` labels and docstrings) and
  `docker/` (2).
