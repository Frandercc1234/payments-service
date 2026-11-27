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
