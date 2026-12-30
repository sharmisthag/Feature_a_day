# Oracle GDD LiveLabs runbook

A flagship Oracle GDD LiveLabs project about one retailer's promise during a busy sale. When a shopper presses **Buy** and the response disappears, the retailer must answer three questions. Did we charge the shopper once? Did we reserve stock we actually had? Can the warehouse finish the order without releasing it twice?

This project tells **one fictional retailer story using three separate, recorded LiveLabs exercises**. The fixtures do not share an order ID, payment processor, inventory record, or warehouse queue. The test suite models those components with synthetic data and simulated downstream effects. A single linked order is the next validation milestone.

- [Five-minute demo script](demo-script.md)

## What the three tests showed

| Story beat | Oracle GDD behavior and application control | Recorded result |
| --- | --- | --- |
| **Payment**. Checkout loses the response after a payment commits. | A different shard serves the payment key after failover. The application retries with the same payment ID and reconciles its ledger with the simulated processor. | **FAIL, then PASS.** The first attempt hit a listener refusal. After adding bounded reconnects, the rerun reconciled 151 acknowledged payments with no missing payments or duplicate debits. |
| **Inventory**. Online checkout and stores compete for stock. | The affected key gets a new serving leader while the control key keeps its leader. The reservation transaction checks stock and saves the result against the request ID. | **PASS after resume.** The affected SKU accepted 100 of 500 distinct requests against 100 units. The control accepted 50 of 50. Ten replays consumed no additional stock. A separate host reboot interrupted the final phase, which resumed with the original IDs. |
| **Fulfillment**. A worker stops after releasing work but before acknowledging it. | A replacement worker reads the saved checkpoint. A deliberately promoted, recovered replica can also read a checkpoint committed during its absence. Stable step IDs let the simulated warehouse deduplicate effects. | **PASS.** Three durable workflow events and three simulated warehouse effects reconciled, with none missing or duplicated. |

The shopper story links the business outcomes. The payment, inventory, and fulfillment counts apply to their own fixtures and should be reported separately.

## Reproduce the exercises

### 1. Set up the reservation

- Open [Oracle Raft LiveLabs workshop 3772](https://livelabs.oracle.com/ords/r/dbpm/livelabs/view-workshop?wid=3772), launch your own sandbox, and complete [Lab 1](https://livelabs.oracle.com/cdn/database/sharding/raft23ai/workshops/sandbox/index.html?lab=initialize-environment).
- Copy the [gdd-livelabs-reproduction folder](lab/gdd-livelabs-reproduction) to your home directory on the sandbox host. It includes the Bash launcher, Python orchestration, Java JDBC client, SQL, and setup and cleanup instructions.
- Use a disposable reservation. Each test intentionally stops a shard. The recorded image used Podman, three shards, six replication units (RUs) with three members each, two shard directors, a catalog, and an application client. Use the installed GDSCTL help if the workshop image differs. The tested switchover flag was `-shard`; the launcher accepts `GDD_SWITCH_TARGET=-database` for images that require that spelling.

### 2. Create one fixture and verify the baseline

Run in the Linux host terminal inside the reservation. Repeat this step with a fresh run ID before each of the three tests.

```bash
cd "$HOME/gdd-livelabs-reproduction"
export GDD_RUN_ID=$(openssl rand -hex 4 | tr '[:lower:]' '[:upper:]')
printf 'Save this run ID: %s\n' "$GDD_RUN_ID"
bash lab.sh status
bash lab.sh setup
```

Go ahead once the expected containers and service are ready and the relevant RUs are healthy. If setup or keyed login fails, stop before injecting a fault. Check the generated fixture and service readiness, and use a fresh fixture if needed.

### 3. Run the test and capture its result

Choose **one** block per fixture. Wait for the runner to finish before moving on.

**Payment retry**

```bash
bash lab.sh run payment
grep -F 'PASS PAYMENT_RETRY' "$HOME/.gdd-livelabs-tests/$GDD_RUN_ID/payment.log"
```

Check that the replay uses the same payment ID and that acknowledged payments, ledger entries, and simulated processor effects reconcile. Record any initial listener errors even if the rerun passes. [Replay evidence](evidence/payment-01.png) · [Reconciliation](evidence/payment-02.png)

**Inventory reservation**

```bash
bash lab.sh run inventory
grep -F 'PASS INVENTORY_RESERVATION' "$HOME/.gdd-livelabs-tests/$GDD_RUN_ID/inventory.log"
```

Check the affected and control counts. The affected test expects 100 accepted and 400 sold-out decisions across 500 IDs, with 10 additional replays using the original outcomes. If the host is interrupted after the runner writes its post-recovery checkpoint, reconnect to the same reservation and keep the original run ID:

```bash
bash lab.sh status
bash lab.sh client-install
bash lab.sh resume-inventory
grep -F 'PASS INVENTORY_RESERVATION' "$HOME/.gdd-livelabs-tests/$GDD_RUN_ID/inventory-resume.log"
```

Resume requires that the checkpoint and original fixture still exist. If they do not, use a fresh fixture. [Outage evidence](evidence/inventory-01.png) · [Final reconciliation](evidence/inventory-02.png)

**Fulfillment recovery**

```bash
bash lab.sh run workflow
grep -F 'PASS WORKFLOW_RECOVERY' "$HOME/.gdd-livelabs-tests/$GDD_RUN_ID/workflow.log"
```

Check that the worker exits at the intended point, the replay does not repeat its effect, the recovered and promoted replica serves the checkpoint written while it was away, and the original leader is restored. [Worker and checkpoint evidence](evidence/workflow-01.png) · [Promotion and reconciliation](evidence/workflow-02.png)

### 4. Close out each fixture before the next run

```bash
bash lab.sh cleanup
bash lab.sh status
curl -fsS -o /dev/null -w 'Customers HTTP %{http_code}\n' http://localhost:8080/customers
```

Use the same run ID. Save the case log and cleanup result. Verify that all expected containers are running, every RU has its healthy members, the read-write service is ready, and the demo returns HTTP 200. If a runner is interrupted with a shard still stopped, identify the exact test shard using `sudo podman ps -a` and the case log. Restart that shard with `sudo podman start <test-shard>` after replacing the placeholder. Check health before attempting another change. If a workflow promotion was interrupted, consult the bundle README to restore the recorded original leader once the members are healthy.

## What a production pilot must prove

Create one linked synthetic order with stable order, payment, reservation, and fulfillment IDs. Exercise loss of the client response, loss of one serving database, and worker restart at different points in the same order. Reconcile the payment, stock, and fulfillment records together. Then repeat with representative sale traffic, independently placed replicas, and the intended external integrations. Compare against the retailer's current highly available design using customer-visible delay, missing acknowledged orders, duplicate actions, and operator intervention.
