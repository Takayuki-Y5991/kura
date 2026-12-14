# Wrapping Kura up as a finished piece

Status: purpose and goals agreed by the author (2026-12-15). Stages 1 to 3 met their
exits; the author chose on 2026-12-15 to start no stage 4 and to wrap the project up. Built;
the reworked page accepted by the author on 2026-12-15. With the risks below in front of
them, the author judged the piece presentable and accepted the decision left open since
2026-12-13 (2026-12-15).

## Purpose

An engineer who opens the repository finds a finished piece: what it is, why it is built
this way and what it does not do, told once and current, with nothing that reads as
work in progress. The author can then decide, with the remaining risks in front of them,
whether it is presentable.

## Goals

1. The name: the author decides it. "Kura (working title)" goes from every document, or
   stays as the name.
2. The README read through whole and made current: no stale figure (test counts and
   times), the stages and what each delivered, the reading order. Every link between the
   documents resolves on GitHub.
3. The operator's page restyled to a design the author accepts, by the author's review
   of screenshots and the page itself (candidate 7). The page's behaviour is unchanged;
   its tests stay as they are.
4. The remaining risks in one list, each with where it is written: the author decides
   whether the piece is presentable (essence-dev, "after the exit").
5. PRODUCT.md and ARCHITECTURE.md end in a finished state: no "awaiting the author"
   left open, the issue candidates that stay are marked as not planned.

## Not doing

- New features, or fixes of the open limits (they are listed, not built).
- Rewriting the history of decisions in PRODUCT.md and ARCHITECTURE.md: they stay as the
  record.

## Done (2026-12-15)

1. The name stays Kura (author): "working title" is gone from every document.
2. The README read through whole: its opening now says what stage 3 added; a design
   decision on the workflow as data (9); the history's collection entries; the page's rule
   and its place in production (not served); the limits brought up to date; the renewal's
   files in the reading order; the test figures current. The five links between the
   documents resolve, anchors included.
3. The operator's page: restyled after Apple's design principles, then rebuilt for work
   (option A, the API unchanged): where the account stands, a statement of a row a month,
   one month's detail, the history filtered and linked, the customer and month in the URL.
   What it reads off a history is `kura.browser.account`, tested on Node (21 tests, 75
   assertions with the shared ones). Driven in headless Chrome, light and dark: a link
   opened before sign-in came back to its month, every month agreed, a reload kept the
   month, the filter held, no console or CSP error, GETs only. Accepted by the author.
4. The risks, below.
5. PRODUCT.md: the project ends after stage 3, the candidates left are not planned,
   candidate 7 done. ARCHITECTURE.md: the reworked page and `kura.browser.account`.

## The risks that remain (for the author's decision)

Each is written down where a reader meets it.

- Not for real billing: worked examples, no tax compliance, whole yen, no real payment
  (README, "Limits").
- The simulated gateway keeps its keys in memory: after a real restart, an attempt left
  unanswered would be charged again; a real gateway keeps them (ARCHITECTURE.md,
  "Collection").
- One Kura process per store: a second would slip between a check and its write, and
  renew too (README, "Running Kura").
- Resuming after a stop was tested by stopping between steps in one process, not by
  killing it (PRODUCT.md, "Stage 3", verdict).
- A retry rule that takes effect after a first decline does not apply to that payment; a
  declined amount stays due; nothing tells anyone of an issue, a collection or a
  cancellation (README, "Limits").
- The service's day is UTC: a Tokyo caller's date before 09:00 is a day ahead of it
  (README, "The service's rules").
- The operator's page signs in only through the dev Hydra, which asks no password; it is
  not served in production; it finds the anchor from the history, which can differ from
  the recorded one in one rare case; it was tried in headless Chrome and the author's
  browser, not in Firefox (README, "Limits"; ARCHITECTURE.md, "The operator's page").
- What Kura hides from its output has known holes (README, "Running Kura", "Not tried").
- Tried on Linux with Docker Engine only; not on Docker Desktop, macOS or Windows (README,
  "Not tried").
- (Settled 2026-12-15: the decision that a list of facts written by code is checked in
  order, awaiting the author since 2026-12-13, was accepted; PRODUCT.md, "Decision record".)
