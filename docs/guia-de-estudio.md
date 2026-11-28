# Guía de estudio: payments-service

Guía para entender y poder **explicar en una entrevista** cada pieza del proyecto. Para cada una: qué hace, dónde está,
cómo se compara con NestJS y preguntas de entrevista con respuesta.

> Convención: el código vive en la carpeta `payments-service/`. Las rutas son relativas a
> `payments-service/src/main/java/cr/portfolio/payments/`; las que empiezan con `src/` son relativas a `payments-service/`.
> Los números de línea son del momento de escribir esta guía; si el archivo cambió, buscá el nombre del método.

## Mapa mental rápido (NestJS → Spring)

| NestJS | Spring Boot | Idea |
|---|---|---|
| `@Controller`, `@Get`, `@Post` | `@RestController`, `@GetMapping`, `@PostMapping` | recibir HTTP |
| DTO + `class-validator` + `ValidationPipe` | `record` + Jakarta Validation + `@Valid` | validar entrada |
| `@Injectable()` + módulos | `@Service`/`@Component` + *component scan* (no hay módulos) | inyección de dependencias |
| `Repository<T>` de TypeORM / Prisma client | interfaz `JpaRepository` (Spring la implementa en ejecución) | acceso a datos |
| `ExceptionFilter` | `@RestControllerAdvice` | errores uniformes |
| `@nestjs/config` | `application.yml` + `@ConfigurationProperties` | configuración |
| `Test.createTestingModule` + supertest | `@SpringBootTest` + `TestRestTemplate` | pruebas de integración |
| `package.json` + npm | `pom.xml` + Maven (`mvnw`) | dependencias y build |
| `@nestjs/microservices` (`Transport.RMQ`, `ClientProxy`, `@EventPattern`) | `spring-boot-starter-amqp` (`RabbitTemplate`, `@RabbitListener`) | mensajería con RabbitMQ |
| `@nestjs/schedule` (`@Cron`, `@Interval`) | `@Scheduled` + `@EnableScheduling` | tareas periódicas |

Diferencia de fondo: Nest corre en un solo hilo de Node con `async/await`; Spring (Tomcat) usa **un hilo por petición**,
con código bloqueante. Por eso aquí la concurrencia real (varios hilos tocando la misma fila) es un problema central y en Node
se manifiesta distinto (varias peticiones intercaladas en el mismo proceso, o varias instancias).

---

## 1. Controladores

**Qué hacen.** Reciben la petición HTTP, validan la forma de la entrada, delegan al servicio y devuelven la respuesta.
No contienen reglas de negocio.

**Dónde.**
- `web/PaymentController.java`: `POST /payments` (exige el header `Idempotency-Key`) y `GET /payments/{id}`.
- `web/AccountController.java`: `POST /accounts`, `GET /accounts/{id}`.
- `web/WebhookController.java`: `POST /webhooks/provider` (recibe el cuerpo como `byte[]`, ver sección 8).
- `web/dto/`: los DTO son `record` de Java (inmutables, con constructor y getters generados).

**Cómo se compara con NestJS.**
- `@RequestBody` ≈ `@Body()`; `@RequestHeader` ≈ `@Headers()`; `@PathVariable` ≈ `@Param()`.
- `@Valid` sobre el cuerpo dispara las anotaciones del `record` (`@NotNull`, `@Positive`…) igual que `ValidationPipe`
  con `class-validator`. El error se convierte en 400 con la lista de campos (`web/ApiExceptionHandler.java`).
- En Nest, `ResponseEntity` no existe: devolvés el objeto y el status por decorador (`@HttpCode`). En Spring `ResponseEntity`
  permite controlar status y headers (acá `Location` e `Idempotent-Replayed`).

**Preguntas de entrevista.**
1. *¿Por qué el controlador no calcula saldos ni abre transacciones?*
   Porque es la capa de transporte: traduce HTTP a llamadas de negocio. Si tuviera lógica, no se podría reutilizar ni probar sin
   levantar HTTP, y la transacción abarcaría el trabajo de serialización. La transacción vive en el servicio.
2. *¿Qué pasa si el JSON trae `"amount": 10.5` y el campo es `long`?*
   Por defecto Jackson lo trunca a `10` sin avisar. En dinero es inaceptable, así que `application.yml` pone
   `accept-float-as-int: false` y la petición se rechaza con 400. Hay una prueba (`decimalAmountIsRejectedInsteadOfTruncated`).
3. *¿Qué hace `@Valid` y qué pasa si falla?*
   Valida el objeto con Jakarta Validation antes de entrar al método; si falla lanza `MethodArgumentNotValidException`, que
   `ApiExceptionHandler` convierte en un `ProblemDetail` 400 con `errors[]`.

---

## 2. Servicios

**Qué hacen.** Contienen los casos de uso: orquestan dominio, repositorios y transacciones.

**Dónde.**
- `service/PaymentService.java`: crea el pago, mueve saldos y escribe el ledger.
- `service/IdempotentPaymentService.java`: envuelve la creación con la idempotencia.
- `service/WebhookService.java`: aplica un evento ya autenticado → efecto sobre el pago (la firma la verifica la capa web).
- `service/AccountService.java`, `service/AccountLocks.java`, `service/SignatureVerifier.java`.

**Cómo se compara con NestJS.** `@Service` ≈ `@Injectable()`. La inyección por constructor es idéntica en espíritu; la diferencia es
que Spring descubre los beans escaneando paquetes (no declarás `providers` en un módulo). Las reglas de negocio puras
(`Account.debit`, `PaymentStatus`) están en `domain/`, no en el servicio, para poder probarlas sin Spring.

**Preguntas de entrevista.**
1. *¿Dónde pusiste las reglas de negocio y por qué?*
   Las invariantes (saldo no negativo, moneda igual, transiciones de estado) están en el dominio (`domain/Account`,
   `domain/PaymentStatus`) y se prueban con tests unitarios que corren en milisegundos. El servicio orquesta el orden y la transacción.
2. *¿Por qué `IdempotentPaymentService` llama a `PaymentService` en vez de duplicar la lógica?*
   Separa dos responsabilidades: "cómo se hace un pago" y "cómo se evita repetirlo". Como ambos métodos son `@Transactional` y el
   segundo se une a la transacción del primero, o queda todo (clave + pago + ledger) o no queda nada.
3. *¿Qué estaba mal en tu arquitectura y cómo lo corregiste?*
   `IdempotentPaymentService` (capa `service`) importaba `CreatePaymentRequest` y `PaymentResponse` de `web.dto`: el servicio
   dependía de la capa web, así que cambiar el contrato HTTP obligaba a tocar la lógica de negocio, y el servicio no se podía
   reutilizar (otro endpoint, un job) sin arrastrar los DTO. Lo corregí así: el servicio ahora recibe un `CreatePaymentCommand`
   (con un `Money` del dominio) y devuelve un `PaymentSnapshot`, ambos definidos en `service/`. El controlador hace el mapeo
   (`request.toCommand()` de ida, `PaymentResponse.from(snapshot)` de vuelta), de modo que la dependencia ahora apunta en un solo
   sentido: `web → service → domain`. El snapshot conserva los mismos nombres de campo que el JSON ya guardado en
   `idempotency_keys`, así que las claves existentes siguen leyéndose y no hizo falta migración. Lo comprobé con las 70 pruebas
   de integración sin cambiarlas. `WebhookService` tenía el mismo defecto (importaba `WebhookDtos`) y se corrigió igual: ahora
   recibe un `ProviderEventCommand` y devuelve un `WebhookOutcome`; la firma y el parseo pasaron a `web/WebhookRequestReader`.
   Resultado verificable: ninguna clase de `service/` importa nada de `web`.

---

## 3. Repositorios (Spring Data JPA)

**Qué hacen.** Acceso a datos. Escribís una **interfaz** y Spring genera la implementación en tiempo de ejecución.

**Dónde.** `repository/` (`AccountRepository`, `PaymentRepository`, `LedgerEntryRepository`, `IdempotencyRepository`,
`WebhookEventRepository`). Las entidades JPA están en `domain/` (`Account`, `Payment`, `LedgerEntry`…).

**Cómo se compara con NestJS.**
- `JpaRepository<Account, UUID>` da `save`, `findById`, etc. sin escribir nada, parecido al `Repository<T>` de TypeORM o al
  cliente de Prisma.
- Métodos derivados del nombre (`findByPaymentId`) ≈ `find({ where: { paymentId } })`.
- `@Query` con JPQL o SQL nativo ≈ `createQueryBuilder` / `$queryRaw`.
- Hibernate (la implementación de JPA) lleva un **contexto de persistencia**: las entidades que cargás dentro de una transacción
  se "vigilan" y los cambios se escriben solos al terminar (*dirty checking*). Por eso `account.debit(...)` no llama a `save()`.
  TypeORM/Prisma no hacen esto: ahí siempre hay que guardar explícitamente.

**Preguntas de entrevista.**
1. *Si no llamás a `save()` después de `debit()`, ¿cómo se guarda el saldo?*
   La cuenta se cargó dentro de una transacción y Hibernate la tiene en el contexto de persistencia. Al hacer commit compara
   el estado con el original y emite el `UPDATE`. Fuera de una transacción no pasaría.
2. *¿Por qué `spring.jpa.open-in-view: false`?*
   Con `true` (el valor por defecto) la sesión de Hibernate queda abierta durante toda la petición HTTP, permitiendo cargas
   perezosas desde el controlador y ocultando consultas N+1 y conexiones retenidas. En un servicio de pagos prefiero que todo el
   acceso a datos ocurra, de forma explícita, dentro del servicio transaccional.
3. *¿Por qué `ddl-auto: validate`?*
   Hibernate no crea ni modifica tablas: solo comprueba que las entidades coincidan con el esquema que construyó Flyway. Si no
   coinciden, la aplicación no arranca. Es como tener `synchronize: false` en TypeORM, con una verificación extra.

---

## 4. Transacciones con `@Transactional`

**Qué hace.** Abre una transacción de base de datos al entrar al método y la confirma (commit) al salir; si el método lanza una
`RuntimeException`, la deshace (rollback). Todo lo que ocurra dentro, aunque pase por varios repositorios, es atómico.

**Dónde.**
- `service/PaymentService.java:32`: crear pago (débito, crédito, pago, 2 asientos: todo o nada).
- `service/IdempotentPaymentService.java:39`: reclamar la clave + crear el pago en la misma transacción.
- `service/WebhookService.java:37`: registrar el evento + cambiar el estado + reversión.
- `service/AccountLocks.java:28`: `Propagation.MANDATORY`, exige que ya exista una transacción abierta.

**Cómo se compara con NestJS.** En Nest no hay un decorador estándar equivalente: hacés `dataSource.transaction(async manager => …)`
o un `QueryRunner` y pasás el `manager` a cada llamada a mano. En Spring la transacción se asocia al **hilo actual** y todos los
repositorios la usan automáticamente, sin pasar nada. Se implementa con un **proxy**: Spring envuelve tu bean en un objeto que abre
y cierra la transacción alrededor de tu método.

**Trampas clásicas (muy preguntadas).**
- *Auto-invocación:* si un método de la clase llama a otro método `@Transactional` **de la misma clase**, la llamada no pasa por el
  proxy y no se abre transacción. (Lo evité en `WebhookService`: el único método público transaccional es `handle`.)
- *Qué revierte:* por defecto solo `RuntimeException` y `Error`. Una excepción comprobada (*checked*) hace commit.
- *`readOnly = true`:* permite optimizaciones y comunica la intención, pero no impide escribir por sí solo.

**Preguntas de entrevista.**
1. *¿Qué pasa con el saldo si el crédito al destino falla después de haber debitado al origen?*
   La `RuntimeException` hace rollback de toda la transacción: el débito no queda. Se prueba en
   `PaymentFlowIntegrationTest` (saldo insuficiente / moneda distinta dejan los saldos y el ledger intactos).
2. *¿Por qué la clave de idempotencia y el pago comparten transacción?*
   Para que un intento fallido (por ejemplo, saldo insuficiente) no deje la clave "consumida". Si fueran transacciones separadas,
   el cliente no podría reintentar con la misma clave tras corregir el problema (`failedAttemptDoesNotConsumeTheKey`).
3. *¿Qué es `Propagation.MANDATORY` y por qué lo usás en `AccountLocks`?*
   Obliga a que ya exista una transacción; si no, lanza excepción. Un `SELECT … FOR UPDATE` fuera de una transacción libera el
   bloqueo de inmediato y no protege nada, así que prefiero fallar ruidosamente que tener una protección falsa.

---

## 5. Bloqueo `PESSIMISTIC_WRITE`

**Qué hace.** Traduce a `SELECT … FOR UPDATE`: la fila queda bloqueada hasta que termina la transacción; otra transacción que pida
esa misma fila **espera**. Así dos pagos simultáneos no leen el mismo saldo viejo (el *lost update*).

**Dónde.**
- `repository/AccountRepository.java:22-24`: `findByIdForUpdate` con `@Lock(LockModeType.PESSIMISTIC_WRITE)`.
- `service/AccountLocks.java`: bloquea las dos cuentas **en orden de ID** para evitar deadlocks.
- `repository/PaymentRepository.java:15-17`: mismo bloqueo sobre el pago al procesar webhooks.
- Prueba: `src/test/java/cr/portfolio/payments/ConcurrencyIntegrationTest.java`.

**Cómo se compara con NestJS.** TypeORM: `findOne({ where, lock: { mode: 'pessimistic_write' } })` dentro de una transacción
(o `.setLock('pessimistic_write')`). Prisma no tiene bloqueo de filas nativo: hay que usar `$queryRaw` con `FOR UPDATE` dentro de
`$transaction`. Con una sola instancia de Node podrías creer que no hay carreras por ser un único hilo, pero en cuanto hay dos
instancias (o `await` entre lectura y escritura) el problema es exactamente el mismo.

**Preguntas de entrevista.**
1. *¿Por qué pesimista y no optimista?*
   El optimista (`@Version` + reintentos) asume pocos conflictos. Aquí la prueba de 50 pagos contra una cuenta es contención pura:
   con optimista casi todos fallarían y reintentarían en cascada. Con pesimista cada pago espera su turno y el resultado es
   determinista. El costo: los pagos de una misma cuenta se serializan (una cuenta muy activa es un cuello de botella).
2. *¿Qué es un deadlock y cómo lo evitás?*
   Pago A→B bloquea A y espera B; pago B→A bloquea B y espera A: se esperan para siempre y PostgreSQL aborta uno. Se evita bloqueando
   siempre en el mismo orden global (ID ascendente): ambos piden primero la misma cuenta y uno espera al otro. Hay una prueba con
   40 pagos opuestos simultáneos.
3. *¿Cómo sabés que la prueba de concurrencia de verdad prueba algo?*
   La validé con una mutación: quité `@Lock` y las 6 pruebas de esa clase fallaron; al restaurarlo, pasaron. Una prueba que
   nunca puede fallar no demuestra nada.

---

## 6. Idempotencia

**Qué hace.** `POST /payments` exige `Idempotency-Key`. Misma clave + mismo cuerpo → mismo resultado, sin cobrar de nuevo
(responde con `Idempotent-Replayed: true`). Misma clave + cuerpo distinto → 409.

**Dónde.**
- `service/IdempotentPaymentService.java`: `create` (línea 39), reclamo en la línea 42.
- `repository/IdempotencyRepository.java:22-24`: `INSERT … ON CONFLICT DO NOTHING` (`claim`).
- Migración `src/main/resources/db/migration/V1__create_core_schema.sql`: tabla `idempotency_keys` con la clave como PK.
- Prueba: `src/test/java/cr/portfolio/payments/IdempotencyIntegrationTest.java`.

**Cómo se compara con NestJS.** En Nest suele hacerse con un interceptor y Redis (o una caché en memoria). Aquí la unicidad la
garantiza **PostgreSQL** (PK) dentro de la misma transacción del pago: no hace falta otra pieza de infraestructura y no hay ventana
entre "comprobar" y "guardar".

**Preguntas de entrevista.**
1. *Dos peticiones idénticas llegan al mismo tiempo. ¿Qué pasa?*
   Ambas hacen `INSERT … ON CONFLICT DO NOTHING`. PostgreSQL deja pasar a una y hace esperar a la otra hasta que la primera
   termine: si confirma, la segunda recibe 0 filas y devuelve la respuesta guardada; si hace rollback, la segunda inserta. Hay
   una prueba con 10 peticiones simultáneas: se crea un solo pago.
2. *¿Por qué no `if (existe) … else insertar`?*
   Tiene una carrera entre el `SELECT` y el `INSERT`: dos hilos pueden ver "no existe" a la vez. La restricción única de la base de
   datos es la única fuente de verdad.
3. *¿Cómo decidís que "es el mismo cuerpo"?*
   Con un hash SHA-256 de los campos ya interpretados (origen, destino, monto, moneda), no del texto JSON. Así, reordenar campos o
   cambiar espacios no cuenta como cuerpo distinto (`jsonFieldOrderDoesNotChangeTheRequestIdentity`).
4. *¿Qué limitaciones tiene?* Las claves no caducan y no están ligadas a un cliente; solo se guardan los resultados exitosos
   (ver "Límites" en el README).

---

## 7. Firma HMAC del webhook

**Qué hace.** El proveedor firma el cuerpo con un secreto compartido (HMAC-SHA256) y manda `X-Signature: sha256=<hex>`.
El servicio recalcula la firma y rechaza con 401 si no coincide; nada del cuerpo se interpreta antes de validarla.

**Dónde.**
- `service/SignatureVerifier.java`: cálculo del HMAC (`Mac`) y comparación en tiempo constante (línea 40, `MessageDigest.isEqual`).
- `web/WebhookController.java`: recibe `@RequestBody byte[]` (bytes crudos).
- `web/WebhookRequestReader.java`: orden firma → parseo → validación, **antes** de abrir ninguna transacción.
- `service/WebhookService.java:37`: la transacción (bloqueo del pago, registro del evento, efecto).
- `config/WebhookProperties.java`: el secreto, desde `app.webhook.secret` / variable `WEBHOOK_SECRET`.
- Prueba: `src/test/java/cr/portfolio/payments/WebhookIntegrationTest.java` (calcula la firma con `javax.crypto` por su cuenta,
  sin reutilizar el código bajo prueba).

**Cómo se compara con NestJS.** `crypto.createHmac('sha256', secret).update(body).digest('hex')` y `crypto.timingSafeEqual` (que exige
buffers del mismo largo o lanza). En Nest necesitás activar `rawBody: true` en `NestFactory.create` para conservar los bytes crudos;
si no, el body ya parseado cambia espacios/orden y la firma deja de coincidir. Aquí lo resolvemos pidiendo `byte[]` desde el inicio.

**Preguntas de entrevista.**
1. *¿Por qué firmar los bytes crudos y no el objeto parseado?*
   Porque la firma cubre el texto exacto que mandó el proveedor. Si lo parseás y volvés a serializar, cualquier diferencia de
   espacios o de orden de campos invalida una firma legítima (o, peor, hace que valides algo distinto de lo que se firmó).
2. *¿Qué es la comparación en tiempo constante y por qué importa?*
   Con `equals`, la comparación termina en el primer byte distinto; midiendo el tiempo de respuesta un atacante puede adivinar la
   firma byte a byte (*timing attack*). `MessageDigest.isEqual` recorre siempre todo.
3. *El proveedor reenvía el mismo evento. ¿Cómo evitás procesarlo dos veces?*
   Cada evento trae un `eventId` que se guarda en `webhook_events` (PK) con `INSERT … ON CONFLICT DO NOTHING`. Si ya existía, responde
   200 `duplicate` sin efectos. Además se bloquea la fila del pago, de modo que dos eventos distintos sobre el mismo pago se procesan
   uno después del otro.
4. *¿Esto protege contra un atacante que reenvía un webhook válido capturado?* Solo parcialmente: el `eventId` repetido no hace nada,
   pero no hay marca de tiempo firmada ni rotación de secretos (está en "Límites").

---

## 8. Flyway

**Qué hace.** Versiona el esquema de la base como archivos SQL numerados que se aplican una sola vez y en orden. Guarda en la tabla
`flyway_schema_history` qué se aplicó y el *checksum* de cada archivo.

**Dónde.** `src/main/resources/db/migration/V1__create_core_schema.sql` (tablas, restricciones `CHECK`, claves únicas e índices).
Configuración en `application.yml` (`spring.flyway.enabled`, `jpa.hibernate.ddl-auto: validate`).

**Cómo se compara con NestJS.** Equivale a las migraciones de TypeORM o a `prisma migrate`. La diferencia cultural: aquí el SQL se
escribe a mano y es la fuente de verdad; Hibernate solo valida. No se usa el equivalente de `synchronize: true`.

**Preguntas de entrevista.**
1. *¿Por qué no editar una migración ya aplicada?*
   Flyway guarda su checksum y, al arrancar, si el archivo cambió, falla. Los cambios van en una migración nueva (`V2__…`). Mientras el
   proyecto no estaba desplegado en ningún lado reemplacé el `V1` provisional; después de eso ya no se toca.
2. *¿Por qué poner `CHECK (balance >= 0)` en la base si ya lo valida el código?*
   Defensa en profundidad: aunque haya un bug, un script manual o un acceso por otra vía, la base no admite saldos negativos.
   Se prueba directamente con SQL en `SchemaIntegrationTest`.
3. *¿Qué pasó con el `V1__baseline.sql` y los dos "V1"?*
   Al reemplazarlo, `mvn verify` sin `clean` dejó el archivo viejo en `target/classes` y Flyway falló con "more than one migration with
   version 1". Es un buen ejemplo de por qué CI siempre compila desde limpio.

---

## 9. Testcontainers

**Qué hace.** Levanta contenedores Docker reales (aquí PostgreSQL 16) durante las pruebas y los elimina al terminar.

**Dónde.** `src/test/java/cr/portfolio/payments/AbstractIntegrationTest.java`: contenedor único compartido, propiedades de conexión con
`@DynamicPropertySource`, `TestRestTemplate` y los helpers `postPayment` / `paymentBody`. Todas las pruebas de integración la extienden.

**Cómo se compara con NestJS.** Existe `testcontainers` para Node con la misma idea. En Spring, `@SpringBootTest` levanta toda la
aplicación (como `Test.createTestingModule(...).compile()` + `app.init()`), y `TestRestTemplate` cumple el papel de `supertest`.

**Preguntas de entrevista.**
1. *¿Por qué PostgreSQL real y no H2?*
   H2 no implementa igual `SELECT … FOR UPDATE`, `ON CONFLICT` ni el aislamiento transaccional: justo lo que este proyecto necesita
   probar. Una prueba verde contra H2 podría ser falsa contra producción.
2. *¿Por qué el contenedor se arranca en un bloque `static` y no con `@Container`?*
   Spring guarda en caché el contexto entre clases de prueba. Con `@Container` el contenedor se detenía al terminar cada clase y el
   contexto cacheado apuntaba a un puerto que ya no existía (me falló así: `CannotGetJdbcConnection`). Un contenedor único para toda
   la ejecución evita eso; Testcontainers lo limpia al terminar la JVM.
3. *¿Cómo se prueba la concurrencia sin que sea inestable?*
   Todos los hilos esperan en un `CountDownLatch` y arrancan a la vez; el resultado esperado es determinista (exactamente 10 de 50),
   no depende del orden. Además se repite 5 veces y un hilo vigía comprueba que el saldo nunca se vea negativo.

---

> **Ampliación de la sección 9 (Testcontainers).** Las pruebas de mensajería usan además un RabbitMQ real:
> `src/test/java/cr/portfolio/payments/AbstractRabbitIntegrationTest.java` (mismo patrón de contenedor único y `@DynamicPropertySource`) y
> `notifications-service/src/test/java/cr/portfolio/notifications/AbstractIntegrationTest.java` (PostgreSQL + RabbitMQ). Como el consumo es
> asíncrono, las pruebas esperan con **Awaitility** (`await().untilAsserted(...)`) en lugar de `Thread.sleep` a ciegas. Una trampa que me
> encontré: una cola `autoDelete` se borra cuando se cancela el consumidor de `receive(queue, timeout)`, así que el segundo `receive` fallaba.

## 10. Outbox transaccional

**Qué hace.** Resuelve el problema de la **doble escritura**: "guardar el pago" y "avisar al otro servicio" son dos sistemas distintos (PostgreSQL y
RabbitMQ) y no existe una transacción que abarque a ambos. Si guardás y después publicás, una caída entre los dos pasos pierde el evento; si publicás
y después guardás, podés avisar de un pago que nunca existió. La solución: el evento se **escribe como una fila** en la tabla `outbox_events`, en la
**misma transacción** que el pago. Un proceso aparte (el relay) lee esas filas y las publica.

**Dónde.**
- `src/main/resources/db/migration/V2__create_outbox.sql`: la tabla y un índice parcial solo sobre las filas pendientes.
- `domain/OutboxEvent.java`, `repository/OutboxEventRepository.java`.
- `service/OutboxService.java`: `record(...)`, con `Propagation.MANDATORY` (exige una transacción abierta).
- Se llama desde `service/PaymentService.java` (creación) y `service/WebhookService.java` (confirmado/fallido, solo cuando el evento no es un duplicado).
- Pruebas: `src/test/java/cr/portfolio/payments/OutboxIntegrationTest.java`.

**Cómo se compara con NestJS.** `ClientProxy.emit()` de `@nestjs/microservices` publica directo al broker: es justamente la doble escritura que el outbox evita.
En Nest lo harías con TypeORM guardando pago y evento con el mismo `manager` dentro de `dataSource.transaction(...)`, más un `@Cron`/`@Interval` (o una cola como Bull)
que publique. Spring no trae el patrón hecho: es una tabla, un servicio y un proceso.

**Preguntas de entrevista.**
1. *¿Por qué no publicás a RabbitMQ directamente dentro de `POST /payments`?*
   Porque la base y el broker no comparten transacción. Si publico antes del commit y el commit falla, aviso de un pago que no existe; si publico después y la
   aplicación muere entre ambos pasos, el pago existe y nadie se entera. Con el outbox, el evento y el pago se confirman o se deshacen juntos.
2. *¿Cómo demostraste que el evento y el pago son atómicos?*
   Con una prueba (`ifTheEventCannotBeWrittenThePaymentRollsBackToo`) que crea un *trigger* en PostgreSQL que hace fallar el `INSERT` del outbox para una cuenta concreta:
   el `POST /payments` responde 500 y los saldos y la tabla de pagos quedan intactos. La dirección contraria (un pago rechazado no deja evento) también tiene prueba.
3. *¿Qué garantía da y cuál no?*
   Garantiza que **todo cambio confirmado genera su evento**, pero la entrega es **al menos una vez**, no exactamente una: el evento puede publicarse dos veces. Por eso
   el consumidor tiene que ser idempotente (sección 12).
4. *¿Por qué `Propagation.MANDATORY` en `OutboxService`?*
   Si alguien lo llamara sin transacción, el evento se guardaría aunque el pago después fallara: se rompería exactamente la garantía. Prefiero que falle con ruido.

---

## 11. El relay y la publicación fiable a RabbitMQ

**Qué hace.** Cada 500 ms lee los eventos pendientes del outbox, los publica a RabbitMQ y, **solo cuando el broker confirma**, los marca como publicados.
Corre como un proceso aparte: el mismo código que la API pero con el perfil `relay` (sin servidor web).

**Dónde.**
- `service/OutboxPublisher.java`: `publishPending()` (un lote) y el envío con confirmación.
- `service/OutboxRelayRunner.java`: el `@Scheduled`, que solo existe si `app.outbox.relay.enabled=true`.
- `src/main/resources/application-relay.yml`: el perfil `relay` (sin web, sin Flyway, relay activado).
- `repository/OutboxEventRepository.java`: `lockPending` con `FOR UPDATE SKIP LOCKED`.
- `config/RabbitConfig.java` y `config/OutboxProperties.java`.
- Pruebas: `OutboxRelayIntegrationTest` (RabbitMQ real) y `service/OutboxPublisherTest` (Mockito).

**Cómo se compara con NestJS.** `@Scheduled(fixedDelay…)` ≈ `@Interval()` de `@nestjs/schedule`; `RabbitTemplate` ≈ el `ClientProxy` del transporte RMQ.
Los **perfiles** de Spring (`SPRING_PROFILES_ACTIVE=relay`) cargan un `application-relay.yml` adicional: es como tener otro `.env` por modo de ejecución.

**Preguntas de entrevista.**
1. *¿Qué son las confirmaciones del publicador (*publisher confirms*) y `mandatory`?*
   Sin ellas, publicar es "dispararlo y olvidarlo": el broker puede no haberlo recibido o no haberlo enrutado a ninguna cola. Con confirmaciones el broker responde ack/nack por mensaje.
   Con `mandatory=true` devuelve el mensaje si ninguna cola lo recibió. El relay trata el nack, la devolución y el silencio (timeout) como fallo: el evento queda pendiente y se reintenta.
   Eso evita perder eventos si el consumidor todavía no creó su cola (lo verifiqué en las pruebas y deteniendo RabbitMQ en el stack real).
2. *¿Qué hace `FOR UPDATE SKIP LOCKED` y qué prueba lo respalda?*
   Cada relay toma un lote de filas pendientes y las bloquea; otro relay salta las filas bloqueadas en vez de esperarlas o repetirlas. La prueba de dos relays simultáneos exige que cada
   evento salga una sola vez. Hice una mutación quitando el bloqueo y esa prueba falla. Ojo: lo que esa prueba detecta es la **falta de bloqueo**; la ventaja de `SKIP LOCKED` sobre un `FOR UPDATE` simple es que no espera.
3. *¿Qué pasa si el relay muere después de publicar y antes de marcar la fila?*
   La fila sigue pendiente y se publica de nuevo: el consumidor recibirá un duplicado. Es el costo de "al menos una vez", y por eso el consumidor deduplica.
4. *¿Por qué el relay se detiene en el primer fallo de un lote?*
   Para no reordenar: si saltara el evento fallido y siguiera, un evento posterior saldría antes que uno anterior.
5. *¿Por qué la API nunca se conecta al broker?*
   Para que un RabbitMQ caído no afecte a los pagos. Lo comprobé en el stack real: con el broker detenido `POST /payments` respondió 201 y el evento se entregó al volver.

---

## 12. Consumidor idempotente, reintentos y cola de mensajes muertos (DLQ)

**Qué hace.** `notifications-service` consume los eventos y crea una notificación (simulada) por cada uno, **sin duplicar aunque el mensaje llegue varias veces**.
Lo logra reclamando el `messageId` y creando la notificación en **una sola transacción**, y confirmando (ack) al broker **después** del commit. Los mensajes que
nunca podrán procesarse van a una DLQ en lugar de reintentarse para siempre.

**Dónde** (todo en `notifications-service/src/main/java/cr/portfolio/notifications/`).
- `messaging/PaymentEventListener.java`: `@RabbitListener`; rechaza sin reencolar los mensajes imposibles.
- `service/NotificationService.java`: `process(...)`, idempotente.
- `repository/ProcessedMessageRepository.java`: `claim(...)` con `INSERT … ON CONFLICT DO NOTHING`.
- `config/RabbitTopology.java`: la cola, la DLQ y los enlaces. `src/main/resources/application.yml`: concurrencia y reintentos.
- Migración `V1__create_notifications_schema.sql` (`processed_messages` y `notifications` con `UNIQUE(message_id)`).
- Pruebas: `NotificationConsumerIntegrationTest`.

**Cómo se compara con NestJS.** `@RabbitListener(queues=…)` ≈ `@EventPattern()`/`@MessagePattern()` con `Transport.RMQ`. El ack manual de Nest (`noAck: false` y
`context.getChannelRef().ack(...)`) lo hace Spring por vos: confirma cuando el método termina sin excepción. La DLQ se configura con los argumentos `x-dead-letter-exchange`
de la cola, igual en ambos. El patrón "reclamar el id y crear el efecto en una transacción" en Nest lo harías con TypeORM dentro de `dataSource.transaction`.

**Preguntas de entrevista.**
1. *¿Confirmás (ack) antes o después de procesar? ¿Por qué?*
   Después del commit. Si confirmara antes y el proceso muriera, el mensaje se perdería. Si el proceso muere entre el commit y el ack, el broker lo reentrega y el `messageId` ya
   reclamado lo descarta. Ese es el motivo de que las dos cosas (reclamar y crear la notificación) vayan en la misma transacción.
2. *Tenés 3 consumidores y llegan 10 copias del mismo mensaje a la vez. ¿Cómo se evita notificar 10 veces?*
   Todos hacen `INSERT … ON CONFLICT DO NOTHING` sobre `processed_messages`. PostgreSQL deja pasar a uno y hace esperar a los demás hasta que termine; cuando confirma, los demás
   reciben 0 filas y salen sin hacer nada. Hay una prueba con diez copias y tres consumidores; además comprueba que los duplicados **no** terminan en la DLQ (un duplicado es normal, no un error),
   y una mutación que rompe ese chequeo hace fallar las pruebas.
3. *¿Qué es una DLQ y qué NO resuelve?*
   Es la cola a la que van los mensajes rechazados o que agotaron sus reintentos, para inspeccionarlos sin bloquear el resto. No los reprocesa sola: aquí se revisan a mano desde la
   consola de RabbitMQ. Además los reintentos actuales no distinguen errores: un mensaje con JSON ilegible también se reintenta 3 veces antes de llegar a la DLQ (está en "Límites").
4. *Si falla la base al crear la notificación, ¿queda el mensaje marcado como procesado?*
   No: la reclamación y la notificación comparten transacción, así que el rollback deshace ambas. Está probado con un trigger que hace fallar el insert: el mensaje va a la DLQ, no queda
   fila en `processed_messages`, y al reentregarlo después se procesa normalmente.
5. *¿Por qué el listener recibe un `Message` en bruto y no un objeto?*
   Para controlar yo mismo qué es "mensaje imposible" (JSON ilegible, versión desconocida, sin `messageId`) y rechazarlo sin reencolar, en lugar de depender de un conversor automático.

---

## 13. Dos servicios: contrato, una base por servicio y Docker Compose

**Qué hace.** Son dos aplicaciones independientes con sus propias bases de datos, que solo comparten el **contrato del evento** (el JSON versionado).

**Dónde.**
- `docker-compose.yml`: PostgreSQL, RabbitMQ, API, relay y notificaciones, con *healthchecks* y `depends_on` con `condition: service_healthy`.
- `docker/postgres/init-notifications-db.sh`: crea la base y el usuario de `notifications` la primera vez que se inicializa el volumen.
- `payments-service/…/service/PaymentEvent.java` (el contrato que se publica) y `notifications-service/…/messaging/PaymentEvent.java` (la copia del consumidor).
- `scripts/smoke-test.sh` y el job `docker-image` de `.github/workflows/ci.yml`.

**Cómo se compara con NestJS.** En un monorepo de Nest es común una librería compartida (`libs/`) con los DTO. Aquí no hay código compartido a propósito.

**Preguntas de entrevista.**
1. *¿Por qué no compartir una librería con el DTO del evento?*
   Acopla los servicios al compilar y al desplegar: un cambio obliga a recompilar y desplegar ambos a la vez, que es lo que los microservicios intentan evitar. Cada servicio tiene su copia del
   contrato; el consumidor ignora campos desconocidos (*tolerant reader*) y rechaza una `version` que no entiende. El costo: no hay pruebas de contrato automáticas (está en "Límites").
2. *¿Por qué una base de datos por servicio?*
   Si compartieran tablas, cualquier cambio de esquema rompería al otro servicio y el "acoplamiento por base de datos" anularía la independencia. Aquí son dos bases (y dos usuarios) en la misma instancia
   de PostgreSQL: independientes lógicamente, baratas de operar.
3. *¿En qué orden arranca el sistema y qué pasa si algo no está listo?*
   Compose espera con *healthchecks*: PostgreSQL y RabbitMQ primero, luego la API (dueña del esquema `payments`), luego el relay y las notificaciones. Si el consumidor tarda en crear su cola, el relay
   no pierde eventos (`mandatory`): quedan pendientes. Lo comprobé deteniendo RabbitMQ con el sistema corriendo.
4. *¿Cómo sabés que todo funciona junto?*
   `scripts/smoke-test.sh`: crea un pago, espera `payment.created`, confirma con un webhook firmado, espera `payment.confirmed`, reenvía el webhook y verifica que no aparece una tercera notificación.
   Corre en cada push en GitHub Actions.

---

## 14. Observabilidad: OpenTelemetry, Prometheus, Grafana y Tempo

**Lo nuevo, explicado desde cero.**
- **Los tres "pilares".** *Métricas*: números agregados en el tiempo (pagos por segundo, p95). Son baratas y sirven para alertar. *Trazas*: el recorrido de **una**
  petición por todos los procesos, con la duración de cada tramo. Sirven para saber *dónde* se va el tiempo o *dónde* falló. *Logs*: el detalle de cada evento.
  Aquí hay métricas y trazas; los logs siguen en la salida estándar de cada contenedor.
- **Traza y span.** Una traza es un árbol de *spans*. Cada span es una operación con inicio, fin, atributos y un padre. Todos los spans de una traza comparten el
  `trace-id` (32 caracteres hex). Entre procesos el contexto viaja en el header W3C `traceparent`: `00-<trace-id>-<span-id del padre>-<flags>`.
- **OpenTelemetry (OTel)** es el estándar abierto para producir esos datos: una API, SDKs y el protocolo OTLP. No guarda nada; **exporta** a un backend.
  El **agente Java** es un `.jar` que se engancha a la JVM con `-javaagent` y modifica las clases al cargarlas. Así crea spans para Spring MVC, JDBC y RabbitMQ,
  y propaga el `traceparent` en HTTP y en los headers AMQP, sin tocar el código.
- **Prometheus** es una base de series de tiempo que va a buscar (*pull*, "scrape") las métricas a cada servicio cada pocos segundos. Se consulta con PromQL.
- **Tempo** guarda trazas y las busca con TraceQL. **Grafana** es la pantalla: dibuja dashboards con datos de Prometheus y muestra las trazas de Tempo.

**Qué hace en este proyecto.** Un pago deja **una sola traza** que cruza tres procesos: `payments-api` (HTTP, base, fila del outbox) → `payments-relay` (lee el outbox y
publica) → RabbitMQ → `notifications-service` (consume y escribe la notificación). Además hay un dashboard con pagos por segundo, latencia p50/p95/p99, errores,
eventos pendientes en el outbox y mensajes en la DLQ.

**Dónde.**
- `payments-service/Dockerfile` y `notifications-service/Dockerfile`: descargan el agente (versión fija y `--checksum`) y lo activan en `JAVA_TOOL_OPTIONS`. Por
  defecto no exportan nada (`OTEL_TRACES_EXPORTER=none`); `docker-compose.yml` lo activa con el ancla `x-otel`.
- `observability/OutboxTracing.java`: guarda el `traceparent` con el evento y abre el span del relay como hijo. Migración `V3__outbox_trace_context.sql`.
- `service/OutboxPublisher.java` (`sendTraced`): publica con ese span activo, y así el agente cuelga debajo el span de RabbitMQ.
- `observability/OutboxMetrics.java` (gauges del outbox) y `service/PaymentService.java` (contador `payments.accepted` (no `payments.created`: el cliente de Prometheus reserva el sufijo `_created`), solo después del commit).
- `observability/` en la raíz: `prometheus/prometheus.yml`, `tempo/tempo.yaml`, `grafana/provisioning/` y `grafana/dashboards/payments-overview.json`.
- `scripts/verify-trace.sh`: busca en Tempo la traza del pago de la prueba de humo y comprueba que tiene spans de los tres procesos. Corre en CI.
- Pruebas: `OutboxTracingTest` (SDK de OTel en memoria) y `MetricsIntegrationTest`.

**El problema difícil: la traza se corta en el outbox.** El agente propaga el contexto cuando una llamada sale de un proceso y entra en otro (HTTP, AMQP). El outbox no es
una llamada: la API escribe una fila y **termina**; segundos después, **otro proceso** la lee. Ningún header viaja. La solución es tratar la fila como un mensaje más:
1. Al escribir el evento, `OutboxTracing.currentTraceParent()` guarda el `traceparent` del span activo en la columna `trace_parent`.
2. El relay lo lee y abre `outbox relay payment.created` con ese padre. Mientras ese span está activo publica, y el agente crea el span de RabbitMQ como hijo y mete
   el contexto en los headers AMQP.
3. El consumidor lo extrae (también lo hace el agente) y continúa la misma traza.

El span del relay lleva el atributo `outbox.wait_ms`: cuánto esperó el evento en la tabla. Esa latencia no se ve en ningún otro lado.

**Decisiones y alternativas descartadas.**
- *Span hijo* en lugar de *span link*. Un link (relación "causado por" entre dos trazas distintas) es lo que recomienda OTel para mensajería por lotes, porque un lote
  tiene muchos padres. Aquí cada evento se publica dentro de su propio span, así que hay un padre claro, y el hijo da lo que se pidió: una sola traza de punta a punta. El costo
  es que la traza "dura" lo que el evento esperó en el outbox.
- *Sin OpenTelemetry Collector.* Lo normal en producción es un Collector entre los servicios y los backends (reintentos, muestreo, cambiar de backend sin redeploy). En una
  máquina con 3,5 GB para Docker, los agentes exportan directo a Tempo por OTLP/HTTP. Agregarlo es cambiar una URL.
- *Métricas con Micrometer y Prometheus (pull), no por OTLP (push).* Spring Boot ya mide HTTP, el pool de conexiones y la JVM con Micrometer, y Prometheus es el estándar
  de facto. El agente exporta solo trazas (`OTEL_METRICS_EXPORTER=none`) para no medir lo mismo dos veces.
- *Formato W3C fijo en la base.* `OutboxTracing` usa `W3CTraceContextPropagator` directamente, no los propagadores configurados: lo guardado tiene que poder leerse aunque cambie la configuración.
- *Relay sin trazas del sondeo.* El relay consulta el outbox cada 500 ms. Con el agente completo, cada consulta vacía sería una traza nueva. En el relay se apagan las
  instrumentaciones de `@Scheduled`, JDBC, Hibernate y Spring Data (variables `OTEL_INSTRUMENTATION_*_ENABLED`): solo se traza la publicación.
- *Histograma, no percentiles calculados en la app.* Con `percentiles-histogram` la app expone cubetas y Prometheus calcula p95 con `histogram_quantile`. Un percentil
  calculado en cada instancia no se puede promediar entre instancias; las cubetas sí se suman.

**Cómo se compara con NestJS.** En Node se usa `@opentelemetry/auto-instrumentations-node` cargado con `--require` antes de la app: es el equivalente del `-javaagent`.
Para métricas, `prom-client` con un endpoint `/metrics` cumple el papel de Micrometer y `/actuator/prometheus`.

**Preguntas de entrevista.**
1. *¿Qué diferencia hay entre una métrica y una traza? ¿Cuándo mirás cada una?*
   La métrica dice *que* algo pasa ("el p95 subió a 800 ms") y es barata de guardar y alertar. La traza dice *dónde* y *por qué* en una petición concreta ("700 ms esperando el bloqueo de la cuenta").
   El flujo típico: la alerta salta por la métrica, y buscás trazas lentas de ese momento.
2. *¿Cómo se propaga una traza entre dos servicios?*
   En el header W3C `traceparent`, que lleva el trace-id y el id del span padre. El agente lo inyecta al salir (HTTP, AMQP) y lo extrae al entrar. Si un salto no lleva headers, como una
   tabla, hay que guardarlo y restaurarlo a mano: es lo que hace este proyecto con el outbox.
3. *¿Por qué el outbox rompe la traza y cómo lo resolviste?* Ver arriba: la columna `trace_parent` y el span hijo en el relay. La alternativa era un span link.
4. *¿Por qué p95 y p99 y no el promedio?*
   El promedio esconde la cola. Si 95 de 100 pagos tardan 20 ms y 5 tardan 2 s, el promedio da unos 120 ms y no describe a nadie. El p99 dice cómo le va al 1 % peor, y en un sistema
   con muchas llamadas por usuario ese 1 % le toca a casi todos.
5. *¿Qué medirías para saber que el outbox está sano?*
   Cuántos eventos están pendientes y la antigüedad del más viejo. Si crecen y no bajan, el relay está caído o el broker no acepta, aunque la API responda bien. Las dos son gauges
   que Prometheus lee cada 5 s, con consultas que usan el índice parcial de pendientes.
6. *¿Por qué el contador de pagos se incrementa después del commit?*
   Si se incrementara dentro de la transacción y el commit fallara, el panel mostraría un pago que no existe. `TransactionSynchronization.afterCommit` lo cuenta solo cuando es real.
7. *¿Qué pasa si Tempo está caído?*
   Nada para el negocio: el agente exporta en segundo plano, con un buffer acotado, y descarta lo que no puede enviar. Se pierden trazas, no pagos. Por eso la imagen arranca con el exportador
   apagado y el stack lo activa.
8. *¿Por qué un Collector en producción?*
   Desacopla las apps del backend: reintentos y buffer centralizados, muestreo por cola (*tail sampling*: guardar solo las trazas lentas o con error) y quitar datos sensibles antes de exportar.
   Aquí se omitió por memoria.

## 15. Pruebas de carga con k6 y lo que enseñaron

**Lo nuevo, explicado desde cero.**
- **k6** es una herramienta de carga: un script en JavaScript describe qué pedidos hacer y a qué ritmo, y k6 mide cada respuesta.
  Corre en un contenedor (`grafana/k6`), así que no hay que instalar nada.
- **Modelo abierto contra cerrado.** En el *abierto* (`constant-arrival-rate`) k6 manda N pedidos por segundo aunque la API tarde: es
  como el tráfico real, donde los clientes no esperan a los demás. Si la API se frena, los pedidos se acumulan y se ve. En el
  *cerrado* (`constant-vus`) hay N clientes y cada uno manda el siguiente pedido cuando recibe la respuesta: si la API se frena, los
  clientes también, y la carga baja sola. El cerrado esconde la saturación; aquí se usa solo a propósito, en la cuenta caliente.
- **Percentiles.** p95 = el 95 % de los pedidos tardó eso o menos. Ver sección 14 sobre por qué no el promedio.
- **Umbral (*threshold*).** Una condición que, si no se cumple, hace fallar a k6 con código de salida distinto de 0: así la CI falla.
- **Ley de Little:** clientes en el sistema = throughput × tiempo de respuesta. Si el throughput tiene un techo, más clientes solo
  agregan espera.
- **cgroup v2.** Docker limita cada contenedor con un *cgroup* del kernel. Sus archivos dicen la verdad sobre el contenedor:
  `memory.current` (memoria total, **incluida la caché de archivos**), `memory.stat` (desglose: `anon` es la memoria propia del
  proceso, `file` la caché que el kernel puede liberar), `memory.events` (cuántas veces chocó con el límite), `cpu.pressure`
  (cuánto tiempo hubo tareas esperando CPU).
- **GC de la JVM.** Con menos de 2 CPU o menos de 1.792 MB, la JVM elige **Serial**: un solo hilo y todo frenado mientras limpia.
  Las pausas *jóvenes* (objetos recién creados) son cortas; un *Full GC* revisa todo el heap y tarda más. **G1** limpia por regiones
  y marca en paralelo, pero usa más memoria fuera del heap.
- **`Persistable` de Spring Data.** `repository.save(x)` decide entre `persist` (INSERT) y `merge` (SELECT y después INSERT o
  UPDATE) mirando si la entidad es nueva. Por defecto, "nueva" es "id en `null`". Si el id se asigna en el código (un UUID), nunca es
  `null`, así que hace `merge`: una ida y vuelta a la base de más por fila. Implementar `Persistable` le dice cuándo es nueva.

**Qué hace en este proyecto.**
- `load/`: los escenarios (`sweep.js` barrido, `constant.js` carga constante con umbral, `spike.js` pico, `hot-account.js` cuenta
  caliente), `lib.js` (pagos con `Idempotency-Key` única) y `reset.sql` (mismos datos en cada corrida).
- `scripts/load-test.sh`: prepara las mismas condiciones (datos, colas, JVM nuevas, Tempo recreado), corre k6 y guarda todo lo
  necesario para explicar un resultado: CPU y memoria (`anon` y `file`) por contenedor cada segundo, el log de GC, el pool de
  conexiones, la p95 medida dentro de la API, el outbox y las lecturas por índice de cada tabla.
- `.github/workflows/carga.yml`: workflow manual que mide en un runner de GitHub (la máquina de desarrollo paginaba). La CI corre un
  umbral corto: 25 pagos/s, p95 < 50 ms, 0 % de errores.
- Lo que se cambió por lo medido: RabbitMQ sin *busy-wait*, Tempo con bloques de 1 minuto, 2 h de retención y límites de ingesta,
  `Persistable` en las entidades con id asignado y `-Xms144m -XX:MetaspaceSize=160m` en la API. Todo está en `docs/rendimiento.md`.

**Preguntas de entrevista.**
1. *¿Por qué mediste en un runner de GitHub y no en tu máquina?*
   Porque en mi máquina Windows paginaba la VM de Docker y las corridas no eran comparables. Y aun en los runners, el procesador
   cambia de una corrida a otra (a 25 pagos/s: ~7 ms en un EPYC 7763 y ~14 ms en un EPYC 9V74): por eso solo comparo corridas del
   mismo job y cada tabla dice el procesador.
2. *¿Por qué el umbral de la CI es 50 ms si la p95 real es 7 ms?*
   Porque la CI corre en el procesador que toque y comparte la máquina con todo el stack. 50 ms es más de 3 veces la peor p95 medida
   en el runner más lento: no falla por ruido y sí detecta una regresión grande (una consulta sin índice, un N+1).
3. *¿Qué se llena primero con un pico de tráfico?*
   El pool de conexiones a la base (10): en el pico de 250 pagos/s hubo hasta 42 hilos esperando conexión, antes de que la CPU
   llegara a la mitad. Recién después se ocupan los hilos de Tomcat.
4. *¿Qué pasa si 30 clientes pagan a la vez desde la misma cuenta?*
   El bloqueo de fila los pone en fila: el throughput queda en ~535 pagos/s con 10 o con 30 clientes, y la latencia crece con los
   clientes (ley de Little). El saldo final cuadró exacto en las tres corridas: ni un pago perdido ni aplicado dos veces.
5. *Tempo mostraba 512 MiB de 512 y no pasaba nada. ¿Por qué?*
   `memory.current` incluye la caché de archivos, y Tempo escribe un bloque por minuto. El kernel libera esa caché cuando hace
   falta. Lo que lleva a un OOM es la memoria propia (`anon`). Hay que mirar `memory.stat`, no solo `docker stats`.
6. *¿Por qué `save()` hacía un SELECT antes de cada INSERT y cómo lo comprobaste?*
   Porque el id era un UUID asignado en el código y Spring Data no podía saber que la entidad era nueva: hacía `merge`. Escribí
   primero una prueba con un `StatementInspector` de Hibernate (ve cada sentencia SQL) que exige que no haya un SELECT de la misma
   tabla, la vi fallar en la CI y después implementé `Persistable` con una marca `@Transient` que se apaga en `@PostPersist` y
   `@PostLoad`. En la traza de la CI desaparecieron los 5 SELECT. Descarté `@Version` (agrega una columna solo para esto) y llamar
   a `entityManager.persist` directo (saca a los servicios del repositorio).
7. *¿Por qué no pasaste a G1?*
   Evitaría los Full GC de *old gen* con carga, pero usa memoria fuera del heap y con el agente de OpenTelemetry a la API le quedan
   22–30 MiB de 512 en el peor caso. Me quedé con Serial y solo moví dos umbrales del arranque, sabiendo que eso no mejora la
   latencia con carga.
8. *¿Qué dejaste sin explicar?*
   Ráfagas de 100 a 500 ms a carga baja que solo aparecieron en un tipo de procesador. Descarté el pool, los hilos, el GC, la CPU y
   el agente, y lo documenté como no explicado en lugar de abrir una investigación sin fin. Y Tempo, que con 512 MiB cae después de
   unos 10 minutos de carga alta: es un límite conocido, con la compactación como sospecha.

## 16. Seguridad: OAuth2, JWT y Keycloak

**Lo nuevo, explicado desde cero.**
- **Autenticación y autorización.** Autenticar es saber *quién* llama; autorizar es decidir *qué* puede hacer. 401 = no sé quién sos
  (falta el token o no vale); 403 = sé quién sos, pero no podés hacer esto.
- **OAuth2** es un estándar para que un cliente obtenga un **token de acceso** de un **servidor de autorización** (aquí Keycloak) y lo
  presente a un **servidor de recursos** (la API). Tiene varios "flujos"; aquí se usa **client credentials**: el cliente es un servidor
  (el backend del comercio), se autentica con su `client_id` y su secreto y recibe un token a su nombre, sin usuario ni navegador.
- **JWT** (JSON Web Token): tres partes en Base64 separadas por puntos, `cabecera.claims.firma`. Los *claims* dicen quién lo emitió
  (`iss`), para quién es (`aud`), a qué cliente se le dio (`azp`), cuándo vence (`exp`) y aquí también los roles (`roles`). La firma
  (RS256: RSA con SHA-256) la hace Keycloak con su clave **privada**; cualquiera con la clave **pública** puede comprobar que el token
  no fue alterado. Por eso la API no necesita preguntarle nada a Keycloak por cada pedido.
- **JWKS** (JSON Web Key Set): la lista de claves públicas que Keycloak publica en `/protocol/openid-connect/certs`. Cada token dice en
  su cabecera (`kid`) con qué clave se firmó. La API baja el JWKS una vez y lo guarda en caché.
- **Bearer token**: el token va en el header `Authorization: Bearer <jwt>`. "Bearer" = portador: quien lo tiene, lo usa. Si se filtra,
  sirve hasta que vence; por eso vence rápido (5 minutos aquí).
- **Keycloak** es un servidor de identidad de código abierto: guarda *realms* (espacios aislados), clientes, roles y usuarios, y emite
  los tokens. Los *mappers* deciden qué claims lleva cada token.

**Qué hace en este proyecto.**
- `keycloak/realm-payments.json`: el realm `payments` con los roles `pagos:crear` y `pagos:consultar`, el cliente `merchant-backend`
  (los dos roles) y `merchant-solo-consulta` (solo consulta), cada uno con un mapper de audiencia (`payments-api` y `notifications-api`)
  y otro que pone los roles en un claim `roles` de primer nivel. Compose lo importa al arrancar.
- `security/SecurityConfig.java` (en los dos servicios): qué ruta pide qué rol, sin sesión ni CSRF. `ProblemSecurityHandlers.java`:
  el 401 y el 403 como `application/problem+json`, con el header `WWW-Authenticate` del estándar.
- `application.yml`: `spring.security.oauth2.resourceserver.jwt` con `jwk-set-uri` (claves por la red interna), `issuer-uri` (el emisor
  que debe decir el token), `audiences` y de qué claim salen los roles. Spring Security valida firma, `exp`, `iss` y `aud` solo con esto.
- Pruebas: `security/TestTokens.java` firma tokens con una clave RSA generada al arrancar y sirve la pública como JWKS desde un servidor
  HTTP del JDK. `SecurityIntegrationTest` cubre cada 401 y cada 403. La prueba de humo pide tokens reales a Keycloak.

**Comparación con NestJS.** Es como `@nestjs/passport` con `passport-jwt` y un `JwtStrategy` que valida contra el JWKS
(`jwks-rsa`), más un `RolesGuard`. En Spring, la cadena de filtros de Spring Security hace las dos cosas antes de llegar al controlador.

**Preguntas de entrevista.**
1. *¿Qué diferencia hay entre 401 y 403?*
   401: no hay identidad válida (sin token, vencido, firma mala, otro emisor u otra audiencia). 403: el token es válido pero le falta el
   rol. Las pruebas cubren los dos, y los dos responden con el mismo formato de error que el resto de la API.
2. *¿Por qué client credentials y no una API key?*
   El token vence solo, lleva roles y audiencia, y lo emite un sistema que ya sabe rotar claves y revocar clientes. Una API key no vence,
   no dice para qué sirve y habría que guardarla y rotarla en la base.
3. *¿Cómo valida la API un token sin llamar a Keycloak?*
   Con la clave pública: baja el JWKS una vez, lo guarda en caché y comprueba la firma en memoria. Después revisa `exp`, `iss` y `aud`.
   Keycloak no está en el camino de cada pago. Si se cae, los tokens ya emitidos siguen valiendo mientras las claves estén en la
   caché; cuando la caché vence y no puede renovarla, la API empieza a responder 401 (y los clientes tampoco pueden pedir tokens nuevos).
4. *¿Para qué sirve la audiencia?*
   Para que un token emitido para otro servicio no sirva aquí. Si el mismo Keycloak emite tokens para varias APIs, sin `aud` un token
   para la API de reportes también abriría la de pagos.
5. *¿Qué problema da Docker con el emisor y cómo lo resolviste?*
   El host pide el token a `localhost:8180` y los contenedores a `keycloak:8080`: Keycloak pondría un `iss` distinto según quién pregunta
   y la API rechazaría uno de los dos. Fijé el emisor con `KC_HOSTNAME` y le di a la API las claves por la red interna con
   `jwk-set-uri`, comparando el `iss` contra un valor configurado en lugar de usar el descubrimiento.
6. *¿Por qué las pruebas no levantan Keycloak?*
   Porque firmar el token con una clave propia y servir la pública como JWKS prueba exactamente el mismo código de validación, en
   milisegundos y sin otra dependencia. El Keycloak real se prueba una vez, en la prueba de humo de la CI.
7. *¿Qué agujeros de autorización quedan?*
   Dos, documentados con su solución: cualquier comercio con `pagos:crear` puede pagar desde cualquier cuenta (falta el dueño de la
   cuenta), y la `Idempotency-Key` es global, así que un comercio que repite la clave de otro recibe la respuesta guardada del pago
   ajeno, una fuga de datos. Se arregla ligando la clave al `azp` del token, con una migración de la clave primaria.
8. *¿Validar el JWT en cada pago cuesta latencia?*
   Verificar una firma RSA en memoria tarda microsegundos, contra milisegundos del pago. Lo que sí hay que mirar es la renovación de la
   caché de claves: cada 5 minutos un pedido vuelve a bajar el JWKS. Se midió con 8 minutos de carga antes y después (ver
   `docs/rendimiento.md`).

## 17. Kubernetes con Helm y kind

**Lo nuevo, explicado desde cero.**
- **Kubernetes** corre contenedores en un grupo de máquinas (*nodos*) y los mantiene en el estado que se le describe en YAML: "quiero
  una réplica de la API con esta imagen y estos límites". Si un contenedor muere o deja de responder, lo reemplaza.
- **Pod**: uno o más contenedores que comparten red; es lo que Kubernetes programa en un nodo. **Deployment**: mantiene N pods
  iguales y los reemplaza al cambiar la imagen o la configuración. **StatefulSet**: como un Deployment, pero con nombre estable
  (`postgres-0`) y un volumen propio por pod: para bases de datos y brokers. **Service**: un nombre DNS estable (`api`, `postgres`)
  que reparte el tráfico entre los pods listos. **NodePort**: un Service que además abre un puerto en el nodo.
- **ConfigMap y Secret**: configuración y secretos que se montan como archivos o variables de entorno.
- **Sondas (probes)**: *startup* dice cuándo terminó de arrancar (hasta entonces las otras no corren); *liveness* dice si sigue vivo
  (si falla, Kubernetes reinicia el contenedor); *readiness* dice si puede atender tráfico (si falla, el Service no le manda pedidos,
  pero no lo reinicia).
- **requests y limits**: `requests` es lo que se le reserva al pod para decidir en qué nodo cabe; `limits` es el techo. Si la memoria
  pasa el límite, el kernel mata el proceso (OOMKilled). Con la CPU, pasar el límite no mata: frena (*throttling*).
- **initContainer**: un contenedor que corre hasta terminar antes de los contenedores del pod. Sirve para esperar a una dependencia.
- **Helm** es un empaquetador: un *chart* es un conjunto de plantillas de YAML con valores (`values.yaml`). `helm upgrade --install`
  instala o actualiza todo junto, y `--wait` espera a que esté listo.
- **kind** (Kubernetes in Docker) levanta un clúster entero dentro de un contenedor de Docker. Sirve para probar en la CI.

**Qué hace en este proyecto.**
- `deploy/helm/payments`: un chart propio, sin subcharts, con una réplica de cada componente. PostgreSQL y RabbitMQ como StatefulSet;
  el resto como Deployment. La configuración (realm, Tempo, Prometheus, Grafana, el script de la base) sale de los mismos archivos que
  usa Compose, pasados con `--set-file`.
- `deploy/kind/cluster.yaml`: un nodo, con los NodePort publicados en los mismos puertos que Compose (8082, 8081, 8180...). Así la
  prueba de humo, `verify-trace.sh` y `check-tempo-up.sh` corren sin cambios, y el emisor del token sigue siendo `localhost:8180`.
- `scripts/k8s-up.sh`: crea el clúster, construye y carga las imágenes (`kind load docker-image`, sin registro), instala el chart y, si
  algo no queda listo en 10 minutos, muestra eventos y logs. `scripts/k8s-memory.sh`: la memoria de cada contenedor según el kubelet.
- `.github/workflows/k8s.yml`: todo eso desde cero en cada push a `main`, más cero reinicios y la memoria de cada contenedor.

**Comparación con NestJS.** No cambia por el lenguaje: un servicio NestJS en Kubernetes usa los mismos objetos. Lo que cambia es el
proceso: la JVM tarda más en arrancar y pide más memoria fuera del heap, por eso la sonda de arranque y el `-Xmx` fijo.

**Preguntas de entrevista.**
1. *¿Qué diferencia hay entre liveness y readiness, y por qué la base va solo en readiness?*
   Liveness reinicia; readiness solo saca del tráfico. Si la base se cae, reiniciar la API no la arregla y la haría entrar en un bucle
   de reinicios; sacarla del Service hasta que la base vuelva sí tiene sentido.
2. *¿Para qué sirve la sonda de arranque?*
   Una JVM con Spring tarda decenas de segundos en arrancar, más en un nodo donde arranca todo a la vez. Sin sonda de arranque, la
   liveness empieza antes de tiempo, falla y Kubernetes reinicia la API en bucle. La de arranque da hasta 5 minutos y después deja
   paso a la liveness.
3. *¿Cómo resolviste el orden de arranque si Kubernetes no tiene `depends_on`?*
   Lo que sí tiene que existir antes, se espera con un initContainer: PostgreSQL para la API y notificaciones (Flyway corre al
   arrancar) y la API para el relay (el esquema lo crea la API). Lo demás tolera arrancar sin la dependencia: RabbitMQ se conecta con
   reintentos, las claves de Keycloak se bajan con el primer token y la readiness saca al pod del tráfico mientras la base no responde.
4. *¿Cómo sondeás un proceso sin servidor HTTP, como el relay?*
   El relay toca un archivo antes de cada lote y la liveness comprueba que no tenga más de 60 s. Así detecta un ciclo colgado, no solo
   un proceso muerto (de eso ya se entera Kubernetes solo).
5. *¿Por qué no pusiste límites de CPU?*
   Porque pasar el límite de CPU no mata el proceso: el kernel lo frena por el resto del período, y eso se ve como pausas de latencia.
   Con `requests` el scheduler reserva lo necesario y el pod puede usar CPU ociosa del nodo. La memoria sí tiene límite, porque es la
   que no se puede devolver.
6. *¿Cómo elegiste el límite de memoria de la API?*
   Con un dato: la memoria propia máxima medida en la cuenta caliente con OAuth2 (506 MiB) más un 20 %, 608 MiB. Y fijé `-Xmx384m`:
   si no, la JVM calcula el heap como el 75 % del límite y el margen nuevo se lo come el heap, cuando lo que crece es la memoria de
   fuera del heap (metaspace, code cache, hilos, el agente).
7. *¿Qué te pasó con las variables `RABBITMQ_PORT`?*
   Kubernetes inyecta por defecto una variable por cada Service (`RABBITMQ_PORT=tcp://10.96.x.x:5672`), y Spring la leyó como el puerto
   del broker: la API no arrancaba. Se apaga con `enableServiceLinks: false`; los servicios se encuentran por DNS.
8. *RabbitMQ se reiniciaba a veces al arrancar en Kubernetes. ¿Qué era?*
   El cookie de Erlang. En el primer arranque no existe y lo crea quien llegue primero. A veces llegaba antes la sonda de arranque
   (`rabbitmq-diagnostics`, que corre como root) y lo creaba como root; el servidor, que corre como usuario `rabbitmq`, no podía
   leerlo (`eacces`) y terminaba. Lo encontré dejando en `k8s.yml` el motivo de salida y los logs del arranque anterior de cualquier
   contenedor que se reinicie. Se arregló con un initContainer que crea el cookie con el dueño y los permisos correctos.
9. *¿Por qué kind en la CI y no un clúster en la nube?*
   Porque no cuesta nada y se crea y se borra en cada corrida. No es un clúster real (un nodo, sin red ni almacenamiento de verdad),
   así que prueba los manifiestos y el arranque, no la alta disponibilidad.

## 18. Cómo se verifica todo (y por qué en GitHub Actions)

**Lo nuevo, explicado desde cero.**
- **GitHub Actions** corre *workflows* (archivos YAML en `.github/workflows/`) en máquinas que GitHub presta (*runners*): Ubuntu, 4
  núcleos y 16 GB. Cada corrida empieza de cero: lo que no está en el repositorio no existe. Por eso una corrida en verde prueba que el
  sistema se levanta desde el código, no desde la máquina de alguien.
- **Disparadores.** `push` corre en cada push; `workflow_dispatch` agrega el botón "Run workflow" para correrlo a mano con parámetros.
- **Artefactos**: archivos que el workflow guarda al final (resultados de k6, capturas) para bajarlos después.

**Qué corre y cuándo.**

| Workflow | Cuándo | Qué prueba |
|---|---|---|
| `ci.yml` | cada push | `mvnw verify` de los dos servicios (124 pruebas, con PostgreSQL y RabbitMQ reales); el stack de Compose; la prueba de humo con tokens reales; la traza en Tempo; Tempo arriba; las métricas en Prometheus; el umbral de carga; la memoria de Keycloak |
| `k8s.yml` | cada push a `main` | clúster kind desde cero, el chart, las mismas pruebas de punta a punta, cero reinicios y la memoria de cada contenedor |
| `carga.yml` | a mano | los escenarios de k6 (barrido, constante, pico, cuenta caliente), con variantes para comparar |
| `grafana-capturas.yml` | a mano | capturas del dashboard con tráfico, para el README |

**Por qué en Actions y no en la máquina de desarrollo.** La máquina tiene 7,4 GB de RAM y Docker Desktop recibe 3,5 GB. Con Keycloak,
el stack usa unos 2,5–2,9 GB, y con todo apagado quedaban 610 MB libres: Windows paginaba la VM de Docker y las mediciones de carga no
se podían comparar. Desde P3, las verificaciones de seguridad y de Kubernetes corren solo en Actions, y en la máquina de desarrollo no
se levanta nada sin necesidad.

**Preguntas de entrevista.**
1. *¿Qué te asegura una corrida en verde de la CI?*
   Que desde el código del commit se compilan los dos servicios, pasan las 124 pruebas contra bases y broker reales, el stack completo
   arranca, un pago de punta a punta funciona con tokens reales y deja su traza, y el rendimiento no empeoró de forma grosera. Y lo
   mismo en Kubernetes, en `k8s.yml`.
2. *¿Por qué las pruebas de carga largas no corren en cada push?*
   Porque duran de 10 a 60 minutos y su resultado depende del procesador que toque. En cada push corre un umbral corto que solo detecta
   regresiones grandes; las mediciones van a mano, comparando corridas del mismo job.
3. *¿Cómo sacaste la captura del dashboard con carga sin tu máquina?*
   Un workflow manual (`grafana-capturas.yml`) levanta el stack, corre un barrido de k6 y saca tres capturas de Grafana (antes,
   durante y después de la carga) con el Chrome sin interfaz que trae el runner, todas con el mismo rango de tiempo fijo. Antes de
   cada captura comprueba que Grafana responda: el script de carga recrea Tempo, y Compose detiene a Grafana porque depende de él.
4. *¿Qué no prueba la CI?*
   Un clúster de varios nodos, alta disponibilidad, tráfico real ni una red entre máquinas: k6 comparte la máquina con lo que mide, y kind
   es un solo nodo. Está escrito en "Límites".

---

## Piezas complementarias

- **Libro mayor de doble entrada** (`domain/LedgerEntry.java`, tabla `ledger_entries`): cada pago escribe un débito y un crédito; una
  reversión escribe dos asientos nuevos. Invariante: por pago, `SUM(CREDIT) − SUM(DEBIT) = 0` (verificado en las pruebas con SQL).
- **Máquina de estados** (`domain/PaymentStatus.java`): `PENDING → CONFIRMED | FAILED`; los dos últimos son terminales.
- **Errores RFC 7807** (`web/ApiExceptionHandler.java`): extiende `ResponseEntityExceptionHandler` para que también los errores propios
  de Spring (JSON ilegible, método no permitido, 415…) salgan como `application/problem+json`. El 500 genérico nunca filtra detalles internos.
- **Montos** (`domain/Money.java`): `long` en centavos, positivo; `Math.addExact` evita el desbordamiento silencioso.

## Cómo estudiarlo (sugerencia)

1. Corré `./mvnw verify` y mirá qué prueba corresponde a cada sección de esta guía.
2. Rompé algo a propósito (quitá `@Lock`, quitá `ON CONFLICT`, cambiá `isEqual` por `equals`, quitá `FOR UPDATE SKIP LOCKED` del relay,
   cambiá `claim(messageId) == 0` en `NotificationService`) y observá qué prueba falla.
3. Explicá en voz alta el recorrido de `POST /payments` desde el controlador hasta el commit, mencionando la transacción y el bloqueo.
4. Seguí un evento de punta a punta: fila del outbox → relay → confirmación del broker → consumidor → notificación. Para cada flecha, respondé: ¿qué pasa si el proceso muere justo aquí?
5. Detené RabbitMQ con `docker compose stop rabbitmq`, creá un pago y mirá `outbox_events` (queda 1 pendiente); iniciá el broker y mirá cómo se entrega.
