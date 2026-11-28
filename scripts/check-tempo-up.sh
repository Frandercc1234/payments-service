#!/usr/bin/env bash
# Comprueba que Prometheus puede leer a Tempo: up{job="tempo"} == 1.
# Un Tempo colgado sigue "running" para Docker (pasó en P2 con 100 pagos/s), pero deja de responder a /metrics y
# Prometheus marca up = 0. Espera hasta ~15 s para dar tiempo a una lectura nueva (Prometheus lee cada 1–5 s).
# Requiere: curl. Uso: ./scripts/check-tempo-up.sh
set -euo pipefail

PROM="${PROM:-http://localhost:9090}"
value=""
for _ in $(seq 1 15); do
  value=$(curl -fsS -G "$PROM/api/v1/query" --data-urlencode 'query=up{job="tempo"}' \
    | grep -o '"value":\[[^]]*\]' | head -1 | sed -E 's/.*,"([^"]*)"\]/\1/' || true)
  [ "$value" = "1" ] && { echo "OK: Tempo responde (up{job=\"tempo\"} = 1)"; exit 0; }
  sleep 1
done
echo "FALLO: Prometheus no puede leer a Tempo (up{job=\"tempo\"} = ${value:-sin dato}); Tempo está caído o colgado" >&2
exit 1
