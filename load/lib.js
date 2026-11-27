// Piezas comunes de los escenarios de carga. Las cuentas las siembra load/reset.sql con UUID fijos, así que cada corrida
// arranca del mismo estado de datos y los scripts no necesitan crear nada antes de medir.
import http from 'k6/http';
import { check } from 'k6';
import exec from 'k6/execution';

export const API = __ENV.API || 'http://api:8080';
export const RUN_ID = __ENV.RUN_ID || `${Date.now()}`;

// load/reset.sql: cuentas 1..50 son origen, 51..100 destino, 999 es la cuenta "caliente". Todas con saldo de sobra.
export const accountId = (n) => `00000000-0000-0000-0000-${String(n).padStart(12, '0')}`;
export const HOT_ACCOUNT = accountId(999);

const HEADERS = { 'Content-Type': 'application/json' };

/**
 * Un pago con su propia Idempotency-Key (única por corrida, escenario, VU e iteración): si se repitiera, la API
 * devolvería la respuesta guardada sin escribir nada y la medición quedaría inflada.
 */
export function pay(source, destination, tags = {}) {
  const key = `${RUN_ID}-${exec.scenario.name}-${exec.vu.idInTest}-${exec.vu.iterationInScenario}`;
  const body = JSON.stringify({ sourceAccountId: source, destinationAccountId: destination, amount: 100, currency: 'CRC' });
  const res = http.post(`${API}/payments`, body, {
    headers: { ...HEADERS, 'Idempotency-Key': key },
    tags: { name: 'POST /payments', ...tags },
  });
  check(res, { 'pago creado (201)': (r) => r.status === 201 });
  return res;
}

/** Origen y destino al azar entre las cuentas sembradas (nunca la misma). */
export function randomPair() {
  const source = 1 + Math.floor(Math.random() * 50);
  const destination = 51 + Math.floor(Math.random() * 50);
  return [accountId(source), accountId(destination)];
}

const fmt = (v) => (v === undefined || v === null ? '-' : Number(v).toFixed(1));

/**
 * Tabla por tramo a partir de las submétricas {stage:x}. k6 solo calcula una submétrica si un umbral la nombra,
 * por eso cada escenario declara umbrales "que siempre pasan" (p(95)>=0): no son límites, son la forma de pedir el dato.
 */
export function stageTable(data, stages) {
  const rows = ['| Tramo | Objetivo (pagos/s) | Logrado (pagos/s) | p50 (ms) | p95 (ms) | p99 (ms) | máx (ms) | Errores | Iteraciones no lanzadas |',
    '|---|---:|---:|---:|---:|---:|---:|---:|---:|'];
  for (const s of stages) {
    const d = data.metrics[`http_req_duration{stage:${s.name}}`];
    const reqs = data.metrics[`http_reqs{stage:${s.name}}`];
    const failed = data.metrics[`http_req_failed{stage:${s.name}}`];
    const dropped = data.metrics[`dropped_iterations{scenario:${s.name}}`];
    const count = reqs ? reqs.values.count : 0;
    rows.push(`| ${s.name} | ${s.rate ?? '-'} | ${fmt(count / s.seconds)} | ${fmt(d?.values['p(50)'])} | ${fmt(d?.values['p(95)'])} | ${fmt(d?.values['p(99)'])} | ${fmt(d?.values.max)} | ${failed ? failed.values.passes : 0} de ${count} | ${dropped ? dropped.values.count : 0} |`);
  }
  return rows.join('\n');
}

/** Umbrales que siempre pasan, solo para que k6 calcule las submétricas de cada tramo. */
export function stageMetricThresholds(stages) {
  const t = {};
  for (const s of stages) {
    t[`http_req_duration{stage:${s.name}}`] = ['p(95)>=0'];
    t[`http_reqs{stage:${s.name}}`] = ['count>=0'];
    t[`http_req_failed{stage:${s.name}}`] = ['rate>=0'];
    t[`dropped_iterations{scenario:${s.name}}`] = ['count>=0'];
  }
  return t;
}
