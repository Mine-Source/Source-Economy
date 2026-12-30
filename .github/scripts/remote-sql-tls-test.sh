#!/usr/bin/env bash
set -euo pipefail

ROOT="${GITHUB_WORKSPACE:-$(pwd)}"
TMP="$(mktemp -d)"
MYSQL_NAME="source-economy-mysql-tls"
MARIA_NAME="source-economy-mariadb-tls"
cleanup() {
  docker rm -f "$MYSQL_NAME" "$MARIA_NAME" >/dev/null 2>&1 || true
  rm -rf "$TMP"
}
trap cleanup EXIT

mkdir -p "$TMP/certs"
cd "$TMP/certs"
openssl req -x509 -newkey rsa:2048 -nodes -keyout ca-key.pem -out ca.pem -days 2 -sha256 \
  -subj "/CN=Source Economy CI Test CA"
openssl req -newkey rsa:2048 -nodes -keyout server-key.pem -out server.csr \
  -subj "/CN=127.0.0.1"
printf 'subjectAltName=IP:127.0.0.1\nextendedKeyUsage=serverAuth\nkeyUsage=digitalSignature,keyEncipherment\n' > server-ext.cnf
openssl x509 -req -in server.csr -CA ca.pem -CAkey ca-key.pem -CAcreateserial \
  -out server.pem -days 2 -sha256 -extfile server-ext.cnf
openssl req -x509 -newkey rsa:2048 -nodes -keyout wrong-ca-key.pem -out wrong-ca.pem -days 2 -sha256 \
  -subj "/CN=Untrusted Source Economy CI CA"
chmod 644 server-key.pem

keytool -importcert -noprompt -alias source-economy-ci-ca -file ca.pem \
  -keystore "$TMP/trust-valid.p12" -storetype PKCS12 -storepass changeit >/dev/null
keytool -importcert -noprompt -alias wrong-source-economy-ci-ca -file wrong-ca.pem \
  -keystore "$TMP/trust-invalid.p12" -storetype PKCS12 -storepass changeit >/dev/null

docker run -d --name "$MYSQL_NAME" -p 33306:3306 \
  -e MYSQL_ROOT_PASSWORD=source-economy-root-ci -e MYSQL_ROOT_HOST=% \
  -e MYSQL_DATABASE=source_economy_mysql -e MYSQL_USER=source_economy_app \
  -e MYSQL_PASSWORD=source-economy-tls-ci \
  -v "$TMP/certs:/certs:ro" mysql:8.0.17 \
  --ssl-ca=/certs/ca.pem --ssl-cert=/certs/server.pem --ssl-key=/certs/server-key.pem \
  --require_secure_transport=ON >/dev/null

docker run -d --name "$MARIA_NAME" -p 33307:3306 \
  -e MARIADB_ROOT_PASSWORD=source-economy-root-ci -e MARIADB_ROOT_HOST=% \
  -e MARIADB_DATABASE=source_economy_mariadb -e MARIADB_USER=source_economy_app \
  -e MARIADB_PASSWORD=source-economy-tls-ci \
  -v "$TMP/certs:/certs:ro" mariadb:10.8 \
  --ssl-ca=/certs/ca.pem --ssl-cert=/certs/server.pem --ssl-key=/certs/server-key.pem \
  --require-secure-transport=ON >/dev/null

wait_db() {
  local name="$1" user="$2" password="$3"
  for _ in $(seq 1 90); do
    if docker exec "$name" mysqladmin ping -h 127.0.0.1 -u"$user" -p"$password" --silent >/dev/null 2>&1; then
      return 0
    fi
    sleep 2
  done
  docker logs "$name"
  echo "Timed out waiting for $name" >&2
  return 1
}
wait_db "$MYSQL_NAME" root source-economy-root-ci
wait_db "$MARIA_NAME" root source-economy-root-ci
docker exec "$MYSQL_NAME" mysql -uroot -psource-economy-root-ci \
  -e "SET GLOBAL log_bin_trust_function_creators=1" >/dev/null

export MYSQL_TLS_PORT=33306
export MARIADB_TLS_PORT=33307

cd "$ROOT"
# Keep the temporary truststore scoped to the forked test JVM. Passing
# javax.net.ssl.trustStore to Maven itself would also replace Maven's truststore
# and break HTTPS downloads from Maven Central in a clean CI runner.
mvn -B -ntp -Dtest=RemoteSqlTlsIntegrationTest \
  -DargLine="-Djavax.net.ssl.trustStore=$TMP/trust-valid.p12 -Djavax.net.ssl.trustStorePassword=changeit -Djavax.net.ssl.trustStoreType=PKCS12" test

mvn -B -ntp -Dtest=RemoteSqlTlsIntegrationTest \
  -Dsourceeconomy.tls.expectUntrusted=true \
  -DargLine="-Djavax.net.ssl.trustStore=$TMP/trust-invalid.p12 -Djavax.net.ssl.trustStorePassword=changeit -Djavax.net.ssl.trustStoreType=PKCS12" test

echo "REMOTE_SQL_TLS_CERTIFICATION_PASS: MySQL and MariaDB trusted chain, hostname identity, untrusted CA and plaintext rejection."
