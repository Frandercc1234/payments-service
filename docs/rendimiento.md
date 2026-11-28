# Rendimiento: pruebas de carga con k6

> Documento en construcción durante la fase P2. Las tablas de resultados se completan con las corridas.

## Máquina y condiciones

Todo corre en **una sola máquina de desarrollo**: Windows 11, AMD Ryzen 5 4500U (6 núcleos, 6 hilos), 7,4 GB de RAM,
Docker Desktop sobre WSL2 con 3,5 GB y 6 CPU.

**k6 comparte la máquina con el sistema que mide.** El generador de carga corre en un contenedor en la misma VM que la API,
PostgreSQL y RabbitMQ, así que les quita CPU (entre 0,2 y 2 núcleos en los escalones altos) y los números son más pesimistas
que con un generador en otra máquina. Lo que sí es comparable es una corrida contra otra hecha en las mismas condiciones.

Condiciones de cada corrida (`scripts/load-test.sh`):

- **Mismo estado de datos:** tablas vacías y las mismas 101 cuentas con UUID fijos (`load/reset.sql`), con saldo de sobra para que no
  aparezcan rechazos por falta de saldo. La cola de RabbitMQ se vacía.
- **JVM nuevas:** se reinician la API, el relay y el servicio de notificaciones, y los primeros 90 s de carga baja (5 pagos/s) son de
  calentamiento y no se cuentan, para que el JIT no ensucie los primeros números.
- **Cada pago con su propia `Idempotency-Key`**, así la idempotencia nunca devuelve una respuesta guardada sin escribir.
- **Grafana apagada mientras se mide:** solo dibuja; las trazas van a Tempo y las métricas a Prometheus, que siguen encendidos.
- **Windows con al menos 2 GB libres:** con menos, Windows comprime y pagina la memoria de la VM de Docker y aparecen trabones de
  segundos que ningún contenedor registra. El script no arranca por debajo de ese mínimo y guarda la memoria de Windows al principio y al final.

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

Visibilidad: Prometheus lee `/metrics` de Tempo; si Tempo se cuelga, `up{job="tempo"}` queda en 0. Lo muestra el panel "Tempo arriba" y lo
comprueban la CI (después de la prueba de humo) y el final del workflow de carga (`scripts/check-tempo-up.sh`). Se descartó meter un binario
estático (busybox) en la imagen de Tempo para un healthcheck de Compose: suma una herramienta y una imagen propia que mantener; en
Kubernetes (P4) la sonda HTTP a `/ready` no necesita ningún binario.

## Señales extra durante las mediciones (override de carga)

Desde la ronda de cinco barridos, el workflow de carga usa `load/compose.carga.yml`: log de GC y safepoints de la API, métricas propias del
agente (spans descartados y exportados) y Prometheus leyendo la API, el agente y Tempo cada 1 s. No cambia ningún límite, pero agrega un
poco de trabajo a las JVM y a Prometheus: las corridas con override no son exactamente las mismas condiciones que las de la primera ronda.
