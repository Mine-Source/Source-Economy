#!/usr/bin/env bash
set -euo pipefail

PROVIDER="$1"
ROOT="${GITHUB_WORKSPACE:-$(pwd)}"
TMP_DIR="$(mktemp -d)"
SERVER_PID=""
CONTAINER=""
PORT=""

cleanup() {
  if [[ -n "$SERVER_PID" ]] && kill -0 "$SERVER_PID" 2>/dev/null; then
    printf 'stop\n' >&3 2>/dev/null || true
    kill -TERM "$SERVER_PID" 2>/dev/null || true
    wait "$SERVER_PID" 2>/dev/null || true
  fi
  exec 3>&- 2>/dev/null || true
  if [[ -n "$CONTAINER" ]]; then docker rm -f "$CONTAINER" >/dev/null 2>&1 || true; fi
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT

case "$PROVIDER" in
  mysql)
    IMAGE="mysql:8.0.17"
    PORT="33316"
    CONTAINER="source-economy-mysql-writer-restart"
    ;;
  mariadb)
    IMAGE="mariadb:10.8"
    PORT="33317"
    CONTAINER="source-economy-mariadb-writer-restart"
    ;;
  *)
    echo "Unsupported provider: $PROVIDER" >&2
    exit 2
    ;;
esac

docker run -d --name "$CONTAINER" -p "$PORT:3306" \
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
  # MySQL 8.0.17 defaults to caching_sha2_password, which requires TLS or
  # explicit RSA public-key retrieval. This restart probe intentionally tests
  # the non-TLS transport path, so use the legacy auth plugin only for its
  # disposable CI account; production connections keep public-key retrieval off.
  docker exec "$CONTAINER" mysql -uroot -psource-economy-root-ci \
    -e "DROP USER IF EXISTS 'source_economy_app'@'%'; CREATE USER 'source_economy_app'@'%' IDENTIFIED WITH mysql_native_password BY 'source-economy-app-ci'; GRANT ALL PRIVILEGES ON source_economy.* TO 'source_economy_app'@'%'; SET GLOBAL log_bin_trust_function_creators=1" >/dev/null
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
mkdir -p "$TMP_DIR/plugins" "$TMP_DIR/probe-classes"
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
  -e "s/^    port: 3306/    port: $PORT/" \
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
motd=Source Economy remote SQL writer restart certification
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
  if ! kill -0 "$SERVER_PID" 2>/dev/null; then cat server.log; exit 1; fi
  sleep 2
done
if [[ "$SERVER_READY" != "true" ]]; then cat server.log; exit 1; fi

printf 'dbprobe seed\n' >&3
for _ in $(seq 1 45); do
  grep -q 'DB_RECONNECT_SEED_PASS' server.log && break
  grep -q 'DB_RECONNECT_SEED_FAIL' server.log && { cat server.log; exit 1; }
  sleep 1
done
grep -q 'DB_RECONNECT_SEED_PASS' server.log

docker stop "$CONTAINER" >/dev/null
printf 'dbprobe outage\n' >&3
for _ in $(seq 1 45); do
  grep -q 'DB_RECONNECT_OUTAGE_EXPECTED' server.log && break
  grep -q 'DB_RECONNECT_OUTAGE_FAIL' server.log && { cat server.log; exit 1; }
  sleep 1
done
grep -q 'DB_RECONNECT_OUTAGE_EXPECTED' server.log

docker start "$CONTAINER" >/dev/null
DB_READY=false
for _ in $(seq 1 90); do
  if docker exec "$CONTAINER" mysqladmin ping -h 127.0.0.1 -uroot -psource-economy-root-ci --silent >/dev/null 2>&1; then
    DB_READY=true
    break
  fi
  sleep 2
done
if [[ "$DB_READY" != "true" ]]; then docker logs "$CONTAINER"; cat server.log; exit 1; fi

# Allow the bounded one-second reconnect backoff to expire before the next queued write.
sleep 3
printf 'dbprobe recover\n' >&3
for _ in $(seq 1 60); do
  grep -q 'DB_RECONNECT_RECOVERY_PASS' server.log && break
  grep -q 'DB_RECONNECT_RECOVERY_FAIL' server.log && { cat server.log; exit 1; }
  sleep 1
done
grep -q 'DB_RECONNECT_RECOVERY_PASS' server.log
grep -q 'Database writer connection restored; subsequent operations may continue.' server.log

COUNT="$(docker exec "$CONTAINER" mysql -N -uroot -psource-economy-root-ci source_economy \
  -e "SELECT COUNT(*) FROM transactions WHERE operation_id='ci-writer-restart-operation'")"
BALANCE="$(docker exec "$CONTAINER" mysql -N -uroot -psource-economy-root-ci source_economy \
  -e "SELECT amount FROM balances WHERE owner_type='PLAYER' AND owner_id='f62e1c9e-86d9-4dd0-8a6f-6e84c08cba41' AND currency='coins'")"
test "$COUNT" = "1"
test "$BALANCE" = "6.00"

printf 'stop\n' >&3
wait "$SERVER_PID"
SERVER_PID=""
exec 3>&-
echo "REMOTE_SQL_WRITER_RESTART_PASS: $PROVIDER; Paper remained online; actual Db writer reconnected; interrupted write failed explicitly; idempotent retry committed once; balance=$BALANCE."
