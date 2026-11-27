-- Contexto de la traza (W3C traceparent) de la petición que creó el evento.
-- El relay publica más tarde y desde otro proceso: sin esta columna la traza se cortaría en el outbox.
-- Formato: 00-<trace-id 32 hex>-<span-id 16 hex>-<flags 2 hex> = 55 caracteres. NULL si no había traza activa.
ALTER TABLE outbox_events ADD COLUMN trace_parent VARCHAR(55);
