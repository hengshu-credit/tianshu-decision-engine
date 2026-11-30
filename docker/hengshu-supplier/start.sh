#!/usr/bin/env bash
set -Eeuo pipefail
umask 077
install -d -m 0711 /state
install -d -m 0700 /state/admin
install -d -o supplier -g supplier -m 0700 /state/app /srv/supplier/{inbox,reports}
if [[ -d /var/lib/mysql/mysql ]] && [[ ! -s /state/admin/mysql-root || ! -s /state/app/db_state || ! -s /state/app/db_ro ]]; then
    echo "Restore the state volume paired with this MySQL volume." >&2
    exit 1
fi
ensure_password() {
    if [[ ! -s "$1" ]]; then
        openssl rand -hex 32 > "$1.pending"
        mv "$1.pending" "$1"
    fi
}
ensure_password /state/admin/mysql-root
for key in db_state db_ro; do
    ensure_password "/state/app/$key"
    chown supplier:supplier "/state/app/$key"
done
supplier=(gosu supplier java -XX:ActiveProcessorCount=2 -Xmx192m
    -Dsun.net.httpserver.maxReqTime=20 -Dsun.net.httpserver.maxRspTime=30
    -Dorg.slf4j.simpleLogger.defaultLogLevel=warn
    -cp '/app/classes:/app/libs/*' com.hengshucredit.rule.supplier.Main)
"${supplier[@]}" provision
pids=()
stop() {
    trap - EXIT TERM INT
    if (( ${#pids[@]} )); then
        kill -TERM "${pids[@]}" 2>/dev/null || true
        wait || true
    fi
}
trap stop EXIT
trap 'exit 0' TERM INT
# The official entrypoint drops privileges before initializing MySQL.
# Use a process environment variable so the mysql user need not read /state/admin.
MYSQL_ROOT_PASSWORD="$(< /state/admin/mysql-root)" MYSQL_ROOT_HOST=localhost docker-entrypoint.sh mysqld --mysqlx=OFF &
pids+=($!)
root_sql=(mysql --protocol=SOCKET --user=root --default-character-set=utf8mb4)
mysql_root() { MYSQL_PWD="$(< /state/admin/mysql-root)" "${root_sql[@]}" "$@"; }
# The entrypoint creates a temporary socket-only server during initialization.
ready=0
for ((attempt=0; attempt<180; attempt++)); do
    if mysql_root --batch --skip-column-names -e 'SELECT @@skip_networking' 2>/dev/null | grep -qx 0; then
        ready=1
        break
    fi
    kill -0 "${pids[0]}" 2>/dev/null || exit 1
    sleep 1
done
if (( ! ready )); then echo "MySQL did not finish initialization." >&2; exit 1; fi
mysql_root <<SQL
CREATE DATABASE IF NOT EXISTS hengshu_demo CHARACTER SET utf8mb4;
CREATE DATABASE IF NOT EXISTS hengshu_state CHARACTER SET utf8mb4;
CREATE USER IF NOT EXISTS 'hs_demo_ro'@'%' IDENTIFIED BY '$(< /state/app/db_ro)';
GRANT SELECT ON hengshu_demo.* TO 'hs_demo_ro'@'%';
-- Previous development installs used the socket identity for this service.
DROP USER IF EXISTS 'hs_state'@'localhost';
CREATE USER IF NOT EXISTS 'hs_state'@'127.0.0.1' IDENTIFIED BY '$(< /state/app/db_state)';
SQL
mysql_root hengshu_demo < /app/sql/ordinary-demo.sql
mysql_root hengshu_state < /app/sql/ordinary-state.sql
mysql_root hengshu_state < /app/sql/pboc-state.sql
mysql_root <<'SQL'
REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'hs_state'@'127.0.0.1';
GRANT SELECT, INSERT ON hengshu_state.ordinary_receipt TO 'hs_state'@'127.0.0.1';
GRANT SELECT, INSERT, DELETE, UPDATE (nonce) ON hengshu_state.ordinary_signed_nonce TO 'hs_state'@'127.0.0.1';
GRANT SELECT, INSERT, DELETE ON hengshu_state.supplier_pboc_token TO 'hs_state'@'127.0.0.1';
GRANT SELECT, INSERT, UPDATE (attempts, state, next_check, claim_id, error_code, material_snapshot, report_json, report_ready_at)
    ON hengshu_state.supplier_pboc_application TO 'hs_state'@'127.0.0.1';
GRANT SELECT, INSERT ON hengshu_state.supplier_pboc_receipt TO 'hs_state'@'127.0.0.1';
GRANT SELECT, INSERT, UPDATE (score_json, scored_at)
    ON hengshu_state.supplier_pboc_model_snapshot TO 'hs_state'@'127.0.0.1';
SQL
"${supplier[@]}" sftp &
pids+=($!)
"${supplier[@]}" http &
pids+=($!)
wait -n "${pids[@]}" || true
echo "A supplier process exited; stopping the container." >&2
exit 1
