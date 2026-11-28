# Rendimiento: pruebas de carga con k6

Resultados de la fase P2: dónde y cómo se midió, qué se encontró, qué se cambió y qué quedó como límite conocido.

## Resumen

| Escenario | Resultado |
|---|---|
| Barrido 10 → 100 pagos/s (5 corridas, EPYC 7763) | p95 de menos de 10 ms de 10 a 100 pagos/s (8,9–9,5 ms a 10 pagos/s; 5,8–7,3 ms de 25 a 100), 0 errores |
| Umbral de la CI (25 pagos/s, 60 s) | p95 < 50 ms y 0 % de errores; medido entre 13,9 y 15,1 ms en el runner más lento |
| Pico 50 → 250 pagos/s | 0 errores; se llena primero el pool de conexiones; vuelve a lo normal en 1–2 s |
| Cuenta caliente (30 clientes, una sola cuenta) | ~535 pagos/s, p95 ~95 ms, saldo exacto en las tres corridas |
| `Persistable` | 5 `SELECT` menos por pago; a 100 pagos/s, p95 de 6,3 a 5,0 ms (una corrida de cada lado) |
| Tempo con 512 MiB | deja de responder tras ~10 min de carga alta; los pagos no se ven afectados (límite conocido) |
| OAuth2 (P3), 8 min a 100 pagos/s | validar el JWT cuesta menos de 1 ms en la p95; la renovación de las claves cada 5 min no se ve |

## Dónde se mide: un runner de GitHub, no la máquina de desarrollo

La máquina de desarrollo es Windows 11 con un AMD Ryzen 5 4500U (6 núcleos), 7,4 GB de RAM y Docker Desktop sobre WSL2 con
3,5 GB. Ahí las corridas no eran comparables entre sí: con poca memoria libre, Windows comprimía y paginaba la VM de Docker
(vmmemWSL llegó a tener solo ~22 % de su memoria en RAM física) y aparecían trabones de segundos que ningún contenedor
registraba. Las mediciones de esta fase se hacen en el workflow manual **"Carga (k6, manual)"** (`.github/workflows/carga.yml`),
en un runner `ubuntu-latest` de 4 núcleos y 16 GB, con **los mismos límites de memoria** que en `docker-compose.yml`. Cada
corrida guarda el hardware (`hardware.txt`) y los datos crudos como artefacto.

**El procesador del runner cambia de una corrida a otra** (vimos AMD EPYC 7763, EPYC 9V45, EPYC 9V74, Intel Xeon 8370C y Xeon
6975P-C) y cambia los números: a 25 pagos/s la p95 fue ~7 ms en el EPYC 7763 y ~14 ms en el EPYC 9V74. Por eso solo se
comparan corridas del mismo job (mismo runner), y cada tabla dice en qué procesador se midió.

**k6 comparte la máquina con lo que mide.** El generador corre en un contenedor en la misma máquina que la API, PostgreSQL y
RabbitMQ y les quita CPU, así que los números son más pesimistas que con un generador aparte. Lo comparable es una corrida contra
otra en las mismas condiciones.

Condiciones de cada corrida (`scripts/load-test.sh`):

- **Mismo estado de datos:** tablas vacías y las mismas 101 cuentas con UUID fijos (`load/reset.sql`), con saldo de sobra para que no
  aparezcan rechazos por falta de saldo. La cola de RabbitMQ se vacía.
- **JVM nuevas:** se reinician la API, el relay y el servicio de notificaciones, y los primeros 90 s de carga baja (5 pagos/s) son de
  calentamiento y no se cuentan, para que el JIT no ensucie los primeros números.
- **Cada pago con su propia `Idempotency-Key`**, así la idempotencia nunca devuelve una respuesta guardada sin escribir.
- **Grafana apagada mientras se mide:** solo dibuja; las trazas van a Tempo y las métricas a Prometheus, que siguen encendidos.
- **En Windows, al menos 2 GB libres:** con menos, Windows pagina la VM de Docker. El script no arranca por debajo de ese mínimo
  (en Linux solo avisa) y guarda la memoria del host al principio y al final.

## Barrido: 10 → 100 pagos/s

`load/sweep.js`, modelo abierto (`constant-arrival-rate`: k6 manda la tasa pedida aunque la API tarde, como hace el tráfico real),
120 s por escalón después de 90 s de calentamiento. Cinco corridas seguidas en el mismo runner (AMD EPYC 7763, 4 núcleos):

| Pagos/s | p50 (ms) | p95 (ms), corridas 1–5 | p99 (ms) | Errores |
|---:|---:|---|---:|---:|
| 10 | 6,2–6,4 | 9,2 / 9,5 / 9,2 / 9,3 / 8,9 | 12–14 | 0 |
| 25 | 4,6–4,7 | 7,3 / 7,1 / 6,7 / 7,3 / 7,2 | 10–11 | 0 |
| 50 | 3,7–3,9 | 6,9 / 6,9 / 6,4 / 6,6 / 6,5 | 9–11 | 0 |
| 75 | 3,4–3,6 | 6,9 / 6,4 / 5,8 / 6,4 / 6,3 | 8–12 | 0 |
| 100 | 3,3–3,5 | 7,0 / 6,6 / 6,0 / 6,3 / 6,2 | 9–12 | 0 |

La latencia **baja** al subir la carga: a 10 pagos/s el JIT y las cachés están más fríos entre una petición y la siguiente. A
100 pagos/s la API usa en promedio 0,8 de los 4 núcleos y el pool de conexiones nunca tiene hilos esperando: **el techo no está en
este rango**. La variación entre corridas es chica (menos de 1 ms en la p95), así que una diferencia de varios milisegundos en el
mismo runner es real.

## El umbral de la CI: 25 pagos/s, p95 < 50 ms, 0 % de errores

La CI corre `scripts/load-test.sh constant` a 25 pagos/s durante 60 s (después de 30 s de calentamiento) y falla si la p95 pasa de
50 ms o si hay un solo error. El workflow de carga usa el mismo umbral.

Por qué esos números y no unos más estrictos:

- **25 pagos/s** es una carga que el runner de la CI (que además construye las imágenes y corre todo el stack) aguanta con holgura.
- **50 ms** es más de 3 veces la peor p95 medida a 25 pagos/s en el runner más lento que vimos (tres corridas entre 13,9 y 15,1 ms en
  un EPYC 9V74) y unas 7 veces la del EPYC 7763 (7,3 ms). Un umbral más ajustado fallaría según qué procesador toque, sin que el
  código haya cambiado. Este detecta **regresiones grandes** (una consulta sin índice, un bloqueo de más, un N+1), que multiplican
  la latencia, no variaciones de pocos milisegundos.
- **0 % de errores** sí es estricto: a esta carga cualquier error es un bug, no ruido.

**Calentamiento de 90 s (después de P3).** Con 30 s de calentamiento, la CI de 189cbfc pasó con una p95 de 35,5 ms (p99 302 ms), cerca
del umbral. Es la misma ráfaga que se ve en la medición de 8 minutos de P3: al pasar de 5 a 25 pagos/s el JIT todavía no compiló con
esa carga el camino nuevo de Spring Security (filtros, decodificación del JWT, verificación de la firma), y en un tramo medido de solo
60 s esos segundos pesan mucho en la p95. El calentamiento ya mandaba pagos con token; lo que faltaba era tiempo. Con 90 s, igual que
en el workflow de carga, tres corridas del mismo job (commit 4dfb1f3):

| Corrida | p50 (ms) | p95 (ms) | p99 (ms) | Errores |
|---|---:|---:|---:|---:|
| 1 | 6,0 | 13,5 | 87,6 | 0 de 1.501 |
| 2 | 7,1 | 11,5 | 19,3 | 0 de 1.501 |
| 3 | 5,9 | 8,8 | 14,3 | 0 de 1.501 |

La p95 vuelve a 9–14 ms, lejos de los 50 ms. La p99 de la primera corrida (88 ms) muestra que todavía puede caer alguna ráfaga en el
tramo medido; el umbral es sobre la p95 justamente para no fallar por eso.

## Hallazgos

### RabbitMQ gastaba CPU en vacío (busy-wait de Erlang)

Con el sistema en reposo, RabbitMQ usaba más de medio núcleo. No era el endpoint `/metrics/detailed` del plugin de Prometheus: con
Prometheus apagado el consumo era el mismo (60,1 % contra 60,6 %). La causa es el *busy-wait* de los schedulers de Erlang: por
defecto, un scheduler que se queda sin trabajo sigue girando un rato antes de dormirse, para responder más rápido. En un servidor
dedicado eso es razonable; en un contenedor que comparte 6 núcleos con la API y PostgreSQL es CPU que se les quita.

`RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS="+sbwt none +sbwtdcpu none +sbwtdio none"` lo apaga. Medición en reposo, alternando la configuración
(un minuto de asentamiento y 20 muestras de `docker stats` en cada caso, salvo la primera prueba, de 10):

| Medición | Sin el cambio | Con `+sbwt none` |
|---|---:|---:|
| Primera prueba | 60,1 % | 22,7 % |
| Control | 57,1 % | — |
| Ronda 1 | 61,9 % | 47,9 % |
| Ronda 2 | 86,1 % | 41,5 % |
| **Mediana** | **~61 %** | **~42 %** |

Un tercio menos de CPU en reposo (unos 20 puntos de un núcleo). La dispersión es grande: estas mediciones se hicieron con Windows
escaso de memoria, que también mete ruido en la CPU. El costo del cambio es una latencia algo mayor para despertar un scheduler
dormido, despreciable frente a los milisegundos de una petición HTTP con base de datos.

### Tempo se colgaba a 100 pagos/s (y seguía "running")

En la ronda de cinco barridos, Tempo (512 MiB) llegó a su límite en la corrida 1, dejó de responder a mitad de la corrida 2 y no volvió a
responder en las corridas 3 a 5. Docker lo mostraba como `running`, sin OOM ni reinicios. El agente de OpenTelemetry llenó su cola (2.048
spans) y descartó alrededor de un millón de spans por corrida. **Los pagos no se vieron afectados:** el agente exporta en segundo plano y,
si no puede, descarta; la p95 de las corridas sin trazas fue casi igual a la de la corrida con trazas.

Diagnóstico (100 pagos/s durante 8 minutos, con Tempo recién creado, cuatro variantes):

| Variante | Spans recibidos | Descartados por el agente | Memoria máxima de Tempo por minuto (MiB) |
|---|---:|---:|---|
| Como estaba | 2.230.121 | 341 | 56, 175, 222, 267, **512**, 303, 344, 387, 427, **512** |
| `GOMEMLIMIT=450MiB` | 2.232.877 | 0 | 53, 176, 221, 267, **512**, 334, 383, 417, 454, **512** |
| Sin spans de Spring Data ni Hibernate | 1.167.197 | 0 | 54, 136, 164, 193, **512**, 293, 325, 364, 396, **512** |
| Las dos | 1.166.266 | 0 | 52, 132, 171, 201, **512**, 284, 319, 355, 381, **512** |

- Las cuatro tocan el límite en el mismo momento, cada ~5 minutos: coincide con `max_block_duration: 5m`. Al cerrar un bloque Tempo lo
  arma en memoria, y eso no depende tanto de cuántos spans llegan.
- Con Tempo recién creado no se cuelga. El cuelgue vino de la **acumulación**: con 24 h de retención, cada corrida empezaba con los bloques
  de la anterior, y compactarlos pedía cada vez más memoria.

Arreglo (sin subir el límite): bloques de 1 minuto y 2 horas de retención (`observability/tempo/tempo.yaml`), `GOMEMLIMIT=450MiB` y sin los
spans de Spring Data ni de Hibernate (de ~47 a ~25 spans por pago; JDBC sigue mostrando cada sentencia). **Costo: las trazas de más de
2 horas no se ven**, y en la traza ya no aparecen el nombre del método del repositorio ni la duración del `commit` de Hibernate.

Límites de ingesta (`overrides` en `tempo.yaml`), elegidos con lo medido: a 100 pagos/s llegan ~1.900–2.450 spans/s (~0,95 MB/s)
con ~3.350 trazas vivas; en el pico 50 → 250, ~5.600 trazas vivas con 279 MiB de memoria propia; en la cuenta caliente (~530
pagos/s, ~12.000 spans/s), las 10.000 trazas vivas por defecto llevaron la memoria propia a ~500 MiB y Tempo se colgó.

| Límite | Valor | Por qué |
|---|---|---|
| `max_traces_per_user` | 6.000 | por encima del pico medido (5.600), lejos de las 10.000 que lo llevaban al límite |
| `rate_limit_bytes` | 2 MB/s | el doble de lo que llega a 100 pagos/s (0,95 MB/s, medido en la verificación) |
| `burst_size_bytes` | 6 MB | deja pasar unos segundos de pico sin rechazar |

Verificación (runner Intel Xeon 6975P-C, dos corridas de 10 minutos de cada caso):

| | Cuenta caliente, 30 clientes | 100 pagos/s |
|---|---|---|
| Llega a Tempo | 2,0 MB/s (el tope), ~4.350 spans/s | 0,95 MB/s, ~1.900 spans/s |
| Spans rechazados por Tempo | ~1,4 millones por corrida (0,94 M por trazas vivas, 0,46 M por bytes) | **0: trazas completas** |
| Memoria propia (`anon`) máxima | 489 / 476 MiB | 440 / 452 MiB |
| `/ready` | deja de responder desde el segundo 575 / 562 | deja de responder desde el segundo 603 / 605, con un evento OOM |
| `up{job="tempo"}` al final | 1 | 1 |
| Pagos | 0 errores, saldo exacto | 0 errores, p95 4,7 / 4,1 ms |

**Límite conocido: con 512 MiB, en estos runners Tempo deja de responder después de unos 10 minutos seguidos de carga alta, también a
100 pagos/s.** Los límites de ingesta funcionan (con sobrecarga, Tempo rechaza en lugar de recibirlo todo) y se quedan, pero no
evitan la caída: a 100 pagos/s no rechaza nada y aun así cae cerca del minuto 10, más o menos cuando cae con la cuenta caliente. Que
coincida el tiempo y no el volumen apunta a algo periódico de Tempo. **Los pagos no se ven afectados:** el agente exporta en segundo
plano y descarta lo que no puede mandar. En Kubernetes (P4) la sonda de `/ready` reinicia el pod.

Pendientes, sin investigar en esta fase:

- **Sospecha: la compactación** de los primeros bloques de 1 minuto. Lo confirmaría una corrida que exporte por segundo las métricas
  de compactación y de escritura de bloques de Tempo y su heap de Go.
- **Contradicción:** una corrida de 30 minutos a 100 pagos/s en un EPYC 9V45, sin los límites de ingesta, respondió `/ready` las
  1.866 veces sin una falla. No se sabe si la diferencia es el procesador, los límites o el azar.

Memoria total contra memoria propia: el `memory.current` del cgroup (lo que muestra `docker stats`) incluye la caché de archivos.
Tempo escribe el WAL y un bloque por minuto, así que su total toca 512 MiB casi cada minuto sin que pase nada: el kernel libera esa
caché cuando hace falta. Lo que lleva a un OOM es la memoria propia (`anon` en `memory.stat`), que el script de carga guarda cada
segundo para cada contenedor.

Visibilidad: Prometheus lee `/metrics` de Tempo; si Tempo se cuelga, `up{job="tempo"}` queda en 0. Lo muestra el panel "Tempo arriba" y lo
comprueban la CI (después de la prueba de humo) y el final del workflow de carga (`scripts/check-tempo-up.sh`). Se descartó meter un binario
estático (busybox) en la imagen de Tempo para un healthcheck de Compose: suma una herramienta y una imagen propia que mantener; en
Kubernetes (P4) la sonda HTTP a `/ready` no necesita ningún binario.

## Señales extra durante las mediciones (override de carga)

Desde la ronda de cinco barridos, el workflow de carga usa `load/compose.carga.yml`: log de GC y safepoints de la API, métricas propias del
agente (spans descartados y exportados) y Prometheus leyendo la API, el agente y Tempo cada 1 s. No cambia ningún límite, pero agrega un
poco de trabajo a las JVM y a Prometheus: las corridas con override no son exactamente las mismas condiciones que las de la primera ronda.

## Anotado sin investigar: p95 de 30 minutos contra 8 minutos

A 100 pagos/s, la corrida de 30 minutos dio p95 6,8 ms y la de 8 minutos 4,1 ms, en el mismo procesador (AMD EPYC 9V45 en
los dos runners). Una causa posible es que la tabla de pagos creció hasta 180.000 filas durante la corrida, sin reinicio de
datos en el medio (índices más grandes, más trabajo de VACUUM). No se investigó más: las dos quedan muy lejos del umbral de 50 ms.

## Cuenta caliente: 1, 10 y 30 clientes pagando desde la misma cuenta

Modelo cerrado (`load/hot-account.js`): cada cliente manda el siguiente pago apenas recibe la respuesta del anterior, siempre
desde la cuenta 999. Cada pago bloquea la fila de esa cuenta (`SELECT ... FOR NO KEY UPDATE`), así que los pagos de la cuenta
caliente se hacen de a uno. Tres corridas de 120 s por escalón en un runner Intel Xeon 6975P-C (4 núcleos):

| Clientes | Pagos/s (3 corridas) | p50 (ms) | p95 (ms) | p99 (ms) | Errores |
|---:|---|---:|---:|---:|---:|
| 1 | 397 / 395 / 389 | 1,8 | 4,9–5,1 | 8,4–9,0 | 0 |
| 10 | 525 / 519 / 519 | 15,0–15,3 | 38,9–40,6 | 57–61 | 0 |
| 30 | 535 / 537 / 538 | 45,4–45,9 | 94,4–95,6 | 116–120 | 0 |

**Ley de Little:** clientes en el sistema = throughput × tiempo de respuesta. Con la fila bloqueada, el throughput tiene un techo
(~530 pagos/s, lo que tarda una transacción en tener el bloqueo); pasado ese techo, más clientes no suman pagos, solo esperan más.
Con 30 clientes: 30 / 537 pagos/s = 56 ms de respuesta media, que coincide con la p50 de 45 ms más la cola. De 10 a 30 clientes el
throughput sube 2 % y la p50 se triplica: es exactamente lo que predice la ley cuando el recurso está saturado.

**El saldo cuadra en las tres corridas.** Al final se compara contra la base el saldo de la cuenta 999 con el esperado
(saldo inicial − pagos aceptados × 100):

| Corrida | Pagos aceptados desde la 999 | Saldo esperado | Saldo real |
|---|---:|---:|---:|
| 1 | 174.862 | 999.999.982.513.800 | 999.999.982.513.800 |
| 2 | 174.089 | 999.999.982.591.100 | 999.999.982.591.100 |
| 3 | 173.508 | 999.999.982.649.200 | 999.999.982.649.200 |

Ningún pago se perdió ni se aplicó dos veces con 30 clientes compitiendo por la misma fila.

## Pico: 50 → 250 pagos/s durante 10 s

`load/spike.js`: 60 s a 50 pagos/s, 10 s a 250 y 60 s otra vez a 50. Tres corridas en un runner AMD EPYC 9V74 (más lento que el
EPYC 9V45 de las corridas a 100 pagos/s; no se comparan entre sí).

| Tramo | p95 (ms), corridas 1 / 2 / 3 | Iteraciones que k6 no lanzó | Errores |
|---|---|---|---:|
| Antes (50 pagos/s) | 17 / 46 / 40 | 0 / 0 / 0 | 0 |
| Pico (250 pagos/s) | 145 / 140 / 253 | 47 / 32 / 54 | 0 |
| Después (50 pagos/s) | 10 / 88 / 147 | 0 / 3 / 17 | 0 |

- **Lo primero que se llena es el pool de conexiones** (10): hacia el segundo 6 del pico hay hasta 42 hilos esperando conexión
  y unos 40 hilos de Tomcat ocupados. La CPU no es el límite: la API llega a 1,1 núcleos y PostgreSQL a 0,75, de 4.
- **El outbox acumula hasta 221 / 221 / 1.046 eventos** (el más viejo espera como mucho 4,4 s) y se vacía unos 6 s después de
  terminar el pico.
- **La latencia vuelve a lo normal 1 o 2 s después del pico.** La p95 alta del tramo "después" no es el pico arrastrándose:
  son ráfagas de 100 a 500 ms que también aparecen antes del pico (ver abajo).
- Las pausas de GC durante el pico son GC jóvenes de 27 ms como mucho: no explican una p95 de 140 a 250 ms.

## `Persistable`: un INSERT sin SELECT previo

Las entidades `Payment`, `LedgerEntry`, `OutboxEvent` y `Notification` asignan su UUID en el código. Spring Data decide entre `persist`
y `merge` mirando si el id es `null`; como nunca lo es, hacía `merge`: un SELECT por id antes de cada INSERT. Primero se escribió una
prueba con un `StatementInspector` de Hibernate que exige que no haya un SELECT de la misma tabla antes de insertar
(`InsertWithoutSelectIntegrationTest`, en los dos servicios); falló en la CI con los 5 SELECT a la vista, y después el arreglo
(`Persistable<UUID>` con una marca `@Transient` que se apaga en `@PostPersist` y `@PostLoad`) la pasó a verde.

En la traza de la prueba de humo de la CI (`scripts/verify-trace.sh` lista los spans), antes y después:

| Span | Antes | Después |
|---|---:|---:|
| `SELECT payments.payments` | 1 | 0 |
| `SELECT payments.ledger_entries` | 2 | 0 |
| `SELECT payments.outbox_events` | 1 | 0 |
| `SELECT notifications.notifications` | 1 | 0 |

Con carga: 3 minutos a 100 pagos/s con el código de antes (commit 7beac1a) y con el de después, en el mismo job (Intel Xeon 6975P-C).
Las lecturas por índice salen de `pg_stat_user_tables`:

| | Antes | Después |
|---|---:|---:|
| p50 / p95 / p99 (ms) | 2,0 / 6,3 / 14,7 | 1,8 / 5,0 / 10,9 |
| Lecturas por índice de `ledger_entries` (36.000 filas insertadas) | 33.060 | **0** |
| Lecturas por índice de `notifications` (18.000 filas) | 12.640 | **0** |
| Lecturas por índice de `payments` por fila insertada | 2,65 | 1,70 |
| Lecturas por índice de `outbox_events` por fila insertada | 1,87 | 0,85 |
| Lecturas por índice en total | 209.616 | 132.368 |

Unas 77.000 lecturas menos en 18.000 pagos, cerca de las 5 por pago que se esperaban. Las que quedan en `payments` y `outbox_events`
son de otras consultas (las claves foráneas de los asientos apuntan al pago; el relay lee los pendientes). La mejora de latencia es una
sola corrida de cada lado y es chica: sirve como indicio, no como medida. Lo seguro es lo que deja de hacer la base.

## Ráfagas de 100 a 500 ms a carga baja: no explicadas

En el pico (antes y después del salto, a 50 pagos/s), en el barrido sin agente y en el umbral de la CI aparecieron segundos sueltos
con la p95 de k6 entre 100 y 500 ms. **Solo aparecieron en runners AMD EPYC 9V74**; en el EPYC 7763, el EPYC 9V45 y los Xeon no.
Eso apunta al runner, pero no está probado. Descartado, con los datos por segundo:

- **Pool de conexiones:** 0 hilos esperando conexión en esos segundos.
- **Hilos de Tomcat:** 1 o 2 ocupados.
- **GC:** las pausas jóvenes de Serial duran 10 ms como mucho.
- **Presión de CPU** (`cpu.pressure` del cgroup): la misma en los segundos lentos que en los normales.
- **El agente de OpenTelemetry:** aparecen también sin el agente.

Para separar "dentro de la API" de "fuera" (red de Docker, aceptación de conexiones, el propio k6), el script exporta ahora la p95
por segundo del histograma de la API. En las corridas que la tienen (Xeon 6975P-C) no hubo ráfagas: a 100 pagos/s la p95 de k6
(2,7 ms) y la de la API (2,6–2,7 ms) coinciden segundo a segundo. En la cuenta caliente también coinciden, porque ahí la latencia es
la fila del bloqueo.

## Memoria de la API: Serial GC, `-Xms144m` y `-XX:MetaspaceSize=160m`

Con 512 MiB de límite, la JVM elige sola el **Serial GC** (lo elige cuando la máquina, o el contenedor, tiene menos de 2 CPU o menos
de 1.792 MB de memoria). Medido con y sin el agente de OpenTelemetry:

| Memoria de la API | Con agente | Sin agente |
|---|---:|---:|
| Memoria propia (`anon`) a 100 pagos/s | 435–438 MiB | 342–349 MiB |
| Memoria propia en la cuenta caliente (~530 pagos/s) | **482–490 MiB** | — |
| Metaspace | 129 MiB | 101 MiB |
| Code cache | 63–70 MiB | 50 MiB |
| Heap reservado (máximo) | 142–164 MiB | 102 MiB |

El agente cuesta unos 90–100 MiB. Con agente y en la cuenta caliente quedan solo 22–30 MiB libres.

Los Full GC de Serial, según el log de GC:

- **Antes de que llegue tráfico** (primeros ~25 s): *Allocation Failure* mientras el heap crece desde unos pocos MiB, y *Metadata
  GC Threshold* cuando el metaspace pasa el umbral inicial (~21 MiB). Pausas de 8 a 220 ms que ningún pago sufre.
- **Con carga, y sí coinciden con segundos lentos:** uno de *CodeCache GC Threshold* (una vez, entre el segundo 80 y el 140, de
  107 a 237 ms; coincidió con un segundo de 212 ms en k6) y uno de *old gen* (*Allocation Failure*) cada ~30 minutos a 100 pagos/s
  (183 ms en k6) o cada ~3 minutos en la cuenta caliente (138 a 198 ms).

Decisión: **seguir con Serial y agregar `-Xms144m -XX:MetaspaceSize=160m`** (`JDK_JAVA_OPTIONS` de la API en `docker-compose.yml`).

- `-XX:MetaspaceSize=160m` no cuesta memoria: es solo el umbral del primer GC de metaspace, por encima de los 129 MiB que se usan.
  Elimina los Full GC de *Metadata*.
- `-Xms144m` es el heap que la API ya reserva con carga, así que no sube la memoria propia. Elimina los Full GC del arranque
  mientras el heap crece.
- **Solo mejora el arranque** (la API queda lista antes, útil en P4), **no la latencia con carga**.

Descartado: **forzar G1** (`-XX:+UseG1GC`). Evitaría los Full GC de *old gen* con carga (marca en paralelo y limpia de a partes),
pero necesita memoria fuera del heap (tablas de referencias entre regiones, bitmaps de marcado, más hilos) y con agente quedan
apenas 22–30 MiB: el riesgo de OOM es real. Queda para reevaluar en P4 si la API tiene más memoria.

**Límite conocido:** el Full GC de code cache y los de *old gen* siguen ahí, de 140 a 240 ms cada uno.

## OAuth2 (P3): cuánto cuesta validar un JWT en cada pago

8 minutos a 100 pagos/s con el código de antes de P3 (commit 355b9b2, sin seguridad) y con el de después, en el mismo job (AMD EPYC
9V74, el runner con ráfagas). Los dos con Keycloak en el stack y k6 pidiendo tokens: el código viejo simplemente ignora el header.
Una corrida de cada lado.

| | Antes de P3 | Con OAuth2 |
|---|---:|---:|
| p50 / p95 / p99, los 8 minutos (ms) | 3,3 / 8,6 / 30,5 | 3,3 / 10,7 / 59,4 |
| p50 / p95 / p99 sin los primeros 15 s (ms) | 3,3 / 7,5 / 13,9 | 3,2 / 8,1 / 18,5 |
| Errores | 0 de 48.001 | 0 de 48.001 |
| Memoria propia de la API (máx.) | 452 MiB | 475 MiB |
| Pedidos de token a Keycloak (k6) | 210 | 210 |
| Pedidos de claves (JWKS) de la API | — | 2: al primer pago (05:22:00) y 5 minutos después (05:27:00) |

- **La renovación de la caché de claves no se ve:** en los segundos alrededor de 05:27:00, el pago más lento de cada segundo tardó 7, 13,
  14, 8 y 8 ms. La caché de Spring vence a los 5 minutos y la vuelve a llenar un solo pedido a Keycloak por la red interna, que tarda
  milisegundos.
- **La diferencia está casi toda en los primeros segundos de la carga medida.** En las dos corridas hay una ráfaga de 100 a 700 ms justo
  al pasar del calentamiento (5 pagos/s durante 30 s) a 100 pagos/s; con OAuth2 dura unos 10 s (de 05:22:30 a 05:22:41), y la p95 medida
  dentro de la API sube igual (hasta 424 ms), así que el tiempo se va dentro de la API: el código de Spring Security todavía no está
  compilado por el JIT con esa carga. En las dos corridas termina con el Full GC de code cache (253 y 237 ms). Sin esos 15 s, la p95
  pasa de 7,5 a 8,1 ms: **validar el token cuesta menos de 1 ms en la p95**, con una sola corrida de cada lado en un runner ruidoso.
- **El umbral de la CI no cambia** (25 pagos/s, p95 < 50 ms): con OAuth2 dio 10,7 ms en la CI.
- Las opciones de memoria de P2 se ven en el log de GC: ya no hay Full GC de *Allocation Failure* ni de *Metadata* al arrancar, solo
  los de code cache.
- **La API usa 23 MiB más de memoria propia con Spring Security** (452 → 475 MiB a 100 pagos/s). En la cuenta caliente de P2 llegaba a
  482–490 MiB de 512 sin seguridad: con OAuth2 quedaría al límite. No se midió en esta fase; es lo primero a medir en P4.

### Keycloak

Memoria propia de Keycloak, separada por entorno. **Compose: 459–516 MiB. kind: 477–523 MiB.** Todas por debajo del corte de 650 MiB.

**Compose**, con el cgroup del contenedor (`scripts/container-memory.sh`):

| Momento | Memoria propia (`anon`) | Caché de archivos | Total | Límite | Corrida |
|---|---:|---:|---:|---:|---|
| En reposo, recién importado el realm | 481 / 459 MiB | 170 MiB | 662 / 641 MiB | 768 MiB | CI [80b05d3](https://github.com/Frandercc1234/payments-service/actions/runs/46110015923) / [189cbfc](https://github.com/Frandercc1234/payments-service/actions/runs/46112624398) |
| Después de la prueba de humo y del umbral de carga | 499 / 481 MiB | 170 MiB | 681 / 663 MiB | 768 MiB | CI [80b05d3](https://github.com/Frandercc1234/payments-service/actions/runs/46110015923) / [189cbfc](https://github.com/Frandercc1234/payments-service/actions/runs/46112624398) |
| Máximo en 8 minutos a 100 pagos/s, 210 tokens emitidos | 516 MiB | 171 MiB | 697 MiB | 768 MiB | [carga](https://github.com/Frandercc1234/payments-service/actions/runs/46110591739) |

**kind**, con el kubelet (`scripts/k8s-memory.sh`), después de la prueba de humo:

| Corrida | Memoria propia | Working set | Total | Límite |
|---|---:|---:|---:|---:|
| [`k8s.yml` en la rama de P4](https://github.com/Frandercc1234/payments-service/actions/runs/46169295343) | 477 MiB | 487 MiB | 659 MiB | 768 MiB |
| [`k8s.yml` en `main` (f64da7b)](https://github.com/Frandercc1234/payments-service/actions/runs/46169936361) | 523 MiB | 533 MiB | 704 MiB | 768 MiB |

La diferencia entre las dos corridas de kind es la misma configuración en otro runner: no cambia nada, sigue lejos del corte.

Con `JAVA_OPTS_KC_HEAP="-Xms64m -Xmx320m"`: por defecto Keycloak toma el 70 % del límite del contenedor para el heap. La CI falla si la
memoria propia de Keycloak pasa de 650 MiB. Durante la carga Keycloak casi no trabaja: solo emite un token por cliente virtual cada
4 minutos y entrega las claves dos veces.

## Memoria de la API para Kubernetes (P4)

Antes de fijar los límites del chart: la cuenta caliente con OAuth2, 30 clientes durante 5 minutos, en Compose con el límite de entonces
(512 MiB). Runner AMD EPYC 9V74.

| | Valor |
|---|---:|
| Pagos (30 clientes, una sola cuenta) | 298 pagos/s, p95 209 ms, 0 errores de 89.462; saldo exacto |
| **Memoria propia máxima de la API** | **506 MiB** (total 510 MiB, límite 512) |
| Heap reservado (máximo) / metaspace / code cache | 164 / 134 / 71 MiB |
| OOM | ninguno |

A 6 MiB del límite: la estimación (482–490 MiB de P2 más los ~23 MiB de Spring Security) era de 505 a 513. Límite nuevo, en el chart y en
Compose: **506 × 1,2 = 607 → 608 MiB**, con `-Xmx384m` fijo para que el margen quede fuera del heap. En este runner la cuenta caliente
hizo 298 pagos/s, menos que los ~535 del Xeon de P2: es la memoria más alta medida, pero no con el ritmo más alto.

En kind, con esos límites, después de la prueba de humo (kubelet):

| Contenedor | Memoria propia | Límite | Uso |
|---|---:|---:|---:|
| api | 401 MiB | 608 MiB | 65 % |
| keycloak | 477 MiB (523 en `main`) | 768 MiB | 62 % (68 %) |
| notifications | 347 MiB | 512 MiB | 67 % |
| outbox-relay | 315 MiB | 512 MiB | 61 % |
| grafana | 145 MiB | 512 MiB | 28 % |
| rabbitmq | 74 MiB | 512 MiB | 14 % |
| postgres | 47 MiB | 512 MiB | 9 % |
| tempo | 37 MiB | 512 MiB | 7 % |
| prometheus | 30 MiB | 384 MiB | 7 % |

Reinicios: `k8s.yml` exige cero. Dos fallaron en P4 por causas distintas, ninguna de memoria. La primera corrida: Kubernetes
inyectaba `RABBITMQ_PORT=tcp://...` y Spring no arrancaba (se apagó con `enableServiceLinks: false`). Después, RabbitMQ se reiniciaba
a veces en el primer arranque por la carrera del cookie de Erlang (`eacces`, 2 de 3 corridas: [1](https://github.com/Frandercc1234/payments-service/actions/runs/46195571814),
[2](https://github.com/Frandercc1234/payments-service/actions/runs/46195945544)); lo resolvió un initContainer (README, decisión 30). Ese reinicio no lo causaban los service links, como se había
supuesto al principio sin comprobarlo.

El workflow `k8s.yml` falla si la memoria propia de un contenedor pasa del 90 % de su límite. Sin carga en kind: la carga sigue
midiéndose en Compose (`carga.yml`).
