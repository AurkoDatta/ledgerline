// Fault-free transfer benchmark: one constant-arrival-rate step after another, each after a short
// warm-up at its own rate, no retries, a new idempotency key every time. Run it through scripts/bench.sh.
import http from 'k6/http';
import exec from 'k6/execution';
import { parseSeconds, parseSteps, settings, stepName, vus, warmUpName } from './summary.js';

const BASE_URL = __ENV.BASE_URL;
const STEPS = parseSteps(__ENV.STEPS);
const STEP_SECONDS = parseSeconds(__ENV.STEP_SECONDS);
const PAUSE_SECONDS = 10;
// Each step first runs this long at its rate; its drops and latency are reported apart and never counted.
const WARM_UP_SECONDS = 15;
const ACCOUNTS = 100;
// Large enough that no account can run dry: a rejection would count as a failed request.
const MINTED = 1000000000;
const MAX_AMOUNT = 100;
const TIMEOUT = '10s';

const headers = { 'X-Api-Key': __ENV.API_KEY, 'Content-Type': 'application/json' };
const account = (run, n) => `bench-${run}-${String(n).padStart(3, '0')}`;

function scenarios() {
  const all = {};
  STEPS.forEach((tps, i) => {
    const start = i * (WARM_UP_SECONDS + STEP_SECONDS + PAUSE_SECONDS);
    all[warmUpName(tps)] = {
      executor: 'constant-arrival-rate',
      rate: tps,
      timeUnit: '1s',
      duration: `${WARM_UP_SECONDS}s`,
      startTime: `${start}s`,
      // Ends exactly where the measured part starts, so k6 hands the same VUs on instead of
      // allocating a second set for an overlap.
      gracefulStop: '0s',
      ...vus(tps),
    };
    all[stepName(tps)] = {
      executor: 'constant-arrival-rate',
      rate: tps,
      timeUnit: '1s',
      duration: `${STEP_SECONDS}s`,
      startTime: `${start + WARM_UP_SECONDS}s`,
      // No longer than the pause, so one step's stragglers never run into the next.
      gracefulStop: `${PAUSE_SECONDS}s`,
      ...vus(tps),
    };
  });
  return all;
}

/** Thresholds that always hold: they exist so the summary carries each figure for each step. */
function thresholds() {
  const all = {};
  STEPS.flatMap((tps) => [stepName(tps), warmUpName(tps)]).forEach((scenario) => {
    const tag = `{scenario:${scenario}}`;
    all[`http_req_duration${tag}`] = ['p(99)>=0'];
    all[`http_req_failed${tag}`] = ['rate>=0'];
    all[`dropped_iterations${tag}`] = ['count>=0'];
    all[`http_reqs${tag}`] = ['count>=0'];
  });
  return all;
}

export const options = {
  scenarios: scenarios(),
  thresholds: thresholds(),
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
  setupTimeout: '120s',
};

function transfer(key, debit, credit, amount, statuses) {
  const body = JSON.stringify({ debitAccountId: debit, creditAccountId: credit, amount, currency: 'USD' });
  return http.post(`${BASE_URL}/v1/transfers`, body, {
    headers: { ...headers, 'Idempotency-Key': key },
    timeout: TIMEOUT,
    responseCallback: statuses,
  });
}

function requireStatus(response, wanted, what) {
  if (!wanted.includes(response.status)) {
    throw new Error(`${what} failed with status ${response.status}: ${response.body}`);
  }
}

export function setup() {
  const run = __ENV.RUN_ID;
  const open = (id, allowOverdraft) => requireStatus(
    http.put(`${BASE_URL}/v1/accounts/${id}`, JSON.stringify({ currency: 'USD', allowOverdraft }),
      { headers, timeout: TIMEOUT }), [200, 201], `opening ${id}`);
  const funding = `bench-${run}-funding`;
  open(funding, true);
  for (let n = 1; n <= ACCOUNTS; n++) {
    open(account(run, n), false);
    requireStatus(transfer(`bench-${run}-mint-${n}`, funding, account(run, n), MINTED,
      http.expectedStatuses(201)), [201], `minting into ${account(run, n)}`);
  }
  return { run };
}

export default function ({ run }) {
  const debit = 1 + Math.floor(Math.random() * ACCOUNTS);
  const credit = 1 + ((debit + Math.floor(Math.random() * (ACCOUNTS - 1))) % ACCOUNTS);
  const key = `bench-${run}-${exec.scenario.name}-${exec.scenario.iterationInTest}`;
  transfer(key, account(run, debit), account(run, credit), 1 + Math.floor(Math.random() * MAX_AMOUNT),
    http.expectedStatuses(201));
}

export function handleSummary(data) {
  const result = settings(data, {
    timestamp: __ENV.RUN_TIMESTAMP,
    gitCommit: __ENV.GIT_COMMIT,
    hardware: __ENV.HARDWARE,
    cpus: __ENV.DOCKER_CPUS,
    memoryBytes: __ENV.DOCKER_MEMORY_BYTES,
    apiPool: __ENV.API_POOL,
    k6Image: __ENV.K6_IMAGE,
  }, STEPS, STEP_SECONDS, WARM_UP_SECONDS);
  const json = `${JSON.stringify(result, null, 2)}\n`;
  return {
    '/out/k6-summary.json': `${JSON.stringify(data, null, 2)}\n`,
    '/out/settings.json': json,
    stdout: json,
  };
}
