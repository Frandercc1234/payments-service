// Pico: carga base, un salto brusco a 5 veces esa tasa durante 10 s, y vuelta a la base.
// Lo que interesa no es solo la latencia durante el pico, sino cuánto tarda en volver a la normalidad
// (latencia y eventos pendientes en el outbox) después.
import { pay, randomPair, stageTable, stageMetricThresholds, RUN_ID } from './lib.js';

const BASE = Number(__ENV.BASE_RATE || 10);
const PEAK = BASE * 5;

const STAGES = [
  { name: 'antes', rate: BASE, seconds: 60 },
  { name: 'pico', rate: PEAK, seconds: 10 },
  { name: 'despues', rate: BASE, seconds: 60 },
];

const common = { executor: 'constant-arrival-rate', timeUnit: '1s', exec: 'payment', preAllocatedVUs: 20, maxVUs: 300 };

export const options = {
  scenarios: {
    calentamiento: { ...common, rate: 5, duration: '90s', startTime: '0s', tags: { stage: 'calentamiento' } },
    antes: { ...common, rate: BASE, duration: '60s', startTime: '90s', tags: { stage: 'antes' } },
    pico: { ...common, rate: PEAK, duration: '10s', startTime: '150s', tags: { stage: 'pico' } },
    despues: { ...common, rate: BASE, duration: '60s', startTime: '160s', tags: { stage: 'despues' } },
  },
  thresholds: stageMetricThresholds(STAGES),
  summaryTrendStats: ['p(50)', 'p(95)', 'p(99)', 'max', 'count'],
};

export function payment() {
  const [source, destination] = randomPair();
  pay(source, destination);
}

export function handleSummary(data) {
  const table = stageTable(data, STAGES);
  return {
    stdout: `\nPico ${RUN_ID} (base ${BASE}/s, pico ${PEAK}/s)\n${table}\n`,
    [`/results/${RUN_ID}-spike.md`]: table + '\n',
    [`/results/${RUN_ID}-spike.json`]: JSON.stringify(data, null, 1),
  };
}
