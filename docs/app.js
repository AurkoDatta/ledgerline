// Renders data/results.json into the page. Text from the file only ever goes in as text nodes.
'use strict';

const RUNS_FOLDER = 'https://github.com/AurkoDatta/ledgerline/tree/main/results/runs';
const README = 'https://github.com/AurkoDatta/ledgerline#readme';
const VISIBLE_RUNS = 10;
const NONE = '–';

const FAULTS = [
  ['KILL', 'Process kill', 'SIGKILL a container, restart it after a delay'],
  ['PAUSE', 'Pause', 'Freeze a container, then resume it'],
  ['LATENCY', 'Added latency', 'Delay traffic on one link'],
  ['TIMEOUT', 'Timeout', 'Hold traffic on a link, then close it'],
  ['RESET_PEER', 'Connection reset', 'Reset connections on a link'],
  ['DOWN', 'Link down', 'Cut a link both ways'],
  ['DUPLICATE_BURST', 'Duplicate burst', 'Re-publish Kafka records twice'],
  ['REORDER_BURST', 'Reorder burst', 'Re-publish Kafka records out of order'],
];
const MUTATIONS = [
  ['skip-idempotency', 'The idempotency key check on transfers'],
  ['skip-inbox', 'The consumer\'s inbox dedupe'],
  ['commit-offset-first', 'Commits the Kafka offset before the effect'],
];
const OPTIONAL_MUTATION = 'commit-offset-first';
const REASONS = {
  'setup': 'setup failed',
  'nemesis': 'fault not applied',
  'drain-timeout': 'drain timeout',
  'history-truncated': 'history truncated',
  'harness-error': 'harness error',
};
const SEEDS_PER_REASON = 3;
const ORDER = { FAIL: 0, INCONCLUSIVE: 1, PASS: 2 };
const MARKS = {
  PASS: ['M1.5 6.5 4.5 9.5 10.5 2.5'],
  FAIL: ['M2.5 2.5 9.5 9.5M9.5 2.5 2.5 9.5'],
  INCONCLUSIVE: ['M3.8 6h4.4'],
};

const count = (value) => (Number.isFinite(value) ? new Intl.NumberFormat('en-US').format(value) : NONE);
// Same rule as the README row: one decimal below 10 ms, whole numbers from 10 ms up.
const latency = (ms) => {
  if (!Number.isFinite(ms)) return NONE;
  const tenths = Math.round(ms * 10) / 10;
  return `${tenths < 10 ? tenths.toFixed(1) : count(Math.round(ms))} ms`;
};
const runs = (n) => `${count(n)} ${n === 1 ? 'run' : 'runs'}`;
const byId = (id) => document.getElementById(id);

/** An element with attributes and children; strings become text nodes. */
function el(tag, attributes = {}, ...children) {
  const node = document.createElement(tag);
  Object.entries(attributes)
    .filter(([, value]) => value !== undefined && value !== null && value !== false)
    .forEach(([name, value]) => node.setAttribute(name, value));
  node.append(...children.filter((child) => child !== null && child !== undefined && child !== ''));
  return node;
}

function svg(className, viewBox, shapes) {
  const ns = 'http://www.w3.org/2000/svg';
  const node = document.createElementNS(ns, 'svg');
  if (className) node.setAttribute('class', className);
  node.setAttribute('viewBox', viewBox);
  node.setAttribute('aria-hidden', 'true');
  shapes.forEach(([tag, attributes]) => {
    const shape = document.createElementNS(ns, tag);
    Object.entries(attributes).forEach(([name, value]) => shape.setAttribute(name, value));
    node.append(shape);
  });
  return node;
}

/** Only web links from the file are followed; anything else is shown as plain text. */
function link(href, text, attributes = {}) {
  const safe = typeof href === 'string' && href.startsWith('https://github.com/');
  return safe ? el('a', { ...attributes, href }, text) : el('span', attributes, text);
}

const fill = (id, ...children) => byId(id).replaceChildren(...children);

function mark(kind, ...label) {
  const shapes = MARKS[kind].map((d) => ['path', { d }]);
  if (kind === 'INCONCLUSIVE') shapes.unshift(['circle', { cx: 6, cy: 6, r: 4.5 }]);
  const modifier = { FAIL: ' fail', INCONCLUSIVE: ' inc', PASS: '' }[kind];
  return el('span', { class: `out${modifier}` }, svg(null, '0 0 12 12', shapes), ...label);
}

function ticked(text, bad = false) {
  const tick = svg('tick', '0 0 10 10', [['path', { d: 'M1 5.5 4 8.5 9 1.5' }]]);
  const anchor = link(RUNS_FOLDER, text, bad ? { class: 'bad' } : {});
  anchor.append(tick);
  return anchor;
}

function findings(data, seeded) {
  const head = data.headline;
  const runsWord = `${count(seeded.length)} seeded ${seeded.length === 1 ? 'run' : 'runs'}`;
  if (head.failRuns > 0 || head.violations > 0) {
    return ['Across ', ticked(runsWord), ', ', ticked(`${count(head.failRuns)} failed`, true), ' the checker, with ',
      ticked(`${count(head.violations)} invariant ${head.violations === 1 ? 'violation' : 'violations'}`, true),
      '. Each failed run is listed first in note 1 and replays from its seed.'];
  }
  if (head.passRuns === 0) {
    return ['Across ', ticked(runsWord), ', none reached a verdict: every one ended inconclusive.'];
  }
  return ['Across ', ticked(runsWord),
    ' with process kills, pauses, network faults and duplicated or reordered messages, the checker found ',
    ticked('0 invariant violations'), ' in ', ticked(`${count(head.transfers)} transfers`),
    ': no money created, lost or posted twice.'];
}

function basis(data) {
  const { inconclusiveRuns: open, failRuns } = data.headline;
  const { runs: tried, detected } = data.mutation;
  const notCounted = (data.mutation.inconclusive ?? []).length;
  const sentences = [
    link(RUNS_FOLDER, runs(open)),
    open === 1
      ? ' ended inconclusive and is excluded from the transfer count; it is listed in note 1 with its reason. '
      : ' ended inconclusive and are excluded from the transfer count; each is listed in note 1 with its reason. ',
    link(RUNS_FOLDER, runs(failRuns)), ' failed.',
  ];
  if (tried === 0 && notCounted > 0) {
    sentences.push(' Builds with idempotency or inbox dedupe switched off ran ',
      el('b', {}, link(RUNS_FOLDER, notCounted === 1 ? '1 time' : `${count(notCounted)} times`)),
      ', and none reached a verdict (note 5).');
  } else if (tried > 0) {
    sentences.push(' Builds with idempotency or inbox dedupe switched off were caught in ',
      el('b', {}, link(RUNS_FOLDER, `${count(detected)} of ${count(tried)}`)),
      tried === 1 ? ' run that reached a verdict' : ' runs that reached a verdict');
    if (detected < tried) {
      sentences.push(' and missed in ', el('b', { class: 'bad' }, count(tried - detected)));
    }
    if (notCounted > 0) {
      sentences.push('; ', el('b', {}, `${count(notCounted)} more`),
        notCounted === 1 ? ' ended inconclusive and is not counted' : ' ended inconclusive and are not counted');
    }
    sentences.push(' (note 5).');
  }
  return sentences;
}

function countRows(data, seeded) {
  const head = data.headline;
  const row = (label, value, bad) => el('tr', {}, el('td', {}, label),
    el('td', { class: bad ? 'fig bad' : 'fig' }, link(RUNS_FOLDER, count(value))));
  return [
    row('Passed', head.passRuns), row('Failed', head.failRuns, head.failRuns > 0),
    row('Inconclusive', head.inconclusiveRuns),
    el('tr', { class: 'total' }, el('td', {}, 'Total seeded runs'), el('td', { class: 'fig' }, count(seeded.length))),
  ];
}

function outcome(run) {
  if (run.outcome === 'INCONCLUSIVE') {
    return mark('INCONCLUSIVE', el('span', {}, 'Inconclusive',
      el('span', { class: 'reason' }, REASONS[run.inconclusiveReason] ?? run.inconclusiveReason ?? NONE)));
  }
  return mark(run.outcome, run.outcome === 'FAIL' ? 'Fail' : 'Pass');
}

function runRow(run) {
  const untrusted = run.outcome === 'INCONCLUSIVE';
  const faults = Object.values(run.faults).reduce((sum, n) => sum + n, 0);
  const cell = (label, value, bad) => el('td', { 'data-l': label, class: bad ? 'bad' : null },
    value === null ? NONE : link(run.link, count(value)));
  return el('tr', {},
    el('td', {}, link(run.link, run.runId, { class: 'id' })),
    el('td', { class: 'l' }, outcome(run)),
    cell('Faults', faults),
    cell('Transfers', untrusted ? null : run.transfers),
    cell('Indefinite', run.ops.info),
    cell('Violations', untrusted ? null : run.violations, run.outcome === 'FAIL'));
}

function renderRuns(data, seeded) {
  fill('counts', ...countRows(data, seeded));
  const sorted = [...seeded].sort((a, b) =>
    ORDER[a.outcome] - ORDER[b.outcome] || a.startedAt.localeCompare(b.startedAt));
  const shown = Math.max(VISIBLE_RUNS, sorted.filter((run) => run.outcome !== 'PASS').length);
  fill('run-rows', ...sorted.slice(0, shown).map(runRow));
  fill('more-rows', ...sorted.slice(shown).map(runRow));
  byId('more').hidden = sorted.length <= shown;
  byId('more-summary').textContent = `Show all ${runs(sorted.length)}`;
}

function renderFaults(data) {
  const counts = FAULTS.map(([kind]) => data.faultsByKind[kind] ?? 0);
  const max = Math.max(1, ...counts);
  const rows = FAULTS.map(([kind, name, what], i) => el('tr', {},
    el('td', {}, name, el('span', { class: 'kind' }, kind)),
    el('td', {}, el('span', { class: 'barcell' },
      el('span', { class: 'bar', style: `--share:${counts[i] / max}` }),
      link(RUNS_FOLDER, count(counts[i])))),
    el('td', { class: 'l' }, what)));
  const sum = counts.reduce((a, b) => a + b, 0);
  fill('fault-rows', ...rows,
    el('tr', { class: 'total' }, el('td', {}, 'Total faults applied'), el('td', {}, count(sum)), el('td', {})));
}

/** A table of labelled figures whose total is a link only when it is not just the sum of the rows. */
function statement(id, rows, totalLabel, totalValue) {
  const sum = rows.reduce((a, [, value]) => a + value, 0);
  fill(id,
    ...rows.map(([label, value, bad]) => el('tr', {}, el('td', {}, label),
      el('td', { class: bad ? 'fig bad' : 'fig' }, link(RUNS_FOLDER, count(value))))),
    el('tr', { class: 'total' }, el('td', {}, totalLabel),
      el('td', { class: 'fig' }, sum === totalValue ? count(totalValue) : link(RUNS_FOLDER, count(totalValue)))));
}

function renderKeys(data) {
  const { applied, notApplied, unsettled } = data.keys;
  const multiple = unsettled - applied - notApplied;
  let result;
  if (unsettled === 0) {
    result = ['No key was still indefinite after retries, so the checker had none to look up.'];
  } else if (multiple === 0 && unsettled === 1) {
    result = ['There was ', el('b', {}, count(unsettled)), ' such key, and it resolved to exactly one outcome.'];
  } else if (multiple === 0) {
    result = ['All ', el('b', {}, count(unsettled)), ' resolved to exactly one outcome.'];
  } else {
    result = [el('b', { class: 'bad' }, count(multiple)), ' of ', el('b', {}, count(unsettled)),
      ' had more than one transfer.'];
  }
  fill('keys-lead', 'Keys whose requests were still indefinite after the client\'s retries. After each run the checker '
    + 'looked every one up in the database: one transfer means it applied, none means it did not, and more than one '
    + 'is a violation. ', ...result);
  const rows = [['Applied (one transfer)', applied], ['Not applied (no transfer)', notApplied]];
  statement('key-rows', multiple > 0 ? [...rows, ['More than one transfer', multiple, true]] : rows,
    'Still indefinite after retries', unsettled);
}

// A run without a verdict (inconclusive, or mutationDetected null) is neither caught nor missed.
const hasVerdict = (run) => run.outcome !== 'INCONCLUSIVE' && run.mutationDetected !== null;
const seedLink = (run) => link(run.link, String(run.seed), { class: 'id' });
const joined = (parts) => parts.flatMap((part, i) => [i > 0 ? ', ' : '', part]);

function missed(misses) {
  if (misses.length === 0) return [];
  if (misses.length === 1) {
    return ['. Missed in ', el('b', {}, link(misses[0].link, runs(1))), ', seed ', seedLink(misses[0]), '.'];
  }
  return ['. Missed in ', el('b', {}, runs(misses.length)), ', seeds ', ...joined(misses.map(seedLink)), '.'];
}

/** At most three seeds for one reason, then "and N more" linking to the runs folder. */
function seedsFor(list) {
  const shown = joined(list.slice(0, SEEDS_PER_REASON).map(seedLink));
  const rest = list.length - SEEDS_PER_REASON;
  return [list.length === 1 ? 'seed ' : 'seeds ', ...shown,
    ...(rest > 0 ? [' and ', link(RUNS_FOLDER, `${count(rest)} more`)] : [])];
}

/** "Not counted: 2 inconclusive (drain timeout), seeds a, b; 1 (setup failed), seed c." on its own line. */
function notCounted(open) {
  if (open.length === 0) return null;
  const byReason = new Map();
  open.forEach((run) => {
    const reason = REASONS[run.inconclusiveReason] ?? run.inconclusiveReason ?? 'no verdict';
    byReason.set(reason, [...(byReason.get(reason) ?? []), run]);
  });
  const groups = [...byReason].flatMap(([reason, list], i) => [
    i === 0 ? `${count(list.length)} inconclusive (${reason}), ` : `; ${count(list.length)} (${reason}), `,
    ...seedsFor(list)]);
  return el('span', { class: 'not-counted' }, 'Not counted: ', ...groups, '.');
}

function mutationRow(data, [kind, what]) {
  const own = data.runs.filter((run) => run.mutation === kind);
  const concluded = own.filter(hasVerdict);
  const open = own.filter((run) => !hasVerdict(run));
  const misses = concluded.filter((run) => run.mutationDetected !== true);
  const tried = concluded.length;
  const detected = tried - misses.length;
  const figure = tried === 0
    ? mark('INCONCLUSIVE', NONE)
    : mark(misses.length === 0 ? 'PASS' : 'FAIL', link(RUNS_FOLDER, `${count(detected)} of ${count(tried)}`));
  const sub = open.length > 0 ? el('span', { class: 'caught-sub' }, `${count(open.length)} inconclusive`) : null;
  return el('tr', {},
    el('td', {}, el('code', {}, kind), kind === OPTIONAL_MUTATION ? el('span', { class: 'reason' }, ' (optional)') : null),
    el('td', {}, figure, sub),
    el('td', { class: 'l' }, what, ...missed(misses), notCounted(open)));
}

function renderMutations(data) {
  const present = MUTATIONS.filter(([kind]) => data.mutation.byKind[kind]);
  byId('no-mutations').hidden = present.length > 0;
  byId('mutation-table').hidden = present.length === 0;
  fill('mutation-rows', ...present.map((mutation) => mutationRow(data, mutation)));
}

function stepRow(step, sustained, folder) {
  const isSustained = step.tps === sustained;
  const muted = step.tps > sustained ? 'muted' : null;
  const figure = (text) => {
    const anchor = link(folder, text);
    return isSustained ? el('b', {}, anchor) : anchor;
  };
  return el('tr', {},
    el('td', { class: muted }, figure(`${count(step.tps)}/s`), ' ',
      isSustained ? mark('PASS', el('span', { class: 'reason' }, 'sustained')) : null),
    el('td', { 'data-l': 'p99', class: muted }, figure(latency(step.p99Ms))),
    el('td', { 'data-l': 'Failed', class: muted }, link(folder, `${(step.failedRate * 100).toFixed(2)}%`)),
    el('td', { 'data-l': 'Dropped', class: muted }, link(folder, count(step.droppedIterations))));
}

function renderBench(data) {
  const bench = data.bench.at(-1);
  byId('no-bench').hidden = Boolean(bench);
  byId('bench-body').hidden = !bench;
  if (!bench) return;
  const folder = bench.link.replace('/blob/main/', '/tree/main/').replace(/\/settings\.json$/, '/');
  const result = (label, text) => el('tr', {}, el('td', {}, label), el('td', { class: 'fig' }, link(folder, text)));
  fill('bench-result',
    result('Sustained rate', `${count(bench.sustainedTps)} transfers/s`),
    result('Client-side p99 at that rate', latency(bench.sustainedP99Ms)));
  fill('hardware', el('b', {}, bench.hardware), ' · ',
    link(folder, `Docker VM ${bench.dockerVm.cpus} CPUs, ${bench.dockerVm.memoryGiB} GiB`), ' · ',
    link(folder, `API connection pool ${bench.apiPool}`), ` · recorded ${bench.timestamp.slice(0, 10)}`);
  fill('step-rows', ...bench.steps.map((step) => stepRow(step, bench.sustainedTps, folder)));
}

function generatedAt(iso) {
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return NONE;
  const day = new Intl.DateTimeFormat('en-GB', { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' });
  const time = new Intl.DateTimeFormat('en-GB', { hour: '2-digit', minute: '2-digit', timeZone: 'UTC' });
  return `${day.format(date)}, ${time.format(date)} UTC`;
}

function hide(sections) {
  sections.forEach((name) => document.querySelectorAll(`[data-section="${name}"]`)
    .forEach((node) => { node.hidden = true; }));
}

function render(data) {
  const seeded = data.runs.filter((run) => run.mutation === null);
  byId('generated').textContent = generatedAt(data.generatedAt);
  byId('generated').classList.remove('pending');
  byId('commit').textContent = data.resultsCommit ?? NONE;
  renderBench(data);
  if (seeded.length === 0) {
    fill('opinion', 'No fault-injection runs have been published yet.');
    hide(['runs', 'faults', 'ops', 'keys', 'mutations']);
    return;
  }
  fill('opinion', ...findings(data, seeded));
  fill('basis', ...basis(data));
  renderRuns(data, seeded);
  renderFaults(data);
  statement('op-rows',
    [['Ok', data.ops.ok], ['Failed, nothing applied', data.ops.fail], ['Indefinite', data.ops.info]],
    'Invoked', data.ops.invoked);
  renderKeys(data);
  renderMutations(data);
}

function couldNotLoad() {
  fill('opinion', 'The results file could not be loaded. Open this page through a web server (for example ',
    el('code', {}, 'python3 -m http.server'), ' in ', el('code', {}, 'docs/'), '), or read the results table in ',
    link(README, 'the README'), '.');
  fill('basis');
  hide(['runs', 'faults', 'ops', 'keys', 'mutations', 'bench']);
}

async function load() {
  try {
    const response = await fetch('data/results.json', { cache: 'no-store' });
    if (!response.ok) throw new Error(`HTTP ${response.status}`);
    render(await response.json());
  } catch (error) {
    // A missing or malformed file must never leave half a page that reads like a result.
    console.error('Could not show the results:', error);
    couldNotLoad();
  }
}

// Paper has no "Show all" control, so every run is opened for printing and closed again afterwards.
// beforeprint can fire twice, hence the flag.
const more = byId('more');
let openedForPrint = false;
addEventListener('beforeprint', () => {
  if (more.open) return;
  more.open = true;
  openedForPrint = true;
});
addEventListener('afterprint', () => {
  if (!openedForPrint) return;
  more.open = false;
  openedForPrint = false;
});

load();
