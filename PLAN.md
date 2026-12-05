# Issue 13: a tax rate that changes mid-period (S4)

Status: purpose, goals and a proposed behaviour drafted 2026-12-05, awaiting the
author's decision. Nothing built. Issues 1 to 12 are done; their conclusions are in
ARCHITECTURE.md and PRODUCT.md.

## Purpose

A reader can see what Kura does when the tax rate changes in the middle of a paid
period, and why: the answer is a stated rule with a test, not an accident of the
code. Today the code uses the rate of the period's first day and carries a comment
saying the period should be split when S4 is built; nobody has decided that. This is
the first check of the seventh riskiest hypothesis in PRODUCT.md.

## How it behaves (proposal; the author's billing judgement is needed here)

Two real choices:

- A (proposed). The rate in force on the first day of the period applies to the
  whole period. A rate that changes mid-period applies from the next period. This is
  what the code does, it matches how prices already behave (decided 2026-12-05: a
  price rise applies from the next month), and it is how the overseas services work:
  tax is fixed when the invoice is made. An adjustment issued after the change, for
  a period that started before it, still uses that period's rate.
- B. The period is split at the change: days before it are taxed at the old rate,
  days after at the new one. This follows the idea that tax belongs to the day the
  service is provided. It makes every invoice line carry its own rate, and an
  invoice total depend on more than one date.

From memory, to be confirmed against documentation before building if B is wanted:
Stripe and Chargebee apply the rate current when the invoice is created.

## Goals under A (each checked by `clojure -M:test` in `kura/`)

1. A tax rate effective mid-period leaves that period's invoice unchanged and
   applies in full to the next period; a hand-written test shows both.
2. An adjustment for the earlier period, issued after the new rate took effect,
   uses the earlier period's rate, and its tax reconciles with what was issued.
3. As known before the new rate was recorded, the next period still shows the old
   rate.
4. `:because` names the rate used, as today.
5. Generated stories record tax-rate changes that take effect mid-period (tagged S4;
   a missing tag fails), and all seeds match the answer key.
6. The "split the period" comment in `kura.core.owed` is replaced by the decision.
   PRODUCT.md marks S4 covered; ARCHITECTURE.md states the rule.

## Not in this issue

- S8 (trial or discount that expires, including "next month free"): the next issue.
- Several tax rates at once (reduced rates per product), tax by customer location.

## Means

Under A no code path changes: tests, stories and documents only. Under B the invoice
shape changes and a diagram comes first.
