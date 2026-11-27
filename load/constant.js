// Carga constante (modelo abierto): calentamiento corto y después una tasa fija durante un tiempo fijo.
// Es el escenario con UMBRAL: si se define THRESHOLD_P95_MS, la corrida falla cuando la p95 del tramo medido lo supera
// o cuando falla cualquier pago. Lo usan la CI (corta) y el workflow de carga.
//
// Variables: RATE (pagos/s, 25), SECONDS (tramo medido, 120), WARMUP_SECONDS (30), THRESHOLD_P95_MS (sin umbral si falta).
import { pay, randomPair, stageTable, stageMetricThresholds, RUN_ID } from './lib.js';

const RATE = Number(__ENV.RATE || 25);
const SECONDS = Number(__ENV.SECONDS || 120);
const WARMUP = Number(__ENV.WARMUP_SECONDS || 30);
const LIMIT = __ENV.THRESHOLD_P95_MS;

const STAGES = [{ name: 'constante', rate: RATE, seconds: SECONDS }];
const common = { executor: 'constant-arrival-rate', timeUnit: '1s', exec: 'payment' };

const thresholds = stageMetricThresholds(STAGES);
if (LIMIT) {
  // El umbral se aplica SOLO al tramo medido: el calentamiento (JIT compilando) no cuenta.
  thresholds['http_req_duration{stage:constante}'] = [`p(95)<${LIMIT}`];
  thresholds['http_req_failed{stage:constante}'] = ['rate==0'];
}

export const options = {
  scenarios: {
    calentamiento: { ...common, rate: 5, duration: `${WARMUP}s`, startTime: '0s', preAllocatedVUs: 10, maxVUs: 50,
      tags: { stage: 'calentamiento' } },
    constante: { ...common, rate: RATE, duration: `${SECONDS}s`, startTime: `${WARMUP}s`,
      preAllocatedVUs: Math.max(10, RATE), maxVUs: Math.max(50, RATE * 4), tags: { stage: 'constante' } },
  },
  thresholds,
  summaryTrendStats: ['p(50)', 'p(95)', 'p(99)', 'max', 'count'],
};

export function payment() {
  const [source, destination] = randomPair();
  pay(source, destination);
}

export function handleSummary(data) {
  const table = stageTable(data, STAGES);
  const verdict = LIMIT ? `\nUmbral: p95 < ${LIMIT} ms y 0 % de errores en el tramo medido.\n` : '';
  return {
    stdout: `\nCarga constante ${RUN_ID} (${RATE} pagos/s, ${SECONDS} s, calentamiento ${WARMUP} s)\n${table}\n${verdict}`,
    [`/results/${RUN_ID}-constant.md`]: table + '\n' + verdict,
    [`/results/${RUN_ID}-constant.json`]: JSON.stringify(data, null, 1),
  };
}
