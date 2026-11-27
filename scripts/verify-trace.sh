#!/usr/bin/env bash
# Comprueba en Tempo que el pago de la prueba de humo dejó UNA sola traza que cruza los tres procesos:
#   payments-api (HTTP + base + outbox) -> payments-relay (outbox -> RabbitMQ) -> notifications-service (consumidor).
# Requiere: curl. Uso: ./scripts/verify-trace.sh <paymentId>   (la prueba de humo imprime el id)
set -euo pipefail

TEMPO="${TEMPO:-http://localhost:3200}"
PID="${1:?Uso: $0 <paymentId>}"

# TraceQL: la traza que contiene el span del relay que publicó el payment.created de ESTE pago y, además, spans de la API
# y del consumidor. Se filtra por el nombre del span porque el mismo pago tiene otra traza (la del webhook payment.confirmed).
QUERY="{ span.payment.id = \"$PID\" && name = \"outbox relay payment.created\" } && { resource.service.name = \"payments-api\" } && { resource.service.name = \"notifications-service\" }"

echo "Buscando en Tempo la traza del pago $PID"
TRACE_ID=""
for _ in $(seq 1 30); do
  TRACE_ID=$(curl -fsS -G "$TEMPO/api/search" --data-urlencode "q=$QUERY" --data-urlencode "limit=1" \
    | grep -o '"traceID":"[0-9a-f]*"' | head -1 | sed -E 's/.*"([0-9a-f]+)"$/\1/' || true)
  [ -n "$TRACE_ID" ] && break
  sleep 2
done
if [ -z "$TRACE_ID" ]; then
  echo "FALLO: no hay en Tempo una traza que una API, relay y consumidor para el pago $PID" >&2
  exit 1
fi

TRACE=$(curl -fsS -H 'Accept: application/json' "$TEMPO/api/traces/$TRACE_ID")
fail=0
for service in payments-api payments-relay notifications-service; do
  if printf '%s' "$TRACE" | grep -q "\"stringValue\":\"$service\""; then
    echo "   ok: spans de $service"
  else
    echo "   FALTA: ningún span de $service" >&2; fail=1
  fi
done
for span in "POST /payments" "outbox_events" "outbox relay payment.created" "publish" "process"; do
  if printf '%s' "$TRACE" | grep -q "\"name\":\"[^\"]*$span"; then
    echo "   ok: span \"$span\""
  else
    echo "   FALTA: span \"$span\"" >&2; fail=1
  fi
done
[ "$fail" -eq 0 ] || exit 1
echo "OK: traza $TRACE_ID de punta a punta ($TEMPO/api/traces/$TRACE_ID)"
