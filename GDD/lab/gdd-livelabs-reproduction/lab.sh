#!/usr/bin/env bash
set -euo pipefail
umask 077

SRC=$(cd -- "$(dirname -- "$0")" && pwd)
ACTION=${1:-}
case "$ACTION" in
  setup|status|run|client-install|resume-inventory|cleanup) ;;
  *) echo 'Usage: bash lab.sh setup|status|run CASE|client-install|resume-inventory|cleanup' >&2; exit 2 ;;
esac
: "${GDD_RUN_ID:?Set GDD_RUN_ID to eight uppercase hexadecimal digits}"
[[ $GDD_RUN_ID =~ ^[0-9A-F]{8}$ ]] || { echo 'Invalid GDD_RUN_ID' >&2; exit 2; }

STATE_HOME="${GDD_STATE_HOME:-$HOME/.gdd-livelabs-tests}"
export GDD_HOST_DIR="$STATE_HOME/$GDD_RUN_ID"
export GDD_CLIENT_DIR="/tmp/gdd-live-$GDD_RUN_ID"
export GDD_SCHEMA="GDDX_$GDD_RUN_ID"
export GDD_JDBC_JAR="${GDD_JDBC_JAR:-/u01/app/oracle/product/23c/client_1/jdbc/lib/ojdbc11.jar}"
export GDD_SWITCH_TARGET="${GDD_SWITCH_TARGET:--shard}"
[[ $GDD_JDBC_JAR =~ ^/[[:alnum:]_./-]+$ ]] || { echo 'Invalid JDBC jar path' >&2; exit 2; }
[[ $GDD_SWITCH_TARGET == -shard || $GDD_SWITCH_TARGET == -database ]] || exit 2
TABLESPACE="GDDT_$GDD_RUN_ID"

command -v flock python3 openssl sudo >/dev/null
mkdir -p -- "$STATE_HOME"
exec 9>"$STATE_HOME/raft-suite.lock"
flock -n 9 || { echo 'A GDD reproduction command is already running on this host.' >&2; exit 1; }
sudo -v

template() {
    local line
    while IFS= read -r line || [[ -n $line ]]; do
        line=${line//@SCHEMA@/$GDD_SCHEMA}
        line=${line//@TABLESPACE@/$TABLESPACE}
        line=${line//@PASSWORD@/${password:-}}
        printf '%s\n' "$line"
    done < "$SRC/$1"
}

admin_sql() {
    template "$1" |
        sudo podman exec -i -u oracle catalog bash -lc 'sqlplus -s -L / as sysdba'
}

schema_sql() {
    {
        printf 'whenever sqlerror exit sql.sqlcode\n'
        printf 'connect %s/"%s"@//localhost:1521/GDS$CATALOG.oradbcloud\n' "$GDD_SCHEMA" "$password"
        template "$1"
    } | sudo podman exec -i -u oracle catalog bash -lc 'sqlplus -s -L /nolog'
}

status() {
    sudo podman ps -a --format '{{.Names}} {{.Status}}'
    sudo podman exec gsm1 bash -lc 'gdsctl config service'
    sudo podman exec gsm1 bash -lc 'gdsctl status ru -sort'
}

client_install() {
    sudo podman exec -u oracle appclient bash -c         'umask 077; mkdir -p -- "$1"; test -r "$2"' _ "$GDD_CLIENT_DIR" "$GDD_JDBC_JAR"
    sudo podman exec -i -u oracle appclient bash -c         'umask 077; cat > "$1/password"' _ "$GDD_CLIENT_DIR" < "$GDD_HOST_DIR/password"
    sudo podman exec -i -u oracle appclient bash -c         'umask 077; cat > "$1/Enterprise.java"' _ "$GDD_CLIENT_DIR" < "$SRC/Enterprise.java"
    sudo podman exec -u oracle appclient bash -lc         'cd -- "$1" && javac -cp "$2" Enterprise.java' _ "$GDD_CLIENT_DIR" "$GDD_JDBC_JAR"
}

require_fixture() {
    [[ -f "$GDD_HOST_DIR/setup.ok" && -r "$GDD_HOST_DIR/password" ]] ||
        { echo 'No initialized fixture for this GDD_RUN_ID.' >&2; exit 1; }
    IFS= read -r password < "$GDD_HOST_DIR/password"
    [[ $password =~ ^GddA1[0-9a-f]{24}$ ]] || exit 1
}

case "$ACTION" in
    status)
        status
        ;;
    setup)
        for container in catalog appclient gsm1 gsm2 shard1 shard2 shard3; do
            [[ $(sudo podman inspect --format '{{.State.Status}}' "$container") == running ]] ||
                { echo "$container is not running. Complete LiveLabs Lab 1." >&2; exit 1; }
        done
        sudo podman exec -u oracle appclient bash -lc 'command -v javac; test -r "$1"' _ "$GDD_JDBC_JAR"
        mkdir -- "$GDD_HOST_DIR" || { echo 'Run ID already exists. Generate a fresh ID.' >&2; exit 1; }
        password="GddA1$(openssl rand -hex 12)"
        printf '%s\n' "$password" > "$GDD_HOST_DIR/password"
        {
            admin_sql 01-admin.sql
            schema_sql 02-table.sql
            client_install
            touch "$GDD_HOST_DIR/setup.ok"
        } 2>&1 | tee "$GDD_HOST_DIR/setup.log"
        ;;
    client-install)
        require_fixture
        client_install
        ;;
    run)
        require_fixture
        CASE=${2:-}
        case "$CASE" in payment|inventory|workflow) ;; *) exit 2 ;; esac
        mkdir "$GDD_HOST_DIR/started" ||
            { echo 'This fixture already ran a case. Use a fresh ID or resume-inventory.' >&2; exit 1; }
        printf '%s\n' "$CASE" > "$GDD_HOST_DIR/started/case"
        python3 -u "$SRC/run.py" "$CASE" 2>&1 | tee "$GDD_HOST_DIR/$CASE.log"
        ;;
    resume-inventory)
        require_fixture
        [[ -f "$GDD_HOST_DIR/started/case" ]] &&
            [[ $(<"$GDD_HOST_DIR/started/case") == inventory ]] || exit 2
        if grep -qs 'PASS INVENTORY_RESERVATION'             "$GDD_HOST_DIR/inventory.log" "$GDD_HOST_DIR/inventory-resume.log"; then
            echo 'Inventory already passed for this run ID.' >&2
            exit 1
        fi
        python3 -u "$SRC/run.py" resume-inventory 2>&1 |
            tee -a "$GDD_HOST_DIR/inventory-resume.log"
        ;;
    cleanup)
        require_fixture
        {
            schema_sql 03-drop-table.sql
            admin_sql 04-drop-fixture.sql
            sudo podman exec -u oracle appclient rm -f -- "$GDD_CLIENT_DIR/password"
            rm -f -- "$GDD_HOST_DIR/password" "$GDD_HOST_DIR/setup.ok"
            status
            curl -fsS http://localhost:8080/customers |
                grep -oE 'Count: <span>[0-9]+' | sed 's/<span>//'
        } 2>&1 | tee "$GDD_HOST_DIR/cleanup.log"
        ;;
esac
