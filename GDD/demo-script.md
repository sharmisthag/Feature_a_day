# Keeping the customer promise

## Five-minute demo

**Audience.** Retail technology leaders, architects, and DBAs.

**Set up before the clock starts.** Open the [runbook results](RUNBOOK.md#what-the-three-tests-showed) and the evidence tabs below. Use recorded evidence for the three faults. The five minutes cover the walkthrough, while complete runs take their own time. An initialized sandbox is useful for showing current health, but the script works entirely from the replayed evidence.

| Time | Show | Say |
| --- | --- | --- |
| **0:00–0:40** | Runbook results table. Point to payment, stock, and fulfillment. | “A shopper presses Buy during a sale, and the confirmation never arrives. Support needs to know whether the shopper was charged, whether stock was set aside, and whether the warehouse should release the order. I’ll use three recorded LiveLabs tests to tell that story. They ran separately, so each proves one part of the promise.” |
| **0:40–1:45** | [Payment replay](evidence/payment-01.png), then [151-payment reconciliation](evidence/payment-02.png). | “Imagine the payment went through just before the shopper lost the response. The app repeated the request with the same payment ID. A surviving shard served the request, and the application recognized the original payment. The first attempt hit a listener error. After we added bounded reconnects, the rerun reconciled 151 acknowledged payments with no missing payments or duplicate debits. The simulated processor saw one effect for the retried ID.” |
| **1:45–2:50** | [Stock during the outage](evidence/inventory-01.png), then [final counts](evidence/inventory-02.png). | “Now picture several checkout counters trying to sell the same stock. The affected item started with 100 units. The database moved that item’s work to a surviving shard, while the comparison item kept its leader. Across 500 distinct requests for the affected item, exactly 100 were accepted. The ten repeats returned their old answers and took no stock. The later host reboot interrupted the final phase, and the run finished using the same IDs.” |
| **2:50–3:55** | [Worker stops after acting](evidence/workflow-01.png), then [promotion and reconciliation](evidence/workflow-02.png). | “Finally, suppose a warehouse worker releases work and crashes before confirming it. The replacement worker reads the last saved checkpoint and can recognize the same step. In a separate part of this test, a returning database replica was promoted and served a checkpoint written while it was away. We finished with three recorded events and three simulated warehouse actions, with none missing or duplicated.” |
| **3:55–4:35** | Point to the results table in the [runbook](RUNBOOK.md#what-the-three-tests-showed). | “Oracle GDD helps keep the data available after a shard failure. The application still needs stable IDs, stock rules, and checkpoints so a retry does not create more work. These tests demonstrate those controls on a single VM. They provide three pieces of evidence for a pilot.” |
| **4:35–5:00** | Runbook section on the production pilot. | “The next test is one linked order through the real checkout and warehouse integrations. Run it under sale traffic with databases on separate infrastructure. We can then compare delays, lost orders, duplicates, and IT intervention with the current design. The runbook has the commands and evidence if you want to reproduce any of today’s three checks.” |

****Disclaimer**

This article is for educational purposes only. The exercises ran in a temporary Oracle LiveLabs sandbox using synthetic data and simulated payment and fulfillment systems. Do not use these results for performance benchmarking, capacity planning, or production readiness decisions. The commands are intended for a disposable lab environment and should never be run against production systems.
