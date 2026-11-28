#!/usr/bin/env bash
# Memoria de cada contenedor del clúster según el kubelet (/stats/summary): rssBytes es la memoria propia (anon del
# cgroup), workingSetBytes es lo que Kubernetes compara contra el límite para desalojar, y usageBytes incluye la caché.
# Termina con error si la memoria propia de algún contenedor pasa del 90 % de su límite.
# Requiere: kubectl y jq. Uso: ./scripts/k8s-memory.sh [contexto]
set -euo pipefail
CTX="${1:-kind-payments}"
NODE=$(kubectl --context "$CTX" get nodes -o jsonpath='{.items[0].metadata.name}')

limits=$(kubectl --context "$CTX" get pods -o json | jq -r '
  .items[] | .metadata.name as $p | .spec.containers[] | "\($p)/\(.name) \(.resources.limits.memory // "-")"')
mib() { awk -v b="$1" 'BEGIN { printf "%.0f", b / 1048576 }'; }
to_bytes() { case "$1" in *Gi) echo $(( ${1%Gi} * 1073741824 ));; *Mi) echo $(( ${1%Mi} * 1048576 ));; *) echo 0;; esac; }

printf '| Contenedor | Propia (rss) | Working set | Total (con caché) | Límite | Propia / límite |\n|---|---:|---:|---:|---:|---:|\n'
fail=0
while read -r name rss ws usage; do
  limit=$(awk -v n="$name" '$1 == n { print $2 }' <<<"$limits")
  lb=$(to_bytes "${limit:--}")
  pct="-"; [ "$lb" -gt 0 ] && pct="$(( rss * 100 / lb )) %"
  printf '| %s | %s MiB | %s MiB | %s MiB | %s | %s |\n' "$name" "$(mib "$rss")" "$(mib "$ws")" "$(mib "$usage")" "${limit:--}" "$pct"
  if [ "$lb" -gt 0 ] && [ $(( rss * 100 / lb )) -ge 90 ]; then echo "FALLO: $name usa más del 90 % de su límite" >&2; fail=1; fi
done < <(kubectl --context "$CTX" get --raw "/api/v1/nodes/$NODE/proxy/stats/summary" | jq -r '
  .pods[] | select(.podRef.namespace == "default") | .podRef.name as $p | .containers[]
  | "\($p)/\(.name) \(.memory.rssBytes // 0) \(.memory.workingSetBytes // 0) \(.memory.usageBytes // 0)"' | sort)
exit "$fail"
