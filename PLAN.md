# Issue 15: usage-based pricing, with usage reported late (S6)

Status: PROPOSAL of 2026-12-08, awaiting the author. Purpose, behaviour and goals are
drafts; the shape (schema, port) is drawn only after the behaviour is agreed. Issues 1
to 14 are done; their conclusions are in ARCHITECTURE.md and PRODUCT.md.

## Purpose

A reader can follow a customer who pays a fixed plan in advance and is charged for
what they used afterwards, and see what happens when a usage report arrives after the
period was invoiced: the usage is a fact dated twice (when it was used, when we
learned of it), the invoice of the period it was used in gains a line, and "as known
on date Y" shows the period before and after the late report. This is the last open
scenario, and the one where the two time axes do the most work.

## What the large services do (official documentation, read 2026-12-08)

- All three (Stripe Billing Meters, Chargebee, Recurly) bill usage in arrears and keep
  the time of use apart from the time of the report.
- Usage that arrives after the invoice is final: Stripe accepts it and never bills it;
  Chargebee stores it and bills it only if the invoice is regenerated; Recurly bills it
  on the next invoice as a "usage correction", grouped by the cycle it corrects.
- Stripe and Chargebee hold the invoice open for a short while to catch late reports
  (1 hour and 2 hours by default). Recurly has no such window.
- No service changes a final invoice. Recurly is the closest to Kura's "a correction
  becomes a later adjustment". Recurly refuses corrections under volume and stairstep
  pricing, because the old cycle cannot be re-priced.
- Coupons apply to usage lines like other lines (Stripe, Recurly). Duplicates are
  caught by an identifier the sender supplies (Stripe, Chargebee).
- Not confirmed from official pages: how Stripe and Chargebee treat a correction to
  usage already invoiced; Chargebee's tax and discount rules for usage.

## How it would behave (proposal; each item is the author's to change)

1. A usage report is a fact: customer, meter (what was used, for example `:api-calls`),
   quantity (a whole number, zero or more), the day it was used, and an id supplied by
   the sender.
2. A usage price is a rule: meter, whole yen per unit, tax treatment, effective date.
   The price in force on the first day of a period prices all usage of that period
   (the same rule as every other price; seventh hypothesis). Usage prices do not
   depend on the plan.
3. The invoice of a period gains one line per meter: the total quantity used on the
   days inside the period, times the unit price. Plan lines come first and are
   unchanged.
4. Charged in arrears, with no new mechanism. A period is issued at its start as
   today (plan only, since nothing is used yet). Asked again after the period, the
   invoice holds the usage, and the existing adjustment (invoice as now known, minus
   what was issued) is the usage charge. Whoever runs billing issues it together with
   the next period; the ledger still has no notion of a billing cycle.
5. Late usage, DECISION A. A report recorded after its period was issued shows up as
   an adjustment of the period it was used in, however late; nothing is dropped and
   there is no cut-off. Recommended: it is what the ledger already does for every
   other late fact, and it is Recurly's behaviour. Alternatives: drop it (Stripe), or
   put it on the next period's invoice, which would make an invoice depend on more
   than its own period.
6. A report is corrected by sending the same customer and id again; a quantity of
   zero withdraws it. A report sent twice by mistake is therefore harmless. A lower
   quantity after issuing is an overpayment and follows the plan's policy (credit).
7. Discounts, DECISION B. A discount on a period reduces its usage lines like its plan
   lines. Recommended, because it keeps one rule and matches Stripe and Recurly.
   Consequence: in a free month the usage is free too. Alternative: discounts reduce
   plan lines only.
8. Tax and rounding as for plan lines: the rate and rounding of the period's first
   day; each usage line is rounded once.
9. Cancellation, DECISION C. Usage is billed whenever it is dated, including after a
   cancellation (the service runs to the end of the paid period, and the ledger does
   not compute when service stops). Recommended. Alternative: refuse usage dated in a
   period with no plan, which needs the ledger to know period boundaries.
10. A report for a customer not on record, or for a meter with no price in force, is
    refused at the port.

## Goals (each checked by `clojure -M:test` in `kura/`)

1. A customer on a plan uses a meter during October: as known on 1 October the
   invoice is the plan alone; as known on 1 November it has the usage line, and the
   adjustment is exactly the usage charge with tax. Figures hand-computed.
2. Late report: usage dated 30 October is recorded on 10 November, after October was
   issued twice. October as known on 9 November is unchanged; as known on
   10 November it has the larger line; the adjustment charges the difference, and
   everything issued for October sums to its invoice.
3. A report sent twice is counted once; a corrected quantity replaces the old one; a
   lower quantity after issuing becomes credit under a carry-credit policy.
4. A usage price change effective mid-period applies from the next period.
5. A discounted period reduces its usage line (or does not, per decision B).
6. The port refuses a report for an unknown customer, a meter without a price, and a
   negative quantity.
7. An issued amount reads back with its usage lines and the reports behind them as
   they stood when issued.
8. Generated stories include usage and late usage (tagged S6; a missing tag fails);
   the answer key computes them independently; the invoice properties hold or are
   restated. All seeds match.
9. Eighth hypothesis, written in PRODUCT.md and read by the author: a charge in
   arrears fits a ledger built for payment in advance with no second settlement
   mechanism, that is, `owed/adjustment` does not change. If it must change, say why.
   PRODUCT.md marks S6 covered.

## Not in this issue

- Tiered, volume, package and percentage pricing; an allowance included in a plan;
  prices of a fraction of a yen per unit. (Re-pricing a whole period on a late report
  is what would let tiers work where Recurly refuses them; worth a later issue.)
- Usage with a time of day; a stream or queue of events; limits on how far back a
  report may be dated; invoices that bill at a usage threshold.
- Stage 2.

## Means

To be drawn after the behaviour is agreed: the usage and usage-price facts at the
port, the schema additions, and how an issued usage line refers to its reports.
