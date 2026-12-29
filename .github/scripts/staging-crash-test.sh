#!/usr/bin/env bash
set -euo pipefail

PLUGIN_JAR="$(realpath "${1:?Usage: staging-crash-test.sh path/to/Source-Economy.jar}")"
WORKSPACE="${GITHUB_WORKSPACE:-$(pwd)}"
TMP_DIR="$(mktemp -d)"
SERVER_PID=""
BOT_PID=""

cleanup() {
  if [[ -n "$BOT_PID" ]] && kill -0 "$BOT_PID" 2>/dev/null; then kill "$BOT_PID" 2>/dev/null || true; fi
  if [[ -n "$SERVER_PID" ]] && kill -0 "$SERVER_PID" 2>/dev/null; then
    kill -TERM "$SERVER_PID" 2>/dev/null || true
    wait "$SERVER_PID" 2>/dev/null || true
  fi
  exec 3>&- 2>/dev/null || true
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT

USER_AGENT="Source-Economy-Staging/1.0 (https://github.com/Mine-Source/Source-Economy)"
API_URL="https://fill.papermc.io/v3/projects/paper/versions/1.21.11/builds?channel=STABLE"
BUILDS="$(curl -fsSL --retry 4 --retry-delay 2 --retry-all-errors -H "User-Agent: $USER_AGENT" "$API_URL")"
SERVER_URL="$(jq -r 'first(.[] | select(.channel == "STABLE") | .downloads."server:default".url) // empty' <<< "$BUILDS")"
SERVER_SHA="$(jq -r 'first(.[] | select(.channel == "STABLE") | .downloads."server:default".checksums.sha256) // empty' <<< "$BUILDS")"
if [[ -z "$SERVER_URL" || -z "$SERVER_SHA" ]]; then
  echo "No stable Paper 1.21.11 build or checksum was returned."
  exit 1
fi
curl -fsSL --retry 4 --retry-delay 2 --retry-all-errors -H "User-Agent: $USER_AGENT" "$SERVER_URL" -o "$TMP_DIR/server.jar"
echo "$SERVER_SHA  $TMP_DIR/server.jar" | sha256sum --check --status
jar tf "$TMP_DIR/server.jar" >/dev/null

mkdir -p "$TMP_DIR/plugins" "$TMP_DIR/stage-classes" "$TMP_DIR/node"
cp "$PLUGIN_JAR" "$TMP_DIR/plugins/Source-Economy.jar"
MAVEN_CP="$(find "$HOME/.m2/repository" -type f -name '*.jar' ! -path '*/org/spigotmc/spigot-api/*' -print | paste -sd: -)"
javac --release 21 -cp "$MAVEN_CP:$PLUGIN_JAR" -d "$TMP_DIR/stage-classes" "$WORKSPACE/.github/staging/StageProbe.java"
cp "$WORKSPACE/.github/staging/plugin.yml" "$TMP_DIR/stage-classes/plugin.yml"
jar --create --file "$TMP_DIR/plugins/StageProbe.jar" -C "$TMP_DIR/stage-classes" .

cp "$WORKSPACE/.github/staging/staging-bot.js" "$TMP_DIR/node/staging-bot.js"
(
  cd "$TMP_DIR/node"
  npm install --no-save --no-audit --no-fund mineflayer@4
)

cd "$TMP_DIR"
printf 'eula=true\n' > eula.txt
cat > server.properties <<'PROPERTIES'
online-mode=false
server-port=25565
max-players=5
view-distance=4
simulation-distance=4
spawn-protection=0
enable-command-block=false
motd=Source-Economy crash recovery staging
PROPERTIES

start_server() {
  rm -f server.stdin
  mkfifo server.stdin
  exec 3<> server.stdin
  : > server.log
  java -Xms512M -Xmx1G -jar server.jar --nogui < server.stdin >> server.log 2>&1 &
  SERVER_PID=$!
  for _ in $(seq 1 150); do
    if grep -q 'Source Economy enabled (' server.log \
      && grep -q 'STAGE_PROBE_READY' server.log; then
      return 0
    fi
    if ! kill -0 "$SERVER_PID" 2>/dev/null; then
      echo "Staging server exited during startup."
      cat server.log
      exit 1
    fi
    sleep 1
  done
  echo "Timed out waiting for staging server startup."
  cat server.log
  exit 1
}

wait_for_join() {
  for _ in $(seq 1 60); do
    grep -q 'StageBotA joined the game' server.log && return 0
    if ! kill -0 "$SERVER_PID" 2>/dev/null; then
      echo "Server stopped before StageBotA joined."
      cat server.log
      exit 1
    fi
    sleep 1
  done
  echo "Timed out waiting for StageBotA to join."
  cat server.log
  exit 1
}

run_bot() {
  local mode="$1"
  local count="$2"
  node "$TMP_DIR/node/staging-bot.js" "$mode" "$count" &
  BOT_PID=$!
}

start_server
printf 'stage stress\n' >&3
for _ in $(seq 1 90); do
  if grep -q 'STAGE_STRESS_FAIL' server.log; then
    echo "Concurrent ledger stress test failed."
    cat server.log
    exit 1
  fi
  grep -q 'STAGE_STRESS_PASS operations=1000 conserved=100.00 remaining=90.00' server.log && break
  sleep 1
done
if ! grep -q 'STAGE_STRESS_PASS operations=1000 conserved=100.00 remaining=90.00' server.log; then
  echo "Concurrent ledger stress test timed out."
  cat server.log
  exit 1
fi

run_bot crash 5
wait_for_join
printf 'op StageBotA\ngive StageBotA minecraft:diamond 5\n' >&3
if ! wait "$BOT_PID"; then
  echo "Staging bot failed; server log follows."
  cat server.log
  exit 1
fi
BOT_PID=""
set +e
wait "$SERVER_PID"
CRASH_CODE=$?
set -e
SERVER_PID=""
exec 3>&-
if [[ "$CRASH_CODE" -ne 73 ]] || ! grep -q 'STAGE_CRASH_UNCOMMITTED' server.log; then
  echo "Uncommitted item-operation crash was not triggered as expected (exit=$CRASH_CODE)."
  cat server.log
  exit 1
fi

start_server
run_bot recover-uncommitted 5
if ! wait "$BOT_PID"; then
  echo "Staging bot failed; server log follows."
  cat server.log
  exit 1
fi
BOT_PID=""

JOIN_COUNT_BEFORE="$(grep -c 'StageBotA joined the game' server.log || true)"
run_bot commit 10
for _ in $(seq 1 60); do
  JOIN_COUNT_NOW="$(grep -c 'StageBotA joined the game' server.log || true)"
  [[ "$JOIN_COUNT_NOW" -gt "$JOIN_COUNT_BEFORE" ]] && break
  if ! kill -0 "$SERVER_PID" 2>/dev/null; then
    echo "Server stopped before StageBotA rejoined for the committed-operation test."
    cat server.log
    exit 1
  fi
  sleep 1
done
JOIN_COUNT_NOW="$(grep -c 'StageBotA joined the game' server.log || true)"
if [[ "$JOIN_COUNT_NOW" -le "$JOIN_COUNT_BEFORE" ]]; then
  echo "Timed out waiting for StageBotA to rejoin for the committed-operation test."
  cat server.log
  exit 1
fi
printf 'give StageBotA minecraft:diamond 5\n' >&3
if ! wait "$BOT_PID"; then
  echo "Staging bot failed; server log follows."
  cat server.log
  exit 1
fi
BOT_PID=""
set +e
wait "$SERVER_PID"
CRASH_CODE=$?
set -e
SERVER_PID=""
exec 3>&-
if [[ "$CRASH_CODE" -ne 74 ]] || ! grep -q 'STAGE_CRASH_COMMITTED' server.log; then
  echo "Committed item-operation crash was not triggered as expected (exit=$CRASH_CODE)."
  cat server.log
  exit 1
fi

start_server
run_bot recover-committed 8
if ! wait "$BOT_PID"; then
  echo "Staging bot failed; server log follows."
  cat server.log
  exit 1
fi
BOT_PID=""

printf 'stop\n' >&3
wait "$SERVER_PID"
SERVER_PID=""
exec 3>&-

echo "STAGING_CRASH_TEST_PASS: 1000 concurrent transfers conserved funds; uncommitted item removal refunded exactly once; committed removal was not refunded after restart."
