#!/usr/bin/env bash
set -euo pipefail

PROVIDER="$1"
ROOT="${GITHUB_WORKSPACE:-$(pwd)}"
TMP_DIR="$(mktemp -d)"
SERVER_PID=""
PROXY_PID=""
CONTAINER=""
DB_PORT=""
PROXY_PORT=""

cleanup() {
  if [[ -n "$SERVER_PID" ]] && kill -0 "$SERVER_PID" 2>/dev/null; then
    printf 'stop\n' >&3 2>/dev/null || true
    kill -TERM "$SERVER_PID" 2>/dev/null || true
    wait "$SERVER_PID" 2>/dev/null || true
  fi
  exec 3>&- 2>/dev/null || true
  if [[ -n "$PROXY_PID" ]] && kill -0 "$PROXY_PID" 2>/dev/null; then
    kill -TERM "$PROXY_PID" 2>/dev/null || true
    wait "$PROXY_PID" 2>/dev/null || true
  fi
  if [[ -n "$CONTAINER" ]]; then docker rm -f "$CONTAINER" >/dev/null 2>&1 || true; fi
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT

case "$PROVIDER" in
  mysql)
    IMAGE="mysql:8.0.17"
    DB_PORT="33316"
    PROXY_PORT="33326"
    CONTAINER="source-economy-mysql-network-fault"
    ;;
  mariadb)
    IMAGE="mariadb:10.8"
    DB_PORT="33317"
    PROXY_PORT="33327"
    CONTAINER="source-economy-mariadb-network-fault"
    ;;
  *)
    echo "Unsupported provider: $PROVIDER" >&2
    exit 2
    ;;
esac

docker run -d --name "$CONTAINER" -p "$DB_PORT:3306" \
  -e MYSQL_ROOT_PASSWORD=source-economy-root-ci \
  -e MYSQL_ROOT_HOST=% \
  -e MYSQL_DATABASE=source_economy \
  -e MYSQL_USER=source_economy_app \
  -e MYSQL_PASSWORD=source-economy-app-ci \
  "$IMAGE" >/dev/null

DB_READY=false
for _ in $(seq 1 90); do
  if docker exec "$CONTAINER" mysqladmin ping -h 127.0.0.1 -uroot -psource-economy-root-ci --silent >/dev/null 2>&1; then
    DB_READY=true
    break
  fi
  sleep 2
done
if [[ "$DB_READY" != "true" ]]; then docker logs "$CONTAINER"; exit 1; fi

if [[ "$PROVIDER" == "mysql" ]]; then
  docker exec "$CONTAINER" mysql -uroot -psource-economy-root-ci \
    -e "DROP USER IF EXISTS 'source_economy_app'@'%'; CREATE USER 'source_economy_app'@'%' IDENTIFIED WITH mysql_native_password BY 'source-economy-app-ci'; GRANT ALL PRIVILEGES ON source_economy.* TO 'source_economy_app'@'%'; SET GLOBAL log_bin_trust_function_creators=1" >/dev/null
fi

mkdir -p "$TMP_DIR/plugins" "$TMP_DIR/probe-classes"
python3 "$ROOT/.github/staging/sql-commit-fault-proxy.py" \
  "$PROXY_PORT" "$DB_PORT" "$TMP_DIR/proxy.control" "$TMP_DIR/proxy.log" \
  >"$TMP_DIR/proxy.stdout" 2>&1 &
PROXY_PID=$!
for _ in $(seq 1 20); do
  if grep -q 'PROXY_READY' "$TMP_DIR/proxy.log" 2>/dev/null; then break; fi
  if ! kill -0 "$PROXY_PID" 2>/dev/null; then
    echo "SQL fault proxy exited during startup"
    cat "$TMP_DIR/proxy.stdout"
    exit 1
  fi
  sleep 1
done
if ! grep -q 'PROXY_READY' "$TMP_DIR/proxy.log" 2>/dev/null; then
  echo "SQL fault proxy startup timed out"
  cat "$TMP_DIR/proxy.stdout"
  exit 1
fi

USER_AGENT="Source-Economy-CI/1.0"
BUILDS="$(curl -fsSL --retry 4 --retry-delay 2 --retry-all-errors -H "User-Agent: $USER_AGENT" \
  "https://fill.papermc.io/v3/projects/paper/versions/1.21.11/builds?channel=STABLE")"
SERVER_URL="$(jq -r 'first(.[] | select(.channel == "STABLE") | .downloads."server:default".url) // empty' <<< "$BUILDS")"
SERVER_SHA="$(jq -r 'first(.[] | select(.channel == "STABLE") | .downloads."server:default".checksums.sha256) // empty' <<< "$BUILDS")"
test -n "$SERVER_URL" && test -n "$SERVER_SHA"
curl -fsSL --retry 4 --retry-delay 2 --retry-all-errors -H "User-Agent: $USER_AGENT" \
  "$SERVER_URL" -o "$TMP_DIR/server.jar"
echo "$SERVER_SHA  $TMP_DIR/server.jar" | sha256sum --check --status

PLUGIN_JAR="$(find "$ROOT/target" -maxdepth 1 -type f -name 'SourceEconomy-*.jar' ! -name '*-original.jar' -print -quit)"
test -s "$PLUGIN_JAR"
cp "$PLUGIN_JAR" "$TMP_DIR/plugins/Source-Economy.jar"
MAVEN_CP="$(find "$HOME/.m2/repository" -type f -name '*.jar' ! -path '*/org/spigotmc/spigot-api/*' -print | paste -sd: -)"
javac --release 21 -cp "$MAVEN_CP:$PLUGIN_JAR" -d "$TMP_DIR/probe-classes" \
  "$ROOT/.github/staging/DbReconnectProbe.java"
cp "$ROOT/.github/staging/db-reconnect-plugin.yml" "$TMP_DIR/probe-classes/plugin.yml"
jar --create --file "$TMP_DIR/plugins/DbReconnectProbe.jar" -C "$TMP_DIR/probe-classes" .

mkdir -p "$TMP_DIR/plugins/SourceEconomy"
cp "$ROOT/src/main/resources/config.yml" "$TMP_DIR/plugins/SourceEconomy/config.yml"
sed -i \
  -e "s/^  provider: sqlite.*/  provider: $PROVIDER/" \
  -e "s/^    port: 3306/    port: $PROXY_PORT/" \
  -e "s/^    username: source_economy/    username: source_economy_app/" \
  -e 's/^    password: ""/    password: "source-economy-app-ci"/' \
  -e 's/^    tls: true.*/    tls: false/' \
  "$TMP_DIR/plugins/SourceEconomy/config.yml"

printf 'eula=true\n' > "$TMP_DIR/eula.txt"
cat > "$TMP_DIR/server.properties" <<'PROPERTIES'
online-mode=false
server-port=25567
max-players=5
view-distance=3
simulation-distance=3
spawn-protection=0
motd=Source Economy remote SQL network fault certification
PROPERTIES

cd "$TMP_DIR"
mkfifo server.stdin
exec 3<> server.stdin
java -Xms512M -Xmx1G -jar server.jar --nogui < server.stdin > server.log 2>&1 &
SERVER_PID=$!

SERVER_READY=false
for _ in $(seq 1 150); do
  if grep -q 'Source Economy enabled (16 modules, MC 1.21.11)' server.log \
      && grep -q 'DB_RECONNECT_PROBE_READY' server.log; then
    SERVER_READY=true
    break
  fi
  if ! kill -0 "$SERVER_PID" 2>/dev/null; then cat server.log; cat proxy.log; exit 1; fi
  sleep 2
done
if [[ "$SERVER_READY" != "true" ]]; then cat server.log; cat proxy.log; exit 1; fi

wait_for_marker() {
  local pass="$1" fail="$2"
  for _ in $(seq 1 60); do
    grep -q "$pass" server.log && return 0
    if grep -q "$fail" server.log; then cat server.log; cat proxy.log; return 1; fi
    sleep 1
  done
  echo "Timed out waiting for $pass"
  cat server.log
  cat proxy.log
  return 1
}

printf 'dbprobe seed\n' >&3
wait_for_marker 'DB_RECONNECT_SEED_PASS' 'DB_RECONNECT_SEED_FAIL'

# Drop COMMIT before the database receives it: the transaction must roll back.
printf 'drop_commit_request\n' > "$TMP_DIR/proxy.control"
printf 'dbprobe before-commit\n' >&3
wait_for_marker 'DB_NETWORK_PRECOMMIT_FAILURE_PASS' 'DB_NETWORK_PRECOMMIT_FAILURE_FAIL'
for _ in $(seq 1 30); do
  grep -q 'COMMIT_REQUEST_DROPPED' proxy.log && break
  sleep 1
done
grep -q 'COMMIT_REQUEST_DROPPED' proxy.log
sleep 3
printf 'dbprobe before-commit-retry\n' >&3
wait_for_marker 'DB_NETWORK_PRECOMMIT_RETRY_PASS' 'DB_NETWORK_PRECOMMIT_RETRY_FAIL'

# Forward COMMIT to the database, then discard its acknowledgement. The client
# must report an uncertain failure; retrying the same receipt must be a no-op.
printf 'drop_commit_response\n' > "$TMP_DIR/proxy.control"
printf 'dbprobe ambiguous-commit\n' >&3
wait_for_marker 'DB_NETWORK_AMBIGUOUS_FAILURE_PASS' 'DB_NETWORK_AMBIGUOUS_FAILURE_FAIL'
for _ in $(seq 1 30); do
  grep -q 'COMMIT_RESPONSE_DROPPED' proxy.log && break
  sleep 1
done
grep -q 'COMMIT_REQUEST_FORWARDED' proxy.log
grep -q 'COMMIT_RESPONSE_DROPPED' proxy.log
sleep 3
printf 'dbprobe ambiguous-commit-retry\n' >&3
wait_for_marker 'DB_NETWORK_AMBIGUOUS_RETRY_PASS' 'DB_NETWORK_AMBIGUOUS_RETRY_FAIL'

BEFORE_TX="$(docker exec "$CONTAINER" mysql -N -uroot -psource-economy-root-ci source_economy \
  -e "SELECT COUNT(*) FROM transactions WHERE operation_id='ci-network-before-commit-operation'")"
BEFORE_RECEIPT="$(docker exec "$CONTAINER" mysql -N -uroot -psource-economy-root-ci source_economy \
  -e "SELECT COUNT(*) FROM economic_operations WHERE operation_id='ci-network-before-commit-operation' AND state='COMMITTED'")"
AMBIGUOUS_TX="$(docker exec "$CONTAINER" mysql -N -uroot -psource-economy-root-ci source_economy \
  -e "SELECT COUNT(*) FROM transactions WHERE operation_id='ci-network-ambiguous-commit-operation'")"
AMBIGUOUS_RECEIPT="$(docker exec "$CONTAINER" mysql -N -uroot -psource-economy-root-ci source_economy \
  -e "SELECT COUNT(*) FROM economic_operations WHERE operation_id='ci-network-ambiguous-commit-operation' AND state='COMMITTED'")"
BALANCE="$(docker exec "$CONTAINER" mysql -N -uroot -psource-economy-root-ci source_economy \
  -e "SELECT amount FROM balances WHERE owner_type='PLAYER' AND owner_id='f62e1c9e-86d9-4dd0-8a6f-6e84c08cba41' AND currency='coins'")"
test "$BEFORE_TX" = "1"
test "$BEFORE_RECEIPT" = "1"
test "$AMBIGUOUS_TX" = "1"
test "$AMBIGUOUS_RECEIPT" = "1"
test "$BALANCE" = "7.00"

# Five concurrent batches exercise the actual Paper writer against each remote engine.
printf 'dbprobe stress\n' >&3
for _ in $(seq 1 600); do
  grep -q 'DB_REMOTE_LOAD_PASS' server.log && break
  if grep -q 'DB_REMOTE_LOAD_FAIL' server.log; then cat server.log; cat proxy.log; exit 1; fi
  sleep 1
done
if ! grep -q 'DB_REMOTE_LOAD_PASS .*operations=5000 batches=5 conserved=100.00 remaining=50.00' server.log; then
  echo "Remote SQL load probe did not produce the expected success marker."
  tail -n 160 server.log
  cat proxy.log
  exit 1
fi
LOAD_SOURCE="$(sed -n 's/.*DB_REMOTE_LOAD_PASS source=\([0-9a-f-]*\).*/\1/p' server.log | tail -n 1)"
if [[ -z "$LOAD_SOURCE" ]]; then
  echo "Remote SQL load source UUID was not logged."
  tail -n 80 server.log
  exit 1
fi
LOAD_TX="$(docker exec "$CONTAINER" mysql -N -uroot -psource-economy-root-ci source_economy \
  -e "SELECT COUNT(*) FROM transactions WHERE operation_id LIKE 'ci-remote-load-%'")"
echo "REMOTE_SQL_LOAD_LEDGER_ROWS=$LOAD_TX source=$LOAD_SOURCE"
if [[ "$LOAD_TX" != "5000" ]]; then
  echo "Remote SQL load ledger row count mismatch."
  docker exec "$CONTAINER" mysql -uroot -psource-economy-root-ci source_economy \
    -e "SELECT COUNT(*),MIN(operation_id),MAX(operation_id) FROM transactions WHERE operation_id LIKE 'ci-remote-load-%'"
  tail -n 80 server.log
  exit 1
fi

printf 'stop\n' >&3
wait "$SERVER_PID"
SERVER_PID=""
exec 3>&-
echo "REMOTE_SQL_NETWORK_FAULT_PASS: $PROVIDER; pre-COMMIT cut rolled back and retry applied once; post-COMMIT acknowledgement loss returned failure and retry was a no-op; both receipts and ledger rows are unique; balance=$BALANCE."
