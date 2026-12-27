#!/usr/bin/env bash
set -euo pipefail

JAR="$(realpath "${1:?Usage: verify-jar-boundaries.sh path/to/Source-Economy.jar}")"
CONTENTS="$(jar tf "$JAR")"

for required in plugin.yml config.yml messages.yml org/sqlite/JDBC.class org/sqlite/core/NativeDB.class META-INF/services/java.sql.Driver; do
  if ! grep -Fqx "$required" <<< "$CONTENTS"; then
    echo "Required JAR entry missing: $required"
    exit 1
  fi
done

if ! grep -Eq '^org/sqlite/native/.+\.(so|dll|dylib)"$(unzip -p "$JAR" META-INF/services/java.sql.Driver)"
grep -qx 'org.sqlite.JDBC' <<< "$SERVICES"

for forbidden in \
  'org/bukkit/' \
  'org/spigotmc/' \
  'io/papermc/paper/' \
  'net/kyori/adventure/' \
  'net/milkbowl/vault/' \
  'me/clip/placeholderapi/' \
  'net/luckperms/api/' \
  'org/junit/' \
  'com/minesource/economy/staging/'; do
  if grep -Fq "$forbidden" <<< "$CONTENTS"; then
    echo "External/test-only classes must not be shaded into the plugin: $forbidden"
    exit 1
  fi
done

echo "JAR boundary verification passed: SQLite JDBC classes and native libraries are bundled; server, optional integration, test, and staging APIs are not shaded."
 <<< "$CONTENTS"; then
  echo "SQLite JDBC native libraries are missing from the distributable JAR."
  exit 1
fi

SERVICES="$(unzip -p "$JAR" META-INF/services/java.sql.Driver)"
grep -qx 'org.sqlite.JDBC' <<< "$SERVICES"

for forbidden in \
  'org/bukkit/' \
  'org/spigotmc/' \
  'io/papermc/paper/' \
  'net/kyori/adventure/' \
  'net/milkbowl/vault/' \
  'me/clip/placeholderapi/' \
  'net/luckperms/api/' \
  'org/junit/' \
  'com/minesource/economy/staging/'; do
  if grep -Fq "$forbidden" <<< "$CONTENTS"; then
    echo "External/test-only classes must not be shaded into the plugin: $forbidden"
    exit 1
  fi
done

echo "JAR boundary verification passed: SQLite JDBC is bundled; server, optional integration, test, and staging APIs are not shaded."
