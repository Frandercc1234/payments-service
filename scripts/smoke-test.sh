#!/usr/bin/env bash
# Prueba de humo de punta a punta contra el stack levantado con `docker compose up`:
#   pago -> outbox -> relay -> RabbitMQ -> notifications-service (y lo mismo con la confirmación por webhook).
# Con tokens reales de Keycloak (client credentials): el backend del comercio crea y consulta; además comprueba el 401
# sin token y el 403 del cliente de solo consulta al crear.
# Requiere: curl, openssl. Uso: ./scripts/smoke-test.sh
set -euo pipefail

API="${API:-http://localhost:8082}"
NOTIF="${NOTIF:-http://localhost:8081}"
SECRET="${WEBHOOK_SECRET:-dev-only-secret-change-me}"
KEYCLOAK="${KEYCLOAK:-http://localhost:8180}"
CLIENT_SECRET="${MERCHANT_CLIENT_SECRET:-dev-merchant-backend-secret}"
QUERY_CLIENT_SECRET="${QUERY_CLIENT_SECRET:-dev-merchant-solo-consulta-secret}"
JSON='Content-Type: application/json'

# Token por client credentials (RFC 6749 §4.4): el cliente se autentica con su id y secreto, sin usuario.
token() {
  curl -fsS -X POST "$KEYCLOAK/realms/payments/protocol/openid-connect/token" \
    -d grant_type=client_credentials -d "client_id=$1" -d "client_secret=$2" \
    | sed -E 's/.*"access_token":"([^"]+)".*/\1/'
}
echo "0) Tokens de Keycloak (client credentials)"
TOKEN=$(token merchant-backend "$CLIENT_SECRET")
QUERY_TOKEN=$(token merchant-solo-consulta "$QUERY_CLIENT_SECRET")
AUTH="Authorization: Bearer $TOKEN"
status() { curl -s -o /dev/null -w '%{http_code}' "$@"; }

S=$(status -X POST "$API/payments" -H "$JSON" -H "Idempotency-Key: smoke-anon-$RANDOM" -d '{}')
[ "$S" = 401 ] || { echo "FALLO: sin token se esperaba 401 y respondió $S" >&2; exit 1; }
S=$(status -X POST "$API/accounts" -H "$JSON" -H "Authorization: Bearer $QUERY_TOKEN" \
  -d '{"ownerName":"X","currency":"CRC","initialBalance":0}')
[ "$S" = 403 ] || { echo "FALLO: el cliente de solo consulta al crear debía recibir 403 y recibió $S" >&2; exit 1; }
S=$(status "$NOTIF/notifications?paymentId=00000000-0000-0000-0000-000000000000")
[ "$S" = 401 ] || { echo "FALLO: notificaciones sin token se esperaba 401 y respondió $S" >&2; exit 1; }
echo "   ok: 401 sin token (API y notificaciones), 403 del cliente de solo consulta al crear"

id_of() { sed -E 's/.*"id":"([^"]+)".*/\1/'; }
count_notifications() { curl -fsS -H "Authorization: Bearer $QUERY_TOKEN" "$NOTIF/notifications?paymentId=$PID" | grep -o '"eventType"' | wc -l | tr -d ' '; }

wait_for_notifications() {
  local expected="$1"
  for _ in $(seq 1 60); do
    [ "$(count_notifications)" -ge "$expected" ] && return 0
    sleep 1
  done
  echo "FALLO: no llegaron $expected notificaciones en 60 s (hay $(count_notifications))" >&2
  exit 1
}

echo "1) Crear dos cuentas y un pago"
A=$(curl -fsS -X POST "$API/accounts" -H "$JSON" -H "$AUTH" -d '{"ownerName":"Ana","currency":"CRC","initialBalance":100000}' | id_of)
B=$(curl -fsS -X POST "$API/accounts" -H "$JSON" -H "$AUTH" -d '{"ownerName":"Beto","currency":"CRC","initialBalance":0}' | id_of)
PID=$(curl -fsS -X POST "$API/payments" -H "$JSON" -H "$AUTH" -H "Idempotency-Key: smoke-$(date +%s)-$RANDOM" \
  -d "{\"sourceAccountId\":\"$A\",\"destinationAccountId\":\"$B\",\"amount\":25000,\"currency\":\"CRC\"}" | id_of)
echo "   pago $PID"
# Para encadenar otras verificaciones (p. ej. scripts/verify-trace.sh en CI) con el mismo pago.
if [ -n "${SMOKE_PAYMENT_ID_FILE:-}" ]; then echo "$PID" > "$SMOKE_PAYMENT_ID_FILE"; fi

echo "2) Esperar la notificación payment.created (outbox -> relay -> RabbitMQ -> consumidor)"
wait_for_notifications 1

echo "3) Confirmación del proveedor (webhook firmado)"
BODY="{\"eventId\":\"smoke-$(date +%s)-$RANDOM\",\"type\":\"payment.confirmed\",\"paymentId\":\"$PID\"}"
SIG=$(printf '%s' "$BODY" | openssl dgst -sha256 -hmac "$SECRET" -hex | sed 's/^.* //')
curl -fsS -X POST "$API/webhooks/provider" -H "$JSON" -H "X-Signature: sha256=$SIG" -d "$BODY" >/dev/null
wait_for_notifications 2

echo "4) Reenviar el MISMO webhook: no debe generar otra notificación"
curl -fsS -X POST "$API/webhooks/provider" -H "$JSON" -H "X-Signature: sha256=$SIG" -d "$BODY" >/dev/null
sleep 3

FINAL=$(count_notifications)
if [ "$FINAL" != "2" ]; then
  echo "FALLO: se esperaban exactamente 2 notificaciones y hay $FINAL" >&2
  exit 1
fi
STATUS=$(curl -fsS -H "Authorization: Bearer $QUERY_TOKEN" "$API/payments/$PID" | sed -E 's/.*"status":"([A-Z]+)".*/\1/')
[ "$STATUS" = CONFIRMED ] || { echo "FALLO: el pago debía quedar CONFIRMED y está $STATUS" >&2; exit 1; }
echo "OK: 2 notificaciones (payment.created y payment.confirmed) para el pago $PID, CONFIRMED leído con el cliente de solo consulta"
