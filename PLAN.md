# Issue 11: README and one-command demo

Status: done on 2026-12-05. Goals 1 to 4 met; goal 5 ran its first pass twice (fresh AI
readers) and the author withdrew the ten-minute bar instead of doing the timed read;
verdict in PRODUCT.md. All seven MVP exit conditions are met; release is the
author's decision.

## Purpose

An engineer who opens the repository with no context understands, within ten
minutes, what Kura is, why its design suits Clojure, and what was traded away, and
can watch it work with one command. This is the product's stated purpose and the
fifth riskiest hypothesis in PRODUCT.md; nothing has tested it yet. It also meets
MVP exit 7, the last one open.

## Goals

1. One command from a clean clone runs a demo that tells one customer's story in the
   terminal: facts recorded on dates, the invoice as known on two different dates, a
   backdated change settled as an adjustment, a rule changed with no code change, a
   credit carried and used, a cancellation, and one figure with its explanation.
2. The demo cannot rot: `clojure -M:test` runs it and checks its key figures.
3. The README, in English, readable in ten minutes: what Kura is and is not; the
   central idea with one diagram; each design decision with what it cost, pointing
   at the code or test that shows it; the limits stated plainly (strategies in code
   chosen by data, no write port yet, not tax compliant); how to run tests and demo.
4. A fresh `git clone` into an empty directory runs both commands; checked by doing it.
5. The hypothesis check, in two passes. First a fresh AI session given only the
   repository reads the README and restates the design decisions and trade-offs; what
   it gets wrong or cannot find is fixed. Then the author reads it cold, timed, and
   says what was unclear. The author's reading decides the verdict.
6. The verdict is written in PRODUCT.md.

## Not in this issue

- Stage 2 (HTTP, tenants), scenarios S4 and S8, the ledger port.
- Publishing: a remote, CI, a licence. Decided when the author chooses to publish.
- A rendered diagram image or a recorded terminal session; Mermaid and text only.

## MVP exit 6

MVP exit 6 says "data lives in one local directory". Every run so far, tests and the
planned demo, uses Datomic Local in memory, so no directory has ever been written.
Decided by the author on 2026-12-05: the demo stays in memory (it must start clean on every run, because
recorded dates only increase), and exit 6 now says that a persistent ledger is one Datomic
Local directory, first exercised in stage 2.

## Means

To be written after a prototype of the demo. No schema change is expected.
