#!/usr/bin/env bash
set -euo pipefail

PLUGIN_JAR="$(realpath "${1:?Usage: paper-smoke-test.sh path/to/Source-Economy.jar}")"
TMP_DIR="$(mktemp -d)"
SERVER_PID=""

cleanup() {
  if [[ -n "$SERVER_PID" ]] && kill -0 "$SERVER_PID" 2>/dev/null; then
    kill -TERM "$SERVER_PID" 2>/dev/null || true
    wait "$SERVER_PID" 2>/dev/null || true
  fi
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT

USER_AGENT="Source-Economy-CI/1.0 (https://github.com/Mine-Source/Source-Economy)"
API_URL="https://fill.papermc.io/v3/projects/paper/versions/1.21.11/builds?channel=STABLE"
BUILDS="$(curl -fsSL --retry 4 --retry-delay 2 --retry-all-errors -H "User-Agent: $USER_AGENT" "$API_URL")"
PAPER_URL="$(jq -r 'first(.[] | select(.channel == "STABLE") | .downloads."server:default".url) // empty' <<< "$BUILDS")"
PAPER_SHA="$(jq -r 'first(.[] | select(.channel == "STABLE") | .downloads."server:default".checksums.sha256) // empty' <<< "$BUILDS")"

if [[ -z "$PAPER_URL" || -z "$PAPER_SHA" ]]; then
  echo "No stable Paper 1.21.11 build or checksum was returned by PaperMC."
  exit 1
fi

curl -fsSL --retry 4 --retry-delay 2 --retry-all-errors -H "User-Agent: $USER_AGENT" "$PAPER_URL" -o "$TMP_DIR/paper.jar"
echo "$PAPER_SHA  $TMP_DIR/paper.jar" | sha256sum --check --status

mkdir -p "$TMP_DIR/plugins"
cp "$PLUGIN_JAR" "$TMP_DIR/plugins/Source-Economy.jar"
printf 'eula=true\n' > "$TMP_DIR/eula.txt"
cat > "$TMP_DIR/server.properties" <<'PROPERTIES'
online-mode=false
server-port=25566
motd=Source-Economy CI smoke test
view-distance=3
simulation-distance=3
spawn-protection=0
PROPERTIES

cd "$TMP_DIR"
timeout --signal=TERM --kill-after=15s 270s java -Xms512M -Xmx1G -jar paper.jar --nogui > server.log 2>&1 &
SERVER_PID=$!

for _ in $(seq 1 120); do
  if grep -q "Source-Economy enabled" server.log 2>/dev/null; then
    if grep -E "SEVERE.*Module .* failed to start|SEVERE.*No se pudo abrir la base de datos" server.log; then
      echo "Source-Economy logged a startup failure."
      cat server.log
      exit 1
    fi
    if ! grep -q "Source-Economy enabled (16 modules, MC 1.21.11)" server.log; then
      echo "Source-Economy did not enable all 16 default modules on Paper 1.21.11."
      cat server.log
      exit 1
    fi
    grep -E "SQLite JDBC|Source-Economy enabled" server.log
    echo "Source-Economy successfully enabled all 16 modules on Paper 1.21.11."
    kill -TERM "$SERVER_PID" 2>/dev/null || true
    wait "$SERVER_PID" 2>/dev/null || true
    SERVER_PID=""
    exit 0
  fi

  if ! kill -0 "$SERVER_PID" 2>/dev/null; then
    echo "Paper stopped before Source-Economy finished enabling."
    cat server.log
    exit 1
  fi
  sleep 2
done

echo "Timed out waiting for Source-Economy to enable on Paper 1.21.11."
cat server.log
exit 1
