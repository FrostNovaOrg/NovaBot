// 「直播间互动」页。
//
// 抓的用户故障：打开页面就往直播间发了东西；点一次「发送」发出去两条，或者结果回来之前还能再点；
// 页面上没有「直播间里所有人都看得见」的提醒；当前发送账号旁没有更改入口；字数上限和已输入字数不显示。
//
// 跑的是插件里真正交付的 live-interact.js：它 import 的几个控制台模块换成最小替身，接口回包由这里给。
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
    export async function api(path, options) { return globalThis.__api(path, options); }
    export function markDirty() { globalThis.__markDirty(); }
    export const esc = value => String(value ?? '').replace(/&/g, '&amp;').replace(/</g, '&lt;')
      .replace(/>/g, '&gt;').replace(/"/g, '&quot;');
  `),
  'store.js': encode('export const store = globalThis.__store;'),
};
const source = readFileSync(new URL('plugins/nova-bilibili-interact/src/main/resources/config-ui-pages/live-interact.js', root), 'utf8')
  .replace(/from '\.\/([^']+)'/g, (_, file) => {
    if (!STUBS[file]) throw new Error('live-interact.js 新引了 ' + file + '，夹具得补一个替身');
    return 'from ' + JSON.stringify(STUBS[file]);
  });

let timers = 0;
globalThis.setTimeout = () => { timers++; return timers; };
globalThis.setInterval = () => { timers++; return timers; };
globalThis.clearTimeout = () => {};
globalThis.location = {hash: ''};
globalThis.__store = {effects: {}, pages: [
  {id: 'streamers', displayName: '主播'},
  {id: 'live-interact', displayName: '直播间互动', parent: 'streamers'},
]};

const KEY = 'novabot.bilibili.interact.danmaku.account';
const removedUid = '9007199254740993';
let state = {
  success: true, choice: 'speaker', settingKey: KEY,
  choices: [{value: 'speaker', label: '单独的发言账号'}, {value: 'listener', label: '和监听直播间用的同一个账号'}],
  account: {usable: false, failure: 'NO_ACCOUNT', name: '发言账号', uid: null,
    reason: '选的是单独的发言账号，但还没有登录发言账号，这条没发。请到「连接」页的「哔哩哔哩发言账号」卡上扫码登录'},
  rooms: [{uid: '501', name: '示例主播', roomId: '1001'}, {uid: '502', name: '另一位', roomId: '1002'}],
  historyRooms: [{uid: '501', name: '示例主播'}, {uid: removedUid, name: '旧主播'}],
  minInterval: 3, pauseMinutes: 5, defaultLimit: 20,
};
const defaultThanksTemplates = {gift: '感谢 {用户} 赠送的 {礼物}', membership: '感谢 {用户} 开通{等级}',
  superChat: '感谢 {用户} 的醒目留言', follow: '感谢 {用户} 的关注', share: '感谢 {用户} 的分享直播间'};
const defaultWelcomeTemplates = {guardWelcome: '欢迎{等级} {用户} 进入直播间', listedWelcome: '欢迎 {用户} 进入直播间'};
const defaultPkTemplate = '本场PK对手：{对手}，粉丝 {粉丝}，大航海 {舰队}，高能 {高能}';
const defaultPkFanWelcomeTemplate = '欢迎 {用户} 来串门';
const blankSettings = {pkFanWelcomeLimit: 3, pkFanWelcomeTemplate: '', keywordRules: [], pkTemplate: '', welcome: {minimumLevel: 'CAPTAIN', guardTemplate: '', listedTemplate: '', people: []},enabled: false, perMinute: 6, features: {}, plans: [], thanks: {
  giftWindowSeconds: 8, giftIncludeFree: false, giftMinYuan: 0, followWindowSeconds: 30, shareWindowSeconds: 30, templates: {},
}};
const settingsByRoom = {};
const settingsRejections = new Map();
const calls = [];
const heldReplies = new Map();
let thanksHistory = false;
let release = null;
let sendReply = {success: true, sent: true, message: '已发出：「你好」'};

function holdReply(path, method = 'GET') {
  let arrived;
  let respond;
  const received = new Promise(resolve => { arrived = resolve; });
  const reply = new Promise(resolve => { respond = resolve; });
  heldReplies.set(method + ' ' + path, {arrived, reply});
  return {received, respond};
}

globalThis.__api = async (path, options) => {
  const call = {path, method: options?.method || 'GET', body: options?.body ? JSON.parse(options.body) : null};
  calls.push(call);
  const key = call.method + ' ' + path;
  const held = heldReplies.get(key);
  if (held) {
    heldReplies.delete(key);
    held.arrived(call);
    const reply = await held.reply;
    if (reply instanceof Error) throw reply;
    if (reply !== undefined) return reply;
  }
  if (path === '/interact/danmaku/state') return structuredClone(state);
  if (path.startsWith('/interact/danmaku/settings?uid=')) {
    const uid = path.split('=').pop();
    return {success: true, defaultThanksTemplates, defaultWelcomeTemplates, defaultPkTemplate, defaultPkFanWelcomeTemplate, settings: structuredClone(settingsByRoom[uid] || blankSettings)};
  }
  if (path === '/interact/danmaku/settings') {
    const {uid, settings} = JSON.parse(options.body);
    if (settingsRejections.has(uid)) return {success: false, message: settingsRejections.get(uid)};
    settingsByRoom[uid] = settings;
    state.rooms.find(r => r.uid === uid).autoEnabled = settings.enabled;
    return {success: true, settings: structuredClone(settings)};
  }
  if (path.startsWith('/interact/danmaku/history?')) {
    const params = new URLSearchParams(path.split('?')[1]);
    if (thanksHistory) {
      const rows = Object.keys({...defaultThanksTemplates, ...defaultWelcomeTemplates, keywordReply: true, pkOpponent: true, pkFanWelcome: true}).map(feature => ({
        time: 1795680000000, text: '示例记录', feature, outcome: 'SENT', reason: '已发出',
      }));
      return {success: true, rows, total: rows.length, pageSize: 20};
    }
    const filtered = params.get('outcome') === 'DROPPED';
    const text = filtered ? '迟到的弹幕' : params.get('page') === '2' ? '上一页的试发' : '第一条';
    return {success: true, rows: [{time: 1795680000000, text, feature: filtered ? 'timed' : 'test',
      outcome: filtered ? 'DROPPED' : 'SENT', reason: filtered ? '排队已满' : '已发出'}], total: filtered ? 1 : 21, pageSize: 20};
  }
  if (path.startsWith('/interact/danmaku/limit?uid=')) return {success: true, limit: path.endsWith('502') ? 30 : 20, fromPlatform: true};
  if (path === '/interact/danmaku/test') {
    await new Promise(resolve => { release = resolve; });
    if (sendReply instanceof Error) throw sendReply;
    return sendReply;
  }
  throw new Error('意外请求：' + path);
};
const flush = async () => { for (let i = 0; i < 6; i++) await new Promise(resolve => setImmediate(resolve)); };

const page = await import(encode(source));
let barCount = 0;
globalThis.__markDirty = () => { barCount = page.changeCount(); };
const section = document.createElement('section');
section.id = 'page-live-interact';
document.body.appendChild(section);
page.render(section);

const failures = [];
let checks = 0;
function check(name, ok, detail) {
  checks++;
  if (!ok) failures.push(name + (detail ? '：' + detail : ''));
}
const byId = id => section.querySelector('#' + id);
const sends = () => calls.filter(call => call.path === '/interact/danmaku/test');
const open = (tail = '', sub = 'bilibili') => {
  location.hash = '#/live-interact' + (tail ? '/' + sub + '/' + tail : '');
  return page.refresh({sub: tail ? sub : '', tail});
};
const callsFor = (start, uid) => calls.slice(start).filter(call => call.path !== '/interact/danmaku/state')
  .every(call => (call.body?.uid ?? new URLSearchParams(call.path.split('?')[1]).get('uid')) === uid);
const reads = (start, ...paths) => JSON.stringify(calls.slice(start).map(call => call.method + ' ' + call.path).sort())
  === JSON.stringify(paths.map(path => 'GET /interact/danmaku' + path).sort());
const hasLink = (href, words) => section.querySelectorAll('a').some(link =>
  link.getAttribute('href') === href && link.textContent.includes(words) && link.classList.contains('lnkbtn'));
function finish() {
  if (failures.length) {
    console.error('跑了 ' + checks + ' 格，红 ' + failures.length + ' 格');
    failures.forEach(line => console.error('  ' + line));
    process.exit(1);
  }
  console.log('跑了 ' + checks + ' 格，全绿');
}

const settingsPosts = start => calls.slice(start).filter(call => call.method === 'POST' && call.path === '/interact/danmaku/settings');
async function waitFor(fact) {
  const deadline = Date.now() + 5000;
  while (!fact() && Date.now() < deadline) {
    await new Promise(resolve => setImmediate(resolve));
  }
  return fact();
}

async function openSettings(uid) {
  await open(uid);
  if (!await waitFor(() => byId('li-editor')?.disabled === false)) throw new Error('没等到主播 ' + uid + ' 的设置表单');
}

function editRate(value) {
  const input = byId('li-per-minute');
  input.value = String(value);
  input.dispatchEvent({type: 'input'});
}

async function resetSettings() {
  await openSettings('501');
  await page.reload();
  delete settingsByRoom['501'];
  delete settingsByRoom['502'];
  settingsRejections.clear();
  await open();
  calls.length = 0;
}

// —— 用地址选主播 ——
await open();
check('旧地址列出主播及自动发弹幕开关和历史主播', hasLink('#/live-interact/bilibili/501', '示例主播')
  && hasLink('#/live-interact/bilibili/502', '另一位')
  && hasLink('#/live-interact/bilibili/' + removedUid, '旧主播 · 已移除')
  && section.textContent.includes('自动发弹幕：关'));
check('清单只读取状态，仍可去连接页改账号', calls.length === 1 && calls[0].path === '/interact/danmaku/state'
  && hasLink('#/links', '去连接页改'));

let start = calls.length;
await open(removedUid);
check('已移除主播只看到记录，只读取状态与这个 UID 的记录', byId('li-history') && !byId('li-send') && !byId('li-editor')
  && section.querySelector('h2').textContent.includes('旧主播 · 已移除')
  && calls.slice(start).map(call => call.path).join(' ') ===
    '/interact/danmaku/state /interact/danmaku/history?uid=' + removedUid + '&page=1');

for (const [sub, tail] of [['bilibili', '999'], ['bilibili', 'abc'], ['other', '502'], ['bilibili', '%']]) {
  start = calls.length;
  await open(tail, sub);
  check('没有可用主播的地址给出说明与返回链接', section.textContent.includes('这位主播现在不能设置直播间互动')
    && section.querySelectorAll('a').some(link => link.textContent.includes('返回'))
    && calls.slice(start).every(call => call.path === '/interact/danmaku/state'), location.hash);
}

start = calls.length;
const hidden = section.textContent;
location.hash = '#/settings';
await page.reload();
await page.refresh();
check('别页整体刷新时没有请求和页面更改', calls.length === start && section.textContent === hidden);

state.rooms[0].autoEnabled = true;
const rooms = state.rooms;
await open();
check('清单区分自动发弹幕开和关', hasLink('#/live-interact/bilibili/501', '自动发弹幕：开')
  && hasLink('#/live-interact/bilibili/502', '自动发弹幕：关'));
state.rooms = [];
await page.refresh();
check('没有可设主播时显示原提示，仍可查历史', section.textContent.includes('添加一位哔哩哔哩主播，才能试发')
  && hasLink('#/streamers', '主播') && hasLink('#/live-interact/bilibili/' + removedUid, '旧主播'));
state.rooms = rooms;
state.rooms[0].autoEnabled = false;

start = calls.length;
location.hash = '#/live-interact/bilibili/%35%30%32';
await page.refresh();
check('无参数刷新从地址取出 UID，试发上限、设置和记录都用该 UID',
  reads(start, '/state', '/limit?uid=502', '/settings?uid=502', '/history?uid=502&page=1'), JSON.stringify(calls.slice(start)));
check('主播页画主播名与详情返回链接，三个主播下拉都移除',
  section.querySelector('h2').textContent.includes('另一位') && hasLink('#/streamers/bilibili/502', '‹ 返回主播')
  && ['li-room', 'li-settings-room', 'li-history-room'].every(id => !byId(id)));

start = calls.length;
byId('li-text')?.dispatchEvent({type: 'input'});
byId('li-send')?.click();
if (release) release();
await flush();
editRate(7);
await page.save();
check('试发与保存都向地址指定的主播提交', callsFor(start, '502')
  && calls.slice(start).some(call => call.path === '/interact/danmaku/test' && call.method === 'POST')
  && calls.slice(start).some(call => call.path === '/interact/danmaku/settings' && call.method === 'POST'),
  JSON.stringify(calls.slice(start)));

// 宿主参数与地址栏独立给出，地址在回包前就位。
start = calls.length;
const routed = page.refresh({sub: 'bilibili', tail: '501'});
location.hash = '#/live-interact/bilibili/501';
await routed;
await flush();
check('进页使用宿主给的主播参数', section.querySelector('h2').textContent.includes('示例主播')
  && reads(start, '/state', '/limit?uid=501', '/settings?uid=501', '/history?uid=501&page=1'), JSON.stringify(calls.slice(start)));

const [streamersPage] = globalThis.__store.pages.splice(0, 1);
start = calls.length;
await open();
check('缺主播页时旧地址仍显示清单，不替管理员选主播', !byId('li-send') && !byId('li-editor')
  && hasLink('#/live-interact/bilibili/502', '另一位') && reads(start, '/state'), JSON.stringify(calls.slice(start)));
start = calls.length;
await open('502');
check('缺主播页也能管理当前主播，页头无主播详情链接',
  byId('li-send') && byId('li-editor') && byId('li-history') && !byId('li-back').textContent
  && section.querySelector('h2').textContent.includes('另一位')
  && reads(start, '/state', '/settings?uid=502', '/history?uid=502&page=1'), JSON.stringify(calls.slice(start)));
globalThis.__store.pages.unshift(streamersPage);

if (failures.length) finish();
delete settingsByRoom['502'];
calls.length = 0;

// —— 进页 ——
await open('501');
await flush();
check('页面上有「所有人都看得见」的提醒', byId('li-reminder').textContent.includes('试发的内容直播间里所有人都看得见'));
const summary = byId('li-summary');
check('摘要显示当前账号与可用状态', summary.textContent.includes('发言账号') && summary.textContent.includes('不可用'));
check('摘要链接到连接页', summary.querySelector('a')?.getAttribute('href') === '#/links');
check('互动页没有发送账号单选', !section.querySelectorAll('input').some(input => input.type === 'radio'));
check('进页不发弹幕', sends().length === 0, JSON.stringify(calls));
check('再次进页只读状态、所选主播设置与记录，沿用已知上限',
  reads(0, '/state', '/settings?uid=501', '/history?uid=501&page=1'), JSON.stringify(calls));
check('不轮询', timers === 0, '排了 ' + timers + ' 次定时器');

// —— 字数 ——
byId('li-text').value = '你好呀';
byId('li-text').dispatchEvent({type: 'input'});
check('显示已输入字数与上限', byId('li-count').textContent.includes('已输入 3 字') && byId('li-count').textContent.includes('最多 20 字'),
  byId('li-count').textContent);
byId('li-outcome').value = 'DROPPED';
byId('li-outcome').dispatchEvent({type: 'change'});
await open('502');
await flush();
check('换了主播就换这个房间的上限', byId('li-count').textContent.includes('最多 30 字'), byId('li-count').textContent);
check('换主播后显示这位主播的设置和默认记录筛选', Number(byId('li-per-minute').value) === 6
  && !byId('li-outcome').value && byId('li-history').textContent.includes('第一条'));
check('超出上限时字数标红', (() => {
  byId('li-text').value = '一'.repeat(31);
  byId('li-text').dispatchEvent({type: 'input'});
  return byId('li-count').classList.contains('over');
})());
byId('li-text').value = '你好';
byId('li-text').dispatchEvent({type: 'input'});

// —— 试发：点两下只发一条，结果回来之前按钮是灰的 ——
byId('li-per-minute').value = '11';
byId('li-per-minute').dispatchEvent({type: 'input'});
start = calls.length;
byId('li-send').click();
byId('li-send').click();
byId('li-text').dispatchEvent({type: 'keydown', key: 'Enter', preventDefault() {}});
await flush();
check('点了才发，点三下只发一条', sends().length === 1, '发了 ' + sends().length + ' 条');
check('发的是选中的主播与写的字', sends()[0] && sends()[0].body.uid === '502' && sends()[0].body.text === '你好',
  JSON.stringify(sends()[0]));
check('结果回来之前不能再点', byId('li-send').disabled === true);
release();
await flush();
check('结果用一句人话显示', byId('li-result').textContent.includes('已发出'), byId('li-result').textContent);
check('结果回来之后又能点', byId('li-send').disabled === false);
check('试发后仍在当前主播页，未保存设置保留', section.querySelector('h2').textContent.includes('另一位')
  && Number(byId('li-per-minute').value) === 11 && barCount === 1
  && callsFor(start, '502'));

sendReply = {success: true, sent: false, uncertain: false, failure: 'TOO_FAST', failureText: '发得太快或重复',
  message: '同一个账号两条弹幕之间至少隔 3 秒，这条来得太快，没发（不排队）。稍等再发'};
byId('li-send').click();
await flush();
release();
await flush();
check('没发出时写清原因', byId('li-result').textContent.includes('没发出') && byId('li-result').textContent.includes('3 秒'),
  byId('li-result').textContent);
check('没发出不自动重发', sends().length === 2, '发了 ' + sends().length + ' 条');

// —— 在连接页换账号，再打开互动页 ——
const limitCalls = () => calls.filter(call => call.path === '/interact/danmaku/limit?uid=502').length;
const before = limitCalls();
state = {...state, choice: 'listener', account: {usable: true, name: '监听账号', uid: '42'}};
await page.refresh();
check('刷新后摘要显示新账号，链接还在', summary.textContent.includes('监听账号') && summary.textContent.includes('可用')
  && summary.querySelector('a')?.getAttribute('href') === '#/links');
check('刷新发现换了账号，重新查询房间字数上限', limitCalls() === before + 1);
check('全程没有多发弹幕', sends().length === 2);

// 试发回包丢失时若显示「没发」，管理员可能点第二次，直播间里收到两条。
sendReply = new Error('连接中断');
byId('li-send').click();
await flush();
release();
await flush();
check('连接中断时引导管理员核实发送结果', byId('li-result').textContent.includes('不确定')
  && byId('li-result').textContent.includes('发送记录'), byId('li-result').textContent);

// 关着总开关还能编辑下方内容，或把甲的定时计划存到了乙的直播间。
await page.reload();
await open('501');
await flush();
check('总开关关闭时显示原因且设置置灰', byId('li-features').disabled && !byId('li-off-note').hidden);
byId('li-enabled').checked = true;
byId('li-enabled').dispatchEvent({type: 'change'});
byId('li-timed').checked = true;
byId('li-add').click();
const planRow = () => byId('li-plans').querySelector('.li-plan');
check('新计划默认十分钟、轮流、安静时跳过', Number(planRow().querySelector('.li-minutes').value) === 10
  && planRow().querySelector('.li-order').value === 'cycle' && planRow().querySelector('.li-quiet').checked);
planRow().querySelector('.li-lines').value = '你好，{主播}\n欢迎';
planRow().querySelector('.li-minutes').value = '3';
await page.save();
check('保存后可见已生效与启用主播的名字', byId('li-settings-result').textContent.includes('已生效')
  && byId('li-summary').textContent.includes('示例主播'));
const saved = settingsByRoom['501'];
check('选中的主播有且只有一条计划', saved?.plans.length === 1 && saved.plans[0].minutes === 3
  && saved.plans[0].texts.length === 2 && saved.features.timed);
planRow().querySelector('.li-plan-on').checked = false;
planRow().querySelector('.li-plan-on').dispatchEvent({type: 'change'});
await page.save();
check('停用计划后写回同一条', settingsByRoom['501'].plans.length === 1 && !settingsByRoom['501'].plans[0].enabled);
planRow().querySelector('.li-remove').click();
await page.save();
check('删除计划后保存了空列表', settingsByRoom['501'].plans.length === 0);
await open('502');
await flush();
check('切换到另一位主播后显示自己的开关', !byId('li-enabled').checked && byId('li-features').disabled);

// 想查之前的试发或被丢掉的弹幕，却只能看第一屏或筛不到原因。
byId('li-next').click();
await flush();
check('可翻到第二页的试发', byId('li-page').textContent.includes('2 / 2') && byId('li-history').textContent.includes('上一页的试发'));
byId('li-outcome').value = 'DROPPED';
byId('li-outcome').dispatchEvent({type: 'change'});
await flush();
check('筛选后回第一页并显示原因', byId('li-page').textContent.includes('1 / 1') && byId('li-history').textContent.includes('排队已满'));

// 预览用了前一位主播的字数上限，或改了话术和免费礼物开关却没有保存。
const thanksKeys = Object.keys(defaultThanksTemplates);
check('五种答谢都有独立开关且默认关闭', thanksKeys.every(key => byId('li-' + key) && !byId('li-' + key).checked));
if (byId('li-gift')) {
  byId('li-enabled').checked = true;
  byId('li-enabled').dispatchEvent({type: 'change'});
  check('预览显示当前设置房间的上限和默认话术', byId('li-gift-preview').textContent.includes('小花花x3')
    && byId('li-gift-count').textContent.includes('30 字'));
  byId('li-gift').checked = true;
  byId('li-giftIncludeFree').checked = true;
  byId('li-giftWindowSeconds').value = '5';
  byId('li-follow-template').value = '谢谢{礼物}';
  byId('li-follow-template').dispatchEvent({type: 'input'});
  check('无效占位符不会被预览成能发送的话术', byId('li-follow-count').textContent.includes('不能使用')
    && byId('li-follow-count').textContent.includes('{礼物}'));
  byId('li-follow-template').value = '';
  byId('li-follow-template').dispatchEvent({type: 'input'});
  byId('li-gift-template').value = '😀'.repeat(31) + '{用户}';
  byId('li-gift-template').dispatchEvent({type: 'input'});
  check('修改话术立即按字符数显示拆条', byId('li-gift-count').textContent.includes('33 字')
    && byId('li-gift-count').textContent.includes('2 条') && byId('li-gift-preview').textContent.endsWith('小明'));
  await page.save();
  check('子选项、话术和开关只存到所选主播', settingsByRoom['502']?.features.gift
    && settingsByRoom['502'].thanks.giftIncludeFree && settingsByRoom['502'].thanks.giftWindowSeconds === 5
    && settingsByRoom['502'].thanks.templates.gift.endsWith('{用户}') && !settingsByRoom['501'].features.gift);
}

// 管理员在记录里分不清是哪一种答谢。
thanksHistory = true;
byId('li-outcome').value = '';
byId('li-reload').click();
await flush();
check('五种答谢记录各有中文功能名', ['礼物答谢', '上舰答谢', '醒目留言答谢', '关注答谢', '分享答谢']
  .every(label => byId('li-history').textContent.includes(label)));

// 管理员配好了欢迎却发给另一房间，或长 UID 在浏览器里被舍入。
check('三种新功能各有开关且默认关闭', ['guardWelcome', 'listedWelcome', 'pauseActivities']
  .every(key => byId('li-' + key) && !byId('li-' + key).checked));
check('免登录的识别限制写在欢迎设置里', section.textContent.includes('监听账号') && section.textContent.includes('可能不起作用'));
check('两种欢迎记录各有中文名', ['欢迎大航海进房', '欢迎指定的人进房']
  .every(label => byId('li-history').textContent.includes(label)));
if (byId('li-person-add')) {
  byId('li-person-add').click();
  const person = () => section.querySelector('.li-person');
  person().querySelector('.li-uid').value = '9007199254740993';
  person().querySelector('.li-alias').value = '小红';
  person().querySelector('.li-person-template').value = '欢迎{用户}';
  byId('li-minimumLevel').value = 'COMMANDER';
  byId('li-listedWelcome').checked = true;
  byId('li-pauseActivities').checked = true;
  byId('li-guardWelcome-template').value = '{主播}欢迎{等级}{用户}';
  byId('li-guardWelcome-template').dispatchEvent({type: 'input'});
  check('欢迎预览使用所选房间的名字和字数上限', byId('li-guardWelcome-preview').textContent.includes('另一位欢迎')
    && byId('li-guardWelcome-count').textContent.includes('30 字'));
  await page.save();
  const room = settingsByRoom['502'];
  check('完整名单和子选项随所选房间保存', room.welcome.people[0]?.uid === '9007199254740993'
    && room.welcome.people[0]?.alias === '小红' && room.welcome.people[0]?.template === '欢迎{用户}'
    && room.welcome.minimumLevel === 'COMMANDER' && room.features.listedWelcome && room.features.pauseActivities
    && !settingsByRoom['501'].features.listedWelcome);
  person().querySelector('.li-person-remove').click();
  await page.save();
  check('删掉的人不再留在名单里', !settingsByRoom['502'].welcome.people.length);
}

// 管理员无法调整匹配顺序，刷新后规则丢失，或者预览和记录分不清两种弹幕。
check('关键词和 PK 开关默认关闭', ['keywordReply', 'pkOpponent'].every(k => byId('li-' + k) && !byId('li-' + k).checked));
check('记录标明关键词回复和 PK 播报',
  await waitFor(() => ['关键词回复', 'PK 对手信息播报'].every(label => byId('li-history').textContent.includes(label))));
if (byId('li-rule-add')) {
  const rows = () => section.querySelectorAll('.li-rule');
  const fill = (row, word, reply) => {
    row.querySelector('.li-keywords').value = word;
    const input = row.querySelector('.li-reply');
    input.value = reply;
    input.dispatchEvent({type: 'input'});
  };
  byId('li-keywordReply').checked = true;
  byId('li-rule-add').click();
  fill(rows()[0], '群号', '{用户}好');
  check('回复旁显示实际文字和字数', rows()[0].querySelector('.li-reply-preview').textContent === '小明好'
    && rows()[0].querySelector('.li-reply-count').textContent.includes('3 字'));
  rows()[0].querySelector('.li-reply-add').click();
  rows()[0].querySelectorAll('.li-reply')[1].value = '另一句';
  byId('li-rule-add').click();
  fill(rows()[1], '群', '{主播}的群');
  rows()[1].querySelector('.li-rule-up').click();
  rows()[0].querySelector('.li-rule-on').checked = false;
  byId('li-pkOpponent').checked = true;
  byId('li-pkOpponent-template').value = '{主播}遇到{对手}，粉丝 {粉丝}';
  byId('li-pkOpponent-template').dispatchEvent({type: 'input'});
  check('PK 预览使用示例数字和当前主播', byId('li-pkOpponent-preview').textContent.includes('另一位遇到')
    && byId('li-pkOpponent-preview').textContent.includes('12.3万'));
  await page.save();
  const savedRules = settingsByRoom['502'].keywordRules;
  check('规则顺序、启停、多句回复与 PK 话术都保存', savedRules.length === 2 && !savedRules[0].enabled
    && savedRules[0].keywords[0] === '群' && savedRules[1].replies.join('/') === '{用户}好/另一句'
    && settingsByRoom['502'].pkTemplate.includes('{粉丝}') && settingsByRoom['502'].features.pkOpponent);
  rows()[0].querySelector('.li-rule-remove').click();
  await page.save();
  check('删除只影响当前主播的所选规则', settingsByRoom['502'].keywordRules.length === 1 && !settingsByRoom['501'].keywordRules.length);
}

const visitorSwitch = byId('li-pkFanWelcome');
check('PK 串门欢迎默认关闭，每场三位', visitorSwitch && !visitorSwitch.checked
  && Number(byId('li-pkFanWelcomeLimit').value) === 3
  && byId('li-pkFanWelcome-preview').textContent === '欢迎 小明 来串门');
check('记录显示 PK 串门欢迎', await waitFor(() => byId('li-history').textContent.includes('PK 串门欢迎')));
if (visitorSwitch) {
  const template = '{主播}欢迎{对手}家的{用户}（{牌子}）';
  visitorSwitch.checked = true;
  byId('li-pkFanWelcomeLimit').value = '12';
  byId('li-pkFanWelcome-template').value = template;
  byId('li-pkFanWelcome-template').dispatchEvent({type: 'input'});
  check('串门话术预览展开四个占位符', byId('li-pkFanWelcome-preview').textContent === '另一位欢迎小蓝家的小明（蓝星）');
  await page.save();
  await open('501');
  await flush();
  check('另一位主播保留默认串门设置', !byId('li-pkFanWelcome').checked
    && Number(byId('li-pkFanWelcomeLimit').value) === 3 && !byId('li-pkFanWelcome-template').value);
  await open('502');
  await flush();
  check('换回主播读到保存的开关、上限和话术', byId('li-pkFanWelcome').checked
    && Number(byId('li-pkFanWelcomeLimit').value) === 12 && byId('li-pkFanWelcome-template').value === template);
}

// 回到保存在途的主播，不把每分钟上限读回旧值再提交。
await open('501');
await flush();
byId('li-per-minute').value = '17';
byId('li-per-minute').dispatchEvent({type: 'input'});
const saving = holdReply('/interact/danmaku/settings', 'POST');
const savingDone = page.save();
const submitted = await saving.received;
await open('502');
start = calls.length;
await open('501');
await flush();
const shownWhileSaving = byId('li-per-minute').value;
check('保存在途时回到这位主播，表单不会读到旧设置', byId('li-editor').disabled
  && (!shownWhileSaving || Number(shownWhileSaving) === 17)
  && !calls.slice(start).some(call => call.path === '/interact/danmaku/settings?uid=501'),
  '表单上限=' + shownWhileSaving + '，请求=' + JSON.stringify(calls.slice(start).map(call => call.path)));
saving.respond();
await savingDone;
check('回到主播后保存成功，界面与已提交的设置一致', submitted.body.uid === '501'
  && settingsByRoom['501'].perMinute === 17 && Number(byId('li-per-minute').value) === 17
  && !byId('li-editor').disabled && byId('li-settings-result').textContent.includes('已生效'),
  '已存上限=' + settingsByRoom['501'].perMinute + '，表单上限=' + byId('li-per-minute').value);
start = calls.length;
byId('li-enabled').checked = !byId('li-enabled').checked;
byId('li-enabled').dispatchEvent({type: 'change'});
const statusAfterEdit = byId('li-settings-result').textContent;
const countAfterEdit = barCount;
await page.save();
const nextSave = calls.slice(start).find(call => call.method === 'POST');
check('只改总开关后清除上次保存成功的提示，再保存时上限不改回旧值', !statusAfterEdit.includes('已生效')
  && countAfterEdit === 1 && nextSave?.body.uid === '501'
  && nextSave.body.settings.perMinute === 17 && settingsByRoom['501'].perMinute === 17,
  '编辑后提示=' + statusAfterEdit + '，改动数=' + countAfterEdit
    + '，再次提交上限=' + nextSave?.body.settings.perMinute + '，已存上限=' + settingsByRoom['501'].perMinute);

// 保存回包失败时，乙页既不更新也不追发。回到甲应能知道这次没有保存成功。
byId('li-per-minute').value = '19';
byId('li-per-minute').dispatchEvent({type: 'input'});
const failingSave = holdReply('/interact/danmaku/settings', 'POST');
const failingSaveDone = page.save();
await failingSave.received;
await open('502');
await flush();
start = calls.length;
const otherSettings = byId('li-settings-result').textContent;
failingSave.respond({success: false, message: '主播设置未能写入磁盘'});
await failingSaveDone;
check('甲的保存失败不改乙的表单也不重取', calls.length === start && byId('li-settings-result').textContent === otherSettings);
await open('501');
await flush();
const failedStatus = byId('li-settings-result').textContent;
check('回到保存失败的主播时仍可看到失败或未保存', /未能写入|未保存/.test(failedStatus)
  && !failedStatus.includes('已生效') && settingsByRoom['501'].perMinute === nextSave?.body.settings.perMinute, failedStatus);

// 已在别处完成的保存要保留结果，回来看表单时再读当前值。
byId('li-per-minute').value = '18';
byId('li-per-minute').dispatchEvent({type: 'input'});
const hiddenSave = holdReply('/interact/danmaku/settings', 'POST');
const hiddenSaveDone = page.save();
await hiddenSave.received;
await open('502');
await flush();
start = calls.length;
const otherRate = byId('li-per-minute').value;
const otherStatus = byId('li-settings-result').textContent;
hiddenSave.respond();
await hiddenSaveDone;
check('甲的保存成功不改乙的表单也不重取乙的数据', settingsByRoom['501'].perMinute === 18
  && calls.slice(start).every(call => call.path === '/interact/danmaku/state')
  && byId('li-per-minute').value === otherRate && byId('li-settings-result').textContent === otherStatus);
settingsByRoom['501'] = {...settingsByRoom['501'], perMinute: 20};
await open('501');
await flush();
check('回到已保存的主播时，显示保存结果和当前设置', Number(byId('li-per-minute').value) === 20
  && byId('li-settings-result').textContent.includes('已生效'), byId('li-per-minute').value);

// 返回试发在途的主播，按钮和回车都不能重复提交。
const sending = holdReply('/interact/danmaku/test', 'POST');
const firstSend = sends().length;
byId('li-text').value = '慢回包';
byId('li-send').click();
await sending.received;
await open('502');
await open('501');
await flush();
const stillDisabled = byId('li-send').disabled;
const textCleared = byId('li-text').value === '';
byId('li-text').value = '慢回包';
byId('li-send').click();
byId('li-text').dispatchEvent({type: 'keydown', key: 'Enter', preventDefault() {}});
const sentUids = sends().slice(firstSend).map(call => call.body.uid).join(',');
check('回到试发在途的主播时输入已清空，按钮仍禁用且只发一条', textCleared && stillDisabled && sentUids === '501',
  '按钮禁用=' + stillDisabled + '，试发 UID=' + sentUids);
sending.respond({success: true, sent: true, message: '已发出'});
if (sentUids !== '501') release();
await flush();
check('在返回的主播页收到试发结果，按钮恢复', !byId('li-send').disabled && byId('li-result').textContent.includes('已发出'),
  byId('li-result').textContent);

// 地址已是乙，但宿主还没调乙的 refresh。
await open('502');
await open('501');
await flush();
const pendingState = holdReply('/interact/danmaku/state');
const refreshing = page.refresh();
await pendingState.received;
location.hash = '#/live-interact/bilibili/502';
start = calls.length;
const oldTitle = byId('li-title').textContent;
pendingState.respond({...state, rooms: [{...state.rooms[0], name: '迟到的主播名'}, state.rooms[1]]});
await refreshing;
await flush();
check('地址已换主播，旧状态回包不重画也不追发设置和记录', calls.length === start && byId('li-title').textContent === oldTitle,
  JSON.stringify(calls.slice(start).map(call => call.path)));

// 记录缩成一页时，离开的页面无需补读第一页。
thanksHistory = false;
await open('502');
await flush();
const pendingHistory = holdReply('/interact/danmaku/history?uid=502&page=2');
byId('li-next').click();
await pendingHistory.received;
location.hash = '#/settings';
start = calls.length;
const oldRecords = byId('li-history').textContent;
pendingHistory.respond({success: true, rows: [], total: 0, pageSize: 20});
await flush();
check('离页后第二页记录回包不重画也不补取第一页', calls.length === start && byId('li-history').textContent === oldRecords,
  JSON.stringify(calls.slice(start).map(call => call.path)));

// 试发回包前离页，返回时可以继续试发。
await open('502');
await flush();
const hiddenSend = holdReply('/interact/danmaku/test', 'POST');
byId('li-text').value = '这条回包会迟到';
byId('li-send').click();
await hiddenSend.received;
location.hash = '#/settings';
start = calls.length;
const oldResult = byId('li-result').textContent;
hiddenSend.respond({success: true, sent: true, message: '已发出'});
await flush();
check('离页后的试发回包不更新结果也不重取', calls.length === start && byId('li-result').textContent === oldResult,
  JSON.stringify(calls.slice(start).map(call => call.path)));
await open('502');
await flush();
check('回到主播时已结束的试发不再占用按钮', !byId('li-send').disabled && !byId('li-result').textContent.includes('正在发送'));

// 设置和字数上限的回包同样要等页面仍显示该主播才应用。
state = {...state, choice: 'speaker'};
const hiddenSettings = holdReply('/interact/danmaku/settings?uid=502');
const hiddenLimit = holdReply('/interact/danmaku/limit?uid=502');
await open('502');
await Promise.all([hiddenSettings.received, hiddenLimit.received]);
location.hash = '#/settings';
const oldCount = byId('li-count').textContent;
hiddenSettings.respond();
hiddenLimit.respond({success: true, limit: 25, fromPlatform: true});
await flush();
check('离页后的设置和字数上限回包不重画', byId('li-editor').disabled && byId('li-count').textContent === oldCount);

settingsByRoom['501'] = {...blankSettings, enabled: true};
settingsByRoom['502'] = {...blankSettings, enabled: true, perMinute: 8};
await openSettings('501');
editRate(13);
byId('li-gift-template').value = '谢谢{用户}';
byId('li-gift-template').dispatchEvent({type: 'input'});
globalThis.__store.effects = {};
await page.reload();
const firstCount = barCount;
await openSettings('502');
const otherRateWithDraft = byId('li-per-minute').value;
const otherDraftLink = byId('li-other-drafts')?.querySelector('a');
const otherDraftCount = page.changeCount();
location.hash = '#/log';
page.leave();
await page.reload();
await page.refresh();
await openSettings('501');
check('换主播或换页后，未保存的设置没有悄悄丢失', firstCount === 1 && otherDraftCount === 1
  && Number(otherRateWithDraft) === 8 && otherDraftLink?.getAttribute('href') === '#/live-interact/bilibili/501'
  && otherDraftLink.textContent.includes('示例主播') && !byId('li-save') && !byId('li-settings-result').textContent.includes('尚未保存')
  && Number(byId('li-per-minute').value) === 13 && byId('li-gift-template').value === '谢谢{用户}',
  '换回甲后的上限=' + byId('li-per-minute').value + '，乙页的改动数=' + otherDraftCount);
await resetSettings();

await openSettings('501');
editRate(12);
await openSettings('502');
editRate(14);
check('两位主播都有草稿时，底部显示两处改动', barCount === 2 && page.changeCount() === 2,
  '底部改动数=' + barCount + '，草稿主播数=' + page.changeCount());
const beforeBoth = calls.length;
await page.save();
const both = settingsPosts(beforeBoth).map(({body}) => [body.uid, body.settings.perMinute]).sort();
check('两位主播的草稿都提交，设置没有存到另一位名下', JSON.stringify(both) === JSON.stringify([['501', 12], ['502', 14]])
  && barCount === 0 && settingsByRoom['501']?.perMinute === 12 && settingsByRoom['502']?.perMinute === 14,
  '提交=' + JSON.stringify(both) + '，剩余改动数=' + barCount);
await resetSettings();

const rejection = '礼物答谢话术最多 60 字';
settingsRejections.set('501', rejection);
await openSettings('501');
editRate(15);
byId('li-gift-template').value = '长'.repeat(61);
byId('li-gift-template').dispatchEvent({type: 'input'});
await openSettings('502');
editRate(16);
await page.save();
const rejectionOnOtherPage = byId('li-other-drafts')?.textContent;
await openSettings('501');
check('部分保存失败后，留下被拒的草稿和原文，只扣掉成功的改动', barCount === 1 && page.changeCount() === 1
  && Number(byId('li-per-minute').value) === 15 && byId('li-gift-template').value.length === 61
  && byId('li-settings-result').textContent.includes(rejection)
  && rejectionOnOtherPage?.includes(rejection) && !settingsByRoom['501'] && settingsByRoom['502']?.perMinute === 16,
  '剩余改动数=' + barCount + '，甲的表单上限=' + byId('li-per-minute').value
    + '，乙的已存上限=' + settingsByRoom['502']?.perMinute + '，甲的提示=' + byId('li-settings-result').textContent);
await resetSettings();

await openSettings('501');
editRate(9);
await openSettings('502');
editRate(10);
const beforeDiscard = calls.length;
await page.reload();
const afterDiscard = byId('li-per-minute').value;
await openSettings('501');
check('放弃清掉两位主播的草稿、还原服务端设置且不发送保存请求', barCount === 0 && page.changeCount() === 0
  && Number(afterDiscard) === blankSettings.perMinute && Number(byId('li-per-minute').value) === blankSettings.perMinute
  && settingsPosts(beforeDiscard).length === 0,
  '放弃后乙的上限=' + afterDiscard + '，甲的上限=' + byId('li-per-minute').value
    + '，保存请求=' + settingsPosts(beforeDiscard).length);
await resetSettings();

const summaryAfterSaving = [];
for (const [uid, viewName] of [['502', '乙页'], ['', '清单页'], [removedUid, '记录页']]) {
  settingsByRoom['501'] = {...blankSettings, enabled: true};
  settingsByRoom['502'] = {...blankSettings, enabled: true};
  state.rooms.forEach(room => { room.autoEnabled = true; });
  await openSettings('501');
  byId('li-enabled').checked = false;
  byId('li-enabled').dispatchEvent({type: 'change'});
  if (uid === '502') await openSettings(uid);
  else await open(uid);
  const before = byId('li-summary-text').textContent;
  const from = calls.length;
  await page.save();
  const after = byId('li-summary-text').textContent;
  const ok = before.includes('示例主播') && !after.includes('示例主播') && after.includes('另一位')
    && settingsByRoom['501'].enabled === false && barCount === 0
    && calls.slice(from).some(call => call.method === 'GET' && call.path === '/interact/danmaku/state');
  summaryAfterSaving.push({viewName, after, ok});
}
check('在其他主播页、清单页或记录页保存后，摘要立即移除已关闭的主播',
  summaryAfterSaving.every(({ok}) => ok), summaryAfterSaving.map(({viewName, after}) => viewName + '=' + after).join('，'));
await resetSettings();

const summaryWarning = '设置已保存，但上面的摘要没能更新。刷新页面可重新读取。';
const failedSummaries = [];
for (const [uid, viewName, reply] of [
  ['502', '乙页', {success: false, message: '读取失败'}],
  ['', '清单页', new Error('无法连接到服务器')],
  [removedUid, '记录页', {success: false}],
]) {
  settingsByRoom['501'] = {...blankSettings, enabled: true};
  state.rooms.find(room => room.uid === '501').autoEnabled = true;
  await openSettings('501');
  byId('li-enabled').checked = false;
  byId('li-enabled').dispatchEvent({type: 'change'});
  await open(uid);
  const oldSummary = byId('li-summary-text').textContent;
  const failedRead = holdReply('/interact/danmaku/state');
  const saveDone = page.save();
  await failedRead.received;
  failedRead.respond(reply);
  await saveDone;
  const warning = byId('li-load-error');
  const shown = !warning.hidden && warning.textContent === summaryWarning;
  const saved = settingsByRoom['501'].enabled === false && barCount === 0;
  const kept = oldSummary.includes('示例主播') && byId('li-summary-text').textContent === oldSummary;
  await page.refresh();
  const recovered = warning.hidden && !byId('li-summary-text').textContent.includes('示例主播');
  await openSettings('501');
  const success = byId('li-settings-result').textContent.includes('已生效');
  failedSummaries.push({viewName, shown, saved, kept, recovered, success});
}
check('保存成功后摘要没更新，页面却看不出来',
  failedSummaries.every(({shown, saved, kept, recovered, success}) => shown && saved && kept && recovered && success),
  JSON.stringify(failedSummaries));
await resetSettings();

const malformedSummaries = [];
for (const [uid, field, malformed] of [
  ['', 'rooms', () => ({rooms: {}})],
  ['', 'historyRooms', () => ({historyRooms: {}})],
  ...['', '502', removedUid].flatMap(uid => [
    [uid, 'rooms 中有 null', () => ({rooms: [...state.rooms, null]})],
    [uid, 'account.name 无法转成文字', () => ({account: {...state.account, name: {toString: null}}})],
  ]),
]) {
  settingsByRoom['501'] = {...blankSettings, enabled: true};
  state.rooms.find(room => room.uid === '501').autoEnabled = true;
  await openSettings('501');
  byId('li-enabled').checked = false;
  byId('li-enabled').dispatchEvent({type: 'change'});
  await open(uid);
  const oldSummary = byId('li-summary-text').textContent;
  const read = holdReply('/interact/danmaku/state');
  const saveDone = page.save().catch(error => error.message);
  await read.received;
  read.respond({...state, ...malformed()});
  const error = await saveDone;
  const warning = byId('li-load-error');
  const shown = !warning.hidden && warning.textContent === summaryWarning;
  const saved = settingsByRoom['501'].enabled === false && barCount === 0;
  const kept = oldSummary.includes('示例主播') && byId('li-summary-text').textContent === oldSummary;
  await openSettings('501');
  const success = byId('li-settings-result').textContent.includes('已生效');
  malformedSummaries.push({uid: uid || '清单页', field, error, shown, saved, kept, success});
  await resetSettings();
}
check('摘要回包异常时保存看起来像出错了',
  malformedSummaries.every(({error, shown, saved, kept, success}) => !error && shown && saved && kept && success),
  JSON.stringify(malformedSummaries));

const batchSummaries = [];
for (const [uid, viewName] of [['', '清单页'], ['501', '首笔对应的主播页']]) {
  await openSettings('501');
  editRate(12);
  await openSettings('502');
  editRate(14);
  if (uid) await openSettings(uid);
  else await open();
  const from = calls.length;
  const summaryRead = holdReply('/interact/danmaku/state');
  const firstPost = holdReply('/interact/danmaku/settings', 'POST');
  const saveDone = page.save();
  await firstPost.received;
  const secondPost = holdReply('/interact/danmaku/settings', 'POST');
  firstPost.respond();
  const firstArrival = await Promise.race([
    secondPost.received.then(() => '第二位主播提交'),
    summaryRead.received.then(() => '摘要读取'),
  ]);
  if (firstArrival === '摘要读取') summaryRead.respond();
  await secondPost.received;
  const deferred = !calls.slice(from).some(call => call.path === '/interact/danmaku/state');
  secondPost.respond();
  await summaryRead.received;
  summaryRead.respond();
  await saveDone;
  const posts = settingsPosts(from).map(({body}) => body.uid).join('、');
  const reads = calls.slice(from).filter(call => call.path === '/interact/danmaku/state').length;
  batchSummaries.push({viewName, firstArrival, deferred, posts, reads, remaining: barCount});
  await resetSettings();
}
check('批量保存时，第二位主播的保存被摘要读取卡住',
  batchSummaries.every(({deferred, posts, reads, remaining}) => deferred && posts === '501、502' && reads === 1 && remaining === 0),
  JSON.stringify(batchSummaries));

await openSettings('501');
editRate(11);
const beforeRepeat = calls.length;
const firstSave = holdReply('/interact/danmaku/settings', 'POST');
const firstSaveDone = page.save();
await firstSave.received;
const secondSaveDone = page.save();
firstSave.respond();
await Promise.all([firstSaveDone, secondSaveDone]);
const submittedUids = settingsPosts(beforeRepeat).map(call => call.body.uid);
check('保存回包前再点保存，同一位主播只提交一次', submittedUids.length === 1 && submittedUids[0] === '501',
  '保存请求的主播=' + JSON.stringify(submittedUids));

finish();
