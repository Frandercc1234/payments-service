# Variantes de carga

Overrides de Compose que el workflow **Carga (k6, manual)** aplica encima de `docker-compose.yml` y `load/compose.carga.yml` para
comparar dos configuraciones en el mismo runner (input `variantes`, o `pares` con `escenario:variante`). `base` es sin variante.

| Variante | Qué cambia | Para qué se usó |
|---|---|---|
| `sin-agente.yml` | las tres JVM sin el agente de OpenTelemetry (`OTEL_JAVAAGENT_ENABLED=false`) | separar cuánta memoria y CPU agrega el agente (P2: ~90–100 MiB de memoria propia en la API; ver `docs/rendimiento.md`, "Memoria de la API") |
| `antes.yml` | la API, el relay y notificaciones construidos del código de otro commit (input `antes`, en `$ANTES_DIR`) | medir el antes y el después de un cambio: `Persistable` (commit 7beac1a) y OAuth2 (commit 355b9b2) |

Las variantes del diagnóstico de Tempo de P2 (`gomemlimit`, `menos-spans`, `ambos`) se borraron cuando pasaron a ser la configuración
base; sus resultados están en `docs/rendimiento.md`, "Tempo se colgaba a 100 pagos/s".
