# Reproduce the GDD enterprise LiveLabs tests

Run this suite only in your own initialized, disposable Oracle Raft LiveLabs reservation. It intentionally stops one shard during each case. The runner uses the original business transactions and workload sizes, with generated fixture names and a separate run ID for each case.

## Environment

Open [the workshop](https://livelabs.oracle.com/ords/r/dbpm/livelabs/view-workshop?wid=3772), choose **Run on LiveLabs Sandbox**, launch the reservation, and complete [Lab 1](https://livelabs.oracle.com/cdn/database/sharding/raft23ai/workshops/sandbox/index.html?lab=initialize-environment). Run commands on the Linux **host terminal inside the sandbox**. The suite targets the image used in the recorded tests: Podman containers catalog, gsm1, gsm2, shard1–shard3, and appclient; catalog PDB CAT1PDB; six RUs with three members each; and the global service oltp_rw_svc.sdb_sys_raft.oradbcloud on port 1522. It uses host Bash, Python 3, OpenSSL, curl, flock, and sudo, plus SQL*Plus in catalog and JDK 17 with ojdbc11.jar in appclient. It needs two distinct RU leaders for payment and inventory.

If the JDBC jar is installed in a different location on the same image, set GDD_JDBC_JAR to its path inside appclient. The tested image accepts GDSCTL switchover ru with -shard. If the installed command help specifies -database, export GDD_SWITCH_TARGET=-database before setup and run. Do not change the service or PDB by trial and error if your workshop image is different. Confirm the expected aliases first using bash lab.sh status and [Lab 3](https://livelabs.oracle.com/cdn/database/sharding/raft23ai/workshops/sandbox/index.html?lab=topology).

## Transfer to the sandbox

Copy this `gdd-livelabs-reproduction` folder into your home directory on the Linux host inside the reservation. Run the commands below from that directory.

## Commands

Choose one case per fresh ID. Use the same ID throughout setup, run, and cleanup. Save its eight digits before running a fault. Do not run multiple scenarios at once.

    cd "$HOME/gdd-livelabs-reproduction"
    export GDD_RUN_ID=$(openssl rand -hex 4 | tr '[:lower:]' '[:upper:]')
    printf 'Save this run ID: %s\n' "$GDD_RUN_ID"
    bash lab.sh status
    bash lab.sh setup
    bash lab.sh run payment
    # Choose inventory or workflow instead of payment for that separate run.
    bash lab.sh cleanup

Expected result markers:

- Payment: PASS PAYMENT_RETRY; 151 unique acknowledged payments, zero missing or duplicate debits, net zero cents. One payment deliberately withholds acknowledgment and is replayed with the same amount and ID.
- Inventory: PASS INVENTORY_RESERVATION; affected SKU accepts 100/500, control accepts 50/50, 10 successful replays consume zero extra units. Each SKU starts with 100.
- Workflow: PASS WORKFLOW_RECOVERY; checkpoint version 3 is COMPLETE, three durable events, three distinct simulated effects, zero duplicates. The worker exits with 75 as a designed fault inside the test. The runner verifies that code.

Logs are in `$HOME/.gdd-livelabs-tests/$GDD_RUN_ID` by default. A pass marker in the correct run log is the expected outcome. Shard and RU numbers depend on the key-to-chunk and leader mapping captured at runtime. The application uses a durable file as a simulated processor or sink in the appclient container. It contains synthetic data and makes no payment or workflow API requests.

## Resume the inventory post-recovery phase

The runner writes an inventory checkpoint after it verifies the offline workload, replay, and shard recovery. If the host is interrupted after that checkpoint, reconnect to the same reservation and restore the saved ID, then run:

    cd "$HOME/gdd-livelabs-reproduction"
    export GDD_RUN_ID=YOUR_SAVED_ID
    bash lab.sh status
    bash lab.sh client-install
    bash lab.sh resume-inventory
    bash lab.sh cleanup

Replace YOUR_SAVED_ID with the actual eight digits. Resume reuses affected IDs 475–499 and control IDs 40–49 and reconciles the same fixture. It never repeats the outage. If the checkpoint file is absent, or the database data are unavailable, start a fresh run. Payment and workflow use local mock state and should be rerun under a fresh ID if their client state is lost.

## SQL and cleanup

The SQL files list the actual DDL the launcher sends. Setup expands @SCHEMA@, @TABLESPACE@, and @PASSWORD@ in memory and sends credentials to SQL*Plus on standard input. The generated password is stored only in the private host and appclient run directories. Do not paste credentials or command output containing credentials into published material. JDBC passes the sharding key and binds DML values in Enterprise.java. See Enterprise.java and run.py for the prepared statements and per-case orchestration.

The runner restarts the designated stopped shard in its recovery block. If the runner itself is interrupted, use the logged shard number and `sudo podman ps -a` to identify the stopped test shard. Start that shard with `sudo podman start shardN`, replacing shardN with that specific name, then verify `gdsctl status ru -sort` and the demo page before starting another case. If a workflow promotion completed before an interruption, use the recorded original RU leader and the supported Lab 3 switchover command to restore it.

Cleanup is explicit. It drops the generated test table, user and tablespace set, removes both password files, and records health and the demo customer count. It leaves test logs, checkpoints, and synthetic sink data available for review. If setup or cleanup fails partway through, inspect setup.log or cleanup.log first. Use the generated GDDX_ and GDDT_ names from the saved run ID to identify the affected objects. Never target the workshop’s APP_SCHEMA or TSP_SET_1.
