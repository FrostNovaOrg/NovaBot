import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {runInNewContext} from 'node:vm';
import * as logModel from '../../../main/resources/config-ui/log-model.js';

const elements = new Map();
function $(id) {
  if (!elements.has(id)) elements.set(id, Object.assign(new EventTarget(), {
    style: {},
    setAttribute() {},
  }));
  return elements.get(id);
}

const requests = [];
let now = 0;
let timerId = 0;
const timers = new Map();
function advance(ms) {
  now += ms;
  for (const [id, {run, due}] of timers) {
    if (now < due) continue;
    timers.delete(id);
    run();
  }
}

const source = readFileSync(new URL('../../../main/resources/config-ui/log.js', import.meta.url), 'utf8');
const location = {hash: '#/log'};
const script = source.replace(/^import [\s\S]*?;\n/gm, '').replace(/^export /gm, '');
runInNewContext(script + '\nsyncLogView();', {
  ...logModel,
  $,
  today: () => '2026-01-01',
  esc: String,
  location,
  history: {replaceState: (_state, _title, hash) => { location.hash = hash; }},
  api: path => { requests.push(path); return new Promise(() => {}); },
  setTimeout: (run, ms) => { timers.set(++timerId, {run, due: now + ms}); return timerId; },
  clearTimeout: id => timers.delete(id),
});

const search = $('#log-q');
function fire(type, properties = {}) {
  search.dispatchEvent(Object.assign(new Event(type), properties));
}
function type(value, isComposing = false) {
  search.value = value;
  fire('input', {isComposing});
}
function queries() {
  return requests.map(path => new URL(path, 'https://example.test').searchParams.get('q'));
}

type('开');
advance(200);
type('开播');
advance(200);
assert.deepEqual(queries(), [], '连续打字时先等停顿');
advance(150);
assert.deepEqual(queries(), ['开播'], '停顿后用完整关键词筛选一次');

type('zhong');
fire('compositionstart');
type('zhongw', true);
fire('keydown', {key: 'Enter', isComposing: true});
advance(1000);
assert.deepEqual(queries(), ['开播'], '拼音还没上屏时不筛');
search.value = '中文';
fire('compositionend');
fire('input', {isComposing: false});
advance(350);
assert.deepEqual(queries(), ['开播', '中文'], '上屏后用中文筛选一次');

console.log('跑了 1 格：输入停顿后筛选，等输入法上屏再筛');
