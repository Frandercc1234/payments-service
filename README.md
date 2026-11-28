# payments-service

[![CI](https://github.com/Frandercc1234/payments-service/actions/workflows/ci.yml/badge.svg)](https://github.com/Frandercc1234/payments-service/actions/workflows/ci.yml)
[![Kubernetes](https://github.com/Frandercc1234/payments-service/actions/workflows/k8s.yml/badge.svg)](https://github.com/Frandercc1234/payments-service/actions/workflows/k8s.yml)

> **English summary.** A portfolio-grade payments backend built with Java 21, Spring Boot 3.5, PostgreSQL, Flyway and
> RabbitMQ. It models accounts with balances in CRC/USD (integer cents, never floating point), creates payments through an
> **idempotent** `POST /payments` (`Idempotency-Key` header), records every movement in an append-only **double-entry
> ledger** (debits and credits always net to zero), prevents overdrafts under concurrency with **pessimistic row locks**
> (50 parallel payments against a balance for 10 → exactly 10 accepted), and processes a simulated provider **webhook**
> verified with **HMAC-SHA256** (constant-time comparison, replays have no effect). Payment events reach a second
> microservice, **notifications-service**, through the **transactional outbox** pattern: the event is written in the same
> database transaction as the payment, a separate **relay** process publishes it to **RabbitMQ** (publisher confirms,
> at-least-once), and the consumer is **idempotent** (a redelivered message never notifies twice; poison messages go to a
> dead-letter queue). Errors follow RFC 7807. Clients authenticate with **OAuth2 client credentials** (JWTs issued by Keycloak,
> validated locally against its cached JWKS, with per-route roles). Each payment leaves **one distributed trace** across the three
> processes (OpenTelemetry, Tempo) and a Grafana dashboard shows rate, latency and outbox lag. It was **load tested with k6**
> (p95 under 10 ms from 10 to 100 payments/s; a CI gate at 25 payments/s) and is deployed with a **Helm chart**, verified from scratch in a
> kind cluster on every push. Everything is tested against real PostgreSQL and RabbitMQ with Testcontainers, starts with a single
> `docker compose up`, and is built, tested and smoke-tested end to end on every push with GitHub Actions.
> **It is a portfolio project: the payment provider is simulated, notifications are simulated, and no real money is involved**
> — see [Límites](#límites).

## Qué resuelve

Los sistemas de pago fallan de formas muy específicas: un cliente reintenta una petición por un corte de red y se cobra
dos veces, dos pagos simultáneos gastan el mismo saldo, un proveedor reenvía una confirmación, alguien falsifica un
webhook, la aplicación se cae justo entre guardar el pago y avisar a otro servicio. Este proyecto es una implementación pequeña
y verificable de las defensas contra cada uno de esos problemas:

| Problema | Defensa | Cómo se prueba |
|---|---|---|
| Reintento del cliente cobra dos veces | `Idempotency-Key` + clave única en PostgreSQL | misma clave: mismo resultado; otro cuerpo: 409; 10 peticiones simultáneas: un solo cobro |
| Dos pagos gastan el mismo saldo | `SELECT … FOR UPDATE` (`PESSIMISTIC_WRITE`) | 50 pagos en paralelo contra saldo para 10: exactamente 10 aceptados, saldo ≥ 0 |
| Pagos cruzados A→B y B→A se bloquean entre sí | bloqueo de cuentas en orden fijo de ID | 40 pagos opuestos simultáneos sin deadlocks |
| Dinero que "aparece" o "desaparece" | libro mayor de doble entrada, solo se agregan filas | suma de débitos y créditos = 0, por pago y global |
| Webhook falsificado o alterado | HMAC-SHA256 sobre el cuerpo crudo, comparación en tiempo constante | firma válida, inválida, ausente, malformada, de otro secreto, cuerpo alterado |
| Proveedor reenvía un evento | tabla de eventos con `event_id` único | reenvío (y 10 simultáneos) no cambia nada |
| Estados imposibles (`FAILED` → `CONFIRMED`) | máquina de estados en el dominio | transiciones válidas e inválidas, también vía webhook |
| El pago se guarda pero el aviso a otro servicio se pierde (o al revés) | **outbox transaccional**: el evento va en la misma transacción que el pago | si el evento no se puede escribir, el pago hace rollback; un rechazo no deja evento |
| RabbitMQ caído | un proceso aparte (relay) publica; la API nunca habla con el broker | con el broker detenido `POST /payments` sigue dando 201 y el evento sale al volver |
| Evento publicado dos veces | consumidor idempotente (`processed_messages` + restricción única) | mismo mensaje dos veces y 10 copias simultáneas: una sola notificación |
| Mensaje que nunca podrá procesarse | reintentos acotados y cola de mensajes muertos (DLQ) | JSON ilegible, sin `messageId`, versión desconocida → DLQ |
| Dos relays publican el mismo evento | bloqueo de filas (`FOR UPDATE SKIP LOCKED`) | dos relays simultáneos: cada evento sale exactamente una vez |
| Cualquiera puede llamar a la API | **OAuth2 con JWT** (Keycloak, client credentials) y un rol por operación | 401 sin token, vencido, de otro emisor, otra audiencia u otra firma; 403 sin el rol; prueba de humo con tokens reales |
| No se sabe dónde se va el tiempo de un pago | **una traza** por pago que cruza API, relay y consumidor; métricas y dashboard | en CI, la traza del pago de la prueba de humo tiene spans de los tres procesos |
| Una regresión de rendimiento pasa sin que nadie la vea | **umbral de carga con k6 en la CI** | 25 pagos/s durante 60 s: falla con p95 > 50 ms o un solo error |

## Stack

| Capa | Tecnología |
|---|---|
| Lenguaje y framework | Java 21, Spring Boot 3.5 (Web, Data JPA, Validation, Actuator) |
| Base de datos | PostgreSQL 16 (una base por servicio) + Flyway para las migraciones |
| **Mensajería** | **RabbitMQ 3.13 (Spring AMQP): exchange `topic`, confirmaciones del publicador, DLQ** |
| **Seguridad** | **OAuth2 con JWT: Spring Security como servidor de recursos y Keycloak 26 como emisor (client credentials)** |
| API docs | springdoc-openapi (Swagger UI) en `payments-service` |
| Pruebas | JUnit 5, Mockito, Testcontainers (PostgreSQL y RabbitMQ reales), Awaitility; **k6** para la carga |
| **Observabilidad** | **OpenTelemetry (agente Java), Prometheus, Grafana y Tempo** |
| Operación | Docker, Docker Compose, **Kubernetes con Helm (verificado en kind)**, GitHub Actions |

## Arquitectura

Dos servicios, dos bases de datos, un broker y un emisor de tokens. No comparten código ni tablas: solo el **contrato del evento**
(ver más abajo). Lo mismo corre con Docker Compose (`docker-compose.yml`) o en Kubernetes (`deploy/helm/payments`).

```mermaid
flowchart LR
    C["Backend del comercio"] -->|"1. client credentials"| KC["Keycloak<br/>realm payments"]
    KC -->|"2. JWT (roles, audiencia)"| C
    C -->|"3. POST /payments<br/>Bearer JWT + Idempotency-Key"| API
    API -.->|"claves públicas (JWKS), en caché"| KC
    P["Proveedor simulado"] -->|"POST /webhooks/provider<br/>X-Signature HMAC"| API

    subgraph PAY ["payments-service"]
        API["API<br/>web, service, domain"] -->|"misma transacción"| DB1[("PostgreSQL payments<br/>accounts, payments, ledger_entries<br/>idempotency_keys, webhook_events<br/>outbox_events")]
        RELAY["outbox-relay<br/>mismo código, perfil relay"] -->|"lee pendientes<br/>FOR UPDATE SKIP LOCKED"| DB1
    end

    RELAY -->|"publica con confirmación"| MQ{{"RabbitMQ<br/>exchange payments.events"}}
    MQ -->|"payment.*"| Q["cola notifications.payment-events"]
    Q -->|"reintentos agotados"| DLQ["cola DLQ"]
    Q --> N["notifications-service<br/>consumidor idempotente"]
    N -.->|"JWKS, para GET /notifications"| KC
    N --> DB2[("PostgreSQL notifications<br/>processed_messages, notifications")]

    subgraph OBS ["Observabilidad"]
        TEMPO[("Tempo<br/>trazas")]
        PROM[("Prometheus<br/>métricas")]
        G["Grafana<br/>dashboard"]
    end
    API & RELAY & N -.->|"trazas OTLP"| TEMPO
    PROM -.->|"lee /actuator/prometheus<br/>y la DLQ"| API & N & MQ
    G --> PROM & TEMPO
```

Flujo de un pago (todo dentro de **una** transacción, incluido el evento del outbox):

```mermaid
sequenceDiagram
    participant C as Cliente
    participant S as PaymentService
    participant DB as PostgreSQL
    C->>S: POST /payments (Idempotency-Key: k1)
    S->>DB: INSERT idempotency_keys ... ON CONFLICT DO NOTHING
    alt clave nueva
        S->>DB: SELECT cuenta menor FOR UPDATE, luego cuenta mayor FOR UPDATE
        S->>DB: UPDATE saldos (débito origen, crédito destino)
        S->>DB: INSERT payment (PENDING) + 2 asientos del ledger + evento payment.created en outbox_events
        S->>DB: COMMIT (clave, pago, asientos y evento juntos)
        S-->>C: 201 + pago
    else clave ya usada, mismo cuerpo
        S-->>C: 201 + la misma respuesta guardada (Idempotent-Replayed: true)
    else clave ya usada, otro cuerpo
        S-->>C: 409 problem+json
    end
    Note over C,DB: Más tarde el proveedor llama al webhook:<br/>payment.confirmed → CONFIRMED<br/>payment.failed → FAILED + asientos de reversión<br/>(cada uno también escribe su evento en el outbox)
```

Del pago a la notificación (el outbox, el relay y el consumidor):

```mermaid
sequenceDiagram
    participant R as outbox-relay
    participant DB as PostgreSQL payments
    participant MQ as RabbitMQ
    participant N as notifications-service
    participant DB2 as PostgreSQL notifications
    loop cada 500 ms
        R->>DB: SELECT pendientes ... FOR UPDATE SKIP LOCKED
        R->>MQ: publicar (messageId = eventId, persistente, mandatory)
        MQ-->>R: confirmación (ack)
        R->>DB: published_at = now() y COMMIT
    end
    MQ->>N: entrega (al menos una vez)
    N->>DB2: INSERT processed_messages ON CONFLICT DO NOTHING
    alt mensaje nuevo
        N->>DB2: INSERT notification y COMMIT (juntos)
    else duplicado
        N->>N: se ignora sin error
    end
    N-->>MQ: ack (después del commit)
    Note over N,MQ: Si falla tras los reintentos o el mensaje es inválido, va a la DLQ
```

### El contrato del evento (versión 1)

`payments-service` publica en el exchange `payments.events` con la clave de enrutamiento `payment.created`, `payment.confirmed`
o `payment.failed`. El `messageId` de AMQP es el `eventId`, y es lo que el consumidor usa para descartar duplicados.

```json
{
  "eventId": "0b5f…",
  "version": 1,
  "type": "payment.created",
  "occurredAt": "2026-11-19T18:00:00Z",
  "payment": {
    "id": "…", "sourceAccountId": "…", "destinationAccountId": "…",
    "amount": 25000, "currency": "CRC", "status": "PENDING"
  }
}
```

La cola `notifications.payment-events` (declarada por el consumidor, no por el productor) se enlaza al exchange con `payment.#`.
Los campos nuevos se pueden agregar sin romper al consumidor (los desconocidos se ignoran); un cambio incompatible exige subir `version`.

## Observabilidad

Cada pago deja **una sola traza** que cruza los tres procesos: la API (HTTP, base y fila del outbox), el relay (lee el outbox y publica)
y el consumidor (RabbitMQ y la notificación). Los agentes de OpenTelemetry la envían a Tempo; Grafana la muestra junto a las métricas que Prometheus
lee de `/actuator/prometheus` y del plugin de RabbitMQ.

```mermaid
flowchart LR
    subgraph APPS ["Procesos (agente Java de OpenTelemetry)"]
        API["payments-api"]
        RELAY["payments-relay"]
        N["notifications-service"]
    end
    API -- "traceparent guardado<br/>en outbox_events" --> RELAY
    RELAY -- "traceparent en<br/>headers AMQP" --> N
    APPS -- "trazas OTLP/HTTP" --> TEMPO[("Tempo")]
    PROM[("Prometheus")] -- "lee cada 5 s<br/>/actuator/prometheus" --> API
    PROM -- "lee" --> N
    PROM -- "lee :15692<br/>colas y DLQ" --> MQ{{"RabbitMQ"}}
    G["Grafana<br/>dashboard versionado"] --> PROM
    G --> TEMPO
```

**La traza de un pago en Tempo** (captura de P1: 47 spans, 3 servicios, una sola raíz; desde P2 son ~25, sin los spans de Spring Data
ni de Hibernate). Arriba la petición `POST /payments` con sus consultas y el commit;
debajo, `outbox relay payment.created` del relay como hijo de esa petición; dentro, la publicación a RabbitMQ y, dentro de esta, el consumo en
`notifications-service`:

![Traza de un pago en Tempo: API, relay y consumidor en la misma traza](docs/img/p1-traza-tempo.png)

**El dashboard** ([`observability/grafana/dashboards/payments-overview.json`](observability/grafana/dashboards/payments-overview.json)), con tráfico de demostración
de 4 clientes en paralelo, uno de cada diez pagos sin saldo (los 422 del panel de errores):

![Dashboard de Grafana: pagos por segundo, latencia p50/p95/p99, errores, outbox y DLQ](docs/img/p1-dashboard.png)

**El mismo dashboard con carga** (P6, generado en GitHub Actions con [`grafana-capturas.yml`](https://github.com/Frandercc1234/payments-service/actions/runs/46175122744)): un barrido de k6 de
5 a 25 y a 50 pagos/s y vuelta a 0, 0 errores, la p95 de `POST /payments` en milisegundos de un dígito, el outbox que se vacía solo y
la DLQ en 0:

![Dashboard de Grafana durante un barrido de 5, 25 y 50 pagos/s](docs/img/p6-dashboard-carga.png)

| Panel | Consulta (PromQL, simplificada) |
|---|---|
| Pagos por segundo | `sum(rate(payments_accepted_total[1m]))`: contador que sube solo después del commit |
| Latencia p50/p95/p99 de `POST /payments` | `histogram_quantile(0.95, sum by (le) (rate(http_server_requests_seconds_bucket{uri="/payments"}[1m])))` |
| Errores por código | `sum by (status) (rate(http_server_requests_seconds_count{status=~"4..\|5.."}[1m]))` |
| Outbox | `outbox_events_pending` y `outbox_oldest_pending_age_seconds` (gauges que consultan el índice parcial de pendientes) |
| DLQ | `rabbitmq_detailed_queue_messages{queue="notifications.payment-events.dlq"}` |

`scripts/verify-trace.sh <paymentId>` busca en Tempo, con TraceQL, la traza de ese pago y exige spans de los tres procesos. En CI corre después de la prueba de humo.

**Memoria medida en P1** con `docker stats` en la máquina de desarrollo (Windows 11, Ryzen 5 4500U, 7,4 GB de RAM, Docker Desktop con
3,5 GB), antes de Keycloak. Las mediciones posteriores son de los runners de GitHub (ver más abajo y `docs/rendimiento.md`).

| Contenedor | Reposo | Pico durante la prueba de humo | Límite |
|---|---:|---:|---:|
| api | 441 MiB | 450 MiB | 512 MiB (608 MiB desde P4) |
| notifications | 382 MiB | 398 MiB | 512 MiB |
| outbox-relay | 317 MiB | 343 MiB | 512 MiB |
| grafana | 283 MiB | 294 MiB | 512 MiB |
| rabbitmq | 140 MiB | 189 MiB | — |
| tempo | 106 MiB | 108 MiB | 512 MiB |
| prometheus | 106 MiB | 106 MiB | 384 MiB |
| postgres | 96 MiB | 97 MiB | — |
| **Total** | **1.871 MiB** | **1.984 MiB** | |

**Keycloak (P3)** suma un contenedor de 768 MiB de límite con el heap acotado (`-Xms64m -Xmx320m`). Su memoria propia, medida en los
runners de GitHub: **Compose 459–516 MiB** (459–481 en reposo, 481–499 después de la prueba de humo y del umbral, 516 como máximo en
8 minutos a 100 pagos/s; CI [1](https://github.com/Frandercc1234/payments-service/actions/runs/46110015923) y [2](https://github.com/Frandercc1234/payments-service/actions/runs/46112624398), [carga](https://github.com/Frandercc1234/payments-service/actions/runs/46110591739)) y **kind 477–523 MiB**
([rama](https://github.com/Frandercc1234/payments-service/actions/runs/46169295343), [main](https://github.com/Frandercc1234/payments-service/actions/runs/46169936361)), más ~170 MiB de caché de archivos que el kernel libera. Todo por debajo del corte de
650 MiB con el que falla la CI. Con Keycloak el stack usa unos 2,4 GB y la suma de límites ronda 3 GB.

Las JVM ocupan casi todo su límite porque el heap se dimensiona al 75 % del contenedor (en la API, fijo en 384 MiB desde P4) y la JVM
no lo devuelve; no es una fuga.
Grafana empezó con 384 MiB y no alcanzó: al dibujar el dashboard con tráfico tardaba minutos en responder (el kernel lo frenó contra su límite
millones de veces), así que quedó en 512 MiB. Con 512 MiB y el dashboard abierto durante el tráfico de demostración llegó a 362 MiB y respondió sin demoras.

## Rendimiento

Medido con k6 en un runner de GitHub (4 núcleos), con los mismos límites de memoria que en Compose. El detalle, con cada tabla y
el procesador de cada corrida, está en [docs/rendimiento.md](docs/rendimiento.md).

| Escenario | Resultado |
|---|---|
| Barrido 10 → 100 pagos/s (5 corridas) | p95 de menos de 10 ms de 10 a 100 pagos/s (8,9–9,5 ms a 10 pagos/s; 5,8–7,3 ms de 25 a 100), 0 errores; la API usa 0,8 de 4 núcleos a 100 pagos/s |
| Pico 50 → 250 pagos/s durante 10 s | 0 errores; lo primero que se llena es el pool de conexiones; el outbox se vacía ~6 s después |
| 30 clientes pagando desde la misma cuenta | ~535 pagos/s con p95 ~95 ms (el bloqueo de fila los pone en fila); el saldo cuadra exacto |
| `Persistable` en las entidades con id asignado | 5 `SELECT` menos por pago (~77.000 lecturas por índice menos en 3 minutos a 100 pagos/s) |
| OAuth2: validar el JWT en cada pago | menos de 1 ms en la p95 (8 minutos a 100 pagos/s, antes y después); la caché de claves se renueva cada 5 minutos sin que se note |
| Umbral en la CI | 25 pagos/s durante 60 s después de 90 s de calentamiento: p95 < 50 ms y 0 % de errores (medido: 9–14 ms) |

Lo que cambió por lo medido: RabbitMQ sin *busy-wait* de Erlang (~61 % → ~42 % de un núcleo en reposo), Tempo con bloques de
1 minuto, 2 horas de retención y límites de ingesta, `Persistable`, las opciones de memoria de la JVM de la API (`-Xms144m
-Xmx384m -XX:MetaspaceSize=160m`) y su límite de 608 MiB.

Para medir: Actions → **Carga (k6, manual)** → Run workflow (escenario `sweep`, `constant`, `spike` o `hot`). No corre en cada push.
Las variantes de comparación (sin el agente, código de otro commit) están en [`load/variantes/`](load/variantes/README.md).

## Kubernetes (Helm y kind)

El mismo sistema, en Kubernetes: un chart propio en `deploy/helm/payments` (sin subcharts), con **una réplica de cada componente**.
Se verifica en GitHub Actions (workflow **Kubernetes (kind + Helm)**, `.github/workflows/k8s.yml`) desde cero en cada push a `main`:
clúster kind nuevo, imágenes construidas y cargadas en el nodo, `helm upgrade --install --wait`, y las **mismas pruebas que contra
Compose**: la prueba de humo con tokens reales de Keycloak, la traza de punta a punta en Tempo, Tempo arriba, cero reinicios de
cualquier contenedor y la memoria de cada uno por debajo del 90 % de su límite.

```bash
./scripts/k8s-up.sh                    # crea el clúster kind, construye y carga las imágenes e instala el chart
kind delete cluster --name payments    # lo borra
```

Requiere `docker`, `kind`, `helm` y `kubectl`. Pide ~4,9 GB de límites de memoria: está pensado para la CI, no para la máquina de
desarrollo (ver "Límites").

| Qué | Cómo está en el chart |
|---|---|
| PostgreSQL, RabbitMQ | StatefulSet con su volumen (PVC). RabbitMQ con el umbral de memoria fijo en 300 MiB y su cookie de Erlang creado por un initContainer |
| API, relay, notificaciones, Keycloak, Tempo, Prometheus, Grafana | Deployment |
| Acceso desde afuera | NodePort publicados por kind en los **mismos puertos que Compose** (8082, 8081, 8180, 3000, 3200, 9090) |
| Configuración | los mismos archivos que Compose (realm, Tempo, Prometheus, Grafana, script de la base), pasados con `--set-file` |
| Secretos | un Secret generado por el chart con los valores de desarrollo, sobrescribibles con `--set secrets.*` |
| Recursos | `requests` y `limits` de memoria medidos; **sin límites de CPU** (ver decisiones) |

**Sondas.**

| Componente | Arranque (`startupProbe`) | Liveness (reinicia) | Readiness (saca del tráfico) |
|---|---|---|---|
| API, notificaciones | `/actuator/health/liveness`, hasta 5 min | `/actuator/health/liveness`, 3 fallas cada 10 s | `/actuator/health/readiness` (incluye la base) |
| Relay (sin HTTP) | existe `/tmp/relay-alive`, hasta 5 min | el latido tiene menos de 60 s, 2 fallas cada 15 s | — (no recibe tráfico) |
| Keycloak | `/health/started` (puerto 9000), hasta 5 min | `/health/live`, 3 fallas cada 10 s | `/health/ready` |
| Tempo | `/ready`, hasta 2 min | `/ready`, **4 fallas cada 15 s** (un minuto sin responder) | `/ready` |
| PostgreSQL, RabbitMQ | — / `rabbitmq-diagnostics ping`, hasta 3 min | `pg_isready` / `rabbitmq-diagnostics ping` | ídem |

La sonda de arranque evita que una JVM que todavía está arrancando (más lenta en un nodo donde arranca todo a la vez) falle la
liveness y entre en un bucle de reinicios. La liveness de Tempo cubre el problema conocido de P2: si deja de responder, se reinicia
(se pierden las trazas en memoria, no los pagos); con cuatro fallas seguidas, una consulta lenta suelta no lo reinicia. El relay no
tiene servidor HTTP: toca un archivo antes de cada lote (`OutboxRelayRunner`) y la liveness mira su antigüedad, así detecta un ciclo de
publicación colgado y no solo un proceso muerto.

**Orden de arranque.** Kubernetes no tiene `depends_on`: todo arranca a la vez. Se resuelve así:

- **Lo que tiene que existir antes, se espera con un initContainer.** La API y notificaciones esperan a PostgreSQL (`pg_isready`),
  porque Flyway corre al arrancar y, sin base, Spring termina con error y Kubernetes reintentaría con esperas cada vez más largas. El
  relay espera a que la API esté lista, porque el esquema lo crea la API.
- **Lo demás tolera arrancar sin la dependencia.** Spring AMQP se conecta a RabbitMQ con reintentos, la API y notificaciones bajan las
  claves de Keycloak con el primer token que validan, y si la base deja de responder la readiness saca al pod del Service sin reiniciarlo.
- **`scripts/k8s-up.sh` espera con `helm --wait --timeout 10m`.** Si algo no queda listo, muestra el estado de los pods, los últimos
  eventos del clúster y los logs (también los del arranque anterior) de cada pod que no está listo, y termina con error.

**Memoria de cada contenedor en kind** (kubelet, `scripts/k8s-memory.sh`; después de la prueba de humo):

| Contenedor | Memoria propia | Límite |
|---|---:|---:|
| api | 401 MiB | 608 MiB |
| keycloak | 477 MiB (523 en `main`) | 768 MiB |
| notifications | 347 MiB | 512 MiB |
| outbox-relay | 315 MiB | 512 MiB |
| grafana | 145 MiB | 512 MiB |
| rabbitmq | 74 MiB | 512 MiB |
| postgres | 47 MiB | 512 MiB |
| tempo | 37 MiB | 512 MiB |
| prometheus | 30 MiB | 384 MiB |

El límite de la API (608 MiB) sale de lo medido: 506 MiB de memoria propia en la cuenta caliente con OAuth2, más un 20 % (ver
`docs/rendimiento.md`). Compose usa el mismo límite.

## Cómo correrlo

| Pieza | Comando | Requiere | Dónde se verifica |
|---|---|---|---|
| Todo el sistema con Compose | `docker compose up --build` | Docker; unos 2,5 GB de RAM libres | CI (`ci.yml`), en cada push |
| Prueba de punta a punta | `./scripts/smoke-test.sh` | el stack levantado, `curl`, `openssl` | CI, contra Compose y contra Kubernetes |
| Pruebas | `./mvnw verify` en cada servicio | JDK 21 y Docker (Testcontainers) | CI, en cada push |
| Carga con k6 | `./scripts/load-test.sh <sweep\|constant\|spike\|hot>` | el stack levantado | workflow manual `carga.yml` (umbral corto en `ci.yml`) |
| Kubernetes | `./scripts/k8s-up.sh` | Docker, kind, Helm, kubectl; ~4,9 GB de límites | `k8s.yml`, en cada push a `main` |
| Capturas del dashboard con carga | Actions → **Capturas del dashboard (manual)** | — | workflow manual `grafana-capturas.yml` |

Requisitos: **Docker** (con Compose). Para compilar y probar en local: **JDK 21** (cada servicio trae su wrapper `mvnw`, que descarga Maven).

```bash
docker compose up --build
```

Levanta todo el sistema: PostgreSQL (con una base por servicio), RabbitMQ, Keycloak, la API, el relay del outbox, el servicio de
notificaciones y la observabilidad (Prometheus, Grafana y Tempo). Cada servicio espera a que sus dependencias estén sanas, y Flyway crea los esquemas.

| Qué | Dónde |
|---|---|
| API de pagos (Swagger UI) | http://localhost:8082/swagger-ui.html |
| OpenAPI JSON | http://localhost:8082/v3/api-docs |
| Salud de la API (Actuator) | http://localhost:8082/actuator/health |
| Notificaciones de un pago | `http://localhost:8081/notifications?paymentId=<id>` |
| Salud de notificaciones | http://localhost:8081/actuator/health |
| Consola de RabbitMQ | http://localhost:15672 (usuario `payments`, contraseña `payments`) |
| **Keycloak** (realm `payments`) | http://localhost:8180 (consola de administración: `admin`/`admin`) |
| **Grafana** (dashboard "Payments: visión general" y trazas en Explore → Tempo) | http://localhost:3000 (entra sin login como Viewer; admin: `admin`/`admin`) |
| Prometheus | http://localhost:9090 |
| API de Tempo | http://localhost:3200 |

> Si ya habías levantado una versión anterior a la base `notifications`, hay que recrear los volúmenes con `docker compose down -v`
> (**borra los datos**): el script que crea esa base solo se ejecuta la primera vez que PostgreSQL inicializa su volumen.

### Probarlo de punta a punta

```bash
./scripts/smoke-test.sh
```

Pide tokens reales a Keycloak (client credentials) y comprueba el **401** sin token y el **403** del cliente de solo consulta al
crear. Después crea dos cuentas y un pago, espera la notificación `payment.created`, confirma el pago con un webhook firmado, espera
la notificación `payment.confirmed`, reenvía el mismo webhook, comprueba que **no** aparece una tercera y lee el pago `CONFIRMED`
con el cliente de solo consulta. Es la misma prueba que corre la CI, contra Compose y contra Kubernetes.

### Probarlo a mano

```bash
# 0) Token del backend del comercio (client credentials; vence a los 5 minutos)
TOKEN=$(curl -s -X POST localhost:8180/realms/payments/protocol/openid-connect/token \
  -d grant_type=client_credentials -d client_id=merchant-backend -d client_secret=dev-merchant-backend-secret \
  | sed -E 's/.*"access_token":"([^"]+)".*/\1/')
AUTH="Authorization: Bearer $TOKEN"

# 1) Dos cuentas (montos en CENTAVOS: 100000 = 1.000,00 CRC)
A=$(curl -s -X POST localhost:8082/accounts -H "$AUTH" -H 'Content-Type: application/json' \
  -d '{"ownerName":"Ana","currency":"CRC","initialBalance":100000}' | sed -E 's/.*"id":"([^"]+)".*/\1/')
B=$(curl -s -X POST localhost:8082/accounts -H "$AUTH" -H 'Content-Type: application/json' \
  -d '{"ownerName":"Beto","currency":"CRC","initialBalance":0}' | sed -E 's/.*"id":"([^"]+)".*/\1/')

# 2) Un pago idempotente: repetir este comando devuelve el MISMO pago y no vuelve a cobrar
curl -si -X POST localhost:8082/payments -H "$AUTH" -H 'Content-Type: application/json' -H 'Idempotency-Key: demo-1' \
  -d "{\"sourceAccountId\":\"$A\",\"destinationAccountId\":\"$B\",\"amount\":25000,\"currency\":\"CRC\"}"

# 3) Confirmación del proveedor (simulado, sin JWT: se autentica con la firma): firmar el cuerpo EXACTO con el secreto compartido
PAYMENT_ID=<id devuelto en el paso 2>
BODY="{\"eventId\":\"evt-1\",\"type\":\"payment.confirmed\",\"paymentId\":\"$PAYMENT_ID\"}"
SIG=$(printf '%s' "$BODY" | openssl dgst -sha256 -hmac "dev-only-secret-change-me" -hex | sed 's/^.* //')
curl -s -X POST localhost:8082/webhooks/provider -H 'Content-Type: application/json' \
  -H "X-Signature: sha256=$SIG" -d "$BODY"

# 4) Las notificaciones llegan solas (outbox -> relay -> RabbitMQ -> notifications-service)
curl -s -H "$AUTH" "localhost:8081/notifications?paymentId=$PAYMENT_ID"
```

Los secretos de desarrollo vienen de `.env.example` (copiarlo a `.env` para cambiarlos; `.env` está ignorado por git).

### Pruebas

```bash
cd payments-service && ./mvnw verify        # 109 pruebas (PostgreSQL y RabbitMQ reales con Testcontainers; requiere Docker)
cd notifications-service && ./mvnw verify   # 15 pruebas (PostgreSQL y RabbitMQ reales)
```

**Total: 124 pruebas** (109 de payments-service y 15 de notifications-service).

| Tipo | Qué cubre |
|---|---|
| Unitarias de dominio | estados válidos/inválidos, montos positivos, saldo insuficiente, moneda distinta, desbordamiento de `long` |
| Integración (Testcontainers) | esquema y restricciones `CHECK` de la base, flujo de pago, ledger balanceado, formato de error, OpenAPI |
| Idempotencia | misma clave/mismo cuerpo, otro cuerpo (409), orden de campos JSON, clave ausente, intento fallido no consume la clave, 10 simultáneas |
| Concurrencia | 50 pagos en paralelo contra saldo para 10 (×5 repeticiones, con un hilo vigilando que el saldo nunca sea negativo); 40 pagos opuestos sin deadlock |
| Webhook | firma válida / inválida / ausente / malformada / de otro secreto / cuerpo alterado, reenvío, 10 entregas simultáneas, reversión, transiciones inválidas |
| Outbox | el evento se escribe con el pago; si el evento no se puede escribir (trigger que falla) el pago hace rollback; rechazos, repeticiones idempotentes y reenvíos de webhook no dejan eventos de más |
| Relay (RabbitMQ real) | publica y marca como publicado, respeta el orden, sin cola enlazada el evento queda pendiente y sale cuando aparece un consumidor, dos relays simultáneos publican cada evento una sola vez; con Mockito: nack, mensaje devuelto, sin confirmación y broker caído dejan el evento pendiente |
| Consumidor (RabbitMQ real) | notifica una vez aunque el mensaje llegue dos veces o diez a la vez, mensajes inválidos a la DLQ, un fallo al notificar deshace la reclamación y el mensaje se procesa al reentregarlo |
| Seguridad (JWT firmados en las pruebas) | 401 sin token, con firma de otra clave, vencido, de otro emisor, para otra audiencia o basura; 403 con el rol que no alcanza (solo consulta al crear, solo crear al leer, sin roles); lo que sí pasa con cada rol; health, Prometheus, OpenAPI y el webhook no piden token. Las claves se sirven como JWKS desde un servidor HTTP del JDK, así que la validación es la misma que con Keycloak |
| `Persistable` (`StatementInspector`) | un INSERT nuevo no va precedido de un SELECT de la misma fila |
| De punta a punta (`smoke-test.sh`, también en CI) | tokens reales de Keycloak, 401 y 403; pago → outbox → relay → RabbitMQ → notificación, y el webhook reenviado no duplica |
| Observabilidad | el `traceparent` se guarda con el evento y el relay publica dentro de un span hijo (SDK de OTel en memoria); `/actuator/prometheus` expone las métricas del dashboard; un pago rechazado no se cuenta; en CI, `verify-trace.sh` exige en Tempo una traza con spans de API, relay y consumidor |

> Las pruebas críticas se validaron con **mutaciones**: al quitar `@Lock(PESSIMISTIC_WRITE)` fallan las 6 pruebas de concurrencia;
> al quitar el bloqueo de filas del relay falla la de dos relays; al romper el chequeo de duplicados del consumidor fallan sus pruebas.
> Es decir, detectan de verdad el defecto que dicen detectar.

## Endpoints

**payments-service** (`:8082` en Compose; `:8080` dentro del contenedor)

| Método y ruta | Rol (JWT) | Descripción | Respuestas |
|---|---|---|---|
| `POST /accounts` | `pagos:crear` | Abre una cuenta (`CRC` o `USD`, saldo inicial en centavos) | 201, 400, 401, 403 |
| `GET /accounts/{id}` | `pagos:consultar` | Consulta una cuenta | 200, 401, 403, 404 |
| `POST /payments` | `pagos:crear` | Crea un pago. **Requiere** `Idempotency-Key` | 201, 400, 401, 403, 404, 409, 422 |
| `GET /payments/{id}` | `pagos:consultar` | Consulta un pago | 200, 401, 403, 404 |
| `POST /webhooks/provider` | sin JWT: firma HMAC | Evento del proveedor. **Requiere** `X-Signature: sha256=<hex>` | 200 (`processed` / `duplicate`), 400, 401, 404, 409, 422 |

**notifications-service** (`:8081` en Compose)

| Método y ruta | Rol (JWT) | Descripción | Respuestas |
|---|---|---|---|
| `GET /notifications?paymentId=` | `pagos:consultar` | Notificaciones de un pago, en orden de creación | 200, 400, 401, 403 |

Todo pedido con JWT necesita un token de Keycloak del realm `payments`, vigente, con la audiencia del servicio (`payments-api` o
`notifications-api`). Sin token o con uno inválido: **401** con `WWW-Authenticate: Bearer`; con un token válido sin el rol: **403**.
`/actuator/health`, `/actuator/info`, `/actuator/prometheus` y la documentación de la API no piden token.

Todos los errores salen como `application/problem+json` (RFC 7807) con `type`, `title`, `status` y `detail`
(más `errors[]` en validaciones). Ejemplo:

```json
{
  "type": "urn:payments:problem:insufficient-funds",
  "title": "Saldo insuficiente",
  "status": 422,
  "detail": "Saldo insuficiente en la cuenta 6f1c…"
}
```

## Decisiones clave

Cada decisión incluye la alternativa que se descartó y por qué.

1. **Montos como `long` en centavos.**
   *Descartado:* `double` (no representa 0,10 exactamente) y `BigDecimal` (correcto, pero innecesario si la unidad mínima es fija).
   Además Jackson se configura para **rechazar** `10.5` en un monto en lugar de truncarlo a `10` en silencio, y las sumas usan `Math.addExact`.

2. **Bloqueo pesimista de filas (`SELECT … FOR UPDATE`) y orden fijo de bloqueo.**
   *Descartado:* bloqueo optimista con `@Version` y reintentos. Es válido, pero bajo contención sobre una misma cuenta (el caso de las
   50 peticiones) produce una avalancha de reintentos; con bloqueo pesimista cada pago espera su turno y el resultado es determinista.
   Las cuentas se bloquean siempre por ID ascendente para que A→B y B→A no se bloqueen mutuamente (deadlock).

3. **Idempotencia respaldada por la base de datos.** La clave se reclama con `INSERT … ON CONFLICT DO NOTHING` en la misma transacción que crea el pago.
   *Descartado:* `if (existe) … else insertar` en Java (tiene una carrera entre el `SELECT` y el `INSERT`), una caché en memoria (se pierde al reiniciar y
   no funciona con varias instancias) y Redis (agrega una pieza de infraestructura que no hace falta). La huella del cuerpo se calcula sobre los campos
   interpretados, no sobre el texto, así que el orden de los campos JSON no importa. Un intento **fallido** hace rollback también de la clave: no queda consumida.

4. **Esquema con Flyway y `ddl-auto=validate`.** Las restricciones `CHECK (balance >= 0)`, `CHECK (amount > 0)` y las claves únicas viven en la base:
   son la última defensa aunque el código tuviera un bug.
   *Descartado:* `ddl-auto=update`, que modifica el esquema sin control de versiones ni revisión.

5. **Ledger de doble entrada de solo-agregar.** Cada pago escribe un débito y un crédito; una reversión escribe dos asientos nuevos (`REVERSAL`).
   *Descartado:* actualizar o borrar filas para "deshacer" un pago, que destruye la trazabilidad.

6. **Webhook: HMAC-SHA256 sobre los bytes crudos del cuerpo, comparación en tiempo constante y firma verificada antes de interpretar nada.**
   *Descartado:* deserializar a objeto y volver a serializar para firmar (cualquier diferencia de espacios o de orden invalida una firma legítima) y comparar con `equals`
   (el tiempo de respuesta delata cuántos bytes coinciden).

7. **El dinero se mueve al crear el pago (queda `PENDING`); el proveedor confirma o rechaza después.** Un rechazo revierte con asientos compensatorios.
   *Descartado:* mover el dinero solo al confirmar, que obligaría a modelar reservas/retenciones (*holds*) y complicaría el requisito de que cada pago produzca su débito y crédito.
   El costo de esta decisión está explicado en [Límites](#límites).

8. **Arquitectura por capas simples (`web → service → repository`, con `domain`), con la dependencia en un solo sentido.**
   El servicio recibe comandos propios (`CreatePaymentCommand`, `ProviderEventCommand`) y devuelve sus propios resultados; el controlador hace el mapeo.
   *Descartado:* arquitectura hexagonal completa (para este tamaño agrega ceremonia sin beneficio visible) y dejar que los servicios importen los DTO web
   (así estaba al principio: cambiar el contrato HTTP obligaba a tocar la lógica de negocio). Un compromiso consciente: las entidades JPA viven en `domain`
   en lugar de duplicarse en un modelo de dominio puro más uno de persistencia.

9. **Pruebas contra PostgreSQL y RabbitMQ reales con Testcontainers.**
   *Descartado:* H2 en memoria y un broker simulado. No implementan igual `FOR UPDATE`, `ON CONFLICT`, los niveles de aislamiento ni las confirmaciones del publicador,
   justo lo que se quiere probar.

10. **Outbox transaccional para publicar eventos.** El evento se escribe en la misma transacción que el pago; un proceso aparte lo publica.
    *Descartado:* publicar a RabbitMQ dentro del `POST /payments` (si el broker cae o la aplicación muere entre el `COMMIT` y la publicación, el pago existe y nadie se entera, o se
    avisa de un pago que luego hizo rollback; no hay transacción que abarque la base y el broker), publicar después del commit con un `@TransactionalEventListener` (mismo
    hueco: la caída entre el commit y la publicación pierde el evento), y CDC con Debezium (resuelve lo mismo, pero suma Kafka Connect: demasiada infraestructura para este alcance).

11. **El relay es un proceso aparte (la misma imagen con el perfil `relay`, sin servidor web).**
    *Descartado:* un hilo `@Scheduled` dentro de la API. Es más simple, pero acopla la disponibilidad de la API al broker y no es un proceso independiente. Con el diseño actual la API
    **nunca** habla con RabbitMQ: un broker caído no afecta a los pagos (verificado deteniendo el contenedor).

12. **Publicación fiable: confirmaciones del publicador + `mandatory` + marcar como publicado solo después de la confirmación + `SKIP LOCKED`.**
    La garantía es **al menos una vez**: si el relay muere entre publicar y confirmar en la base, el evento sale otra vez. Si ninguna cola recibe el evento, el broker lo devuelve y queda pendiente
    en vez de perderse en silencio. `FOR UPDATE SKIP LOCKED` deja que varios relays trabajen sin pisarse.
    *Descartado:* "exactamente una vez" (no existe entre dos sistemas sin una transacción distribuida; se aproxima con al-menos-una-vez más un consumidor idempotente).

13. **Consumidor idempotente: reclamar el `messageId` y crear la notificación en una sola transacción, y confirmar (ack) después del commit.**
    *Descartado:* confirmar antes de procesar (si el proceso muere se pierde el mensaje) y deduplicar solo en memoria (se pierde al reiniciar y no sirve con varias instancias).
    La restricción única de la base es la defensa final; las pruebas comprueban además que un duplicado se ignora en silencio y no termina en la DLQ.

14. **Mensajes que no se pueden procesar van a una cola de mensajes muertos (DLQ) tras reintentos acotados.**
    *Descartado:* reencolar sin límite (un mensaje envenenado bloquearía la cola para siempre) y descartar en silencio (se perdería sin dejar rastro).

15. **Dos servicios con una base de datos por servicio y sin código compartido.**
    *Descartado:* compartir una librería de DTO entre servicios (los acopla en compilación y despliegue: justo lo que los microservicios quieren evitar) y usar una sola base
    (acoplaría los servicios por sus tablas). Cada uno tiene su copia del contrato y tolera campos nuevos.

16. **RabbitMQ como broker.**
    *Descartado:* Kafka (un registro de eventos distribuido es más de lo que pide un flujo de notificaciones de bajo volumen y pide más infraestructura) y colas dentro de PostgreSQL
    (sin enrutamiento ni DLQ nativos).

17. **Medir la carga en un runner de GitHub, con modelo abierto y el mismo estado de datos en cada corrida.**
    *Descartado:* medir en la máquina de desarrollo (Windows paginaba la VM de Docker y las corridas no se podían comparar) y el modelo cerrado
    para el barrido (con clientes que esperan la respuesta, una API lenta recibe menos carga y la saturación no se ve).

18. **`Persistable` en las entidades con id asignado, para que `save()` haga un INSERT sin SELECT previo.**
    *Descartado:* `@Version` (una columna y una migración solo para esto) y llamar a `entityManager.persist()` directo (saca a los servicios
    del repositorio de Spring Data). Se comprobó primero con una prueba que falla (`StatementInspector`) y después en la traza.

19. **Tempo con límites de ingesta, sin subir su memoria ni muestrear.**
    *Descartado:* subir el límite de 512 MiB (más RAM en la máquina de desarrollo) y muestrear (se pierde la traza de pagos que sí importan).
    El costo: con carga alta sostenida Tempo cae igual (ver Límites); los pagos no se ven afectados.

20. **Serial GC con `-Xms144m -XX:MetaspaceSize=160m` en la API.**
    *Descartado:* forzar G1. Evitaría los Full GC con carga, pero usa memoria fuera del heap y con el agente a la API le quedan 22–30 MiB libres.
    Las dos opciones solo mejoran el arranque, no la latencia con carga. En P4 se agregó `-Xmx384m` (ver la decisión 27).

21. **OAuth2 con JWT y client credentials: el backend del comercio pide un token a Keycloak y lo manda en cada pedido.**
    *Descartado:* una API key por comercio (no vence sola, no lleva roles ni audiencia y habría que guardar y rotar las claves en la
    base) y sesiones o cookies (es una API de servidor a servidor, sin navegador). Los servicios validan el token solos, con las
    claves públicas en caché: Keycloak no está en el camino de cada pago.

22. **El servicio de notificaciones no llama a la API.** Recibe todo lo que necesita en el evento (el pago completo va en el mensaje).
    *Descartado:* que el consumidor pida el pago a `GET /payments/{id}` al procesar cada evento. Acoplaría los dos servicios en tiempo
    de ejecución (una API caída frenaría las notificaciones), sumaría un pedido HTTP por mensaje y obligaría a darle a
    notificaciones un token propio con permisos de lectura de pagos. Los mensajes de RabbitMQ no llevan JWT: el broker tiene su
    propio usuario y contraseña.

23. **Emisor fijo (`KC_HOSTNAME=http://localhost:8180`) y claves por la red interna (`keycloak:8080`).**
    *Descartado:* el descubrimiento con `issuer-uri`, que exige que la API resuelva el mismo nombre que usa el cliente. Con Docker, el
    host ve `localhost:8180` y los contenedores ven `keycloak:8080`; si el emisor dependiera de quién pide el token, el `iss` no
    coincidiría y la API lo rechazaría. En Kubernetes es igual: kind publica Keycloak en `localhost:8180` y los pods usan `keycloak:8080`.

24. **Las pruebas firman sus propios JWT y sirven la clave pública como JWKS desde un servidor HTTP del JDK.**
    *Descartado:* Keycloak con Testcontainers dentro de `mvn verify` (una dependencia más y cerca de un minuto por corrida, sin probar
    nada que la prueba de humo con el Keycloak real no pruebe) y desactivar la seguridad en las pruebas (no probaría la configuración
    real). La API valida esos tokens con el mismo camino que en producción: `jwk-set-uri`, emisor, audiencia y roles.

25. **Un chart de Helm propio, sin subcharts, verificado en kind en la CI.**
    *Descartado:* los charts de terceros para PostgreSQL, RabbitMQ o Keycloak (Bitnami y similares): suman dependencias con sus propios
    valores por defecto y, en 2025, Bitnami cambió la distribución y la licencia de sus imágenes. Y un clúster en la nube, que cuesta
    dinero; kind se crea y se borra gratis en cada corrida. Las imágenes se cargan en el nodo con `kind load docker-image`, sin publicar
    nada en un registro.

26. **Sin límites de CPU; límites de memoria medidos.**
    *Descartado:* límites de CPU. Pasar el límite de CPU no mata el proceso: el kernel lo frena por el resto del período (*throttling*), y
    eso aparece como pausas de latencia justo cuando hay carga. Con `requests` el scheduler reserva lo necesario y el pod puede usar CPU
    ociosa. La memoria sí tiene límite, porque no se puede devolver.

27. **API con límite de 608 MiB y `-Xmx384m` fijo.** 506 MiB de memoria propia en la cuenta caliente con OAuth2, más un 20 %.
    *Descartado:* subir solo el límite. La JVM calcula el heap máximo como el 75 % del límite, así que el margen nuevo se lo comería el
    heap, cuando lo que crece es la memoria de fuera del heap (metaspace, code cache, hilos y el agente de OpenTelemetry).

28. **NodePort en los mismos puertos que Compose, no un Ingress.**
    *Descartado:* ingress-nginx: otro componente y más memoria para algo que en kind resuelven los NodePort. Con los mismos puertos, la
    prueba de humo y los scripts corren sin cambios, y el emisor de los tokens sigue siendo `localhost:8180`.

29. **`enableServiceLinks: false` en todos los pods.** Por defecto Kubernetes inyecta una variable por cada Service del namespace, como
    `RABBITMQ_PORT=tcp://10.96.x.x:5672`; Spring la leía como el puerto del broker y la API y notificaciones no arrancaban (primera
    corrida de `k8s.yml`). Los servicios se encuentran por DNS.
    *Descartado:* renombrar las variables de la aplicación para esquivar los nombres que inyecta Kubernetes: se rompería la próxima vez
    que se agregue un Service.

30. **El cookie de Erlang de RabbitMQ lo crea un initContainer.** RabbitMQ se reiniciaba al arrancar en 2 de 3 corridas de `k8s.yml`
    ([1](https://github.com/Frandercc1234/payments-service/actions/runs/46195571814), [2](https://github.com/Frandercc1234/payments-service/actions/runs/46195945544)): `Error when reading /var/lib/rabbitmq/.erlang.cookie: eacces`. En el primer arranque el
    cookie no existe y lo crea quien llegue primero; a veces era la sonda de arranque (`rabbitmq-diagnostics`, que corre como root), y
    el servidor, que corre como usuario `rabbitmq`, no podía leerlo. El initContainer lo crea si falta y lo deja del usuario `rabbitmq`
    con permisos 400. Se encontró con el diagnóstico de reinicios que quedó en `k8s.yml` (motivo de salida y `logs --previous`).
    *Descartado:* el cookie desde un Secret montado como archivo, que es lo más común. Kubernetes monta los archivos de un Secret
    como propiedad de root (con `fsGroup` cambia el grupo, no el dueño), y Erlang exige que el cookie sea del usuario que corre el
    proceso y legible solo por él: un Secret con modo 0400 queda ilegible para `rabbitmq` y con 0440 Erlang lo rechaza por permisos.
    Haría falta un initContainer igual, para copiarlo. Con un solo nodo, el cookie no tiene que coincidir con otro: generarlo alcanza.

## Límites

Esto es un **proyecto de portafolio**, no un sistema listo para producción. Sin rodeos:

- **El proveedor de pagos es simulado.** El "proveedor" es un cliente que firma con un secreto compartido. **No hay dinero real**, ni tarjetas, ni cumplimiento PCI-DSS, ni conciliación bancaria.
- **Las notificaciones son simuladas.** El servicio solo guarda un registro con canal `LOG`; no envía correos, SMS ni notificaciones push.
- **La autorización es por rol, no por dueño de la cuenta.** Cualquier cliente con `pagos:crear` puede pagar desde **cualquier** cuenta, y
  cualquiera con `pagos:consultar` puede leer cualquier pago o cuenta. Falta el modelo de "esta cuenta es de este comercio". La
  solución propuesta: una columna `owner_client_id` en `accounts` (con su migración), que se llena con el `azp` del token al abrir la
  cuenta; `POST /payments` exige que la cuenta de origen sea del cliente que paga, y las lecturas filtran por dueño (404, no 403, para
  no confirmar que existe una cuenta ajena).
- **Las claves de idempotencia son globales, no por cliente: eso es una fuga de datos entre comercios.** Si el comercio B manda una
  `Idempotency-Key` que ya usó el comercio A con el mismo cuerpo, la API le devuelve **la respuesta guardada del pago de A** (su id, las
  cuentas y el monto); con otro cuerpo, B recibe un 409 que le confirma que esa clave existe. La solución propuesta: ligar la clave al
  cliente, con la clave primaria de `idempotency_keys` pasando a ser `(client_id, idempotency_key)` (migración que agrega la columna y
  cambia la restricción), y `client_id` tomado del `azp` del token en `IdempotentPaymentService`. Así cada comercio tiene su propio
  espacio de claves y la de A nunca responde a B.
- **Keycloak en modo desarrollo** (`start-dev`): base embebida, HTTP sin TLS y el realm importado de un archivo del repositorio en cada
  arranque (se pierden los cambios hechos en la consola). En producción iría `start` con su propia base, TLS, hostname configurado y los
  secretos de los clientes fuera del repositorio. El usuario administrador es `admin`/`admin`.
- **Los endpoints de Actuator (`health`, `info`, `prometheus`) y la documentación de la API no piden token.** Prometheus y los
  healthchecks los leen sin credenciales; en Compose solo se publican en la máquina local. En producción `/actuator/prometheus` iría en
  un puerto de gestión aparte, solo visible dentro de la red, o con su propia autenticación.
- **La reversión necesita fondos en el destino.** Como el dinero se mueve al crear el pago, si el destino ya lo gastó, un `payment.failed` responde 422 y el pago sigue `PENDING`
  (nada queda a medias y el proveedor puede reintentar). Un sistema real modelaría retenciones (*holds*), saldos disponibles vs. contables o un proceso de recuperación (*clawback*).
- **Sin conversión de monedas.** Un pago solo ocurre entre cuentas de la misma moneda (`CRC` o `USD`); lo contrario responde 422.
- **Webhook sin protección contra reenvío por tiempo.** Los duplicados se detectan por `eventId`, pero no hay marca de tiempo firmada ni rotación de secretos.
- **Las claves de idempotencia nunca caducan** (no hay TTL ni limpieza) y solo se guardan los resultados exitosos.
- **El ledger es de solo-agregar por convención del código**, no por permisos de la base (no hay triggers ni un rol de base de datos sin `UPDATE`/`DELETE`).
- **Mensajería: garantía "al menos una vez" y sin orden global.** El relay publica en orden de creación y se detiene en el primer fallo, pero los reintentos y varios consumidores en paralelo
  pueden entregar eventos de distintos pagos (e incluso del mismo) fuera de orden; el consumidor actual no depende del orden, otro podría hacerlo.
- **El outbox y la tabla `processed_messages` no se purgan.** Las filas ya publicadas se quedan para siempre; un sistema real las archivaría o borraría pasado un plazo.
- **El relay consulta la base cada 500 ms** (*polling*): agrega latencia de hasta ese intervalo y una consulta constante aunque no haya eventos. La alternativa sería CDC.
- **Los reintentos del consumidor no distinguen errores.** Un mensaje envenenado también se reintenta 3 veces antes de ir a la DLQ (con retardo creciente); podría clasificarse
  para ir directo a la DLQ. Tampoco hay herramienta para reprocesar mensajes desde la DLQ: se inspeccionan a mano desde la consola de RabbitMQ.
- **Un solo nodo de RabbitMQ y un solo PostgreSQL**, sin réplicas ni alta disponibilidad. El contrato del evento no tiene pruebas de contrato entre servicios (cada uno prueba su copia).
- **Escalabilidad no demostrada.** El bloqueo por fila serializa los pagos de una misma cuenta (una cuenta muy activa es un cuello de botella: medido, ~535 pagos/s como techo). Las pruebas de concurrencia corren contra una sola
  instancia de la aplicación; con varias instancias la corrección se apoya en la base de datos, pero eso no está probado aquí.
- **Observabilidad sin alertas ni logs centralizados.** Hay métricas, dashboard y trazas de punta a punta, pero no hay reglas de alerta (Alertmanager) ni logs en un backend
  (siguen en `docker compose logs`). Las trazas viven en el contenedor de Tempo y se pierden al recrearlo. Sin OpenTelemetry Collector: los agentes exportan directo a Tempo.
  Se trazan el 100 % de las peticiones (sin muestreo). Tampoco hay limitación de tasa (*rate limiting*) en la API.
- **Las trazas de más de 2 horas no se ven.** Tempo tiene 512 MiB y arma en memoria cada bloque al cerrarlo: con bloques de 5 minutos tocaba
  el límite a 100 pagos/s y, con 24 horas de retención, los bloques acumulados lo terminaron colgando (P2). Ahora cierra bloques de 1 minuto y
  borra lo que tiene más de 2 horas. Para un entorno local alcanza; en producción el almacenamiento de trazas iría a un backend con disco propio.
  Un Tempo colgado sigue "running" para Docker: lo delata `up{job="tempo"}` en Prometheus (panel "Tempo arriba" y comprobación en la CI).
- **Tempo, con 512 MiB, deja de responder después de unos 10 minutos seguidos de carga alta**, también a 100 pagos/s (medido en los runners
  de GitHub). Con sobrecarga rechaza spans (límites de ingesta) en lugar de recibirlo todo, pero eso no evita la caída. Los pagos no se ven
  afectados: se pierden trazas. Sospecha sin confirmar: la compactación. En Kubernetes (P4) la sonda de `/ready` lo reinicia.
- **La API necesita más de 512 MiB.** Con OAuth2 y 30 clientes sobre la misma cuenta llegó a 506 MiB de memoria propia; el límite pasó a
  608 MiB (lo medido más un 20 %) con el heap fijo en 384 MiB. La medición fue en un runner donde esa prueba hizo 298 pagos/s, no los
  ~535 de otro procesador: con más ritmo podría usar algo más.
- **Pausas de GC con carga.** La API usa Serial GC (la JVM lo elige con menos de 1.792 MB): un Full GC de code cache al principio y uno de *old gen*
  cada ~30 minutos a 100 pagos/s frenan unos 140–240 ms. G1 los evitaría, pero con el agente de OpenTelemetry a la API le quedan 22–30 MiB
  libres en el peor caso; queda para reevaluar ahora que tiene 608 MiB (no se midió en P4).
- **Ráfagas de 100 a 500 ms sin explicar** a carga baja, solo en un tipo de runner (AMD EPYC 9V74). Descartados el pool, los hilos, el GC,
  la CPU y el agente (ver `docs/rendimiento.md`).
- **Las cifras de rendimiento son de runners compartidos** con k6 en la misma máquina que el sistema, y el procesador cambia de corrida a
  corrida: sirven para comparar entre sí, no como capacidad de producción.
- **La seguridad (P3) y Kubernetes (P4) se verificaron solo en GitHub Actions, no en la máquina de desarrollo.** Esa máquina tiene 7,4 GB
  de RAM y Docker Desktop recibe 3,5 GB; con todo apagado quedaban 610 MB libres, y el stack con Keycloak usa unos 2,5–2,9 GB. Las
  pruebas de 401 y 403, la prueba de humo con tokens reales, el clúster kind y `scripts/k8s-up.sh` desde cero corren en cada push en
  la CI. La captura del dashboard con carga también se generó en Actions (`grafana-capturas.yml`), por la misma razón. Iba a ser un
  GIF: tres corridas no dieron cuadros durante la carga, porque recrear Tempo (`load-test.sh`) detiene a Grafana por `depends_on`, y
  quedó una captura fija.
- **Kubernetes verificado solo en kind, en la CI.** Un nodo, una réplica de cada componente (sin alta disponibilidad ni
  `PodDisruptionBudget`), almacenamiento local del nodo y sin Ingress ni TLS. Prueba que los manifiestos, las sondas y el arranque
  funcionan, no cómo se comporta en un clúster real con varios nodos. Los secretos son un Secret del chart con valores de desarrollo,
  sin un gestor de secretos (Vault, External Secrets).
- **Grafana deja entrar sin login como Viewer** (y los Viewer pueden usar Explore para ver trazas). Es cómodo para mirar el dashboard en
  local y lo usa el workflow de capturas; fuera de una máquina local, Grafana iría con login y sin acceso anónimo.
- **Configuración de desarrollo:** `docker-compose.yml` y el chart exponen PostgreSQL y RabbitMQ con contraseñas por defecto, el secreto del
  webhook y los de los clientes de Keycloak tienen valores de desarrollo (en `keycloak/realm-payments.json`) y `/actuator/prometheus` no
  pide credenciales. No usar así fuera de una máquina local.
- **Versión de Spring Boot:** el proyecto usa Spring Boot **3.5.16**, la última línea 3.x, tal como se pidió. Spring Initializr ya solo ofrece la línea 4.x, así que migrar es el siguiente paso natural.
- **No hay listados ni paginación**, ni historial de cuentas, ni endpoint para consultar el ledger (se verifica en las pruebas con SQL).

## Estructura

```
docker-compose.yml                 orquesta todo: PostgreSQL, RabbitMQ, Keycloak, API, relay, notificaciones y observabilidad
.env.example                       valores de desarrollo
docker/postgres/                   script que crea la base "notifications" (una base por servicio)
keycloak/realm-payments.json       realm de Keycloak: roles, clientes (client credentials) y mappers de audiencia y roles
deploy/helm/payments/              chart de Helm propio (una réplica de cada componente)
deploy/kind/cluster.yaml           clúster kind de un nodo con los NodePort en los puertos de Compose
scripts/smoke-test.sh              prueba de punta a punta con tokens reales (también corre en CI, contra Compose y Kubernetes)
scripts/verify-trace.sh            comprueba en Tempo que la traza del pago cruza API, relay y consumidor (CI)
scripts/k8s-up.sh                  clúster kind desde cero, imágenes, helm --wait; si falla, eventos y logs
scripts/load-test.sh, load/        pruebas de carga con k6 (ver docs/rendimiento.md)
.github/workflows/                 ci.yml (pruebas, Compose, umbral de carga), k8s.yml (kind + Helm), carga.yml y grafana-capturas.yml (manuales)
docs/rendimiento.md                resultados de carga, hallazgos y límites medidos
observability/                     Prometheus, Tempo y Grafana (fuentes de datos y dashboard versionado en JSON)
docs/guia-de-estudio.md            guía para entender y explicar cada pieza (con comparación con NestJS)
payments-service/                  proyecto Maven independiente (Dockerfile y mvnw propios)
  src/main/java/cr/portfolio/payments/
    domain/       Money, Account, Payment, PaymentStatus, LedgerEntry, OutboxEvent, … (reglas de negocio)
    repository/   interfaces de Spring Data JPA (+ consultas con bloqueo)
    service/      PaymentService, IdempotentPaymentService, WebhookService, OutboxService, OutboxPublisher, AccountLocks, SignatureVerifier
    web/          controllers, DTOs, WebhookRequestReader y ApiExceptionHandler (ProblemDetail)
    config/       propiedades del webhook y del outbox, OpenAPI, exchange de RabbitMQ
    observability/ OutboxTracing (la traza cruza el outbox), OutboxMetrics (gauges del outbox)
    security/     SecurityConfig (rol por ruta, servidor de recursos OAuth2) y ProblemSecurityHandlers (401/403)
  src/main/resources/db/migration/   migraciones Flyway (V1 esquema, V2 outbox, V3 traceparent del outbox)
  src/test/java/…                    pruebas unitarias y de integración (Testcontainers)
notifications-service/             segundo proyecto Maven, independiente
  src/main/java/cr/portfolio/notifications/
    messaging/    PaymentEventListener (consumidor) y el contrato del evento
    service/      NotificationService (idempotente)
    config/       topología de RabbitMQ: cola, DLQ y enlaces
    web/ domain/ repository/
```
