/**
 * 登录页 paint 接线、机密按钮样式、加主播空输入句的夹具
 *
 * 量三件事，都是源码里写了才成立、漏写页面上照样能用：
 *   paint 是否按 loginControlState 遍历挂 disabled；
 *   登录页内联 .secret button 与控制台那颗眼睛按钮（app.css 里叠出来的）数字是否相同；
 *   加主播空输入句与 placeholder 是否同一条常量（主播页与初始设置页）。
 *
 * 眼睛落点改由 password-reveal-fixture 运行期登记。
 * 由 LoginRevealWiringTest 拉起。引用的是源码树里那几份，不是构建产物里的副本。
 */

import {readFileSync} from 'node:fs';
import {dirname, join} from 'node:path';
import {fileURLToPath} from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const ui = join(here, '../../../main/resources/config-ui');
const pages = join(here, '../../../../../../plugins/nova-console/src/main/resources/config-ui-pages');
const read = name => readFileSync(join(ui, name), 'utf8');

const failures = [];
let checks = 0;

function eq(actual, expected, what) {
  checks++;
  const a = JSON.stringify(actual);
  const b = JSON.stringify(expected);
  if (a !== b) failures.push(what + '：得到 ' + a + '，应为 ' + b);
}

const login = read('login.html');
const paintStart = login.indexOf('function paint()');
const paintEnd = login.indexOf('function tick()');
eq(paintStart >= 0 && paintEnd > paintStart, true, 'login.html 里找得到 paint');
const paint = paintStart >= 0 && paintEnd > paintStart ? login.slice(paintStart, paintEnd) : '';
eq(paint.includes('loginControlState('), true, 'paint 问 loginControlState');
eq(/for\s*\(\s*const id of Object\.keys\(/.test(paint), true, 'paint 遍历挂 disabled');

function ruleProps(css, selector) {
  const quoted = selector.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const match = css.match(new RegExp('(?:^|[\\n}])\\s*' + quoted + '\\s*\\{([^}]+)\\}'));
  if (!match) return null;
  const out = {};
  for (const part of match[1].split(';')) {
    const cut = part.indexOf(':');
    if (cut < 0) continue;
    const name = part.slice(0, cut).trim();
    const value = part.slice(cut + 1).trim();
    if (name) out[name] = value;
  }
  return out;
}

// 控制台的眼睛按钮是小号次按钮（class="ghost sm"），落在 .secret 里再收一下宽度。
// 它画出来的数值由四条规则按先后叠成：按钮基样 → 次按钮 → 小号 → .secret button；
// 字号写的是档位变量，到 product-ui.css 里解成像素（登录页不载 app.css；product-ui.css 是吐页时原样拼进去的）
const app = read('app.css');
const tokens = read('product-ui.css');
const layers = [':is(button,a):is(.primary,.ghost,.danger),.nv-btn,.nv-btn2', ':is(button,a).ghost,.nv-btn2',
  ':is(button,a).sm', '.secret button'].map(selector => ruleProps(app, selector));
const appSecret = layers.every(Boolean) ? Object.assign({}, ...layers) : null;
if (appSecret) {
  for (const [name, value] of Object.entries(appSecret)) {
    const token = /^var\((--fs-[\w-]+)\)$/.exec(value);
    const px = token && new RegExp(token[1] + '\\s*:\\s*([\\d.]+px)').exec(tokens);
    if (px) appSecret[name] = px[1];
  }
}
const loginSecret = ruleProps(login, '.secret button');
if (loginSecret) {
  for (const [name, value] of Object.entries(loginSecret)) {
    const token = /^var\((--fs-[\w-]+)\)$/.exec(value);
    const px = token && new RegExp(token[1] + '\\s*:\\s*([\\d.]+px)').exec(tokens);
    if (px) loginSecret[name] = px[1];
  }
}
eq(!!loginSecret && !!appSecret, true, '两份 .secret button 都找得到');
const drawn = loginSecret && appSecret
  ? Object.fromEntries(Object.keys(loginSecret).map(name => [name, appSecret[name]])) : null;
eq(loginSecret, drawn, '.secret button 数值与控制台那颗眼睛按钮（app.css 叠出来的）相同');

const setupStreamer = readFileSync(join(pages, 'setup-streamer.js'), 'utf8');
eq(/import\s*\{\s*STREAMER_INPUT_HINT\s*\}\s*from ['"]\.\/streamer-add\.js['"]/.test(setupStreamer),
  true, '向导主播步从主播添加模块引入同一条常量');
eq(setupStreamer.includes("'uid、直播间号或链接'"), false, '向导主播步旧标签已撤');
// 核心那一侧不许再留一份：留着的话，向导和主播页的输入提示可能不一致
eq(read('setup.js').includes('STREAMER_INPUT_HINT'), false, '核心 setup.js 不再自带这条常量');
const lookupClick = (() => {
  const from = setupStreamer.indexOf("look.id = 'setup-lookup'");
  const to = setupStreamer.indexOf('host.appendChild(look)');
  return from >= 0 && to > from ? setupStreamer.slice(from, to) : '';
})();
eq(lookupClick.length > 0, true, '找得到向导主播步「找一下」的接线');
eq(lookupClick.includes('STREAMER_INPUT_HINT'), true, '向导主播步空输入句用同一条常量');
const emptyGuard = lookupClick.indexOf('if (!value)');
const lookupCall = lookupClick.indexOf("api('/streamer/lookup'");
eq(emptyGuard >= 0 && lookupCall > emptyGuard, true, '向导主播步空值在发请求前拦住');

console.log('跑了 ' + checks + ' 格，红 ' + failures.length + ' 格');
for (const line of failures) console.log('  红：' + line);
process.exit(failures.length ? 1 : 0);
