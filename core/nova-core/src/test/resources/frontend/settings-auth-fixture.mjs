/**
 * 二次验证开关即时更新 store.totpRequired
 *
 * 切段按花括号配平截到块尾后真执行，不是只 includes。
 * 由 SettingsAuthViewTest 拉起。量的是源码树里那一份，不是构建产物里的副本。
 */

import {readFileSync} from 'node:fs';
import {dirname, join} from 'node:path';
import {fileURLToPath} from 'node:url';

const ui = join(dirname(fileURLToPath(import.meta.url)), '../../../main/resources/config-ui');
const read = name => readFileSync(join(ui, name), 'utf8');

const failures = [];
let checks = 0;

function eq(actual, expected, what) {
  checks++;
  const a = JSON.stringify(actual);
  const b = JSON.stringify(expected);
  if (a !== b) failures.push(what + '：得到 ' + a + '，应为 ' + b);
}

/**
 * 从 marker 起，按花括号配平截到该块的闭合括号（含声明本身）
 *
 * 字符串与注释里的花括号不算层。截到块尾，不按「下一个空行」。
 */
function bracedFrom(src, marker) {
  const start = src.indexOf(marker);
  if (start < 0) return '';
  const open = src.indexOf('{', start + marker.length);
  if (open < 0) return '';
  let depth = 0;
  let quote = '';
  for (let i = open; i < src.length; i++) {
    const c = src[i];
    const prev = i > 0 ? src[i - 1] : '';
    if (quote) {
      if (c === quote && prev !== '\\') quote = '';
      continue;
    }
    if (c === '"' || c === "'" || c === '`') {
      quote = c;
      continue;
    }
    if (c === '/' && src[i + 1] === '/') {
      const nl = src.indexOf('\n', i);
      i = nl < 0 ? src.length : nl;
      continue;
    }
    if (c === '/' && src[i + 1] === '*') {
      const end = src.indexOf('*/', i + 2);
      i = end < 0 ? src.length : end + 1;
      continue;
    }
    if (c === '{') depth++;
    else if (c === '}') {
      depth--;
      if (depth === 0) return src.slice(start, i + 1);
    }
  }
  return '';
}

const settleSrc = bracedFrom(read('settings-auth.js'), 'const settle = state =>');
eq(settleSrc.length > 0, true, '找得到 settle');
eq(settleSrc.includes('store.totpRequired'), true, 'settle 文本含 store.totpRequired');

function runSettle(state) {
  const store = {};
  const authState = {};
  const input = {checked: false};
  const text = {textContent: ''};
  const flow = {innerHTML: ''};
  const settle = new Function('store', 'authState', 'input', 'text', 'flow',
    settleSrc + '\nreturn settle;')(store, authState, input, text, flow);
  settle(state);
  return store.totpRequired;
}

let qTrue = 'missing';
try {
  qTrue = runSettle(true);
} catch (e) {
  qTrue = 'error:' + e.message;
}
eq(qTrue, true, 'settle(true) 后 store.totpRequired === true');

let qFalse = 'missing';
try {
  qFalse = runSettle(false);
} catch (e) {
  qFalse = 'error:' + e.message;
}
eq(qFalse, false, 'settle(false) 后 store.totpRequired === false');

console.log('跑了 ' + checks + ' 格，红 ' + failures.length + ' 格');
for (const line of failures) console.log('  红：' + line);
process.exit(failures.length ? 1 : 0);
