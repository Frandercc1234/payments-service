{{/*
enableServiceLinks: false en todos los pods. Por defecto Kubernetes inyecta una variable por cada Service del
namespace, como RABBITMQ_PORT=tcp://10.96.3.158:5672. Spring lee ${RABBITMQ_PORT} como el puerto del broker y no
arranca ("Could not bind properties to RabbitProperties"): pasó en la primera corrida de k8s.yml. Los servicios se
encuentran por DNS (rabbitmq, postgres, keycloak...), así que esas variables no hacen falta.
*/}}

{{/* Etiquetas comunes y selector de cada componente. */}}
{{- define "payments.labels" -}}
app.kubernetes.io/name: {{ .name }}
app.kubernetes.io/part-of: payments
app.kubernetes.io/managed-by: Helm
{{- end -}}

{{- define "payments.selector" -}}
app.kubernetes.io/name: {{ .name }}
{{- end -}}

{{/* Variables del agente de OpenTelemetry: las mismas que el ancla x-otel de docker-compose.yml. */}}
{{- define "payments.otelEnv" -}}
- name: OTEL_TRACES_EXPORTER
  value: otlp
- name: OTEL_EXPORTER_OTLP_ENDPOINT
  value: http://tempo:4318
- name: OTEL_EXPORTER_OTLP_PROTOCOL
  value: http/protobuf
- name: OTEL_INSTRUMENTATION_SPRING_DATA_ENABLED
  value: "false"
- name: OTEL_INSTRUMENTATION_HIBERNATE_ENABLED
  value: "false"
{{- end -}}

{{/* OAuth2: claves de Keycloak por la red del clúster, emisor fijo (el mismo que en Compose). */}}
{{- define "payments.jwtEnv" -}}
- name: JWT_JWK_SET_URI
  value: http://keycloak:8080/realms/payments/protocol/openid-connect/certs
- name: JWT_ISSUER
  value: {{ .Values.keycloak.hostname }}/realms/payments
{{- end -}}

{{/*
Espera a PostgreSQL antes de arrancar la JVM: Flyway corre al iniciar y, sin base, Spring termina con error y
Kubernetes reintentaría con esperas cada vez más largas (CrashLoopBackOff). Usa la imagen de PostgreSQL, que ya está
en el nodo y trae pg_isready.
*/}}
{{- define "payments.waitForPostgres" -}}
- name: wait-for-postgres
  image: {{ .Values.images.postgres }}
  imagePullPolicy: {{ .Values.pullPolicy }}
  command: ["sh", "-c", "until pg_isready -h postgres -p 5432 -q; do echo 'esperando a PostgreSQL'; sleep 2; done"]
  resources:
    requests: { cpu: 10m, memory: 16Mi }
    limits: { memory: 64Mi }
{{- end -}}

{{/* Sondas HTTP de Spring Boot (Actuator). La de arranque da hasta 5 minutos; liveness y readiness empiezan después. */}}
{{- define "payments.springProbes" -}}
startupProbe:
  httpGet: { path: /actuator/health/liveness, port: http }
  periodSeconds: 5
  failureThreshold: 60
livenessProbe:
  httpGet: { path: /actuator/health/liveness, port: http }
  periodSeconds: 10
  timeoutSeconds: 3
  failureThreshold: 3
readinessProbe:
  httpGet: { path: /actuator/health/readiness, port: http }
  periodSeconds: 5
  timeoutSeconds: 3
  failureThreshold: 3
{{- end -}}

{{- define "payments.required" -}}
{{- required (printf "Falta el archivo %s: pasalo con --set-file (ver scripts/k8s-up.sh)" .key) .value -}}
{{- end -}}
