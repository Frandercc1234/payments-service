// Barrido de carga: modelo ABIERTO (constant-arrival-rate). k6 lanza N pagos por segundo aunque la API tarde, como
// pasa con clientes reales; un modelo cerrado (N usuarios que esperan la respuesta) bajaría la carga justo cuando el
// sistema se pone lento y escondería el problema.
//
// Primero 90 s de calentamiento (no se cuenta: el JIT todavía está compilando) y después escalones de 60 s.
// Sin umbrales de latencia: es una medición, no una prueba que pasa o falla.
import { pay, randomPair, stageTable, stageMetricThresholds, RUN_ID } from './lib.js';

const WARMUP = { name: 'calentamiento', rate: 5, seconds: 90 };
const RATES = (__ENV.RATES || '10,25,50,75,100').split(',').map(Number);
const STEP_SECONDS = Number(__ENV.STEP_SECONDS || 60);
const PAUSE_SECONDS = 10;   // entre escalones: que la cola del escalón anterior no se mezcle con el siguiente

const STAGES = RATES.map((rate) => ({ name: `r${rate}`, rate, seconds: STEP_SECONDS }));

function scenario(stage, startSeconds) {
  return {
    executor: 'constant-arrival-rate',
    rate: stage.rate,
    timeUnit: '1s',
    duration: `${stage.seconds}s`,
    startTime: `${startSeconds}s`,
    preAllocatedVUs: Math.max(10, stage.rate),
    maxVUs: Math.max(50, stage.rate * 4),
    tags: { stage: stage.name },
    exec: 'payment',
  };
}

const scenarios = { [WARMUP.name]: scenario(WARMUP, 0) };
let start = WARMUP.seconds + PAUSE_SECONDS;
for (const s of STAGES) {
  scenarios[s.name] = scenario(s, start);
  start += s.seconds + PAUSE_SECONDS;
}

export const options = {
  scenarios,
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
    stdout: `\nBarrido ${RUN_ID}\n${table}\n`,
    [`/results/${RUN_ID}-sweep.md`]: table + '\n',
    [`/results/${RUN_ID}-sweep.json`]: JSON.stringify(data, null, 1),
  };
}
