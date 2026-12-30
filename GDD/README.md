# Oracle GDD for Multi-Region Checkout — Testing Shard Failover and Recovery in LiveLabs
# Keeping the customer promise

## Objective

Use Oracle Globally Distributed AI Database (GDD) in LiveLabs to test whether a retailer can charge a shopper once, reserve only the stock it has, and fulfill an order once when checkout or a worker is interrupted.

During a busy sale, a shopper clicks **Buy** and never gets confirmation. Support needs to know whether the payment went through, whether the item was set aside, and whether the warehouse should release the order. Oracle GDD helped restore access to the affected data. The application used the original request IDs and saved progress to avoid repeating work.

## What the three tests showed

- **Payment retry.** The rerun reconciled 151 acknowledged payments with no missing payments or duplicate debits.
- **Inventory reservation.** The affected item accepted exactly 100 reservations for 100 units. Ten retries took no extra stock.
- **Fulfillment recovery.** The workflow resumed from saved progress. Three simulated warehouse actions finished with none missing or repeated.

These were three separate tests on one LiveLabs VM. The next step is to run one linked order through all three stages and reconcile it under realistic sale traffic.

[Runbook with commands and screenshots](RUNBOOK.md) · [Five-minute demo script](demo-script.md)

**Disclaimer**

This article is for educational purposes only. The exercises ran in a temporary Oracle LiveLabs sandbox using synthetic data and simulated payment and fulfillment systems. Do not use these results for performance benchmarking, capacity planning, or production readiness decisions. The commands are intended for a disposable lab environment and should never be run against production systems.
