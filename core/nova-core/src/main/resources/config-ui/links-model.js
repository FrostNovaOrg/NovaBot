/**
 * 连接页视图模型
 *
 * 把 /api/status、/api/login、/api/pages 与只读口令清单算成连接页的状态卡：
 * 各自的灯色、那句状态说明、以及要人动手时该说的话。
 *
 * 刻意不碰 DOM，也不发请求。连接页要在「登录态 × 机器人态」九种组合下都说得对，
 * 而这九种在真机上凑齐一次的代价极高——掉登录要等凭据过期，机器人掉线要去把 OneBot 实现停掉，
 * 未配置那一档只在刚装好的机器上出现一次。算成纯函数之后，喂十二份回包跑一遍就能逐条对答案
 * （tools/links-model-check.sh），渲染那一层只管把算好的摆上去。
 *
 * 本文件里没有任何一个直播平台的名字：平台卡的标题取自插件登记时报的显示名，
 * 掉登录之后代价是什么取自那个平台自己的探针。写死一个平台名，这一页就替一件可能没装的东西说了话。
 */

import {OFFICIAL_BOT_CARD, probesIn, worstLamp} from './home-model.js';

/**
 * 机器人那张卡的固定标识
 *
 * 它同时是页面上那张卡的 id（{@code id="card-bot"}），两头由 ConfigUiFrontendTest 钉着。
 * 首页链路图上「QQ」那一站的落点<b>不</b>读这个常量，而是从卡片清单里查——理由见 {@link cardAnchor}。
 */
const BOT_KEY = 'bot';

/**
 * 外部面板那张卡的固定标识
 *
 * 同样是页面上那张卡的 id（{@code id="card-panel"}）。
 */
const PANEL_KEY = 'panel';

/**
 * 设置页上登记页面来源的那一项，以及跳过去的地址（服务组）
 */
const ORIGIN_SETTING = '「设置 → 高级选项 → 服务 → 事件输出 · 页面来源」';
const ORIGIN_SETTING_HREF = '#/settings?card=svc';

/**
 * 平台卡的标识前缀
 *
 * 加前缀是因为它与插件的页签标识同源，而页签标识是插件自己填的——
 * 不加前缀的话，一个把自己叫作 napcat 的插件会顶掉机器人那张卡的锚点。
 */
const PLATFORM_PREFIX = 'p-';

/**
 * 一张平台卡
 *
 * 卡壳由核心画，卡里的内容由插件自己填。分开是因为两侧知道的事不一样：
 * 核心手里有探针与账号状态，答得出「这一段此刻是好是坏」；而扫码、退出登录只有插件做得了。
 *
 * 掉登录时那句「代价是什么」取自平台自己的登录态探针，不在这里写死——
 * 「动态推送停了」这种话只有那个平台说得对，而核心连它叫什么都不该知道。
 * @param card 插件登记的连接卡，{id, displayName, botLink}
 * @param status /api/status 回包
 * @param accounts /api/login 回包里的 accounts
 * @return 卡片视图模型
 */
function platformCard(card, status, accounts) {
  // 按账号标识配卡，不按平台名：同一个平台上可以有两个账号（例如另有一个只用来发言的），
  // 按平台名取第一个的话，这张卡上显示的可能是另一张卡的那个号。老回包没有 id 时退回平台名
  const account = accounts.find(item => (item.id || item.platform) === card.id) || null;
  const base = {key: PLATFORM_PREFIX + card.id, kind: card.botLink ? 'bot-plugin' : 'platform', id: card.id,
    title: card.displayName || card.id, show: true, level: 'off', caption: '', note: '', advice: ''};
  const claims = probesIn(status).filter(item => item.card === card.id);
  if (claims.length) {
    base.kind = claims.every(item => item.scope === 'BOT') ? 'bot-plugin' : 'platform';
    const state = probeState(claims);
    // 账号已登录、探针也说正常时，卡头照账号的口径写「已登录 · 名 · UID」与还能用多久，
    // 与平台主账号那张卡同一种写法；探针那句只在它有话要说（降级、失效）时才换上去
    if (account && account.loggedIn && state.level === 'ok') {
      return Object.assign(base, {level: 'ok', caption: accountCaption(account), note: expiryText(account)});
    }
    return Object.assign(base, state);
  }

  if (!account) {
    return Object.assign(base, {caption: card.botLink ? '尚未配置' : '未获取到连接状态'});
  }

  // 掉登录时那句「代价是什么」只取不驱动别的卡的登录态探针：驱动自己那张卡的探针（card 有值）
  // 说的是另一个账号，借过来的话，平台主账号掉登录时卡上写的会是另一个号的事。
  // ⚠️ 探针仍不申报自己属于哪个平台，同时装两个直播平台时这里可能取到另一个平台的探针；
  //    当下只有一个直播平台，尚不会发生，真装第二个之前探针得先带上平台标识。
  const probe = probesIn(status, 'PLATFORM').find(item => item.loginState && !item.card) || {};

  if (account.disabledReason) {
    // 匿名是配置选出来的，不是故障：判熄灯而不是判黄。判黄等于催人去修一件他自己关掉的事
    return Object.assign(base, {
      level: 'off',
      caption: '匿名模式（未登录）',
      note: account.disabledReason,
      action: {text: '前往设置', href: '#/settings'},
    });
  }

  if (account.loggedIn) {
    return Object.assign(base, {
      level: 'ok',
      caption: accountCaption(account),
      note: expiryText(account),
      advice: '',
    });
  }

  // 可选的账号、要有人点一下才开始扫码的账号：没登录是一种选择，不是故障，判熄灯不判红。
  // 它平时不备二维码，「正在生成二维码，请稍候」那一句在这里永远等不到
  if (account.optional || account.onDemand) {
    return Object.assign(base, {
      level: 'off',
      caption: account.qrCode ? '未登录 · 请扫描下方二维码'
        : (account.onDemand ? '未登录' : '未登录 · 正在生成二维码，请稍候'),
      note: account.notice || '',
    });
  }

  return Object.assign(base, {
    level: 'err',
    caption: account.qrCode ? '未登录 · 请扫描下方二维码' : '未登录 · 正在生成二维码，请稍候',
    note: probe.advice || probe.summary || '登录状态已失效，请重新扫码登录',
  });
}

/**
 * 已登录时卡头那一句
 *
 * 昵称来自登录接口顺手带回的 accountName（平台侧查一次，失败就空）。
 * 有名就名和 uid 都写，没有就只写 uid——两档长得不一样，才看得出「这次没查到」。
 * @param account /api/login 里的一项
 * @return {string}
 */
export function accountCaption(account) {
  const uid = (account && account.accountId) || '未知';
  const name = String((account && account.accountName) || '').trim();
  return name ? '已登录 · ' + name + ' · UID ' + uid : '已登录 · 账号 ' + uid;
}

/**
 * 凭据还能用多久
 *
 * 两段各自可能缺席：有的平台答得出到期时刻，有的只答得出「会不会自动续上」，
 * 也有两样都答不出的。缺的那段不写，不编一个日期出来——使用者恰恰照着它决定何时重新扫码。
 * @param account 账号状态
 * @return {string} 说明，无可说时为空串
 */
function expiryText(account) {
  const parts = [];
  if (account.expiresAt) {
    parts.push('凭据有效期至 ' + day(account.expiresAt));
  }
  if (account.credentialNote) {
    parts.push(account.credentialNote);
  }
  return parts.join(' · ');
}

/**
 * 年-月-日，按浏览器所在时区
 *
 * 不用 toISOString()：那一串是 UTC 的日期，东八区的深夜会显示成前一天。
 * @param at 毫秒时间戳
 * @return {string} 日期
 */
function day(at) {
  const time = new Date(at);
  const pad = n => String(n).padStart(2, '0');
  return time.getFullYear() + '-' + pad(time.getMonth() + 1) + '-' + pad(time.getDate());
}

/**
 * 机器人那张卡
 *
 * 「配没配」的判据是一个推送平台都没注册出来，与首页那一档同源：配置文件里写了但 Token 空着的
 * 那种也算没有，因为它同样发不出消息。此处只看推送平台、不看主播——主播配没配是另一页的事，
 * 而这一页答的是「这条链路通没通」。
 * @param status /api/status 回包
 * @param title 卡片标题，由调用点传入（插件申报的人话词）
 * @return 卡片视图模型
 */
function botCard(status, title, officialTitle) {
  const base = {key: BOT_KEY, kind: 'bot', title: title || '机器人',
    show: true, level: 'off', caption: '', note: '', advice: ''};

  if (status.botChannel?.enabled === false) return Object.assign(base, {caption: '已停用'});

  const senders = status.senders || [];
  const bots = probesIn(status, 'BOT');
  const adapter = bots.filter(item => !item.card);
  const official = bots.find(item => item.card === OFFICIAL_BOT_CARD);
  const otherTitle = officialTitle || official?.name;
  const configured = status.botChannel?.platforms?.length ?? adapter.length;
  if (!configured && otherTitle && ((official && official.lamp !== 'off') || senders.includes('qq-official'))) {
    return Object.assign(base, {caption: '未使用（已在用 ' + otherTitle + '）', unused: true});
  }

  if (!senders.length) {
    return Object.assign(base, {
      caption: '尚未连接机器人 · 请填写地址与端口，并点击「测试连接」',
      note: '',
    });
  }

  const state = probeState(adapter);
  return Object.assign(base, state, {
    caption: state.caption || '未获取到连接状态',
    note: queueText(status, state.level),
  });
}

function probeState(probes) {
  const level = worstLamp(probes.map(item => item.lamp));
  const source = probes.find(item => item.lamp === level) || {};

  return {level, caption: source.summary || '', advice: source.advice || ''};
}

/**
 * 队列里还压着多少条
 *
 * 掉线时消息不会立刻消失，而是在队列里排着——排到队满才开始丢最旧的那条。
 * 光说「连不上」答不了「刚才那条开播通知还在不在」，而这两件事使用者关心的程度完全不同。
 *
 * 累计丢弃数只在真丢过时才说：积压回落到 0 有两种走法——发出去了，和被丢掉了，
 * 只看积压数这两种长得一模一样。
 * @param status /api/status 回包
 * @param level 本卡此刻的灯色
 * @return {string} 说明，无可说时为空串
 */
function queueText(status, level) {
  const queue = status.queue || {};
  const pending = Number(queue.pending) || 0;
  const dropped = Number(queue.dropped) || 0;

  // 一切正常且队列是空的时候不说：那是常态，写出来只会让人以为有个数字要盯
  if (level === 'ok' && !pending && !dropped) {
    return '';
  }
  if (!pending && !dropped) {
    return '';
  }

  return '队列积压 ' + pending + ' 条'
    + (dropped ? '，另有 ' + dropped + ' 条因队列满被丢弃' : '');
}

/**
 * 事件输出此刻要在外部面板卡上说的那一句
 *
 * 正常运行时不说：那是常态，与队列为空时不报积压同一条。
 * 暂停优先于「有未登记的来源来连」：暂停时根本不接连接，也就不会有后者。
 * @param stream /api/event-tokens 回包里的 stream
 * @return {string} 要说的话，无可说时为空串
 */
function streamLine(stream) {
  if (stream.state === 'paused') {
    return '事件输出已暂停：页面来源配置格式不合。请在' + ORIGIN_SETTING + '中修改，然后重启';
  }
  if (stream.state === 'running' && stream.unlistedOrigin) {
    return '未登记的页面来源 ' + stream.unlistedOrigin + ' 最近来连接过，已被拒绝。如需让它连接，请在'
      + ORIGIN_SETTING + '中添加，然后重启';
  }
  return '';
}

/**
 * 外部面板那张卡
 *
 * 「一把有效的都没有」与「还没签发过」不是同一句话：前者是撤干净了，后者是从没用过这条路。
 * 两种情形下外部面板都连不上，而该做的事不一样——前者要想清楚是不是撤错了，后者只需签一把。
 *
 * 事件输出暂停、或有未登记的浏览器页面来源来连时，那一句排在最前，并给一个去设置的链接；
 * 暂停时外部面板一律连不上，灯判红。
 * @param tokens 只读口令清单
 * @param stream 事件输出此刻的运行情况，{state, unlistedOrigin}
 * @return 卡片视图模型
 */
function panelCard(tokens, stream) {
  const card = tokenCard(tokens);
  const line = streamLine(stream || {});
  if (!line) return card;

  return Object.assign(card, {
    level: stream.state === 'paused' ? 'err' : card.level,
    note: line,
    advice: card.note,
    action: {text: '前往设置', href: ORIGIN_SETTING_HREF},
  });
}

/**
 * 外部面板卡上只看令牌的那一部分
 * @param tokens 只读口令清单
 * @return 卡片视图模型
 */
function tokenCard(tokens) {
  const active = tokens.filter(item => item.active).length;
  const revoked = tokens.length - active;
  const base = {key: PANEL_KEY, kind: 'panel', title: '外部面板',
    show: true, level: 'off', caption: '', note: '', advice: ''};

  if (active) {
    return Object.assign(base, {
      level: 'ok',
      caption: '有效令牌 ' + active + ' 个' + (revoked ? ' · 已吊销 ' + revoked + ' 个' : ''),
    });
  }

  return Object.assign(base, {
    caption: revoked ? ('无有效令牌 · 已吊销 ' + revoked + ' 个') : '尚未签发只读访问令牌',
    note: '外部面板无法连接时，请先到访问令牌页确认有没有有效的令牌',
  });
}

/**
 * 算出连接页此刻该显示什么
 * @param status /api/status 回包
 * @param login /api/login 回包
 * @param cards 插件登记的连接卡，[{id, displayName, botLink}]
 * @param tokens 只读口令清单，来自 /api/event-tokens
 * @param botTitle 机器人卡标题，由调用点传入
 * @param stream 事件输出此刻的运行情况，来自 /api/event-tokens 的 stream
 * @return 连接页视图模型
 */
export function linksModel(status, login, cards, tokens, botTitle, stream) {
  const state = status || {};
  const accounts = ((login || {}).accounts) || [];
  const list = (cards || []).map(card => platformCard(card, state, accounts));
  const officialTitle = list.find(card => card.id === OFFICIAL_BOT_CARD)?.title;

  // 平台卡在前：定稿的顺序是「先连上直播平台，再连上机器人，最后才谈把事件送到外面去」，
  // 这也正是使用者第一次配置时的先后
  return {cards: list.concat([botCard(state, botTitle, officialTitle), panelCard(tokens || [], stream)])};
}

/**
 * 首页链路图上某一站，落到本页哪张卡上
 *
 * 一个平台插件都没装时平台那一站没有落点，此时必须回空串而不是回一个页面上不存在的锚——
 * 那种锚点跳过去什么也不会发生，而地址栏确实变了，看起来像是页面卡住了。
 *
 * 「本机」那一站在本页上没有对应的卡：它讲的是这台机器自己的状况，不是它与外面的某一条连接。
 * 点它不跳，好过跳去一张与它无关的卡。
 *
 * 🔴 落点一律<b>从卡片清单里查出来</b>，不回一个写死的标识。回常量的那一版看起来更简单，
 *    可它与真出现在页面上的那张卡之间没有任何东西钉着：改掉卡的标识，常量照旧回旧名，
 *    点那一站就跳向一张不存在的卡——而两处的代码各看各都对，测试也照旧全过。
 * @param model 本页视图模型
 * @param station 站名，platform / self / bot
 * @return {string} 卡片标识，没有落点时为空串
 */
export function cardAnchor(model, station) {
  const kind = STATION_CARD[station];
  if (!kind) {
    return '';
  }

  const hit = (model.cards || []).find(card => card.kind === kind);
  return hit ? hit.key : '';
}

/**
 * 首页链路图上的站，与本页卡片种类的对应
 *
 * 「本机」不在表里：它讲的是这台机器自己的状况，本页上没有对应的卡。
 */
const STATION_CARD = {platform: 'platform', bot: 'bot'};

/**
 * 把机器人自己知道的群与好友名单转成可选项
 *
 * 取值须与 PushTargetType 的 code 一致：GROUP(1)、FRIEND(0)。
 * @param groups /api/bot/targets?type=group 回包
 * @param friends /api/bot/targets?type=friend 回包
 * @return 可选项
 */
export function targetOptions(groups, friends) {
  const options = [];

  for (const row of ((groups || {}).items) || []) {
    const name = row.remark ? (row.name || row.num) + '（' + row.remark + '）' : row.name || '';
    options.push({
      key: row.sender + '|1|' + row.num,
      sender: row.sender, type: 1, num: row.num, configured: !!row.configured,
      // 名与人数、是不是管理员单列，不只拼进 text：推送页要按这几项单独排版
      // （群名一行、群号与人数一行、管理员一枚药丸），从 text 里再切回来的话，
      // 切法与拼法迟早分叉，而分叉的表现是群名里多出半截括号
      name, memberCount: row.memberCount == null ? null : row.memberCount,
      admin: !!row.admin,
      text: '群 · ' + (name || row.num) + '（' + row.num + '）'
        + (row.memberCount ? ' · ' + row.memberCount + ' 人' : ''),
    });
  }

  for (const row of ((friends || {}).items) || []) {
    options.push({
      key: row.sender + '|0|' + row.num,
      sender: row.sender, type: 0, num: row.num, configured: !!row.configured,
      // 备注优先于昵称：备注是这台机器的主人自己写的，昵称是对方随时会改的
      name: row.remark || row.nickname || '', memberCount: null, admin: false,
      text: '好友 · ' + (row.remark || row.nickname || row.num) + '（' + row.num + '）',
    });
  }

  return options;
}

/**
 * 认一个发送目标
 *
 * 🔴 <b>只认名单里有的那几个</b>。填错一位数不会有任何报错，只是消息发去了别处，或者哪儿也没去——
 * 这四类错（群号填错、Token 不对、机器人不在群里、OneBot 没起）的表现完全一样，
 * 而「发一条试试」这件事存在的全部意义正是把它们分开。放一个手填的号码进来，
 * 第一类错就又混了回去，而且是在使用者最相信这一步的时候。
 *
 * 判成一个函数而不是「界面上没有那个输入框」：界面换几次版这条判据都还在。
 * 靠没有输入框来保证的话，下一个人为了「方便」把框加回来时，没有任何东西会红。
 * @param options 可选项，来自 {@link targetOptions}
 * @param key 选中的那一条
 * @return 认出来的目标，或拒绝与理由
 */
export function resolveTarget(options, key) {
  const hit = (options || []).find(item => item.key === key);
  if (!hit) {
    return {ok: false, reason: '请从列表中选择群组或好友。此处不支持手动输入号码：号码填错一位不会报错，'
      + '消息会被发往其他目标'};
  }
  return {ok: true, platform: hit.sender, type: hit.type, num: hit.num};
}
