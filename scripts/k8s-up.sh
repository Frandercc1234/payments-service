#!/usr/bin/env bash
# Levanta payments-service completo en un clúster kind desde cero: crea el clúster, construye y carga las imágenes,
# instala el chart y espera a que todo esté listo. Si algo no queda listo a tiempo, muestra los eventos y los logs de
# los pods que fallaron y termina con error.
#
# Requiere: docker, kind, helm y kubectl. Pensado para GitHub Actions (workflow k8s.yml): en la máquina de desarrollo
# levanta ~4,9 GB de límites de memoria. Uso: ./scripts/k8s-up.sh      (borrar: kind delete cluster --name payments)
set -euo pipefail
cd "$(dirname "$0")/.."

CLUSTER="${CLUSTER:-payments}"
TIMEOUT="${K8S_TIMEOUT:-10m}"     # cuánto espera helm --wait a que TODO esté listo (incluye el arranque de las JVM)
NODE_IMAGE="${KIND_NODE_IMAGE:-kindest/node:v1.37.0@sha256:a1ed56cfb0e7b93589bdf97c8cd566405a265939e3620fc4f5de89adff580ae5}"

echo "1) Clúster kind \"$CLUSTER\" ($NODE_IMAGE)"
if kind get clusters | grep -qx "$CLUSTER"; then
  echo "   ya existe: se reutiliza"
else
  kind create cluster --name "$CLUSTER" --image "$NODE_IMAGE" --config deploy/kind/cluster.yaml --wait 2m
fi

echo "2) Imágenes de los servicios (sin registro: se cargan directo en el nodo)"
docker build -q -t payments-service:dev ./payments-service
docker build -q -t notifications-service:dev ./notifications-service
kind load docker-image --name "$CLUSTER" payments-service:dev notifications-service:dev

echo "3) helm upgrade --install (espera hasta $TIMEOUT)"
if ! helm upgrade --install payments deploy/helm/payments \
    --kube-context "kind-$CLUSTER" \
    --set-file files.realm=keycloak/realm-payments.json \
    --set-file files.tempo=observability/tempo/tempo.yaml \
    --set-file files.prometheus=observability/prometheus/prometheus.yml \
    --set-file files.grafanaDatasources=observability/grafana/provisioning/datasources/datasources.yaml \
    --set-file files.grafanaDashboardsProvider=observability/grafana/provisioning/dashboards/dashboards.yaml \
    --set-file files.dashboard=observability/grafana/dashboards/payments-overview.json \
    --set-file files.postgresInit=docker/postgres/init-notifications-db.sh \
    --wait --timeout "$TIMEOUT"; then
  echo "FALLO: el chart no quedó listo en $TIMEOUT. Estado, eventos y logs de lo que no está listo:" >&2
  kubectl --context "kind-$CLUSTER" get pods -o wide >&2 || true
  kubectl --context "kind-$CLUSTER" get events --sort-by=.lastTimestamp | tail -40 >&2 || true
  for pod in $(kubectl --context "kind-$CLUSTER" get pods -o jsonpath='{range .items[*]}{.metadata.name}{" "}{range .status.containerStatuses[*]}{.ready}{" "}{end}{"\n"}{end}' \
      | awk '/false/ {print $1}'); do
    echo "---- $pod" >&2
    kubectl --context "kind-$CLUSTER" describe pod "$pod" | sed -n '/^Events:/,$p' >&2 || true
    kubectl --context "kind-$CLUSTER" logs "$pod" --all-containers --tail 80 >&2 || true
    kubectl --context "kind-$CLUSTER" logs "$pod" --all-containers --previous --tail 40 >&2 2>/dev/null || true
  done
  exit 1
fi

kubectl --context "kind-$CLUSTER" get pods -o wide
echo "OK: payments-service en Kubernetes. API http://localhost:8082, notificaciones :8081, Keycloak :8180, Grafana :3000"
