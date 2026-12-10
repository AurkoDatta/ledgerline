// Turns a k6 end-of-test summary into settings.json. Pure, so node can test it.

const MAX_FAILED_RATE = 0.001;

export const stepName = (tps) => `rate_${tps}`;

export function parseSteps(text) {
  const steps = String(text ?? '').trim().split(/\s+/).map(Number);
  const rising = steps.every((tps, i) => Number.isInteger(tps) && tps > 0 && (i === 0 || tps > steps[i - 1]));
  if (!rising) {
    throw new Error(`steps must be whole transfers per second in rising order, got "${text}"`);
  }
  return steps;
}

function value(data, metric, tps, name) {
  const key = `${metric}{scenario:${stepName(tps)}}`;
  const found = data.metrics[key]?.values?.[name];
  if (found === undefined) {
    throw new Error(`the k6 summary has no ${name} for ${key}`);
  }
  return found;
}

export function settings(data, facts, steps) {
  const measured = steps.map((tps) => ({
    step: {
      tps,
      p99Ms: Math.round(value(data, 'http_req_duration', tps, 'p(99)') * 10) / 10,
      failedRate: value(data, 'http_req_failed', tps, 'rate'),
      droppedIterations: value(data, 'dropped_iterations', tps, 'count'),
    },
    requests: value(data, 'http_reqs', tps, 'count'),
  }));
  // Sustained: the highest step with an error rate below 0.1% and no dropped iterations.
  const sustained = measured
    .filter(({ step, requests }) => requests > 0 && step.failedRate < MAX_FAILED_RATE && step.droppedIterations === 0)
    .map(({ step }) => step)
    .at(-1);
  // Keys in alphabetical order, like every other result file.
  return {
    apiPool: Number(facts.apiPool),
    dockerVm: { cpus: Number(facts.cpus), memoryGiB: Math.round(Number(facts.memoryBytes) / 1024 ** 3) },
    gitCommit: facts.gitCommit,
    hardware: facts.hardware,
    k6Image: facts.k6Image,
    steps: measured.map(({ step }) => step),
    sustainedP99Ms: sustained ? sustained.p99Ms : null,
    sustainedTps: sustained ? sustained.tps : null,
    timestamp: facts.timestamp,
  };
}
