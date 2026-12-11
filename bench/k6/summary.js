// Turns a k6 end-of-test summary into settings.json. Pure, so node can test it.

const MAX_FAILED_RATE = 0.001;
// k6 can lose the final tick or two of a step to timer jitter without counting them as dropped.
const MAX_SHORT_SHARE = 0.001;

export const stepName = (tps) => `rate_${tps}`;

export function parseSteps(text) {
  const steps = String(text ?? '').trim().split(/\s+/).map(Number);
  const rising = steps.every((tps, i) => Number.isInteger(tps) && tps > 0 && (i === 0 || tps > steps[i - 1]));
  if (!rising) {
    throw new Error(`steps must be whole transfers per second in rising order, got "${text}"`);
  }
  return steps;
}

export function parseSeconds(text) {
  const seconds = Number(text);
  if (!Number.isInteger(seconds) || seconds <= 0) {
    throw new Error(`the step length must be whole seconds, got "${text}"`);
  }
  return seconds;
}

const ranFullLength = (requests, scheduled) => requests >= scheduled - Math.floor(scheduled * MAX_SHORT_SHARE);

function value(data, metric, tps, name) {
  const key = `${metric}{scenario:${stepName(tps)}}`;
  const found = data.metrics[key]?.values?.[name];
  if (found === undefined) {
    throw new Error(`the k6 summary has no ${name} for ${key}`);
  }
  return found;
}

export function settings(data, facts, steps, stepSeconds) {
  const measured = steps.map((tps) => ({
    step: {
      tps,
      p99Ms: Math.round(value(data, 'http_req_duration', tps, 'p(99)') * 10) / 10,
      failedRate: value(data, 'http_req_failed', tps, 'rate'),
      droppedIterations: value(data, 'dropped_iterations', tps, 'count'),
    },
    requests: value(data, 'http_reqs', tps, 'count'),
  }));
  // Sustained: the highest step that ran its full length, with an error rate below 0.1% and no dropped
  // iterations. A step that was cut short sends fewer requests and so never counts.
  const sustained = measured
    .filter(({ step, requests }) => ranFullLength(requests, step.tps * stepSeconds)
      && step.failedRate < MAX_FAILED_RATE && step.droppedIterations === 0)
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
