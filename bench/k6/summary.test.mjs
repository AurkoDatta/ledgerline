// Run with: node --test bench/k6/summary.test.mjs
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { parseSteps, settings } from './summary.js';

const FACTS = {
  timestamp: '2026-12-10T09:00:00Z', gitCommit: 'abc1234', hardware: 'Apple M4 Pro, 24 GB',
  cpus: '10', memoryBytes: String(15.6 * 1024 ** 3), apiPool: '32', k6Image: 'grafana/k6:2.4.0',
};

/** A k6 summary with one entry per step: [tps, p99, failedRate, dropped, requests]. */
function summary(...steps) {
  const metrics = {};
  for (const [tps, p99, failed, dropped, requests = 1000] of steps) {
    const tag = `{scenario:rate_${tps}}`;
    metrics[`http_req_duration${tag}`] = { values: { 'p(99)': p99 } };
    metrics[`http_req_failed${tag}`] = { values: { rate: failed } };
    metrics[`dropped_iterations${tag}`] = { values: { count: dropped } };
    metrics[`http_reqs${tag}`] = { values: { count: requests } };
  }
  return { metrics };
}

test('the highest step within both limits is the sustained one', () => {
  const result = settings(summary([100, 5, 0, 0], [200, 9, 0.0005, 0], [300, 80, 0.002, 0]), FACTS, [100, 200, 300]);
  assert.equal(result.sustainedTps, 200);
  assert.equal(result.sustainedP99Ms, 9);
  assert.deepEqual(result.steps[2], { tps: 300, p99Ms: 80, failedRate: 0.002, droppedIterations: 0 });
});

test('one dropped iteration, an error rate of exactly 0.1% or no requests disqualify a step', () => {
  const result = settings(summary([100, 5, 0, 0], [200, 9, 0, 1], [300, 9, 0.001, 0], [400, 0, 0, 0, 0]), FACTS,
    [100, 200, 300, 400]);
  assert.equal(result.sustainedTps, 100);
});

test('with no qualifying step the sustained figures are null', () => {
  const result = settings(summary([100, 5, 0.5, 0]), FACTS, [100]);
  assert.equal(result.sustainedTps, null);
  assert.equal(result.sustainedP99Ms, null);
});

test('records the machine and settings beside the numbers', () => {
  const result = settings(summary([100, 5, 0, 0]), FACTS, [100]);
  assert.deepEqual(result.dockerVm, { cpus: 10, memoryGiB: 16 });
  assert.equal(result.apiPool, 32);
  assert.equal(result.hardware, 'Apple M4 Pro, 24 GB');
  assert.deepEqual(Object.keys(result), [...Object.keys(result)].sort());
});

test('a step missing from the summary is an error, not a zero', () => {
  assert.throws(() => settings(summary([100, 5, 0, 0]), FACTS, [100, 200]), /rate_200/);
});

test('steps are whole positive rates in rising order', () => {
  assert.deepEqual(parseSteps('250 500 750'), [250, 500, 750]);
  for (const bad of ['', '0', '500 250', '250 250', 'fast', '1.5']) {
    assert.throws(() => parseSteps(bad), /steps/, bad);
  }
});
