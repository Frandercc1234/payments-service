#!/usr/bin/env bash
# Comprueba en Tempo que el pago de la prueba de humo dejó UNA sola traza que cruza los tres procesos:
#   payments-api (HTTP + base + outbox) -> payments-relay (outbox -> RabbitMQ) -> notifications-service (consumidor).
# Requiere: curl. Uso: ./scripts/verify-trace.sh <paymentId>   (la prueba de humo imprime el id)
set -euo pipefail

TEMPO="${TEMPO:-http://localhost:3200}"
PID="${1:?Uso: $0 <paymentId>}"

# 1) Se busca SOLO el span del relay que publicó el payment.created de ESTE pago (el mismo pago tiene otra traza, la del
#    webhook payment.confirmed). 2) Se pide la traza COMPLETA por su id y ahí se exigen los tres procesos y los tramos.
#
# No se usa una búsqueda "{relay} && {api} && {consumidor}": Tempo evalúa la búsqueda por bloques, y si el evento esperó
# en el outbox más que el tiempo en que Tempo cierra una traza inactiva (~10 s; p. ej. con el relay todavía arrancando),
# los spans de la API quedan en otro bloque y la búsqueda no los ve juntos aunque la traza esté completa. Pasó en CI con
# outbox.wait_ms=15524. Pedir la traza por id junta todos los bloques.
QUERY="{ span.payment.id = \"$PID\" && name = \"outbox relay payment.created\" }"

echo "Buscando en Tempo la traza del pago $PID"
TRACE_ID=""
for _ in $(seq 1 30); do
  TRACE_ID=$(curl -fsS -G "$TEMPO/api/search" --data-urlencode "q=$QUERY" --data-urlencode "limit=1" \
    | grep -o '"traceID":"[0-9a-f]*"' | head -1 | sed -E 's/.*"([0-9a-f]+)"$/\1/' || true)
  [ -n "$TRACE_ID" ] && break
  sleep 2
done
if [ -z "$TRACE_ID" ]; then
  echo "FALLO: Tempo no tiene el span del relay que publicó el payment.created del pago $PID" >&2
  # Diagnóstico: qué parte de la consulta no aparece. Si el span del relay existe pero no comparte traza con la API,
  # el traceparent no llegó al outbox; si no existe, el relay no exportó (o no publicó).
  diag() {
    local n
    n=$(curl -sS -G "$TEMPO/api/search" --data-urlencode "q=$2" --data-urlencode "limit=20" | grep -o '"traceID"' | wc -l)
    echo "   $1: $n traza(s)" >&2
  }
  diag "span del relay de este pago (payment.created)" "{ span.payment.id = \"$PID\" && name = \"outbox relay payment.created\" }"
  diag "cualquier span con este payment.id" "{ span.payment.id = \"$PID\" }"
  diag "trazas con spans de payments-api" "{ resource.service.name = \"payments-api\" }"
  diag "trazas con spans de payments-relay" "{ resource.service.name = \"payments-relay\" }"
  diag "trazas con spans de notifications-service" "{ resource.service.name = \"notifications-service\" }"
  RELAY_TRACE=$(curl -sS -G "$TEMPO/api/search" --data-urlencode "q={ span.payment.id = \"$PID\" && name = \"outbox relay payment.created\" }" \
    --data-urlencode "limit=1" | grep -o '"traceID":"[0-9a-f]*"' | head -1 | sed -E 's/.*"([0-9a-f]+)"$/\1/' || true)
  if [ -n "$RELAY_TRACE" ]; then
    echo "   servicios en la traza del relay ($RELAY_TRACE):" >&2
    curl -sS -H 'Accept: application/json' "$TEMPO/api/traces/$RELAY_TRACE" \
      | grep -o '"stringValue":"\(payments-api\|payments-relay\|notifications-service\)"' | sort | uniq -c | sed 's/^/     /' >&2
  fi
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

# Qué spans tiene la traza (cantidad y nombre). Con la instrumentación JDBC cada sentencia SQL es un span propio:
# aquí se ve, por ejemplo, si antes de cada INSERT aparece un SELECT de la misma tabla.
echo "Spans de la traza (cantidad, nombre):"
printf '%s' "$TRACE" | grep -o '"name":"[^"]*"' | sed -E 's/"name":"(.*)"/\1/' | grep -v -E '^(io\.opentelemetry|cr\.portfolio)' \
  | sort | uniq -c | sort -k2 | sed 's/^/   /'
