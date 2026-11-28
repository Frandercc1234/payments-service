#!/usr/bin/env bash
# Memoria de los contenedores del stack según su cgroup v2: la propia (anon), la caché de archivos (file, que el kernel
# libera sola) y el pico total desde que arrancó (memory.peak). docker stats muestra memory.current, que incluye la
# caché: no sirve para saber si un proceso se acerca a un OOM.
# Uso: ./scripts/container-memory.sh [--max-anon-mib N contenedor] contenedor...
#   --max-anon-mib N contenedor: falla (exit 1) si la memoria propia de ese contenedor pasa de N MiB.
set -euo pipefail

LIMIT=""; LIMITED=""
if [ "${1:-}" = "--max-anon-mib" ]; then LIMIT="$2"; LIMITED="$3"; shift 3; fi

printf '| Contenedor | Propia (anon) | Caché (file) | Total ahora | Pico total | Límite |\n|---|---:|---:|---:|---:|---:|\n'
fail=0
for c in "$@"; do
  read -r anon file current peak max < <(docker exec "payments-service-$c-1" sh -c '
    a=$(grep "^anon " /sys/fs/cgroup/memory.stat | cut -d" " -f2)
    f=$(grep "^file " /sys/fs/cgroup/memory.stat | cut -d" " -f2)
    echo "$a $f $(cat /sys/fs/cgroup/memory.current) $(cat /sys/fs/cgroup/memory.peak 2>/dev/null || echo 0) $(cat /sys/fs/cgroup/memory.max)"')
  mib() { [ "$1" = max ] && echo "-" || echo "$(( $1 / 1048576 )) MiB"; }
  printf '| %s | %s | %s | %s | %s | %s |\n' "$c" "$(mib "$anon")" "$(mib "$file")" "$(mib "$current")" "$(mib "$peak")" "$(mib "$max")"
  if [ "$c" = "$LIMITED" ] && [ $(( anon / 1048576 )) -gt "$LIMIT" ]; then fail=1; fi
done
if [ "$fail" = 1 ]; then
  echo "FALLO: la memoria propia de $LIMITED pasa de $LIMIT MiB" >&2
  exit 1
fi
