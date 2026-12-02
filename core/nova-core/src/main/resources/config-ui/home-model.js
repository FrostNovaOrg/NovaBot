/**
 * 首页视图模型
 *
 * 把 /api/status、/api/login、/api/timeline 三份回包算成屏幕上要显示的东西：
 * 链路三段的灯色与说明、六项探针、顶部横条、待办、现在、今天发生了什么。
 *
 * 「今日」那张卡（三个数与推送总开关）已随控制台插件走：它问的是推送这件事今天怎么样，
 * 而推送本身是产品形态。留在这里的表现不是报错，是卸掉那个插件之后三个数永远写着 0。
 *
 * 刻意不碰 DOM，也不发请求。首页要在八种情形下都说得对——正常、首次安装、机器人掉线、
 * 直播平台掉登录、直播间断流、推送变慢、静音时段中、已暂停推送——而这八种情形
 * 在真机上凑齐一次的代价极高：要么等故障发生，要么去改线上配置。算成纯函数之后，
 * 喂八份回包跑一遍就能逐条对答案（tools/home-model-check.sh），渲染那一层只管把算好的摆上去。
 *
 * 本文件里没有任何一个直播平台的名字：站名取自运行时下发的账号显示名，
 * 说明取自探针自己给的那句话。写死一个平台名，这一页就替一件可能没装的东西说了话。
 */

import {extAttrs} from './manual-link.js';

/** 同义 core.js 的 term：有键用词，无键用中性兜底。模型不读全局。 */
function word(terms, key, fallback) {
  return (terms && terms[key]) || fallback;
}

/** 同义 core.js 的 phrase：词在则套进 withTerm，词缺则整句退成中性 without。 */
function say(terms, key, withTerm, without) {
  const v = terms && terms[key];
  return v ? withTerm(v) : without;
}

/**
 * 内置四步，闭集
 *
 * {@code skippable} 是「界面上给不给跳过按钮」，不是「不填也能过」——
 * 第 3 步跳过等于选了免登录，要先过一段后果确认。
 * 第 1、2 步不给跳过按钮：没上锁的控制台谁都进得来，没连上机器人一条消息也发不出去。
 * 插件步插在「登录直播平台」之后、「试发」之前，见 {@link withPluginSteps}。
 *
 * 「第一位主播，推到哪」不在这张表上：查主播、挑推送目标、往数据源写一位主播全是产品形态，
 * 那一步由控制台插件按 {@code setup_step} 槽自己带来。留在这里的话，核心就得认识
 * 一个它管不着的页里的判定，而卸掉那个插件之后这一步会永远走不完。
 */
export const SETUP_STEPS = [
  {key: 'lock', title: '设置控制台密码', skippable: false},
  {key: 'bot', title: '连接机器人', skippable: false},
  {key: 'account', title: '登录直播平台', skippable: true},
  {key: 'test', title: '发送测试消息', skippable: false},
];

const BUILTIN_STEP_KEYS = new Set(SETUP_STEPS.map(step => step.key));

/**
 * 内置四步加上插件申报的向导步骤
 *
 * 只收 {@code slot === 'setup_step'} 的页。插在内置锚点之后、「试发」之前，
 * 按 order 升序（同 order 按 id）。无插件页时返回 {@link SETUP_STEPS} 本身。
 * @param pages /api/pages 的 pages 清单
 * @param terms 词表，缺则机器人那一步仍说「连接机器人」
 * @param afterKey 插件步插在哪一步之后，缺省 {@code 'account'}
 * @return {{key: string, title: string, skippable?: boolean, plugin?: boolean}[]}
 */
export function withPluginSteps(pages, terms, afterKey) {
  const extra = (Array.isArray(pages) ? pages : [])
    .filter(page => page
      && page.slot === 'setup_step'
      && page.id
      && !BUILTIN_STEP_KEYS.has(page.id))
    .slice()
    .sort((a, b) => {
      const order = (Number(a.order) || 0) - (Number(b.order) || 0);
      return order !== 0 ? order : String(a.id).localeCompare(String(b.id));
    })
    .map(page => ({key: page.id, title: page.displayName, plugin: true}));
  let table = SETUP_STEPS;
  if (extra.length) {
    const want = afterKey || 'account';
    let at = SETUP_STEPS.findIndex(step => step.key === want);
    if (at < 0) at = SETUP_STEPS.findIndex(step => step.key === 'account');
    table = [...SETUP_STEPS.slice(0, at + 1), ...extra, ...SETUP_STEPS.slice(at + 1)];
  }
  return table.map(step => step.key !== 'bot' ? step : Object.assign({}, step, {
    title: say(terms, 'bot.platform', v => '连接 ' + v + ' 机器人', '连接机器人'),
  }));
}

/**
 * 探针级别 → 灯色
 *
 * 探针那一侧的取值是闭集。认不出的一律当熄灯而不是当正常：一个读不懂的级别
 * 被显示成绿灯，比显示成灰的更危险。
 */
const LAMP_OF = {OK: 'ok', DEGRADED: 'warn', DOWN: 'err'};
export const OFFICIAL_BOT_CARD = 'qqbot';

/**
 * 灯色由轻到重
 *
 * 「熄灯」排在最轻的一端，它既不是好也不是坏，而是「这一段此刻无从谈起」——
 * 还没连上机器人、正处在静音时段，都是这种。
 */
const SEVERITY = ['off', 'ok', 'warn', 'err'];

/**
 * 一组灯里最重的那个，空组为熄灯
 * @param levels 灯色
 * @return {string} 最重的灯色
 */
export function worstLamp(levels) {
  let worst = 'off';
  for (const level of levels) {
    if (SEVERITY.indexOf(level) > SEVERITY.indexOf(worst)) worst = level;
  }
  return worst;
}

/**
 * 取某一档范围内的探针
 *
 * 按探针自报的 scope 归并，不按名字认：名字是随时会改的东西，
 * 按名字分档的判据在探针改个显示名的那天静默失效，而失效方向是「这一段从此永远绿着」。
 *
 * 连接页也要读同一批探针（见 links-model.js），因此导出去而不是各写一份：
 * 「哪个级别算黄、认不出的级别算什么」这条规则有两份实现的话，改了其中一份的另一份不会跟着变，
 * 而两页说的是同一件事。
 * @param status /api/status 回包
 * @param scope 范围，BOT / PLATFORM / SYSTEM，省略时取全部
 * @return 该范围内的探针
 */
export function probesIn(status, scope) {
  return (status.health || [])
    .filter(item => scope == null || item.scope === scope)
    .map(item => ({
      name: item.name || '',
      scope: item.scope,
      card: item.card,
      lamp: LAMP_OF[item.level] || 'off',
      summary: item.summary || '',
      advice: item.advice || '',
      // 「登录掉了」与「连不上」要人做的事完全不同，前者非得有人去扫码不可。
      // 这一位由探针自己声明，见 HealthProbe#loginState
      loginState: !!item.loginState,
      reason: item.reason || '',
    }));
}

export function botSetupStatus(status) {
  const bots = probesIn(status, 'BOT');
  const adapter = bots.filter(item => !item.card);
  const official = bots.find(item => item.card === OFFICIAL_BOT_CARD);
  const adapterReady = adapter.length > 0 && adapter.every(item => item.lamp === 'ok' || item.lamp === 'warn');
  return {adapterReady, official, done: adapterReady || official?.lamp === 'ok'};
}

/**
 * 一段链路：灯色取该档探针里最重的那个，说明取那盏灯所属探针自己写的那句话
 * @param probes 该档探针
 * @param fallback 一个探针都没有时说的话
 * @return 灯色与说明
 */
function segment(probes, fallback) {
  const lamp = worstLamp(probes.map(item => item.lamp));
  const source = probes.find(item => item.lamp === lamp);
  return {level: lamp, caption: source ? source.summary : fallback};
}

/**
 * 这台机器上的直播平台叫什么
 *
 * 只装了一个平台时就写它的名字，装了多个或一个都没装时用通名——
 * 界面文件里不写死任何一个平台名，装了哪个是运行期才知道的事。
 * @param login /api/login 回包
 * @return {string} 站名
 */
function platformName(login) {
  const accounts = requiredAccounts(login);
  return accounts.length === 1 ? (accounts[0].displayName || '直播平台') : '直播平台';
}

/**
 * 不是可选的那些账号
 *
 * 可选账号（例如另有一个只用来发言的号）不登录也不妨碍采集与推送：初始设置不把它当必做的一步，
 * 首页链路上「直播平台」那一站也不按它算。算进去的话，一个本来就可以不登录的号会让那一步永远没做完，
 * 它掉登录时首页那一站也会变红，看着像监听坏了。
 * @param login /api/login 回包
 * @return 账号清单
 */
export function requiredAccounts(login) {
  return ((login && login.accounts) || []).filter(item => !item.optional);
}

/**
 * 可选账号自己那张卡的标识
 *
 * 驱动这几张卡的探针不进首页链路那一段，理由同 {@link requiredAccounts}。
 * @param login /api/login 回包
 * @return {Set<string>} 卡片标识
 */
function optionalCards(login) {
  return new Set(((login && login.accounts) || []).filter(item => item.optional)
    .map(item => item.id || item.platform));
}

/**
 * 初始设置各步各自成立了没有
 *
 * <b>这组布尔是这条规则唯一的一份实现</b>：首页那条待办要拿它算「N 步里完成了 M 步」
 * （N 为步骤表长度，无插件时为 4），初始设置页要拿它画进度条与决定从第几步接着走。
 * 两处各判一遍的话，同一台机器上首页说「完成了 3 步」而设置页停在第 2 步，
 * 而两边的代码看起来都对。摆在本文件里是因为内置那几步全部读探针（见 {@link probesIn}），
 * 设置页那一侧反过来引它。
 *
 * 末步「发一条试试」没有任何服务端事实可推——这台机器有没有真的发过一条，
 * 只有初始设置页自己记得住（见 /api/setup/state 的 testSentAt）。因此它由调用方交进来：
 * 不交（{@code null}）时按「它前面那几步都成立」算，那是首页那条待办的读法——
 * 能把消息推出去的前提正是前面几步都成立，换成「今天推成功过」的话，
 * 这条待办会在每天零点自己复活，催一件早就做完的事。
 * <p>
 * 「前面那几步」<b>连插件步一起算</b>，不是写死的前四位：主播那一步已经是插件带来的，
 * 按写死的下标算等于把它排除在外，于是一台还没加主播的机器上末步会自己变绿。
 * @param status /api/status 回包
 * @param login /api/login 回包
 * @param sent 末步的事实；不知道时传 null
 * @param pages /api/pages 的 pages 清单；缺＝无插件
 * @param pluginDone 插件步事实，{@code {key: boolean}}；缺键＝假
 * @return {boolean[]} 与步骤表等长，各步成立与否
 */
export function setupSteps(status, login, sent, pages, pluginDone) {
  const accounts = requiredAccounts(login);
  // 上锁：设了控制台口令（通行密钥跟着口令登录走，没有口令时它签出来的会话打不开任何门）
  const lock = !!status.locked;
  const bot = botSetupStatus(status).done;
  // 登录直播平台：每个平台要么登录了，要么被配置明确关掉了（例如免登录模式）。
  // 一个平台插件都没装时这一步不是「没做完」，是没得做，因此算它已定
  const account = accounts.every(item => !!(item.loggedIn || item.disabledReason));
  const builtin = {lock, bot, account};
  const done = pluginDone || {};
  const table = withPluginSteps(pages);
  const settled = step => (step.plugin ? done[step.key] === true : !!builtin[step.key]);
  const before = table.filter(step => step.key !== 'test').map(settled);
  const test = sent === null || sent === undefined ? before.every(Boolean) : !!sent;
  return table.map(step => (step.key === 'test' ? test : settled(step)));
}

/**
 * 初始设置这几步走完了几步
 * @param status /api/status 回包
 * @param login /api/login 回包
 * @param pages /api/pages 的 pages 清单；缺＝无插件
 * @param pluginDone 插件步事实；缺＝无插件
 * @return {number} 完成的步数，含插件步
 */
export function setupDone(status, login, pages, pluginDone) {
  return setupSteps(status, login, null, pages, pluginDone).filter(Boolean).length;
}

/**
 * 打开控制台该不该直接落到初始设置页
 * <p>
 * 只看这几步完成了 0 步。配置文件在不在不算：同意使用协议就会写出 application.yml，
 * 若按文件在不在判，刚装好的机器会停在空首页。
 * <p>
 * 「稍后再说」由调用方自己记（只活在这一趟里），本函数不看。
 * status 还没取到时回 false：当成「没配过」会让已经配好的机器先闪一下初始设置页。
 * @param status /api/status 回包；还没有时传 null
 * @param login /api/login 回包
 * @return {boolean} 该落到初始设置页为 true
 */
export function shouldOpenSetup(status, login) {
  if (!status) return false;
  return setupDone(status, login) === 0;
}

/**
 * 顶部横条
 *
 * 一次只出一条，按「使用者此刻最需要知道哪件事」排序：暂停排在静音前面，
 * 因为两者可以同时成立，而「所有推送都被丢弃」比「这个时段不推」更要紧。
 * @return 横条，没有要说的返回 null
 */
function banner(status, chain, fresh) {
  const quiet = status.quiet || {};

  if (status.pushEnabled === false) {
    // 🔴 这一条<b>不带按钮</b>：把推送恢复回来的那一趟已经随「今日」卡去了控制台插件，
    // 而横条是宿主画的。留一个按钮在这里的话，卸掉那个插件之后它按下去是 404，
    // 而屏幕上只有一句「切换失败」。开关就在同一页那张卡上，隔着一屏不到
    return {
      kind: 'paused', level: 'err',
      text: '推送已暂停：推送、群命令回复与机器人告警均不发送，暂停期间的消息不会补发',
      action: null,
    };
  }

  if (quiet.active) {
    return {
      kind: 'quiet', level: 'dim',
      text: '静音时段 ' + quiet.start + ' – ' + quiet.end + ' · 期间的推送不发送，也不会补发；运营周报顺延到静音结束后发送',
      action: {text: '修改静音时段', href: '#/settings?card=push'},
    };
  }

  if (fresh) {
    return {
      kind: 'setup', level: 'warn',
      text: '尚未完成配置 · 完成设置引导后即可收到第一条推送',
      action: {text: '前往设置引导', href: '#/setup'},
    };
  }

  if (chain.bot.level === 'err') {
    return {
      kind: 'botdown', level: 'err',
      text: '机器人连接不可用 · ' + chain.bot.caption,
      action: {text: '前往连接页', href: '#/links'},
    };
  }

  if (chain.bot.level === 'warn') {
    return {
      kind: 'botslow', level: 'warn',
      text: chain.bot.caption,
      action: {text: '前往连接页', href: '#/links'},
    };
  }

  if (chain.platform.level === 'err' || chain.platform.level === 'warn') {
    return {
      kind: 'platform', level: chain.platform.level === 'err' ? 'err' : 'warn',
      text: chain.platform.caption,
      action: {text: '前往连接页', href: '#/links'},
    };
  }

  return null;
}

/**
 * Webhook 或邮件配好了没有
 * <p>
 * 首页那条「QQ 告警有死角」催的是掉线时还有一路能叫到人，QQ 那路本身会一起掉，
 * 所以不算。设置页药丸各卡仍各报各的；这条待办只看 Webhook 与邮件两位。
 * 邮件那一位由服务端按收件＋SMTP 主机同一口径下发，这里不另判。
 * @param status /api/status 回包
 * @return {boolean} Webhook 或邮件至少一路已配
 */
export function alertConfigured(status) {
  const alerts = (status || {}).alerts || {};
  return !!(alerts.webhook || alerts.mail);
}

/**
 * 机器人待办标题按原因码分，不按中文文案匹配
 * @param terms 词表
 * @param reason unconfigured／unreachable／account（缺省按账号掉线）
 * @return {string} 待办标题
 */
function botTodoTitle(terms, reason) {
  if (reason === 'unconfigured') {
    return '连接机器人';
  }
  if (reason === 'unreachable') {
    return say(terms, 'bot.impl', v => '连接 ' + v, '连接机器人');
  }
  return say(terms, 'bot.impl', v => '重新登录 ' + v, '重新登录机器人');
}

/**
 * 待办
 *
 * 只放「要人动手，不动就一直不好」的事。会自己恢复的异常不进这里——
 * 它们在探针那一栏里逐条列着，混进待办只会让这张单子长到没人看。
 */
function todos(status, login, chain, fresh, pages, pluginDone, terms, botFailure) {
  // 「初始设置还没完成」只在刚装好那一档出现，而且此时它是唯一的一条：
  // 那五步里第 1 步就是上锁、第 2 步就是连机器人，再摆几条说同一件事的待办，
  // 使用者会以为是几件事。
  //
  // 🔴 它<b>不</b>由「此刻各项健不健康」推出来。掉一次登录就说「初始设置没做完」，
  //    等于把一次运行期故障说成使用者没配好，而他明明配过——那条待办会在故障期间
  //    一直挂着催他重走一遍五步，而重走一遍并不能让登录态自己回来。
  if (fresh) {
    const table = withPluginSteps(pages, terms);
    const done = setupDone(status, login, pages, pluginDone);
    return [{
      key: 'setup',
      title: '设置引导尚未完成 · 共 ' + table.length + ' 步，已完成 ' + done + ' 步',
      // 这一行按步骤表现拼，不写死一串步名：装了插件的机器上会多出几步
      // （「第一位主播，推到哪」就是其中一步），写死的那份会漏掉它们，
      // 而漏掉的表现是使用者照着这行字走完却发现进度条还差一格。
      //
      // 不写「走完就生效，不用重启」：连接参数是进程启动时按配置注册的，
      // 第 2 步存下来之后要重启一次那条连接才真的建立起来。写一句不成立的承诺，
      // 换来的是使用者对着一份空名单猜自己填错了什么
      body: table.map(step => step.title).join(' → ') + '。每一步完成后立即保存。',
      action: '继续设置', href: '#/setup', soft: false,
    }];
  }

  const list = [];

  // 按探针原级判，不看链路段被暂停／静音改成的熄灯：掉线要人动手，藏进待办等于没说
  if (botFailure) {
    const official = botFailure.card === OFFICIAL_BOT_CARD;
    list.push({
      key: 'bot',
      title: official ? botFailure.name : botTodoTitle(terms, botFailure.reason),
      body: official ? botFailure.summary : chain.bot.advice || chain.bot.caption,
      action: '前往连接页', href: '#/links', soft: false,
    });
  }

  if (!status.locked) {
    list.push({
      key: 'lock',
      title: '控制台尚未设置密码',
      body: '未设置密码，也未登记通行密钥，任何能访问此端口的人都可以进入控制台。',
      action: '设置密码', href: '#/settings?card=auth', soft: false,
    });
  }

  if (!alertConfigured(status)) {
    list.push({
      key: 'webhook',
      title: say(terms, 'bot.platform', v => v + ' 告警存在盲区，建议同时配置 Webhook',
        '机器人告警存在盲区，建议同时配置 Webhook'),
      body: say(terms, 'bot.platform',
        v => '机器人掉线时，' + v + ' 告警无法送达；配置 Webhook 或邮件中的任意一种后，此提示即消失',
        '机器人掉线时，经机器人发送的告警无法送达；配置 Webhook 或邮件中的任意一种后，此提示即消失'),
      action: '前往配置', href: '#/settings?card=alert', soft: true,
    });
  }

  // 有新版。排在最后：它是软的——不升级机器照常跑，不该把重新登录机器人这类
  // 不动就一直不好的事压下去。href 指向站外说明，渲染那一侧按 http 开头给它新开一页。
  // 地址不是 http(s) 时 href 留空、不出链接：它来自新版来源的回包，可能是一段 javascript:。
  // 首装机器到不了这里：服务器对配置文件还没建立的机器不下发 update 块，
  // 而 fresh 那一支在更前面就整段返回了
  if (status.update) {
    list.push({
      key: 'update',
      title: '发现新版本 ' + status.update.latestVersion,
      body: '控制台不提供在线更新：请在服务器上替换 jar 文件并重启。',
      action: '查看完整说明', href: extAttrs(status.update.url) ? status.update.url : '', soft: true,
    });
  }

  return list;
}

/**
 * 「现在」：谁在播
 *
 * 主播的推送目标数从 users 那份清单里取：live 只回答「谁在播」，
 * 两份数据同属一次 /api/status，不会出现「在播的是新的、推送目标是旧的」这种画面。
 */
function now(status, chain, fresh) {
  const users = status.users || [];
  const byKey = new Map(users.map(item => [item.platform + ':' + item.uid, item]));

  const live = (status.live || []).map(item => {
    const user = byKey.get(item.platform + ':' + item.uid) || {};
    return {
      uid: item.uid, uname: item.uname || user.uname || String(item.uid),
      roomId: item.roomId, platform: item.platform,
      since: item.since || 0, targets: user.targets || 0,
    };
  });

  let text = '';
  if (fresh) text = '尚未配置任何主播，配置后此处将显示正在直播的主播。';
  else if (!live.length) text = '当前没有主播在直播 · 共监听 ' + users.length + ' 位主播';

  // 断流那一档要在这里加一句：报告里的数字会缺一块，而缺的那块不会自己写在图上。
  // 判据是「直播平台侧有非登录态的探针发黄或发红」——登录掉了不影响弹幕采集，
  // 两者不能混为一谈，因此按探针自报的 loginState 分，不按名字认
  const gap = probesIn(status, 'PLATFORM')
    .some(item => !item.loginState && (item.lamp === 'warn' || item.lamp === 'err'));

  return {
    live, text,
    note: (gap && live.length)
      ? '有直播间的连接中断：本场报告将标注采集缺口，弹幕与礼物计数仅为下界。'
      : '',
    paused: status.pushEnabled === false && live.length > 0,
  };
}

/** 今日事件分组：同一目标、同一原因的失败合并，卡片时间取最近一次。 */
function shortStrip(timeline) {
  const events = (timeline && timeline.events) || [];
  const problems = timeline && timeline.problems;
  const bad = (problems && Array.isArray(problems.events))
    ? problems.events
    : events.filter(item => item.level && item.level !== 'info');
  const total = (problems && typeof problems.matched === 'number') ? problems.matched : bad.length;
  const groups = new Map();
  for (const item of bad) {
    const detail = item.detail || {};
    // 只按失败类型、目标与原因合并；耗时、消息摘要等单次详情保留最近一份。
    const key = JSON.stringify([item.level, item.type, item.text, item.streamer, item.channel,
      detail.platform, detail.streamerPlatform, detail.streamerUid, detail.reason]);
    const previous = groups.get(key);
    const count = previous ? previous.count + 1 : 1;
    groups.set(key, {...(previous && previous.at > item.at ? previous : item), count, group: 'attention'});
  }
  const sorted = [...groups.values()].sort((a, b) => b.at - a.at);
  const limit = 8;
  const overflow = sorted.length > limit || total > bad.length;
  const shown = sorted.slice(0, overflow ? limit - 1 : limit);
  if (overflow) {
    const hidden = total - shown.reduce((n, item) => n + item.count, 0);
    return shown.concat([{text: '另有 ' + hidden + ' 条失败或告警', href: '#/log', group: 'attention'}]);
  }
  const rest = events.filter(item => !item.level || item.level === 'info')
    .slice().sort((a, b) => b.at - a.at)
    .slice(0, Math.max(0, Math.min(6, limit - shown.length)))
    .map(item => ({...item, group: 'other'}));
  return shown.concat(rest);
}

/** 展示时解释诊断码，原始读数仍可放在提示中。 */
export function healthText(text) {
  const raw = String(text || '');
  const counts = /^412 (至少 \d+|\d+) 次\/7 天，-352 (至少 \d+|\d+) 次\/时，-509 (至少 \d+|\d+) 次\/时，-401 (至少 \d+|\d+) 次\/日，质询 (至少 \d+|\d+) 次\/日，快照缺失 (至少 \d+|\d+) 次\/日，1006 (至少 \d+|\d+) 次\/时（(至少 \d+|\d+) 次\/日）/;
  const readable = raw.replace(counts, (_, ...parts) => {
    const labels = ['近 7 天请求被拦截', '近 1 小时被限流', '近 1 小时请求过于频繁', '近 24 小时需重新验证身份',
      '近 24 小时遇到验证', '近 24 小时开播快照缺失', '近 1 小时直播连接异常断开', '近 24 小时直播连接异常断开'];
    const lines = labels.flatMap((label, i) => parts[i] === '0' ? [] : [label + ' ' + parts[i] + ' 次']);
    return lines.length ? lines.join('；') : '近 7 天没有被风控';
  });
  return readable
    .replace(/412 /g, '请求被拦截 ').replace(/-352 /g, '请求被限流 ')
    .replace(/-509 /g, '请求过于频繁 ').replace(/-401 /g, '需重新验证身份 ')
    .replace(/1006 断线次数/g, '直播连接异常断开的次数')
    .replace(/1006 /g, '直播连接异常断开 ')
    .replace(/真实 HTTP 请求被拦截/g, '请求被拦截')
    .replace(/业务码 /g, '').replace(/长连接 直播连接异常断开/g, '直播连接异常断开');
}

/**
 * 算出首页此刻该显示什么
 * @param status /api/status 回包
 * @param login /api/login 回包
 * @param timeline /api/timeline?date=今天 回包
 * @return 首页视图模型
 */
export function homeModel(status, login, timeline, pages, pluginDone, terms) {
  const state = status || {};
  const account = login || {};
  const words = terms || {};

  const extraCards = optionalCards(account);
  const platform = probesIn(state, 'PLATFORM').filter(item => !(item.card && extraCards.has(item.card)));
  const self = probesIn(state, 'SYSTEM');
  const bot = probesIn(state, 'BOT');
  // 官方连接探针在凭据保存后启用，推送平台尚未登记时也应显示连接状态。
  const disabled = state.botChannel?.enabled === false ? state.botChannel : null;
  const senders = (state.senders || []).filter(name => !disabled?.platforms.includes(name));
  const fresh = senders.length === 0 && (state.users || []).length === 0
    && !bot.some(item => item.card === OFFICIAL_BOT_CARD);

  const chain = {
    platform: Object.assign(
      {station: platformName(account), sub: '账号与直播间', advice: ''},
      segment(platform, '尚未登录直播平台')),
    self: Object.assign(
      {station: 'NovaBot', sub: '本机', advice: ''},
      segment(self, '尚未开始运行')),
    bot: Object.assign(
      {station: word(words, 'bot.platform', '机器人'), sub: word(words, 'bot.targets', '会话'), advice: ''},
      segment(bot, '尚未连接机器人')),
  };

  // 建议那句话跟着最重的那盏灯走：横条与待办都要用它，各自再算一遍就会分叉
  chain.platform.advice = (platform.find(item => item.lamp === chain.platform.level) || {}).advice || '';
  chain.self.advice = (self.find(item => item.lamp === chain.self.level) || {}).advice || '';
  chain.bot.advice = (bot.find(item => item.lamp === chain.bot.level) || {}).advice || '';

  // 待办看探针原级：暂停／静音会把这一段改成熄灯，真掉线时待办仍要出
  const missingBot = disabled && !bot.length && !senders.length;
  const botFailure = bot.find(item => item.lamp === 'err') || (missingBot ? {reason: 'unconfigured'} : null);
  if (disabled) chain.bot.channelNote = disabled.name + '已停用';
  if (missingBot) chain.bot.stateText = '尚未连接机器人';

  if (fresh) {
    // 什么都还没配的时候，三段一律熄灯：此时报红是在说「坏了」，而它没坏，是还没开始
    chain.platform.level = 'off';
    chain.self.level = 'off';
    chain.bot.level = 'off';
  } else if (state.pushEnabled === false) {
    chain.bot.level = 'off';
    chain.bot.stateText = '已暂停';
    chain.bot.caption = '已暂停 · 期间的消息不发送、不补发';
  } else if (state.quiet && state.quiet.active) {
    // 静音期间这一段判熄灯而不是判正常：链路本身通着，是这一段此刻按配置不走消息，
    // 而绿灯会让人以为「推送在正常发出去」
    chain.bot.level = 'off';
    chain.bot.stateText = '静音中';
    chain.bot.caption = '静音中 · ' + state.quiet.start + ' – ' + state.quiet.end + ' 期间的推送不发送、不补发；运营周报顺延到静音结束后发送';
  }

  return {
    fresh,
    chain,
    // 六项探针照后端给的顺序原样列出，这一栏不重排也不筛
    probes: (state.health || []).map(item => ({
      name: item.name || '',
      lamp: LAMP_OF[item.level] || 'off',
      summary: item.summary || '',
      advice: item.advice || '',
    })),
    banner: banner(state, chain, fresh),
    todos: todos(state, account, chain, fresh, pages, pluginDone, words, botFailure),
    now: now(state, chain, fresh),
    events: shortStrip(timeline),
    // 空态那句话分两种：刚装好的机器与「今天真的没发生什么」不是一回事
    eventsEmpty: fresh
      ? '今天暂无事件。完成配置并收到第一条推送后，事件将在此逐条记录。'
      : '当天没有记录。',
  };
}

/**
 * 首页链路图上某一站，点下去该去哪
 *
 * 「本机」去本页健康自检那一块，另外两站去连接页对应的卡。
 * 落点写在这一份而不是写在渲染代码里：渲染那边写死 {@code #/links?card=} 的话，
 * 本机那一站会跟着跳去连接页，而连接页上没有它的卡——地址栏变了、屏幕没动，
 * 看起来像页面卡住了。
 *
 * 未知的站名回空串，不编一个去处。
 */
export const STATION_HREF = {
  platform: '#/links?card=platform',
  self: '#/home?card=probes',
  bot: '#/links?card=bot',
};

/** 首页健康自检那一张卡的 id，与 index.html 上那一块对得上 */
export const PROBE_ANCHOR = 'home-probes';

/**
 * @param station 站名，platform / self / bot
 * @return {string} 地址，没有去处时为空串
 */
export function stationHref(station) {
  return STATION_HREF[station] || '';
}
