#!/bin/bash
set -euo pipefail
case "${DATABASE_URL:-}" in
  postgres://*|postgresql://*)
    db_location="${DATABASE_URL#*://}"
    db_host_path="${db_location#*@}"
    export DATABASE_URL="jdbc:postgresql://${db_host_path}"
    ;;
esac
: "${DATABASE_URL:?DATABASE_URL is required}"
export PORT="${PORT:-10000}"
export SERVER_PORT=8080
# Render secret file: Aiven Kafka CA certificate (PEM).
# Kafka accepts PEM truststore files directly; retain hostname verification.
if [[ "${KAFKA_SECURITY_PROTOCOL:-}" == "SASL_SSL" || "${KAFKA_SECURITY_PROTOCOL:-}" == "SSL" ]]; then
  ca_file=/etc/secrets/ca.pem
  if [[ ! -s "$ca_file" ]]; then
    echo "Kafka TLS: CA file missing or empty at $ca_file" >&2
    exit 1
  fi
  echo "Kafka TLS: configuring PEM truststore"
  export SPRING_KAFKA_PROPERTIES_SSL_TRUSTSTORE_TYPE=PEM
  export SPRING_KAFKA_PROPERTIES_SSL_TRUSTSTORE_LOCATION="$ca_file"
  export SPRING_KAFKA_PROPERTIES_SSL_ENDPOINT_IDENTIFICATION_ALGORITHM=https
fi
sed -e "s/{{PORT}}/${PORT}/g" -e "s/{{SERVER_PORT}}/${SERVER_PORT}/g" /etc/nginx/templates/default.conf.template > /etc/nginx/conf.d/default.conf
nginx -t
java -Dserver.port=8080 -jar /app/app.jar &
java_pid=$!
nginx -g 'daemon off;' &
nginx_pid=$!
trap 'kill -TERM "$java_pid" "$nginx_pid" 2>/dev/null || true; wait || true' EXIT
trap 'exit 143' TERM
trap 'exit 130' INT
wait -n "$java_pid" "$nginx_pid"
