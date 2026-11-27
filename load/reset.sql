-- Estado de datos idéntico al empezar cada corrida de carga: tablas vacías y las mismas cuentas con UUID fijos.
-- Sin esto la tabla crece de corrida en corrida (índices más grandes, más páginas) y las comparaciones no valen.
-- Se ejecuta contra la base "payments". ¡Borra todos los datos! Solo para el entorno local de pruebas de carga.
TRUNCATE outbox_events, ledger_entries, idempotency_keys, webhook_events, payments, accounts;

-- 1..50: cuentas de origen. 51..100: destino. 999: la cuenta "caliente" del escenario de concurrencia.
-- Saldo de 10^15 centavos: imposible agotarlo en una corrida, así que no aparecen 422 por falta de saldo.
INSERT INTO accounts (id, owner_name, currency, balance, created_at)
SELECT ('00000000-0000-0000-0000-' || lpad(n::text, 12, '0'))::uuid, 'carga-' || n, 'CRC', 1000000000000000, now()
FROM (SELECT generate_series(1, 100) AS n UNION ALL SELECT 999) AS numbers;

VACUUM ANALYZE;
