// 发言账号连接卡。
//
// 抓的用户故障：没登录发言账号时，卡却在后台一直轮询、或者自己去要二维码；点「扫码登录」没反应；
// 被拒的理由（扫出来的是监听账号）不出现在卡上；点这张卡上的「退出登录」退掉的是监听账号。
//
// 跑的是插件里真正交付的 bilibili-speaker.js：它 import 的几个控制台模块换成最小替身，接口回包由这里给。
import {readFileSync} from 'node:fs';

const root = new URL('../../../../../../', import.meta.url);
const {MiniNode} = await import(new URL('core/nova-core/src/test/resources/frontend/layout-dom.mjs', root).href);
Object.defineProperty(MiniNode.prototype, 'dataset', {
  get() {
    const node = this;
    return new Proxy({}, {
      get: (_, key) => node.getAttribute('data-' + String(key).replace(/[A-Z]/g, c => '-' + c.toLowerCase())) ?? undefined,
    });
  },
});

const encode = source => 'data:text/javascript;base64,' + Buffer.from(source).toString('base64');
const STUBS = {
  'core.js': encode(`
    export const $ = selector => document.querySelector(selector);
    export async function api(path, options) { return globalThis.__api(path, options); }
    export function el(tag, cls) { const node = document.createElement(tag); if (cls) node.className = cls; return node; }
    export const esc = value => String(value ?? '').replace(/&/g, '&amp;').replace(/</g, '&lt;')
      .replace(/>/g, '&gt;').replace(/"/g, '&quot;');
  `),
  'confirm.js': encode('export async function ask(spec) { return globalThis.__ask(spec); }'),
  'link-feedback.js': encode('export function showLinkResult(node, text) { if (node) node.textContent = text || ""; }'),
  'links.js': encode('export async function refreshLinks() { globalThis.__links = (globalThis.__links || 0) + 1; }'),
  'store.js': encode('export const store = {tab: "bot", values: {}};'),
};
const source = readFileSync(new URL('plugins/nova-bilibili-interact/src/main/resources/config-ui-pages/bilibili-speaker.js', root), 'utf8')
  .replace(/from '\.\/([^']+)'/g, (_, file) => {
    if (!STUBS[file]) throw new Error('bilibili-speaker.js 新引了 ' + file + '，夹具得补一个替身');
    return 'from ' + JSON.stringify(STUBS[file]);
  });

let timers = [];
globalThis.setTimeout = (fn, ms) => { timers.push({fn, ms}); return timers.length; };
globalThis.clearTimeout = () => {};

const MAIN = {platform: 'bilibili', id: 'bilibili', displayName: '哔哩哔哩', loggedIn: true, accountId: '42'};
let speaker = {platform: 'bilibili', id: 'bilibili-speaker', displayName: '发言账号', optional: true, onDemand: true,
  loggedIn: false, accountId: null, notice: null};
const KEY = 'novabot.bilibili.interact.danmaku.account';
const warning = '这个号如果因为发弹幕被平台限制，所有主播的监听、开播通知和直播报告会一起受影响。';
let choice = 'speaker';
let stateUnavailable = false;
let statePending = false;
const asked = [];
let answer;
globalThis.__ask = async spec => {
  asked.push(spec);
  if (!spec.danger) return true;
  return new Promise(resolve => { answer = resolve; });
};
const calls = [];
globalThis.__api = async (path, options) => {
  const method = options?.method || 'GET';
  const body = options?.body ? JSON.parse(options.body) : null;
  calls.push({path, method, body});
  if (path === '/login') return {success: true, accounts: [MAIN, speaker]};
  if (path === '/login/start') return {success: true, message: '正在获取二维码，请稍候'};
  if (path === '/login/logout') {
    speaker = {...speaker, loggedIn: false, accountId: null, qrCode: null};
    return {success: true, message: '已退出登录，本机保存的凭据已清除'};
  }
  if (path === '/interact/danmaku/state') {
    if (statePending) return new Promise(() => {});
    if (stateUnavailable) throw new Error('连接中断');
    return {success: true, choice, settingKey: KEY,
      choices: [{value: 'speaker', label: '单独的发言账号'}, {value: 'listener', label: '和监听直播间用的同一个账号'}],
      account: choice === 'listener' ? {usable: true, name: '监听账号', uid: '42'}
        : {usable: speaker.loggedIn, name: '发言账号', uid: speaker.accountId, reason: '还没有登录发言账号'},
      minInterval: 3, pauseMinutes: 5};
  }
  if (path === '/values' || path === '/values?confirmed=true') {
    if (body[KEY] === 'listener' && path === '/values') {
      return {success: false, confirm: [{name: KEY, body: warning + '确定用监听直播间的账号发弹幕吗？'}]};
    }
    choice = body[KEY];
    return {success: true};
  }
  throw new Error('意外请求：' + path);
};
const flush = async () => { for (let i = 0; i < 4; i++) await new Promise(resolve => setImmediate(resolve)); };
async function waitFor(predicate) {
  const deadline = performance.now() + 4000;
  while (!predicate() && performance.now() < deadline) await new Promise(resolve => setImmediate(resolve));
  return !!predicate();
}

const card = await import(encode(source));
const section = document.createElement('div');
document.body.appendChild(section);
card.render(section);

const failures = [];
let checks = 0;
function check(name, ok, detail) {
  checks++;
  if (!ok) failures.push(name + (detail ? '：' + detail : ''));
}
const buttons = () => section.querySelectorAll('button');
const button = kind => buttons().find(b => b.getAttribute('data-speaker') === kind);
const radios = () => section.querySelectorAll('input').filter(input => input.type === 'radio');
const radio = value => radios().find(input => input.getAttribute('value') === value);
const values = () => calls.filter(call => call.path.startsWith('/values'));
function select(value) {
  const input = radio(value);
  if (!input) return false;
  radios().forEach(item => { item.checked = item === input; });
  input.dispatchEvent({type: 'change'});
  return true;
}

// —— 从没登录过 ——
card.refresh();
await flush();
check('没登录：有「扫码登录」按钮', !!button('start'));
check('没登录：没有退出按钮', !button('logout'));
check('没登录：不轮询', timers.length === 0, '排了 ' + timers.length + ' 次定时刷新');
check('没登录：只读取登录和发送账号状态', calls.length === 2
  && ['/login', '/interact/danmaku/state'].every(path => calls.some(call => call.path === path && call.method === 'GET')),
  JSON.stringify(calls));
check('卡上有风险提醒', section.textContent.includes('可能被平台限制') && section.textContent.includes('有权管理'));
check('未登录也能选账号，默认选中发言账号', radios().length === 2
  && radio('speaker')?.checked && radios().every(input => !input.disabled));
check('单选区写明当前不可用的原因和使用监听账号的风险',
  section.textContent.includes('现在不能用：还没有登录发言账号') && section.textContent.includes(warning));

// —— 改用监听账号，先取消再确认 ——
let prompted = select('listener') && await waitFor(() => answer);
check('改用监听账号会弹出风险确认', prompted && asked.at(-1).body.includes(warning));
check('确认前只向设置接口提交一次且没有改动', values().length === 1 && values()[0].path === '/values'
  && values()[0].method === 'POST' && values()[0].body[KEY] === 'listener' && choice === 'speaker');
if (prompted) answer(false);
check('取消后恢复原单选', prompted && await waitFor(() => radio('speaker')?.checked && !radio('speaker').disabled)
  && !radio('listener').checked);
check('取消没有发送已确认的保存', values().length === 1 && choice === 'speaker');

answer = null;
prompted = select('listener') && await waitFor(() => answer);
if (prompted) answer(true);
check('确认后带 confirmed 保存，刷新后显示监听账号', prompted
  && await waitFor(() => section.textContent.includes('现在用的是监听账号') && !radio('listener')?.disabled)
  && radio('listener')?.checked && values().at(-1).path === '/values?confirmed=true' && choice === 'listener'
  && section.textContent.includes('不用重启'));
check('切回发言账号即存即生效', select('speaker')
  && await waitFor(() => choice === 'speaker' && section.textContent.includes('现在不能用：还没有登录发言账号')
    && !radio('speaker')?.disabled)
  && radio('speaker')?.checked && values().at(-1).body[KEY] === 'speaker' && asked.length === 2);

choice = 'listener'; // 模拟在设置页改过同一个配置项
await card.refresh();
await flush();
check('刷新后显示设置页保存的账号并收起旧的保存提示',
  radio('listener')?.checked && !section.textContent.includes('下一条起用'));

stateUnavailable = true;
await card.refresh();
await flush();
check('发送账号读取失败时提示失败，扫码仍可用', section.textContent.includes('没取到')
  && section.textContent.includes('发送账号') && !!button('start'));

// —— 点「扫码登录」 ——
speaker = {...speaker, qrCode: 'iVBORw0KGgo='};
button('start').click();
await flush();
const start = calls.find(call => call.path === '/login/start');
check('点了才发起扫码，而且发的是自己的标识', !!start && start.body.id === 'bilibili-speaker', JSON.stringify(start));
check('二维码摆出来了', section.querySelectorAll('img').length === 1);
check('等扫码时轮询', timers.length > 0);

// —— 被拒 ——
timers = [];
speaker = {...speaker, qrCode: null, notice: '扫码登录的是监听直播间用的那个账号，这次登录已作废。发言账号要另用一个号，请换一个账号扫码。'
  + '要用同一个号发弹幕，不必在这里登录：请到「直播间互动」页，把「发弹幕用哪个账号」选成「和监听直播间用的同一个账号」'};
card.refresh();
await flush();
check('被拒的理由写在卡上', section.textContent.includes('监听直播间用的那个账号'), section.textContent);
check('被拒时仍指向本卡的选项', section.textContent.includes('发弹幕用哪个账号')
  && !section.textContent.includes('请到「直播间互动」页'));
check('被拒之后不再轮询', timers.length === 0, '排了 ' + timers.length + ' 次定时刷新');
timers = [];

// —— 已登录、点退出 ——
speaker = {...speaker, notice: null, loggedIn: true, accountId: '7'};
card.refresh();
await flush();
check('已登录：不轮询', timers.length === 0);
check('已登录：有退出按钮', !!button('logout'));
statePending = true;
button('logout').click();
await flush();
const logout = calls.find(call => call.path === '/login/logout');
check('退出登录只发自己的标识', !!logout && logout.body.id === 'bilibili-speaker', JSON.stringify(logout));
const canScan = () => !!button('start') && !button('start').disabled;
const canScanAfterLogout = await waitFor(canScan);
card.refresh(); // 模拟重新进入连接页
await flush();
check('发送状态请求一直挂起时，退出成功和重新进页后都能扫码', canScanAfterLogout && canScan(),
  '退出后可扫码 ' + canScanAfterLogout + '，重新进页后可扫码 ' + canScan());
statePending = false;

// —— 登录过、后来失效：探针在 ——
speaker = {...speaker, loggedIn: false, accountId: null};
card.status({health: [{card: 'bilibili-speaker', scope: 'PLATFORM', level: 'DOWN', loginState: true}]});
card.refresh();
await flush();
check('失效后：可重新扫码，也可退出清掉凭据', !!button('start') && !!button('logout'));

if (failures.length) {
  console.error('跑了 ' + checks + ' 格，红 ' + failures.length + ' 格');
  failures.forEach(line => console.error('  ' + line));
  process.exit(1);
}
console.log('跑了 ' + checks + ' 格，全绿');
