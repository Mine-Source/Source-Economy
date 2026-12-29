#!/usr/bin/env bash
set -euo pipefail

PLUGIN_JAR="$(realpath "${1:?Usage: paper-smoke-test.sh path/to/Source-Economy.jar [paper|purpur|spigot]}")"
SERVER_TYPE="${2:-paper}"
SERVER_JAR="server.jar"
TMP_DIR="$(mktemp -d)"
SERVER_PID=""

cleanup() {
  if [[ -n "$SERVER_PID" ]] && kill -0 "$SERVER_PID" 2>/dev/null; then
    kill -TERM "$SERVER_PID" 2>/dev/null || true
    wait "$SERVER_PID" 2>/dev/null || true
  fi
  exec 3>&- 2>/dev/null || true
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT

USER_AGENT="Source-Economy-CI/1.0 (https://github.com/Mine-Source/Source-Economy)"
case "$SERVER_TYPE" in
  paper)
    API_URL="https://fill.papermc.io/v3/projects/paper/versions/1.21.11/builds?channel=STABLE"
    BUILDS="$(curl -fsSL --retry 4 --retry-delay 2 --retry-all-errors -H "User-Agent: $USER_AGENT" "$API_URL")"
    SERVER_URL="$(jq -r 'first(.[] | select(.channel == "STABLE") | .downloads."server:default".url) // empty' <<< "$BUILDS")"
    SERVER_SHA="$(jq -r 'first(.[] | select(.channel == "STABLE") | .downloads."server:default".checksums.sha256) // empty' <<< "$BUILDS")"
    if [[ -z "$SERVER_URL" || -z "$SERVER_SHA" ]]; then
      echo "No stable Paper 1.21.11 build or checksum was returned by PaperMC."
      exit 1
    fi
    curl -fsSL --retry 4 --retry-delay 2 --retry-all-errors -H "User-Agent: $USER_AGENT" "$SERVER_URL" -o "$TMP_DIR/$SERVER_JAR"
    echo "$SERVER_SHA  $TMP_DIR/$SERVER_JAR" | sha256sum --check --status
    ;;
  purpur)
    SERVER_URL="https://api.purpurmc.org/v2/purpur/1.21.11/latest/download"
    curl -fsSL --retry 4 --retry-delay 2 --retry-all-errors "$SERVER_URL" -o "$TMP_DIR/$SERVER_JAR"
    ;;
  spigot)
    if [[ -n "${SPIGOT_SERVER_JAR:-}" ]]; then
      test -s "$SPIGOT_SERVER_JAR"
      cp "$SPIGOT_SERVER_JAR" "$TMP_DIR/$SERVER_JAR"
    else
      curl -fsSL --retry 4 --retry-delay 2 --retry-all-errors \
        "https://hub.spigotmc.org/jenkins/job/BuildTools/lastSuccessfulBuild/artifact/target/BuildTools.jar" \
        -o "$TMP_DIR/BuildTools.jar"
      (cd "$TMP_DIR" && java -jar BuildTools.jar --rev 1.21.11 --compile SPIGOT)
      SPIGOT_JAR="$(find "$TMP_DIR" -maxdepth 1 -type f -name 'spigot-1.21.11.jar' -print -quit)"
      if [[ -z "$SPIGOT_JAR" ]]; then
        echo "BuildTools did not produce a Spigot 1.21.11 server jar."
        exit 1
      fi
      cp "$SPIGOT_JAR" "$TMP_DIR/$SERVER_JAR"
      if [[ "${SPIGOT_SERVER_ARTIFACT:-false}" == "true" ]]; then
        mkdir -p "${GITHUB_WORKSPACE:-$(pwd)}/ci-artifacts"
        cp "$TMP_DIR/$SERVER_JAR" "${GITHUB_WORKSPACE:-$(pwd)}/ci-artifacts/spigot-1.21.11.jar"
        (cd "${GITHUB_WORKSPACE:-$(pwd)}/ci-artifacts" && sha256sum spigot-1.21.11.jar > spigot-1.21.11.jar.sha256)
      fi
    fi
    ;;
  *)
    echo "Unsupported server type: $SERVER_TYPE"
    exit 2
    ;;
esac
test -s "$TMP_DIR/$SERVER_JAR"
jar tf "$TMP_DIR/$SERVER_JAR" >/dev/null

mkdir -p "$TMP_DIR/plugins"
cp "$PLUGIN_JAR" "$TMP_DIR/plugins/Source-Economy.jar"

if [[ "${COMPATIBILITY_PROBE:-false}" == "true" ]]; then
  curl -fsSL "https://github.com/MilkBowl/Vault/releases/download/1.7.3/Vault.jar" -o "$TMP_DIR/plugins/Vault.jar"
  curl -fsSL "https://github.com/PlaceholderAPI/PlaceholderAPI/releases/download/2.12.3/PlaceholderAPI-2.12.3.jar" -o "$TMP_DIR/plugins/PlaceholderAPI.jar"
  LP_URL="$(curl -fsSL "https://metadata.luckperms.net/data/downloads" | python3 -c 'import json,sys; print(json.load(sys.stdin)["downloads"]["bukkit"])')"
  curl -fsSL "$LP_URL" -o "$TMP_DIR/plugins/LuckPerms.jar"
  mkdir -p "$TMP_DIR/probe-classes"
  MAVEN_CP="$(find "$HOME/.m2/repository" -type f -name '*.jar' ! -path '*/org/spigotmc/spigot-api/*' -print | paste -sd: -)"
  javac --release 21 -cp "$MAVEN_CP:$PLUGIN_JAR:$TMP_DIR/plugins/Vault.jar:$TMP_DIR/plugins/PlaceholderAPI.jar" \
    -d "$TMP_DIR/probe-classes" "$GITHUB_WORKSPACE/.github/compat/CompatProbe.java"
  cp "$GITHUB_WORKSPACE/.github/compat/plugin.yml" "$TMP_DIR/probe-classes/plugin.yml"
  jar --create --file "$TMP_DIR/plugins/CompatProbe.jar" -C "$TMP_DIR/probe-classes" .

  # Load a deliberately conflicting org.sqlite.JDBC from another plugin first.
  # Source Economy must still use its own bundled driver through the isolated child-first loader.
  mkdir -p "$TMP_DIR/sqlite-conflict-classes"
  SQLITE_PROBE_CP="$(find "$HOME/.m2/repository" -type f -name '*.jar' ! -path '*/org/xerial/sqlite-jdbc/*' ! -path '*/org/spigotmc/spigot-api/*' -print | paste -sd: -)"
  javac --release 21 -cp "$SQLITE_PROBE_CP" -d "$TMP_DIR/sqlite-conflict-classes" \
    "$GITHUB_WORKSPACE/.github/compat/sqlite-conflict/JDBC.java" \
    "$GITHUB_WORKSPACE/.github/compat/sqlite-conflict/ConflictProbe.java"
  cp "$GITHUB_WORKSPACE/.github/compat/sqlite-conflict/plugin.yml" "$TMP_DIR/sqlite-conflict-classes/plugin.yml"
  jar --create --file "$TMP_DIR/plugins/SQLiteConflictProbe.jar" -C "$TMP_DIR/sqlite-conflict-classes" .

  jar tf "$TMP_DIR/plugins/Vault.jar" | grep -q 'plugin.yml'
  jar tf "$TMP_DIR/plugins/PlaceholderAPI.jar" | grep -q 'plugin.yml'
  jar tf "$TMP_DIR/plugins/LuckPerms.jar" | grep -q 'plugin.yml'
fi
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
mkfifo server.stdin
exec 3<> server.stdin
timeout --signal=TERM --kill-after=15s 270s java -Xms512M -Xmx1G -jar "$SERVER_JAR" --nogui < server.stdin > server.log 2>&1 &
SERVER_PID=$!

for _ in $(seq 1 120); do
  if grep -q "Source Economy enabled" server.log 2>/dev/null; then
    if grep -E "SEVERE.*Module .* failed to start|SEVERE.*No se pudo abrir la base de datos" server.log; then
      echo "Source-Economy logged a startup failure."
      cat server.log
      exit 1
    fi
    if ! grep -q "Source Economy enabled (16 modules, MC 1.21.11)" server.log; then
      echo "Source-Economy did not enable all 16 default modules on $SERVER_TYPE 1.21.11."
      cat server.log
      exit 1
    fi
    grep -E "SQLite JDBC|Source Economy enabled" server.log
    echo "Source-Economy successfully enabled all 16 modules on $SERVER_TYPE 1.21.11."

    if [[ "${COMPATIBILITY_PROBE:-false}" == "true" ]]; then
      CONFLICT_LINE="$(grep -n 'SQLITE_CONFLICT_PROBE: LOADED' server.log | head -n 1 | cut -d: -f1 || true)"
      ECONOMY_LINE="$(grep -n '\[SourceEconomy\] Enabling SourceEconomy' server.log | head -n 1 | cut -d: -f1 || true)"
      if [[ -z "$CONFLICT_LINE" || -z "$ECONOMY_LINE" || "$CONFLICT_LINE" -ge "$ECONOMY_LINE" ]]; then
        echo "The deliberate SQLite classloader collision was not loaded before Source Economy."
        cat server.log
        exit 1
      fi
      if [[ "${REQUIRE_SQLITE_CONFLICT:-false}" == "true" ]] &&
          ! grep -q 'Detected server-shared SQLite JDBC from .*SQLiteConflictProbe.jar' server.log; then
        echo "The Spigot classloader did not expose the deliberately conflicting SQLite class to the test."
        cat server.log
        exit 1
      fi
      if ! grep -q 'SQLite JDBC 3.55 loaded from Source Economy JAR via isolated child-first classloader' server.log; then
        echo "Source Economy did not load its own SQLite driver through the isolated child-first classloader."
        cat server.log
        exit 1
      fi
      echo "SQLite classloader collision isolation passed."

      for _ in $(seq 1 60); do
        if grep -q 'COMPAT_PROBE: FAIL' server.log; then
          echo "Compatibility integration probe failed."
          cat server.log
          exit 1
        fi
        grep -q 'COMPAT_PROBE: PASS' server.log && break
        sleep 1
      done
      if ! grep -q 'COMPAT_PROBE: PASS' server.log; then
        echo "Compatibility integration probe did not complete."
        cat server.log
        exit 1
      fi
      echo "Vault, PlaceholderAPI, LuckPerms, and Source-Economy API integration passed."
    fi

    # Exercise the actual backup/restore path on an empty offline-mode staging server.
    printf 'eco backup\n' >&3
    BACKUP=""
    for _ in $(seq 1 30); do
      BACKUP="$(grep -Eo 'economy-manual-[0-9]{8}-[0-9]{6}-[0-9]{3}-[a-f0-9]{8}\.db' server.log | tail -n 1 || true)"
      [[ -n "$BACKUP" ]] && break
      sleep 1
    done
    if [[ -z "$BACKUP" ]]; then
      echo "Manual database backup did not complete."
      cat server.log
      exit 1
    fi

    printf 'eco restore %s\n' "$BACKUP" >&3
    for _ in $(seq 1 120); do
      ENABLED_COUNT="$(grep -c 'Source Economy enabled (16 modules, MC 1.21.11)' server.log || true)"
      if [[ "$ENABLED_COUNT" -ge 2 ]] && grep -q 'Base de datos restaurada correctamente' server.log; then
        break
      fi
      if ! kill -0 "$SERVER_PID" 2>/dev/null; then
        echo "Server stopped during database restore staging."
        cat server.log
        exit 1
      fi
      sleep 1
    done
    ENABLED_COUNT="$(grep -c 'Source Economy enabled (16 modules, MC 1.21.11)' server.log || true)"
    if [[ "$ENABLED_COUNT" -lt 2 ]] || ! grep -q 'Base de datos restaurada correctamente' server.log; then
      echo "Database restore did not complete and re-enable all modules."
      cat server.log
      exit 1
    fi

    if [[ "${COMPATIBILITY_PROBE:-false}" == "true" ]]; then
      for _ in $(seq 1 60); do
        if grep -q 'COMPAT_PROBE: FAIL' server.log; then
          echo "Compatibility probe failed after database restore."
          cat server.log
          exit 1
        fi
        PASS_COUNT="$(grep -c 'COMPAT_PROBE: PASS' server.log || true)"
        [[ "$PASS_COUNT" -ge 2 ]] && break
        sleep 1
      done
      PASS_COUNT="$(grep -c 'COMPAT_PROBE: PASS' server.log || true)"
      if [[ "$PASS_COUNT" -lt 2 ]]; then
        echo "Compatibility integrations did not recover after plugin restore."
        cat server.log
        exit 1
      fi
      echo "Vault, PlaceholderAPI, LuckPerms, and Source-Economy API recovered after restore."
    fi

    echo "Source-Economy backup and restore completed successfully on $SERVER_TYPE 1.21.11."

    kill -TERM "$SERVER_PID" 2>/dev/null || true
    wait "$SERVER_PID" 2>/dev/null || true
    SERVER_PID=""
    exit 0
  fi

  if ! kill -0 "$SERVER_PID" 2>/dev/null; then
    echo "Server stopped before Source-Economy finished enabling."
    cat server.log
    exit 1
  fi
  sleep 2
done

echo "Timed out waiting for Source-Economy to enable on $SERVER_TYPE 1.21.11."
cat server.log
exit 1
