#!/usr/bin/env bash
# Corre un escenario de k6 contra el stack de Compose, desde el mismo estado de datos cada vez, y junta lo que hace falta
# para interpretarlo: latencias por tramo (k6), memoria y CPU por contenedor (docker stats), memoria de la JVM de la API,
# pool de conexiones e hilos (Prometheus) y si algún contenedor murió por falta de memoria (OOM).
#
# Uso: ./scripts/load-test.sh <sweep|constant|spike|hot> [etiqueta]
# Requiere el stack levantado (docker compose up -d). Resultados en load/results/ (no se versionan).
# ¡Borra los datos de las bases! Es solo para el entorno local de pruebas de carga.
# Sale con el código de k6: distinto de 0 si un umbral (escenario constant con THRESHOLD_P95_MS) no se cumple.
set -euo pipefail
export MSYS_NO_PATHCONV=1   # Git Bash en Windows: no convertir "/payments" ni "/results" en rutas de Windows

SCENARIO="${1:?Uso: $0 <sweep|constant|spike|hot> [etiqueta]}"
LABEL="${2:-}"
case "$SCENARIO" in
  sweep)    SCRIPT=sweep.js;        WARMUP=100 ;;   # 90 s de calentamiento + 10 s de pausa
  constant) SCRIPT=constant.js;     WARMUP="${WARMUP_SECONDS:-30}" ;;
  spike)    SCRIPT=spike.js;        WARMUP=90 ;;
  hot)      SCRIPT=hot-account.js;  WARMUP=70 ;;
  *) echo "Escenario desconocido: $SCENARIO" >&2; exit 1 ;;
esac

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
HOST_ROOT="$(cd "$ROOT" && (pwd -W 2>/dev/null || pwd))"   # ruta que entiende Docker (también en Windows)
RUN_ID="$(date +%Y%m%d-%H%M%S)-${SCENARIO}${LABEL:+-$LABEL}"
OUT="$ROOT/load/results"
mkdir -p "$OUT"
# Salida de cada comando de Compose (recrear Tempo, reiniciar JVM, Grafana): antes se descartaba y no se veía, por ejemplo,
# que recrear Tempo detenía a Grafana por depends_on.
COMPOSE_LOG="$OUT/$RUN_ID-compose.log"
INFRA="$OUT/$RUN_ID-infra.md"
PROM=http://localhost:9090
K6_IMAGE=grafana/k6:1.8.3
NETWORK="$(docker inspect payments-service-api-1 --format '{{range $k, $v := .NetworkSettings.Networks}}{{$k}}{{end}}')"

cd "$ROOT"
compose() { docker compose "$@"; }

# --- Memoria de Windows (solo si hay PowerShell, o sea en la máquina de desarrollo; en Linux/CI se omite) ---
# Si Windows se queda sin RAM, comprime y pagina la memoria de la VM de Docker y aparecen trabones de segundos que
# ningún contenedor registra: los números dejan de valer. Por eso no se mide con menos de MIN_FREE_GB libres.
#
# En Linux (el runner de GitHub Actions) Docker corre directo sobre el host, sin VM que Windows pueda paginar: el control
# equivalente es la memoria disponible y el swap en uso de /proc/meminfo. Ahí solo AVISA, no frena la corrida.
MIN_FREE_GB="${MIN_FREE_GB:-2}"
if command -v powershell.exe >/dev/null 2>&1; then HOST_KIND=windows; else HOST_KIND=linux; fi
host_memory() {   # imprime: disponible_MB|compresion_MB|paginacion_o_swap_MB|vmmemWSL_MB  (lo que no aplica: "-")
  if [ "$HOST_KIND" = linux ]; then
    awk '/^MemAvailable:/ { a = $2 } /^SwapTotal:/ { t = $2 } /^SwapFree:/ { f = $2 }
         END { printf "%d|-|%d|-\n", a / 1024, (t - f) / 1024 }' /proc/meminfo 2>/dev/null || echo "-|-|-|-"
    return
  fi
  powershell.exe -NoProfile -NonInteractive -Command '
    $os = Get-CimInstance Win32_OperatingSystem
    $ws = { param($n) [int]((Get-Process -Name $n -ErrorAction SilentlyContinue | Measure-Object WorkingSet64 -Sum).Sum / 1MB) }
    $page = [int]((Get-CimInstance Win32_PageFileUsage | Measure-Object CurrentUsage -Sum).Sum)
    "{0}|{1}|{2}|{3}" -f [int]($os.FreePhysicalMemory / 1KB), (& $ws "Memory Compression"), $page, (& $ws "vmmemWSL")' | tr -d '\r'
}

# --- Presión dentro de los contenedores (contadores acumulados del cgroup v2; se reporta la diferencia) ---
# memory.events "max": veces que el contenedor chocó con su límite. *.pressure "total": microsegundos que algún
# proceso estuvo frenado esperando memoria o CPU.
PRESSURE_CONTAINERS="api outbox-relay notifications postgres rabbitmq"
cgroup_snapshot() {   # imprime: contenedor|max|mem_some_us|mem_full_us|cpu_some_us
  for c in $PRESSURE_CONTAINERS; do
    docker exec "payments-service-$c-1" sh -c '
      max=$(grep "^max " /sys/fs/cgroup/memory.events | cut -d" " -f2)
      ms=$(grep "^some" /sys/fs/cgroup/memory.pressure | sed "s/.*total=//")
      mf=$(grep "^full" /sys/fs/cgroup/memory.pressure | sed "s/.*total=//")
      cs=$(grep "^some" /sys/fs/cgroup/cpu.pressure | sed "s/.*total=//")
      echo "$max|$ms|$mf|$cs"' 2>/dev/null | sed "s/^/$c|/" || echo "$c|-|-|-|-"
  done
}

HOST_BEFORE="$(host_memory)"
FREE_MB="${HOST_BEFORE%%|*}"
if [ "$HOST_KIND" = linux ] && [ "$FREE_MB" != "-" ] && [ "$FREE_MB" -lt $((MIN_FREE_GB * 1024)) ]; then
  echo "AVISO: el host tiene ${FREE_MB} MB disponibles (menos de ${MIN_FREE_GB} GB). Se mide igual; revisá el swap en el informe." >&2
elif [ "$FREE_MB" != "-" ] && [ "$FREE_MB" -lt $((MIN_FREE_GB * 1024)) ]; then
  echo "NO SE MIDE: Windows tiene ${FREE_MB} MB libres (mínimo ${MIN_FREE_GB} GB)." >&2
  echo "Con menos, Windows pagina la VM de Docker y los resultados no son comparables. Cerrá aplicaciones y repetí." >&2
  IFS="|" read -r _ COMP PAGE VMMEM <<< "$HOST_BEFORE"
  echo "Memory Compression: ${COMP} MB, paginación en uso: ${PAGE} MB, vmmemWSL: ${VMMEM} MB" >&2
  exit 2
fi

echo "== $RUN_ID"
echo "0) Host ($HOST_KIND): disponible|compresión|paginación o swap|vmmemWSL (MB) = $HOST_BEFORE"
echo "1) Datos: tablas vacías y las mismas 101 cuentas"
compose exec -T postgres psql -q -U payments -d payments -v ON_ERROR_STOP=1 < "$ROOT/load/reset.sql"
compose exec -T postgres psql -q -U payments -d notifications -v ON_ERROR_STOP=1 \
  -c "TRUNCATE processed_messages, notifications;" -c "VACUUM ANALYZE;"
for q in notifications.payment-events notifications.payment-events.dlq; do
  compose exec -T rabbitmq rabbitmqctl -q purge_queue "$q" >/dev/null 2>&1 || true
done

echo "2) JVM nuevas (API, relay y notificaciones) y Tempo vacío"
# Tempo guarda las trazas de la corrida anterior (bloques y WAL en /tmp del contenedor): recrearlo hace que cada corrida
# empiece igual. En la ronda de 5 barridos del 2026-11-27 Tempo se colgó en la corrida 2, después de que la 1 lo llenó.
compose up -d --force-recreate --no-deps tempo >>"$COMPOSE_LOG" 2>&1
# Recrear Tempo detiene también a Grafana (depends_on: tempo) y --no-deps no la vuelve a levantar. Con KEEP_GRAFANA=1 se
# intenta levantarla aquí, pero en la CI no alcanzó (siguió detenida hasta el final): el workflow de capturas la comprueba
# y la levanta él mismo antes de cada captura.
if [ "${KEEP_GRAFANA:-0}" = 1 ]; then compose start grafana >>"$COMPOSE_LOG" 2>&1 || true; fi
compose restart api outbox-relay notifications >>"$COMPOSE_LOG" 2>&1
for _ in $(seq 1 90); do
  curl -fsS http://localhost:8082/actuator/health >/dev/null 2>&1 \
    && curl -fsS http://localhost:8081/actuator/health >/dev/null 2>&1 \
    && curl -fsS http://localhost:3200/ready >/dev/null 2>&1 && break
  sleep 2
done
curl -fsS http://localhost:8082/actuator/health >/dev/null || { echo "La API no arrancó" >&2; exit 1; }

echo "3) Grafana apagada durante la medición (solo dibuja: las trazas van a Tempo y las métricas a Prometheus)"
# KEEP_GRAFANA=1 la deja encendida (el workflow de capturas fotografía el dashboard mientras corre la carga).
if [ "${KEEP_GRAFANA:-0}" != 1 ]; then compose stop grafana >>"$COMPOSE_LOG" 2>&1 || true; fi
trap 'compose start grafana >>"$COMPOSE_LOG" 2>&1 || true' EXIT
# Lecturas por índice y filas insertadas por tabla (pg_stat_user_tables, acumulados; se reporta la diferencia).
# Un SELECT por id antes de cada INSERT (merge en lugar de persist) se ve como una lectura por índice por fila insertada.
pg_tables() {   # imprime: base.esquema.tabla|idx_scan|n_tup_ins
  for db in payments notifications; do
    compose exec -T postgres psql -q -t -A -F'|' -U payments -d "$db" -c       "SELECT '$db.' || schemaname || '.' || relname, coalesce(idx_scan, 0), n_tup_ins FROM pg_stat_user_tables" 2>/dev/null || true
  done
}
PG_BEFORE="$(pg_tables)"
CGROUP_BEFORE="$(cgroup_snapshot)"

echo "   Muestreo de docker stats durante la corrida"
STATS="$OUT/$RUN_ID-stats.txt"; : > "$STATS"
( while true; do
    now=$(date +%s)
    docker stats --no-stream --format "{{.Name}}|{{.MemUsage}}|{{.CPUPerc}}" | sed "s/^/$now|/" >> "$STATS"
    sleep 3
  done ) &
SAMPLER=$!

# --- CPU, memoria y presión de CPU por contenedor CADA SEGUNDO, leídas del cgroup desde el host (solo Linux) ---
# docker stats cada 3 s es demasiado grueso para cruzar con ráfagas de latencia. Leer los archivos del cgroup desde el
# host no lanza procesos dentro de los contenedores, así que casi no agrega carga.
# Formato: epoch.nanos|contenedor|cpu_usage_usec|memory_current_bytes|cpu_pressure_some_total_usec|anon_bytes|file_bytes
# memory.current incluye la caché de archivos (file), que el kernel libera sin matar el proceso; la memoria propia es anon.
CGROUP_SERIES="$OUT/$RUN_ID-cgroup.txt"; : > "$CGROUP_SERIES"
CG_SAMPLER=""
if [ "$HOST_KIND" = linux ] && [ -d /sys/fs/cgroup ]; then
  ( declare -A path
    while true; do
      now=$(date +%s.%N)
      for c in api outbox-relay notifications postgres rabbitmq tempo prometheus keycloak carga-k6; do
        if [ -z "${path[$c]:-}" ]; then
          name="payments-service-$c-1"; [ "$c" = carga-k6 ] && name=carga-k6
          id=$(docker inspect -f '{{.Id}}' "$name" 2>/dev/null || true)
          for p in "/sys/fs/cgroup/system.slice/docker-$id.scope" "/sys/fs/cgroup/docker/$id"; do
            [ -n "$id" ] && [ -d "$p" ] && path[$c]="$p" && break
          done
        fi
        p="${path[$c]:-}"
        [ -n "$p" ] && [ -r "$p/cpu.stat" ] || continue
        u=$(awk '/^usage_usec/ { print $2 }' "$p/cpu.stat")
        m=$(cat "$p/memory.current" 2>/dev/null || echo -)
        s=$(sed -n 's/^some.*total=//p' "$p/cpu.pressure" 2>/dev/null || echo -)
        a=$(awk '$1=="anon"{a=$2} $1=="file"{f=$2} END{print a "|" f}' "$p/memory.stat" 2>/dev/null || echo "-|-")
        echo "$now|$c|$u|$m|$s|$a"
      done >> "$CGROUP_SERIES"
      sleep 1
    done ) &
  CG_SAMPLER=$!
fi
# --- ¿Tempo responde? Cada segundo, /ready con un tiempo máximo de 2 s. Formato: epoch|código HTTP|segundos ---
# Un Tempo colgado sigue "running" para Docker; esto muestra desde cuándo deja de contestar.
TEMPO_READY="$OUT/$RUN_ID-tempo-ready.txt"; : > "$TEMPO_READY"
( while true; do
    r=$(curl -s -o /dev/null -m 2 -w '%{http_code}|%{time_total}' http://localhost:3200/ready 2>/dev/null || true)
    echo "$(date +%s)|${r:-000|2}" >> "$TEMPO_READY"
    sleep 1
  done ) &
READY_SAMPLER=$!
trap 'kill $SAMPLER $CG_SAMPLER $READY_SAMPLER 2>/dev/null || true; compose start grafana >>"$COMPOSE_LOG" 2>&1 || true' EXIT

# k6 corre con un usuario sin privilegios: en Linux necesita permiso de escritura en la carpeta montada para dejar
# sus resúmenes (*-sweep.md/json) y el CSV con la latencia de cada petición.
chmod a+rwx "$OUT" 2>/dev/null || true

START=$(date +%s)
echo "4) k6 ($K6_IMAGE) dentro de la red de Compose: $SCRIPT"
# --out csv: una fila por petición con su hora (segundos), para cruzar las peticiones lentas con la línea de tiempo.
set +e   # si un umbral falla, igual se junta todo y se escribe el informe; el código de k6 se devuelve al final
docker run --rm --name carga-k6 --network "$NETWORK" \
  -v "$HOST_ROOT/load:/scripts:ro" -v "$HOST_ROOT/load/results:/results" \
  -e RUN_ID="$RUN_ID" -e API=http://api:8080 ${RATES:+-e RATES="$RATES"} ${STEP_SECONDS:+-e STEP_SECONDS="$STEP_SECONDS"} \
  ${VUS:+-e VUS="$VUS"} ${BASE_RATE:+-e BASE_RATE="$BASE_RATE"} ${RATE:+-e RATE="$RATE"} ${SECONDS_MEASURED:+-e SECONDS="$SECONDS_MEASURED"} \
  ${WARMUP_SECONDS:+-e WARMUP_SECONDS="$WARMUP_SECONDS"} ${THRESHOLD_P95_MS:+-e THRESHOLD_P95_MS="$THRESHOLD_P95_MS"} \
  "$K6_IMAGE" run --quiet --system-tags=status,scenario --out "csv=/results/$RUN_ID-k6.csv.gz" /scripts/"$SCRIPT" \
  | tee "$OUT/$RUN_ID-k6.txt"
K6_EXIT=${PIPESTATUS[0]}
set -e
END=$(date +%s)
sleep 6   # una lectura más de Prometheus con el final de la corrida
kill $SAMPLER $CG_SAMPLER $READY_SAMPLER 2>/dev/null || true

# Log de GC de la API (solo existe con load/compose.carga.yml) y series de Prometheus segundo a segundo.
docker cp payments-service-api-1:/tmp/gc.log "$HOST_ROOT/load/results/$RUN_ID-gc.log" >/dev/null 2>&1 || true
prom_range() {   # $1 = nombre del archivo, $2 = PromQL
  curl -sS -G "$PROM/api/v1/query_range" --data-urlencode "query=$2" --data-urlencode "start=$START" \
    --data-urlencode "end=$END" --data-urlencode "step=1" > "$OUT/$RUN_ID-prom-$1.json" 2>/dev/null || true
}
prom_range hikari-pending 'hikaricp_connections_pending{job="payments-api"}'
prom_range hikari-active 'hikaricp_connections_active{job="payments-api"}'
prom_range tomcat-busy 'tomcat_threads_busy_threads{job="payments-api"}'
prom_range spans-agent '{job="otel-agent", __name__=~"(?i).*(processedspans|span_processor|exporter|queuesize|spans).*"}'
prom_range tempo-go-mem '{job="tempo", __name__=~"go_memstats_heap_inuse_bytes|process_resident_memory_bytes"}'
# p95 por segundo medida DENTRO de la API (histograma de Micrometer, leído cada 1 s): comparada con la de k6 dice si
# el tiempo de una ráfaga se va en la API o fuera de ella (red de Docker, aceptación de conexiones, el propio k6).
prom_range api-p95 'histogram_quantile(0.95, sum by (le) (rate(http_server_requests_seconds_bucket{job="payments-api", uri="/payments", method="POST"}[2s])))'
prom_range outbox '{job="payments-api", __name__=~"outbox_events_pending|outbox_oldest_pending_age_seconds"}'
prom_range spans-tempo '{job="tempo", __name__=~"tempo_(distributor_spans_received_total|distributor_bytes_received_total|discarded_spans_total|ingester_live_traces)"}'
# Pedidos a Keycloak durante la corrida (solo con load/compose.carga.yml, que enciende su registro de accesos): los
# de /certs son la API o notificaciones bajando las claves; los de /token, los clientes virtuales de k6.
docker logs --since "$START" payments-service-keycloak-1 > "$OUT/$RUN_ID-keycloak.log" 2>&1 || true
sleep 2   # PostgreSQL publica las estadísticas de cada sesión con hasta ~1 s de demora
PG_AFTER="$(pg_tables)"
CGROUP_AFTER="$(cgroup_snapshot)"
HOST_AFTER="$(host_memory)"
compose start grafana >>"$COMPOSE_LOG" 2>&1 || true
trap - EXIT
# Eventos OOM de TODA la corrida (incluido el calentamiento), consultados al final con una ventana cerrada: un
# "docker events" abierto en segundo plano no muere con kill en Git Bash y dejaba la terminal colgada.
docker events --since "$((START - 120))" --until "$(date +%s)" --filter event=oom \
  --format '{{.Time}} {{.Actor.Attributes.name}} OOM' > "$OUT/$RUN_ID-oom.txt" 2>/dev/null || true

MEASURED_FROM=$((START + WARMUP))
WINDOW=$((END - MEASURED_FROM))

{
  echo "# $RUN_ID"
  echo
  echo "Medido desde el segundo $WARMUP (después del calentamiento) hasta el final: ${WINDOW} s."
  echo
  echo "## Memoria y CPU por contenedor (docker stats, cada ~3 s)"
  echo
  echo "| Contenedor | Memoria media | Memoria máx | Límite | CPU media | CPU máx |"
  echo "|---|---:|---:|---:|---:|---:|"
  awk -F'|' -v from="$MEASURED_FROM" '
    $1 >= from {
      split($3, a, " / "); v = a[1]; m = v + 0
      if (v ~ /GiB/) m *= 1024; else if (v ~ /KiB/) m /= 1024; else if (v ~ /[0-9]B$/ && v !~ /MiB/) m /= 1048576
      c = $4; gsub("%", "", c); c += 0
      name = $2; sub("payments-service-", "", name); sub("-1$", "", name)
      n[name]++; ms[name] += m; cs[name] += c; lim[name] = a[2]
      if (m > mm[name]) mm[name] = m
      if (c > cm[name]) cm[name] = c
    }
    END { for (k in n) printf "| %s | %.0f MiB | %.0f MiB | %s | %.0f %% | %.0f %% |\n", k, ms[k]/n[k], mm[k], lim[k], cs[k]/n[k], cm[k] }
  ' "$STATS" | sort -t'|' -k4 -r
  echo
  echo "CPU de docker stats: 100 % = un núcleo entero (la máquina tiene 6)."
  echo
  echo "## JVM de la API, pool de conexiones e hilos (Prometheus, máximo en la ventana medida)"
  echo
  echo "| Métrica | Valor |"
  echo "|---|---:|"
  q() {   # $1 = etiqueta, $2 = PromQL, $3 = divisor, $4 = unidad
    local v
    v=$(curl -sS -G "$PROM/api/v1/query" --data-urlencode "query=$2" --data-urlencode "time=$END" \
      | grep -o '"value":\[[^]]*\]' | head -1 | sed -E 's/.*,"([^"]*)"\]/\1/' || true)
    if [ -z "$v" ] || [ "$v" = "NaN" ]; then echo "| $1 | - |"; else awk -v v="$v" -v d="$3" -v u="$4" -v l="$1" 'BEGIN { printf "| %s | %.1f %s |\n", l, v / d, u }'; fi
  }
  R="[${WINDOW}s]"
  SUB="[${WINDOW}s:5s]"   # subconsulta: el máximo de una suma necesita evaluar la suma cada 5 s
  A='job="payments-api"'
  q "Heap usado (máx)" "max_over_time(sum(jvm_memory_used_bytes{$A,area=\"heap\"})${SUB})" 1048576 MiB
  q "Heap reservado / committed (máx)" "max_over_time(sum(jvm_memory_committed_bytes{$A,area=\"heap\"})${SUB})" 1048576 MiB
  q "Heap máximo permitido (-Xmx efectivo)" "sum(jvm_memory_max_bytes{$A,area=\"heap\"})" 1048576 MiB
  q "Metaspace usado (máx)" "max_over_time(jvm_memory_used_bytes{$A,id=\"Metaspace\"}${R})" 1048576 MiB
  q "Compressed Class Space (máx)" "max_over_time(jvm_memory_used_bytes{$A,id=\"Compressed Class Space\"}${R})" 1048576 MiB
  q "Code cache (máx)" "max_over_time(sum(jvm_memory_used_bytes{$A,id=~\"CodeHeap.*\"})${SUB})" 1048576 MiB
  q "Buffers directos (máx)" "max_over_time(sum(jvm_buffer_memory_used_bytes{$A})${SUB})" 1048576 MiB
  q "Hilos vivos (máx)" "max_over_time(jvm_threads_live_threads{$A}${R})" 1 ""
  q "Tomcat: hilos ocupados (máx)" "max_over_time(tomcat_threads_busy_threads{$A}${R})" 1 ""
  q "Pool: conexiones activas (máx)" "max_over_time(hikaricp_connections_active{$A}${R})" 1 ""
  q "Pool: hilos esperando conexión (máx)" "max_over_time(hikaricp_connections_pending{$A}${R})" 1 ""
  q "Pool: tamaño máximo" "max(hikaricp_connections_max{$A})" 1 ""
  q "Pool: espera media por conexión" "sum(rate(hikaricp_connections_acquire_seconds_sum{$A}${R})) / sum(rate(hikaricp_connections_acquire_seconds_count{$A}${R}))" 0.001 ms
  q "CPU del proceso de la API (máx, 1 = todos los núcleos)" "max_over_time(process_cpu_usage{$A}${R})" 1 ""
  q "GC: tiempo en pausa por segundo (media)" "sum(rate(jvm_gc_pause_seconds_sum{$A}${R}))" 0.001 "ms/s"
  q "Outbox: pendientes (máx)" "max_over_time(outbox_events_pending${R})" 1 ""
  q "Outbox: antigüedad del más viejo (máx)" "max_over_time(outbox_oldest_pending_age_seconds${R})" 1 s
  echo
  echo "## Presión durante toda la corrida (cgroup v2, diferencia entre el inicio y el final)"
  echo
  echo "| Contenedor | Choques con el límite de memoria | Frenado por memoria (algún proceso) | Frenado por memoria (todos) | Frenado por CPU |"
  echo "|---|---:|---:|---:|---:|"
  paste -d'|' <(echo "$CGROUP_BEFORE") <(echo "$CGROUP_AFTER") | awk -F'|' '
    function d(a, b) { return (a == "-" || b == "-") ? "-" : b - a }
    function ms(a, b) { return (a == "-" || b == "-") ? "-" : sprintf("%.0f ms", (b - a) / 1000) }
    { printf "| %s | %s | %s | %s | %s |\n", $1, d($2, $7), ms($3, $8), ms($4, $9), ms($5, $10) }'
  echo
  echo "## Memoria del host ($HOST_KIND, MB)"
  echo
  echo "| Momento | Disponible | Memory Compression (Windows) | Paginación (Windows) o swap (Linux) en uso | vmmemWSL: RAM física de la VM (Windows) |"
  echo "|---|---:|---:|---:|---:|"
  echo "| Inicio | $(echo "$HOST_BEFORE" | sed 's/|/ | /g') |"
  echo "| Final | $(echo "$HOST_AFTER" | sed 's/|/ | /g') |"
  echo
  echo "Dashboard de esta corrida: http://localhost:3000/d/payments-overview?from=$((START * 1000))&to=$((END * 1000))"
  echo
  echo "## ¿Tempo respondió? (/ready cada segundo, tiempo máximo 2 s)"
  echo
  awk -F'|' -v start="$START" '
    { n++; if ($2 != "200") { bad++; if (!first) first = $1 - start } else if ($3 + 0 > 1) slow++ }
    END { printf "- %d consultas, %d sin respuesta o con error, %d lentas (> 1 s)", n, bad, slow
          if (bad) printf "; la primera falla fue en el segundo %d de la corrida", first
          print "" }' "$TEMPO_READY"
  echo
  echo "## Lecturas por índice y filas insertadas por tabla (PostgreSQL, toda la corrida)"
  echo
  echo "| Tabla | Filas insertadas | Lecturas por índice | Lecturas por fila insertada |"
  echo "|---|---:|---:|---:|"
  awk -F'|' 'NR==FNR { i0[$1]=$2; n0[$1]=$3; next }
    { di=$2-i0[$1]; dn=$3-n0[$1]; if (dn > 0) printf "| %s | %d | %d | %.2f |\n", $1, dn, di, di/dn }' \
    <(printf '%s\n' "$PG_BEFORE") <(printf '%s\n' "$PG_AFTER") | sort
  echo
  echo "## Memoria propia (anon) y caché de archivos (file) por contenedor (cgroup cada segundo, MiB)"
  echo
  echo "memory.current = anon + file + otros. La caché se libera sola al llegar al límite; lo que puede llevar a un OOM es anon."
  echo
  echo "| Contenedor | anon máx | file máx | memory.current máx |"
  echo "|---|---:|---:|---:|"
  awk -F'|' -v start="$START" '$1 >= start && $6 != "" && $6 != "-" {
      c=$2; if ($6 > an[c]) an[c]=$6; if ($7 > fi[c]) fi[c]=$7; if ($4 > cu[c]) cu[c]=$4 }
    END { for (c in an) printf "| %s | %.0f | %.0f | %.0f |\n", c, an[c]/1048576, fi[c]/1048576, cu[c]/1048576 }' "$CGROUP_SERIES" | sort
  echo
  echo "## OOM y reinicios"
  echo
  for c in api outbox-relay notifications postgres rabbitmq prometheus tempo keycloak; do
    docker inspect "payments-service-$c-1" --format "- $c: OOMKilled={{.State.OOMKilled}}, reinicios={{.RestartCount}}, estado={{.State.Status}}"
  done
  if [ -s "$OUT/$RUN_ID-oom.txt" ]; then echo; echo "Eventos OOM durante la corrida:"; sed 's/^/- /' "$OUT/$RUN_ID-oom.txt"; else echo "- Eventos OOM durante la corrida: ninguno"; fi
  if [ "$SCENARIO" = hot ]; then
    echo
    echo "## Invariante de la cuenta caliente (contra la base)"
    echo
    compose exec -T postgres psql -q -t -A -U payments -d payments -c "
      SELECT 'pagos desde la 999: ' || count(*) || ', saldo esperado: ' || (1000000000000000 - coalesce(sum(p.amount), 0))
             || ', saldo real: ' || (SELECT balance FROM accounts WHERE id = '00000000-0000-0000-0000-000000000999')
             || CASE WHEN (1000000000000000 - coalesce(sum(p.amount), 0))
                        = (SELECT balance FROM accounts WHERE id = '00000000-0000-0000-0000-000000000999')
                     THEN ' -> CUMPLE' ELSE ' -> NO CUMPLE' END
      FROM payments p WHERE p.source_account_id = '00000000-0000-0000-0000-000000000999';"
  fi
} > "$INFRA"

echo
cat "$INFRA"
echo
echo "Resultados: load/results/$RUN_ID-*"

exit "$K6_EXIT"
