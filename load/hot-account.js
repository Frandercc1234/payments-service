// Concurrencia sobre la MISMA cuenta de origen. Modelo CERRADO a propósito (constant-vus): N clientes que pagan uno
// tras otro desde la cuenta 999. El bloqueo de fila (SELECT ... FOR UPDATE) los pone en fila: el throughput no puede
// crecer con N y la latencia crece casi lineal (ley de Little: concurrencia = throughput x latencia).
//
// Al final se comprueba la invariante: saldo final = saldo inicial - (pagos aceptados x monto).
import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';
import { API, HOT_ACCOUNT, accountId, bearer, pay, stageTable, stageMetricThresholds, RUN_ID } from './lib.js';

const VUS = (__ENV.VUS || '1,10,30').split(',').map(Number);
const SECONDS = Number(__ENV.STEP_SECONDS || 45);
const AMOUNT = 100;
const accepted = new Counter('pagos_aceptados');

const STAGES = VUS.map((vus) => ({ name: `vus${vus}`, rate: null, seconds: SECONDS, vus }));

const scenarios = {
  calentamiento: { executor: 'constant-arrival-rate', rate: 5, timeUnit: '1s', duration: '60s', startTime: '0s',
    preAllocatedVUs: 10, maxVUs: 20, exec: 'warmup', tags: { stage: 'calentamiento' } },
};
let start = 70;
for (const s of STAGES) {
  scenarios[s.name] = { executor: 'constant-vus', vus: s.vus, duration: `${s.seconds}s`, startTime: `${start}s`,
    exec: 'hotPayment', tags: { stage: s.name } };
  start += s.seconds + 10;
}

export const options = {
  scenarios,
  thresholds: { ...stageMetricThresholds(STAGES), 'checks{invariante:saldo}': ['rate==1'] },
  summaryTrendStats: ['p(50)', 'p(95)', 'p(99)', 'max', 'count'],
};

export function setup() {
  return { initialBalance: http.get(`${API}/accounts/${HOT_ACCOUNT}`, { headers: { Authorization: bearer() } }).json('balance') };
}

export function warmup() {
  pay(accountId(1 + Math.floor(Math.random() * 50)), accountId(51 + Math.floor(Math.random() * 50)));
}

export function hotPayment() {
  const res = pay(HOT_ACCOUNT, accountId(51 + Math.floor(Math.random() * 50)));
  if (res.status === 201) accepted.add(1);
}

export function teardown(data) {
  // Los pagos del calentamiento salen de otras cuentas: la 999 solo la tocan los escenarios calientes.
  const finalBalance = http.get(`${API}/accounts/${HOT_ACCOUNT}`, { headers: { Authorization: bearer() } }).json('balance');
  // El contador no es legible desde teardown; la invariante se valida contra el ledger en scripts/load-test.sh.
  check({ initial: data.initialBalance, final: finalBalance },
    { 'el saldo no aumentó': (v) => v.final <= v.initial }, { invariante: 'saldo' });
  console.log(`saldo inicial ${data.initialBalance}, final ${finalBalance}, gastado ${data.initialBalance - finalBalance} (monto ${AMOUNT} por pago)`);
}

export function handleSummary(data) {
  const table = stageTable(data, STAGES).replace('Objetivo (pagos/s)', 'Usuarios (VUs)');
  const fixed = STAGES.reduce((t, s) => t.replace(`| ${s.name} | - |`, `| ${s.name} | ${s.vus} |`), table);
  const ok = data.metrics.pagos_aceptados ? data.metrics.pagos_aceptados.values.count : 0;
  const text = `${fixed}\n\nPagos aceptados desde la cuenta caliente: ${ok} (x ${AMOUNT} = ${ok * AMOUNT} gastados según k6)\n`;
  return {
    stdout: `\nCuenta caliente ${RUN_ID}\n${text}`,
    [`/results/${RUN_ID}-hot.md`]: text,
    [`/results/${RUN_ID}-hot.json`]: JSON.stringify(data, null, 1),
  };
}
