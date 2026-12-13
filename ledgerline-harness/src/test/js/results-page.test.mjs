// Run with: node --test ledgerline-harness/src/test/js/results-page.test.mjs
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import vm from 'node:vm';

const APP = readFileSync(fileURLToPath(new URL('../../../../docs/app.js', import.meta.url)), 'utf8');

/** Just enough of an element for app.js to fill: children, attributes and their text. */
function node() {
  const element = {
    children: [], hidden: false, open: false,
    classList: { remove() {} },
    setAttribute() {},
    addEventListener() {},
    append(...children) { element.children.push(...children); },
    replaceChildren(...children) { element.children = children; },
    set textContent(value) { element.children = [value]; },
    get textContent() {
      return element.children.map((c) => (typeof c === 'string' ? c : c.textContent)).join('');
    },
  };
  return element;
}

/** Renders the page from the given results and returns the text of an element by id. */
async function render(data) {
  const byId = new Map();
  const element = (id) => {
    if (!byId.has(id)) byId.set(id, node());
    return byId.get(id);
  };
  vm.runInNewContext(APP, {
    document: {
      createElement: node, createElementNS: node, getElementById: element, querySelectorAll: () => [],
    },
    addEventListener() {},
    console: { error(...args) { throw new Error(args.join(' ')); } },
    fetch: async () => ({ ok: true, json: async () => data }),
  });
  await new Promise(setImmediate);
  return (id) => element(id).textContent;
}

const run = (changes) => ({
  runId: 'r', link: 'https://github.com/x', startedAt: '2026-12-13T00:00:00Z', outcome: 'PASS', faults: {},
  transfers: 1, violations: 0, ops: { info: 0 }, mutation: null, seed: 1, ...changes,
});

const results = (changes) => ({
  generatedAt: '2026-12-13T00:00:00Z', resultsCommit: 'abc1234', bench: [], faultsByKind: {},
  headline: { passRuns: 1, failRuns: 0, inconclusiveRuns: 0, violations: 0, transfers: 1 },
  ops: { invoked: 1, ok: 1, fail: 0, info: 0 },
  keys: { unsettled: 0, applied: 0, notApplied: 0 },
  mutation: { runs: 0, detected: 0, byKind: {}, inconclusive: [] },
  runs: [run()], ...changes,
});

const keys = (n) => results({ keys: { unsettled: n, applied: n, notApplied: 0 } });

test('one indefinite key reads in the singular', async () => {
  const text = await render(keys(1));
  assert.match(text('keys-lead'), / There was 1 such key, and it resolved to exactly one outcome\.$/);
});

test('several indefinite keys read in the plural', async () => {
  const text = await render(keys(2));
  assert.match(text('keys-lead'), / All 2 resolved to exactly one outcome\.$/);
});

test('mutation runs that all ended inconclusive are not shown as 0 of 0', async () => {
  const open = run({
    outcome: 'INCONCLUSIVE', inconclusiveReason: 'drain-timeout', mutation: 'skip-inbox', mutationDetected: null,
  });
  const text = await render(results({
    runs: [run(), open],
    mutation: { runs: 0, detected: 0, byKind: { 'skip-inbox': {} }, inconclusive: [open] },
  }));
  assert.match(text('basis'), /ran 1 time, and none reached a verdict \(note 5\)\./);
  assert.doesNotMatch(text('basis') + text('mutation-rows'), /0 of 0/);
});

test('with no mutation runs the page says nothing about catching them', async () => {
  const text = await render(results());
  assert.doesNotMatch(text('basis'), /switched off|0 of 0/);
});
