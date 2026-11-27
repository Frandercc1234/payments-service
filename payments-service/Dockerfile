# ---- Etapa 1: compilar (imagen con JDK + Maven wrapper) ----
FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /workspace

# Primero solo lo necesario para resolver dependencias: Docker cachea esta capa y, mientras el pom
# no cambie, no vuelve a descargar medio internet en cada build.
COPY .mvn .mvn
COPY mvnw pom.xml ./
# Reintentos: la primera llamada a mvnw descarga Maven y las dependencias; un 404/timeout pasajero del
# servidor de descargas no debe tumbar el build. Pausa creciente entre intentos (5 s, 10 s, ... 25 s).
RUN chmod +x mvnw && \
    for i in 1 2 3 4 5; do \
      ./mvnw -B -q dependency:go-offline && exit 0; \
      echo "Descarga fallida (intento $i de 5), reintentando..." >&2; \
      sleep $((i * 5)); \
    done; \
    exit 1

COPY src src
# Las pruebas corren en CI (necesitan Docker para Testcontainers, que no existe dentro de este build).
RUN ./mvnw -B -q -DskipTests package && mv target/payments-service-*.jar target/app.jar

# ---- Etapa 2: ejecutar (solo JRE, sin compilador ni código fuente) ----
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

# No correr como root: si alguien explota la app, no tiene privilegios sobre el contenedor.
RUN addgroup -S app && adduser -S app -G app
USER app

COPY --from=build /workspace/target/app.jar app.jar

# Agente Java de OpenTelemetry: instrumenta Spring MVC, JDBC y RabbitMQ sin tocar el código y propaga el
# contexto de la traza entre servicios. Versión fija y suma de verificación: el build falla si el archivo cambia.
ADD --chmod=644 --checksum=sha256:da44154cea128257779c8a782b9651fd7c0c6aa177cd3810f9a867ac8509555d     https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v2.34.0/opentelemetry-javaagent.jar     /app/opentelemetry-javaagent.jar

EXPOSE 8080
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -javaagent:/app/opentelemetry-javaagent.jar"
# Sin exportador por defecto: la imagen corre igual sin Tempo. Docker Compose (o Kubernetes) activa el envío.
ENV OTEL_TRACES_EXPORTER=none     OTEL_METRICS_EXPORTER=none     OTEL_LOGS_EXPORTER=none
ENTRYPOINT ["java", "-jar", "app.jar"]
