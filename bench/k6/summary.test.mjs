// Run with: node --test bench/k6/summary.test.mjs
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { parseSeconds, parseSteps, settings, vus } from './summary.js';

const FACTS = {
  timestamp: '2026-12-10T09:00:00Z', gitCommit: 'abc1234', hardware: 'Apple M4 Pro, 24 GB',
  cpus: '10', memoryBytes: String(15.6 * 1024 ** 3), apiPool: '32', k6Image: 'grafana/k6:2.4.0',
};

const SECONDS = 20;
const WARM_UP = 15;

function put(metrics, scenario, p99, failed, dropped, requests) {
  const tag = `{scenario:${scenario}}`;
  metrics[`http_req_duration${tag}`] = { values: { 'p(99)': p99 } };
  metrics[`http_req_failed${tag}`] = { values: { rate: failed } };
  metrics[`dropped_iterations${tag}`] = { values: { count: dropped } };
  metrics[`http_reqs${tag}`] = { values: { count: requests } };
}

/**
 * A k6 summary with one entry per step: [tps, p99, failedRate, dropped, requests, warmUp], full length by
 * default; warmUp is [p99, failedRate, dropped] for the step's warm-up scenario, clean by default.
 */
function summary(...steps) {
  const metrics = {};
  for (const [tps, p99, failed, dropped, requests = tps * SECONDS + 1, warmUp = [1, 0, 0]] of steps) {
    put(metrics, `rate_${tps}`, p99, failed, dropped, requests);
    put(metrics, `rate_${tps}_warmup`, ...warmUp, tps * WARM_UP);
  }
  return { metrics };
}

const run = (data, steps) => settings(data, FACTS, steps, SECONDS, WARM_UP);

test('the highest step within both limits is the sustained one', () => {
  const result = run(summary([100, 5, 0, 0], [200, 9, 0.0005, 0], [300, 80, 0.002, 0]), [100, 200, 300]);
  assert.equal(result.sustainedTps, 200);
  assert.equal(result.sustainedP99Ms, 9);
  assert.deepEqual(result.steps[2], {
    tps: 300, p99Ms: 80, failedRate: 0.002, droppedIterations: 0,
    warmUp: { p99Ms: 1, failedRate: 0, droppedIterations: 0 },
  });
});

test('one dropped iteration, an error rate of exactly 0.1% or no requests disqualify a step', () => {
  const result = run(summary([100, 5, 0, 0], [200, 9, 0, 1], [300, 9, 0.001, 0], [400, 0, 0, 0, 0]),
    [100, 200, 300, 400]);
  assert.equal(result.sustainedTps, 100);
});

test('with no qualifying step the sustained figures are null', () => {
  const result = run(summary([100, 5, 0.5, 0]), [100]);
  assert.equal(result.sustainedTps, null);
  assert.equal(result.sustainedP99Ms, null);
});

test('records the machine and settings beside the numbers', () => {
  const result = run(summary([100, 5, 0, 0]), [100]);
  assert.deepEqual(result.dockerVm, { cpus: 10, memoryGiB: 16 });
  assert.equal(result.apiPool, 32);
  assert.equal(result.hardware, 'Apple M4 Pro, 24 GB');
  assert.deepEqual(Object.keys(result), [...Object.keys(result)].sort());
});

test('a step cut short is not sustained, however clean the requests it did send', () => {
  const result = run(summary([50, 5, 0, 0], [100, 5, 0, 0, 997], [150, 0, 0, 0, 0]), [50, 100, 150]);
  assert.equal(result.sustainedTps, 50);
});

test('the last tick or so lost to timer jitter still counts, anything over 0.1% short does not', () => {
  const sent = (requests) => run(summary([1500, 5, 0, 0, requests]), [1500]).sustainedTps;
  assert.equal(sent(29999), 1500);
  assert.equal(sent(29970), 1500);
  assert.equal(sent(29969), null);
});

test('a step missing from the summary is an error, not a zero', () => {
  assert.throws(() => run(summary([100, 5, 0, 0]), [100, 200]), /rate_200/);
});

test('the step length is a whole positive number of seconds', () => {
  assert.equal(parseSeconds('300'), 300);
  for (const bad of ['', '0', '-5', '1.5', '5m', undefined]) {
    assert.throws(() => parseSeconds(bad), /seconds/, String(bad));
  }
});

test('steps are whole positive rates in rising order', () => {
  assert.deepEqual(parseSteps('250 500 750'), [250, 500, 750]);
  for (const bad of ['', '0', '500 250', '250 250', 'fast', '1.5']) {
    assert.throws(() => parseSteps(bad), /steps/, bad);
  }
});

test('drops and errors in a warm-up are reported and do not count against the step', () => {
  const result = run(summary([1000, 40, 0, 0, undefined, [900, 0.02, 143]]), [1000]);
  assert.equal(result.sustainedTps, 1000);
  assert.deepEqual(result.steps[0].warmUp, { p99Ms: 900, failedRate: 0.02, droppedIterations: 143 });
});

test('one drop in the measured part still disqualifies the step, warm-up or not', () => {
  assert.equal(run(summary([1000, 40, 0, 1]), [1000]).sustainedTps, null);
});

test('records the warm-up length', () => {
  assert.equal(run(summary([100, 5, 0, 0]), [100]).warmUpSeconds, WARM_UP);
});

test('a step whose warm-up is missing from the summary is an error', () => {
  const data = summary([100, 5, 0, 0]);
  delete data.metrics['dropped_iterations{scenario:rate_100_warmup}'];
  assert.throws(() => run(data, [100]), /rate_100_warmup/);
});

test('each step pre-allocates half a second of requests and may grow to a full second', () => {
  assert.deepEqual(vus(1000), { preAllocatedVUs: 500, maxVUs: 1000 });
  assert.deepEqual(vus(2000), { preAllocatedVUs: 1000, maxVUs: 2000 });
  assert.deepEqual(vus(20), { preAllocatedVUs: 50, maxVUs: 100 });
});

test('VUs are capped at 2000 pre-allocated and 2500 in all, whatever the rate', () => {
  assert.deepEqual(vus(4000), { preAllocatedVUs: 2000, maxVUs: 2500 });
  assert.deepEqual(vus(5000), { preAllocatedVUs: 2000, maxVUs: 2500 });
  assert.deepEqual(vus(100000), { preAllocatedVUs: 2000, maxVUs: 2500 });
  for (let tps = 1; tps <= 20000; tps += 37) {
    const { preAllocatedVUs, maxVUs } = vus(tps);
    assert.ok(preAllocatedVUs <= maxVUs && maxVUs <= 2500 && preAllocatedVUs <= 2000, `rate ${tps}`);
  }
});
