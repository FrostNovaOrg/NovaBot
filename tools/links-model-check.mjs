/**
 * 连接页视图模型的十档对照
 *
 * 连接页要在「登录态 × 机器人态」这九种组合下都说得对，而这九种在真机上凑齐一次的代价极高：
 * 掉登录要等凭据过期或手动退出，机器人掉线要去把 OneBot 实现停掉，未配置那一档更是
 * 只在刚装好的机器上出现一次。卡片的显隐、灯色与那句关键话因此被切成纯函数
 * （config-ui/links-model.js，不碰 DOM 也不发请求），本文件喂它十份回包逐档对答案。
 *
 * 另有一档核对未装平台插件时平台卡不出现。
 *
 * 本文件里没有任何一个直播平台的名字：平台卡的标题取自插件登记时报的显示名，
 * 夹具因此用一个虚构的名字——核心认得的只是「有这么一张卡」。
 *
 * 用 node 直接跑：
 *   node tools/links-model-check.mjs
 * 十档全对时返回 0。有差异时打印差异并返回 1。
 */

import {accountCaption, cardAnchor, linksModel, resolveTarget, targetOptions}
  from '../core/nova-core/src/main/resources/config-ui/links-model.js';
import {withPluginSteps} from '../core/nova-core/src/main/resources/config-ui/home-model.js';
import {phrase, term} from '../core/nova-core/src/main/resources/config-ui/core.js';
import {store} from '../core/nova-core/src/main/resources/config-ui/store.js';
import {readFileSync} from 'node:fs';
import {dirname, join} from 'node:path';
import {fileURLToPath} from 'node:url';

/** 探针的原样形态，与 /api/status 里 health 那一项逐字段同形 */
function probe(name, scope, level, summary, advice, loginState) {
  return {name, scope, level, summary, advice: advice || '', loginState: !!loginState};
}

/** 登录态探针，三档各一份。advice 那句正是掉登录时卡上要显示的话 */
const LOGIN_PROBE = {
  'in': probe('平台登录', 'PLATFORM', 'OK', '正常（uid 12345678）', '', true),
  'anon': probe('平台登录', 'PLATFORM', 'DEGRADED', '匿名模式（未登录）',
    '匿名下取不到完整数据，配好账号后重启即可', true),
  'out': probe('平台登录', 'PLATFORM', 'DOWN', '未登录',
    '动态通知已停，直播推送不受影响。请扫描本卡上的二维码完成登录', true),
};

/** 机器人探针，三档各一份 */
const BOT_PROBE = {
  'ok': probe('机器人连接', 'BOT', 'OK', '默认：HTTP 正常 / 账号 在线 / WS 正常'),
  'down': probe('机器人连接', 'BOT', 'DOWN', '默认 的 QQ 账号已掉线，接口仍可调用但消息不会送达',
    '请到 OneBot 实现的界面重新扫码登录'),
  'none': probe('机器人连接', 'BOT', 'DOWN', '未配置任何机器人',
    '请在「连接」页填写地址与端口'),
};

function status(loginState, botState, patch) {
  return Object.assign({
    success: true,
    health: [LOGIN_PROBE[loginState], BOT_PROBE[botState]],
    // 未配置那一档的判据是「一个推送平台都没注册出来」，与首页同一条
    senders: botState === 'none' ? [] : ['默认'],
    queue: {pending: botState === 'down' ? 7 : 0, dropped: 0},
    users: [], runtime: {}, version: '5.1.0',
  }, patch || {});
}

function login(loginState) {
  const base = {platform: 'demo', displayName: '某直播平台'};
  if (loginState === 'in') {
    return {success: true, accounts: [Object.assign({loggedIn: true, accountId: '12345678',
      credentialNote: '自动续期已开，凭据有效'}, base)]};
  }
  if (loginState === 'anon') {
    return {success: true, accounts: [Object.assign({loggedIn: false, accountId: null,
      disabledReason: '匿名模式：取不到需要登录才能看的数据'}, base)]};
  }
  return {success: true, accounts: [Object.assign({loggedIn: false, accountId: null,
    qrCode: 'iVBORw0KGgo='}, base)]};
}

/** 插件登记的连接卡，一张 */
const ONE_CARD = [{id: 'demo', displayName: '某直播平台'}];

// ── 十档 ─────────────────────────────────────────────────────────────
// 每档写明登录态、机器人态、平台插件和预期的卡片。
// 期望里的 say 是「这一档必须说出口的那句话」，按子串比——灯色对了而话没说，
// 使用者仍然不知道该做什么，而那正是这一页存在的理由。
const PLATFORM_AND_BOT = ['platform', 'bot'];

const CASES = [
  {name: '已登录 × 机器人正常', login: 'in', bot: 'ok',
    expect: {cards: PLATFORM_AND_BOT, level: ['ok', 'ok'], say: ['已登录', 'HTTP 正常']}},
  {name: '已登录 × 机器人掉线', login: 'in', bot: 'down',
    expect: {cards: PLATFORM_AND_BOT, level: ['ok', 'err'], say: ['已登录', '队列积压 7 条']}},
  {name: '已登录 × 机器人未配置', login: 'in', bot: 'none',
    expect: {cards: PLATFORM_AND_BOT, level: ['ok', 'off'], say: ['已登录', '尚未连接机器人']}},

  {name: '匿名 × 机器人正常', login: 'anon', bot: 'ok',
    expect: {cards: PLATFORM_AND_BOT, level: ['off', 'ok'], say: ['匿名', 'HTTP 正常']}},
  {name: '匿名 × 机器人掉线', login: 'anon', bot: 'down',
    expect: {cards: PLATFORM_AND_BOT, level: ['off', 'err'], say: ['匿名', '队列积压 7 条']}},
  {name: '匿名 × 机器人未配置', login: 'anon', bot: 'none',
    expect: {cards: PLATFORM_AND_BOT, level: ['off', 'off'], say: ['匿名', '尚未连接机器人']}},

  {name: '未登录 × 机器人正常', login: 'out', bot: 'ok',
    expect: {cards: PLATFORM_AND_BOT, level: ['err', 'ok'], say: ['动态通知已停', 'HTTP 正常']}},
  {name: '未登录 × 机器人掉线', login: 'out', bot: 'down',
    expect: {cards: PLATFORM_AND_BOT, level: ['err', 'err'], say: ['动态通知已停', '队列积压 7 条']}},
  {name: '未登录 × 机器人未配置', login: 'out', bot: 'none',
    expect: {cards: PLATFORM_AND_BOT, level: ['err', 'off'], say: ['动态通知已停', '尚未连接机器人']}},

  // 平台卡该整张不出现。上面九档里它一直在，少了这一档「显隐」那一列就是恒真的
  {name: '没装平台插件', login: 'in', bot: 'ok', cards: [],
    expect: {cards: ['bot'], level: ['ok'], say: ['HTTP 正常'], noAnchor: true}},
];

// ── 跑 ─────────────────────────────────────────────────────────────────
const bad = [];
const rows = [];

for (const item of CASES) {
  const cards = item.cards === undefined ? ONE_CARD : item.cards;
  const model = linksModel(status(item.login, item.bot), login(item.login), cards);

  const shown = model.cards.filter(c => c.show);
  const kinds = shown.map(c => c.kind);
  const level = shown.map(c => c.level);
  // 「说了没说」按整张卡的可见文字比：话落在 caption 还是 note 上是渲染的事，
  // 判据只问使用者读不读得到那句
  const text = shown.map(c => [c.caption, c.note, c.advice].join(' '));

  const want = item.expect;
  const fail = [];
  if (kinds.join(',') !== want.cards.join(',')) fail.push(`显隐 期望 [${want.cards}] 实得 [${kinds}]`);
  if (level.join(',') !== want.level.join(',')) fail.push(`灯色 期望 [${want.level}] 实得 [${level}]`);
  want.say.forEach((s, i) => {
    if (s && !(text[i] || '').includes(s)) fail.push(`第 ${i + 1} 张卡没说「${s}」，实得「${text[i]}」`);
  });

  // 首页链路的站点要落到本页对应的卡上。没装平台插件时那一站没有落点，
  // 此时必须回空串而不是回一个页面上不存在的锚——那种锚点跳过去什么也不会发生
  const platformAnchor = cardAnchor(model, 'platform');
  if (want.noAnchor && platformAnchor !== '') fail.push(`平台站不该有落点，实得「${platformAnchor}」`);
  if (!want.noAnchor && !platformAnchor) fail.push('平台站少了落点');
  if (cardAnchor(model, 'bot') !== 'bot') fail.push('机器人站的落点不是 bot 卡');
  if (cardAnchor(model, 'self') !== '') fail.push('本机站不该在连接页有落点，实得「' + cardAnchor(model, 'self') + '」');

  rows.push([item.name, kinds.join('/'), level.join('/'), fail.length ? '红' : '绿'].join('\t'));
  if (fail.length) bad.push(item.name + '：' + fail.join('；'));
}

// ── 测试消息的目标只能来自名单 ────────────────────────────────────────
// 「手填拒」不是靠界面上没有那个输入框来保证的：把它做成一个纯函数，
// 界面换几次版这条判据都还在。没有这一格的话，删掉输入框那一刻它就成立，
// 而下一个人为了「方便」把框加回来时，没有任何东西会红
const OPTIONS = targetOptions(
  {items: [{sender: '默认', num: 12345678, name: '开播通知群', memberCount: 42, admin: true, configured: true}]},
  {items: [{sender: '默认', num: 87654321, nickname: '小号', remark: '', configured: false}]});

const pickBad = [];
if (OPTIONS.length !== 2) pickBad.push('名单该有 2 条，实得 ' + OPTIONS.length);

const good = resolveTarget(OPTIONS, OPTIONS[0].key);
if (!good.ok) pickBad.push('名单里的目标该放行，实得拒：' + good.reason);
if (good.ok && (good.platform !== '默认' || good.type !== 1 || good.num !== 12345678)) {
  pickBad.push('放行的那条拆错了：' + JSON.stringify(good));
}

// 反面四例：手打一个名单外的群号必须被拒。这一条正是「不许手填号码」的实质
for (const forged of ['默认|1|999', '|1|12345678', '默认|1|', '']) {
  const verdict = resolveTarget(OPTIONS, forged);
  if (verdict.ok) pickBad.push('名单外的「' + forged + '」被放行了');
}

console.log(['档', '出了哪几张卡', '灯色', '判定'].join('\t'));
rows.forEach(r => console.log(r));
console.log('目标名单\t' + OPTIONS.length + ' 条\t手填 4 例\t' + (pickBad.length ? '红' : '绿'));

const capBad = [];
if (accountCaption({accountId: '123', accountName: '柚子'}) !== '已登录 · 柚子 · UID 123') {
  capBad.push('接口有昵称时应显名，实得「' + accountCaption({accountId: '123', accountName: '柚子'}) + '」');
}
if (accountCaption({accountId: '123'}) !== '已登录 · 账号 123') {
  capBad.push('接口失败只显 uid，实得「' + accountCaption({accountId: '123'}) + '」');
}
if (accountCaption({accountId: '123', accountName: '  '}) !== '已登录 · 账号 123') {
  capBad.push('空白昵称应视同没有，实得「' + accountCaption({accountId: '123', accountName: '  '}) + '」');
}

if (bad.length || pickBad.length || capBad.length) {
  console.error('\n对不上 ' + (bad.length + pickBad.length + capBad.length) + ' 处：');
  bad.forEach(b => console.error('  ' + b));
  pickBad.forEach(b => console.error('  目标名单：' + b));
  capBad.forEach(b => console.error('  昵称：' + b));
  process.exit(1);
}
console.log('昵称\t阳显名 / 阴显 uid\t' + (capBad.length ? '红' : '绿'));

// ── phrase 三档：有词／无词／只缺 bot.impl ────────────────────────────────
// 三问各自 try/catch，末尾汇总，不得 assert 短路。
const phraseReds = [];
const prevVocab = store.vocab;

function askPhrase(name, fn) {
  try {
    fn();
  } catch (err) {
    phraseReds.push(name + '：' + (err && err.message ? err.message : String(err)));
  }
}

askPhrase('①有词含「NapCat 等」', () => {
  store.vocab = {'bot.impl': 'NapCat', 'bot.platform': 'QQ'};
  const got = phrase('bot.impl', v => '机器人（' + v + ' 等）', '机器人');
  if (!got.includes('NapCat 等')) {
    throw new Error('实得「' + got + '」');
  }
});

askPhrase('②无词恰为「机器人」且不含「（」', () => {
  store.vocab = {};
  const got = phrase('bot.impl', v => '机器人（' + v + ' 等）', '机器人');
  if (got !== '机器人' || got.includes('（')) {
    throw new Error('实得「' + got + '」');
  }
});

askPhrase('③log 那句无词时不含「（」且含「机器人的日志」', () => {
  store.vocab = {'bot.platform': 'QQ'};
  const got = phrase('bot.impl',
    v => term('bot.platform', '聊天平台') + ' 机器人（' + v + '）的日志不在此处，请在其自身的界面中查看。',
    '机器人的日志不在此处，请在机器人自身的界面中查看。');
  if (got.includes('（') || !got.includes('机器人的日志')) {
    throw new Error('实得「' + got + '」');
  }
});

store.vocab = prevVocab;
console.log('phrase 三档\t跑了 3 格\t红 ' + phraseReds.length + ' 格\t' + (phraseReds.length ? '红' : '绿'));
if (phraseReds.length) {
  console.error('\nphrase 三档对不上 ' + phraseReds.length + ' 处：');
  phraseReds.forEach(line => console.error('  ' + line));
  process.exit(1);
}

// ── 阴性：无申报不崩 ────────────────────────────────────────────────────
const negReds = [];
function askNeg(name, fn) {
  try {
    fn();
  } catch (err) {
    negReds.push(name + '：' + (err && err.message ? err.message : String(err)));
  }
}

askNeg('未装插件时卡集只有机器人卡', () => {
  const model = linksModel(status('in', 'ok'), login('in'), []);
  const kinds = model.cards.filter(c => c.show).map(c => c.kind);
  if (kinds.join(',') !== 'bot') {
    throw new Error('实得 [' + kinds + ']');
  }
});

askNeg("cardAnchor(model,'bot')==='bot'", () => {
  const model = linksModel(status('in', 'ok'), login('in'), []);
  if (cardAnchor(model, 'bot') !== 'bot') {
    throw new Error('实得「' + cardAnchor(model, 'bot') + '」');
  }
});

askNeg("cardAnchor(model,'platform')===''", () => {
  const model = linksModel(status('in', 'ok'), login('in'), []);
  if (cardAnchor(model, 'platform') !== '') {
    throw new Error('实得「' + cardAnchor(model, 'platform') + '」');
  }
});

askNeg('withPluginSteps 恰四步 lock/bot/account/test', () => {
  const keys = withPluginSteps(undefined, {}).map(s => s.key);
  if (keys.join('/') !== 'lock/bot/account/test') {
    throw new Error('实得 ' + keys.join('/'));
  }
});

askNeg('适配器不在场时入口保持隐藏、工程日志只剩那句话', () => {
  const root = join(dirname(fileURLToPath(import.meta.url)), '..');
  const html = readFileSync(join(root, 'core/nova-core/src/main/resources/config-ui/index.html'), 'utf8');
  const main = readFileSync(join(root, 'core/nova-core/src/main/resources/config-ui/main.js'), 'utf8');
  const log = readFileSync(join(root, 'core/nova-core/src/main/resources/config-ui/log.js'), 'utf8');
  if (!html.includes('id="bot-entry"') || !html.includes('style="display:none"')) {
    throw new Error('#bot-entry 须默认 display:none');
  }
  const entryTag = html.slice(html.indexOf('id="bot-entry"') - 40, html.indexOf('id="bot-entry"') + 80);
  if (!entryTag.includes('display:none')) {
    throw new Error('#bot-entry 标签须带 display:none，实得「' + entryTag + '」');
  }
  if (!/api\('\/bot\/console'\)[\s\S]{0,400}\.catch\(\(\) => \{\}\)/.test(main)) {
    throw new Error('main.js 问 /bot/console 失败须 catch 空操作');
  }
  if (!/api\('\/bot\/console'\)[\s\S]{0,250}catch \(e\) \{\s*return;/.test(log)) {
    throw new Error('log.js 问 /bot/console 失败须 return，只留那句话');
  }
  if (html.includes('id="eng-bot"') === false) {
    throw new Error('缺 #eng-bot');
  }
});

console.log('阴性\t跑了 5 格\t红 ' + negReds.length + ' 格\t' + (negReds.length ? '红' : '绿'));
if (negReds.length) {
  console.error('\n阴性对不上 ' + negReds.length + ' 处：');
  negReds.forEach(line => console.error('  ' + line));
  process.exit(1);
}

const official = {id: 'qqbot', displayName: 'QQ 官方机器人', botLink: true};
const connected = {...probe('官方机器人连接', 'BOT', 'OK', '已连接 · 小助手'), card: official.id};
const rejected = {...probe('官方机器人凭据', 'BOT', 'DOWN', 'AppID 或 AppSecret 不对，请到连接页重填',
  '核对 QQ 开放平台上的凭据'), card: official.id};
const officialCases = [
  ['官方在线，NapCat 掉线', 'down', [connected], 'ok', connected, 'err', 'p-demo', ONE_CARD],
  ['官方凭据错误，NapCat 在线', 'ok', [connected, rejected], 'err', rejected, 'ok', 'p-demo', ONE_CARD],
  ['官方未配置，NapCat 在线', 'ok', [], 'off', null, 'ok', 'p-demo', ONE_CARD],
  ['只有未配置的官方卡', 'none', [], 'off', null, 'off', '', []],
  ['只配 QQ 官方机器人', 'none', [connected], 'ok', connected, 'off', 'p-demo', ONE_CARD],
  ['官方凭据错误，NapCat 未配置', 'none', [rejected], 'err', rejected, 'off', 'p-demo', ONE_CARD, []],
];
const officialReds = [];
for (const [name, bot, claims, level, source, napLevel, platform, cards, onlyOfficialSenders = ['qq-official']] of officialCases) {
  const base = status('in', bot);
  const meta = claims.length ? {id: official.id, displayName: official.displayName} : official;
  const onlyOfficial = bot === 'none' && claims.length > 0;
  if (onlyOfficial) {
    base.senders = onlyOfficialSenders;
    base.health = base.health.filter(item => item.scope !== 'BOT');
  }
  const model = linksModel({...base, health: base.health.concat(claims)}, login('in'),
    [meta, ...cards]);
  const qq = model.cards.find(card => card.id === official.id);
  const nap = model.cards.find(card => card.key === 'bot');
  const fails = [];
  if (qq.kind !== 'bot-plugin' || qq.level !== level || qq.caption !== (source?.summary || '尚未配置')
      || qq.advice !== (source?.advice || '')) {
    fails.push('官方卡实得 ' + JSON.stringify(qq));
  }
  const napCaption = onlyOfficial ? '未使用（已在用 QQ 官方机器人）'
    : bot === 'none' ? '尚未连接机器人' : BOT_PROBE[bot].summary;
  if (nap.level !== napLevel || !nap.caption.includes(napCaption)
      || (bot !== 'none' && nap.advice !== BOT_PROBE[bot].advice)) {
    fails.push('NapCat 卡实得 ' + JSON.stringify(nap));
  }
  if (cardAnchor(model, 'platform') !== platform || cardAnchor(model, 'bot') !== 'bot') {
    fails.push('落点实得 ' + cardAnchor(model, 'platform') + ' / ' + cardAnchor(model, 'bot'));
  }
  console.log([name, qq.level + '/' + nap.level, fails.length ? '红' : '绿'].join('\t'));
  if (fails.length) officialReds.push(name + '：' + fails.join('；'));
}
if (officialReds.length) {
  officialReds.forEach(line => console.error(line));
  process.exit(1);
}

// —— 同一平台两个账号、两张卡 ——
// 抓的用户故障：装了发言账号之后，原来那张平台卡上显示的是另一个账号的登录态与掉登录提示；
// 发言账号那张卡找不到自己的账号，写着「未获取到连接状态」；没登录它（本来就可以不登录）也亮红灯。
const TWO_CARDS = [{id: 'demo', displayName: '某直播平台'}, {id: 'demo-extra', displayName: '另一个账号'}];
const extraAccount = patch => Object.assign({platform: 'demo', id: 'demo-extra', displayName: '另一个账号',
  optional: true, onDemand: true, loggedIn: false, accountId: null}, patch);
const mainAccount = patch => Object.assign({platform: 'demo', id: 'demo', displayName: '某直播平台',
  loggedIn: true, accountId: '12345678', credentialNote: '自动续期已开，凭据有效'}, patch);
const extraProbe = level => Object.assign(probe('另一个账号登录', 'PLATFORM', level,
  level === 'OK' ? '正常（uid 87654321）' : '凭据已失效，需要重新扫码', level === 'OK' ? '' : '请在本卡上重新扫码登录', true),
  {card: 'demo-extra'});
const twoReds = [];
function twoCase(name, health, accounts, expect) {
  const model = linksModel(Object.assign(status('in', 'ok'), {health}), {success: true, accounts}, TWO_CARDS);
  const main = model.cards.find(card => card.key === 'p-demo');
  const extra = model.cards.find(card => card.key === 'p-demo-extra');
  const fails = [];
  for (const [card, want, label] of [[main, expect.main, '平台卡'], [extra, expect.extra, '另一张卡']]) {
    for (const [field, value] of Object.entries(want)) {
      const got = card[field];
      const ok = value instanceof RegExp ? value.test(String(got)) : got === value;
      if (!ok) fails.push(label + ' ' + field + ' 得到 ' + JSON.stringify(got) + '，应为 ' + value);
    }
  }
  if (cardAnchor(model, 'platform') !== 'p-demo') fails.push('首页平台站落点得到 ' + cardAnchor(model, 'platform'));
  console.log([name, main.level + '/' + extra.level, fails.length ? '红' : '绿'].join('\t'));
  if (fails.length) twoReds.push(name + '：' + fails.join('；'));
}
twoCase('另一个账号从没登录过',
  [LOGIN_PROBE.in, BOT_PROBE.ok],
  [extraAccount(), mainAccount()],
  {main: {level: 'ok', caption: '已登录 · 账号 12345678'}, extra: {level: 'off', caption: /^未登录/}});
twoCase('另一个账号等扫码',
  [LOGIN_PROBE.in, BOT_PROBE.ok],
  [extraAccount({qrCode: 'iVBORw0KGgo='}), mainAccount()],
  {main: {level: 'ok'}, extra: {level: 'off', caption: /扫描/}});
twoCase('另一个账号已登录',
  [LOGIN_PROBE.in, BOT_PROBE.ok, extraProbe('OK')],
  [extraAccount({loggedIn: true, accountId: '87654321'}), mainAccount()],
  {main: {level: 'ok', caption: '已登录 · 账号 12345678'}, extra: {level: 'ok', caption: /87654321/}});
twoCase('另一个账号失效，平台主账号照常',
  [LOGIN_PROBE.in, BOT_PROBE.ok, extraProbe('DOWN')],
  [extraAccount(), mainAccount()],
  {main: {level: 'ok', caption: '已登录 · 账号 12345678'}, extra: {level: 'err', advice: '请在本卡上重新扫码登录'}});
twoCase('平台主账号掉登录，提示不借另一个账号的探针',
  [extraProbe('DOWN'), LOGIN_PROBE.out, BOT_PROBE.ok],
  [extraAccount(), mainAccount({loggedIn: false, accountId: null, qrCode: 'iVBORw0KGgo=', credentialNote: null})],
  {main: {level: 'err', note: LOGIN_PROBE.out.advice}, extra: {level: 'err'}});
if (twoReds.length) {
  twoReds.forEach(line => console.error(line));
  process.exit(1);
}
console.log('\n十档全对，目标名单四例手填全拒，昵称两向对照过，phrase 三档过，阴性过，官方机器人六档过，同平台两张卡五档过');
