/**
 * 入口：整体载入、主导航路由与事件绑定
 * 必须最后加载——它在解析时就会调用其余模块里的函数。
 */

import {bindBotForm, botFormHtml, fillBotForms} from './bot.js';
import {renderExecNotice} from './exec-notice.js';
import {$, api, CONSOLE, clearLoading, currentChangeSource, el, esc, hasUnsavedChanges, markDirty, phrase, registerChangeSource, reloadChangeSources, say} from './core.js';
import {PROBE_ANCHOR, shouldOpenSetup} from './home-model.js';
import {focusStation, loadTargets, mountLinkCard, refreshLinks, sendTestMessage} from './links.js';
import {loadLog, stopFollow, syncLogView} from './log.js';
import {manualHref} from './manual-link.js';
import {refreshHome, renderStatus, runSelfTest} from './overview.js';
import {setAuthState} from './settings-auth.js';
import {setMemberAuthState} from './settings-members.js';
import {bindMineMenu, renderPersonalMenu} from './personal-menu.js';
import {CLEAR, defaultValue} from './settings-model.js';
import {clearFilters, copyConfigPath, discard, filterSettings, focusGroup, renderConfigPath, renderGeneral, save, leaveSettings, toggleKeyNames}
  from './settings.js';
import {notePlatformsArrived, openSetup, stopSetupPolling} from './setup.js';
import {store} from './store.js';
import {ask} from './confirm.js';
import {clearIssuedApiToken, loadApiTokens} from './api-tokens.js';

clearTimeout(window.novaStartupTimer);

/**
 * 插件带来的页，装好之后每项是 {meta, module}
 *
 * 平台页此前是编译期定死的一句 import：核心必须先认识那个平台，页面才存在。
 * 现在它是运行期的一张清单——核心只知道「有几页、叫什么、脚本在哪」，页里做什么与它无关。
 */
const pages = [];
// 脚本还在下载时重试，也复用已经建出的入口与容器。
const pageContainers = new Map();
const accessiblePages = new Set(['home', 'api-tokens']);

/**
 * 成员也进得去的内置页：首页，以及给自己账号签发访问令牌的那一页
 */
const MEMBER_BUILTIN_PAGES = new Set(['home', 'api-tokens']);

/** 身份到达后再显示导航与首页，避免成员先看到实例管理入口。 */
function applyRoleView() {
  const member = store.role === 'MEMBER';
  const tokens = $('#side-api-tokens');
  if (tokens) tokens.style.display = member ? '' : 'none';
  const back = $('#api-tokens-back');
  if (back) back.hidden = member;
  if (!member) {
    document.querySelectorAll('#nav a').forEach(link => { link.style.display = ''; });
    return;
  }
  document.querySelectorAll('#nav a').forEach(link => {
    if (link.dataset.page && !accessiblePages.has(link.dataset.page)) link.remove();
  });
  for (const selector of ['.runbox', '#home-banner', '#home-todo',
    '.home-connections', '#home-all-events', '#home-probes', '#cfg-path']) {
    const node = $(selector);
    if (node) node.style.display = 'none';
  }
}

/** 单主播成员以本人为控制台入口，身份只取服务端已过滤的名单。 */
function applySingleStreamerView() {
  const one = store.singleStreamer;
  if (!one) return;
  const streamers = pages.find(page => page.meta.id === 'streamers');
  one.detailHash = streamers?.module.detailHash?.(one.platform, one.uid);
  if (!one.detailHash) return;
  const nav = $('#nav');
  const data = nav.querySelector('[data-page="streamers"]');
  const push = nav.querySelector('[data-page="push"]');
  if (!data || !push) return;
  data.href = one.detailHash;
  data.innerHTML = navIcon(streamers.meta);
  data.append('直播数据');
  push.href = '#/push/' + one.uid;
  push.innerHTML = navIcon(pages.find(page => page.meta.id === 'push').meta);
  push.append('推送设置');
  const otherLinks = [...nav.querySelectorAll('a')].filter(link => link !== data && link !== push
    && (!link.dataset.page || (topPageIds.has(link.dataset.page) && accessiblePages.has(link.dataset.page))));
  nav.replaceChildren(data, push, ...otherLinks);

  const name = one.uname || String(one.uid);
  $('.brand-name').textContent = name;
  const mark = $('.brand-mark');
  mark.classList.add('brand-streamer');
  const initial = el('span');
  initial.textContent = Array.from(name)[0];
  mark.replaceChildren(initial);
  const avatar = el('img');
  avatar.alt = '';
  avatar.style.display = 'none';
  avatar.addEventListener('load', () => { avatar.style.display = ''; initial.style.display = 'none'; });
  avatar.addEventListener('error', () => { avatar.remove(); initial.style.display = ''; });
  avatar.src = CONSOLE + '/api/streamers/' + encodeURIComponent(one.platform) + '/' + encodeURIComponent(one.uid) + '/avatar';
  mark.appendChild(avatar);

  const home = $('#sd-member-home');
  if (home) home.append($('#home-events'));
}

/**
 * 落在连接页上的那一档，与服务端下发的 slot 取值一致
 *
 * 写成常量而不是三处各写一个字符串：对不上的表现是插件卡挂到了设置页的目录里，
 * 而两处的代码看起来都对
 */
const SLOT_LINKS = 'links';

/**
 * 落在设置页目录里的那一档
 */
const SLOT_SETTINGS = 'settings';

/**
 * 与首页／推送／主播等并列的一整页，地址 #/<页标识>
 */
const SLOT_TOP = 'top';

/**
 * 首页一张卡，不占导航、无独立地址
 */
const SLOT_HOME_CARD = 'home_card';

/**
 * 初始设置向导里的一步。向导页自己从 /api/pages 取并渲染，这里不挂任何地方
 */
const SLOT_SETUP_STEP = 'setup_step';

/**
 * 已挂上的顶级插件页标识。parseHash 靠它认 #/<id>，不把这些名字写进 PAGE_TAB
 */
const topPageIds = new Set();

/** 每次加载清单时替换外部链接，并把它们放在所有页面入口之后。 */
function mountNavLinks(links) {
  const nav = $('#nav');
  if (!nav) return;
  for (const link of nav.querySelectorAll('a')) {
    if (!link.dataset.page) link.remove();
  }
  for (const {name, url} of links) {
    const link = el('a');
    link.href = url;
    link.target = '_blank';
    link.rel = 'noopener noreferrer';
    link.textContent = name;
    nav.appendChild(link);
  }
}

/**
 * 按注册清单建出入口与页面容器，并装载各自的脚本
 *
 * 逐个装而不是一次性 Promise.all：入口的先后要与清单一致，
 * 而某一页装不上时也只该影响它自己——其余的页照常可用，那一页上写清为什么空着。
 *
 * 落位由插件自己申报：连接页上的一张卡、设置页目录中的一张子页
 * （地址 #/settings/<页标识>）、与内置页并列的一整页（地址 #/<页标识>），
 * 或首页一张卡（不占导航、无独立地址）。
 * 核心不认识任何一个具体平台，也就无从判断某一页该摆在哪儿。
 * 清单可为整页指定父页，页面仍通过脚本导出的 render/refresh/status 接入。
 * refresh 调的时机不止一处：进页、整体载入、设置页存完之后的重取都会来一遍
 * （有草稿的页也会被调到），refresh 得按内存里那份状态重画并留住草稿。
 */
async function mountPages(attempt) {
  let list = [];
  let navLinks = [];
  try {
    const response = await api('/pages', {signal: attempt.controller.signal});
    if (!attempt.active) return;
    list = response.pages || [];
    navLinks = response.navLinks || [];
    if (store.role === 'MEMBER') {
      (response.accessiblePages || []).forEach(id => accessiblePages.add(id));
      list = list.filter(meta => meta.slot === SLOT_HOME_CARD
        || (meta.slot === SLOT_TOP && accessiblePages.has(meta.id)));
    }
  } catch (e) {
    // 取不到清单只是没有平台页，控制台其余部分照常
    return;
  }
  store.pages = list;

  const slot = $('#page-tabs');
  for (const meta of list) {
    if (!attempt.active) return;
    let page = pages.find(item => item.meta.id === meta.id);
    if (page?.loaded) continue;
    const container = pageContainers.get(meta.id) || (meta.slot === SLOT_LINKS ? mountLinkCard(meta)
      : meta.slot === SLOT_TOP ? mountTopPage(meta)
      : meta.slot === SLOT_HOME_CARD ? mountHomeCard(meta)
      : meta.slot === SLOT_SETUP_STEP ? null
      : meta.slot === SLOT_SETTINGS ? mountSettingsPage(meta, slot) : null);
    if (!container) continue;
    pageContainers.set(meta.id, container);

    try {
      // 相对入口地址解析，让插件与其相对导入都沿用当前页面的资源版本。
      const module = await import(new URL(meta.script, import.meta.url).href);
      if (!attempt.active) return;
      if (page) page.module = module;
      else {
        page = {meta, module};
        pages.push(page);
      }
      registerPageChangeSource(page);
      module.render?.(container);
      page.loaded = true;
    } catch (e) {
      if (!attempt.active) return;
      // 装不上的页也要留在清单里。清单是路由认页的唯一依据，不留就等于 #/settings/<页标识>
      // 认不出它，于是下面这句「为什么空着」永远显示不出来——而这句话正是给装不上时看的
      if (!pages.some(item => item.meta.id === meta.id)) pages.push({meta, module: {}});
      container.innerHTML = '<p class="hint">' + esc(meta.displayName) + ' 页面加载失败：' + esc(e.message)
        + '。该插件的其余功能不受影响。</p>';
    }
  }
  if (attempt.active) mountNavLinks(navLinks);
}

/**
 * 报得出改动数的页，登记成底部改动条的供数方
 *
 * 只登记自报了 changeCount 的那些：一律登记的话，没有草稿态的页（主播页这类）
 * 上也会冒出保存与放弃两个按钮，而它们按下去无事可做。
 *
 * 登记的键取 meta.id，与 store.tab 同一个值，不另起一个名字：两处各写一个的话，
 * 对不上的表现是保存按钮在那一页上根本不出现，而两处的代码看起来都对。
 * 保存那一路仍经 callPage——它跑的是插件的代码，抛出来只算它自己那一页出事。
 * @param page 已装上的一页 {meta, module}
 */
function registerPageChangeSource(page) {
  if (typeof page.module.changeCount !== 'function') return;
  registerChangeSource(page.meta.id, {
    displayName: page.meta.displayName,
    changeCount: () => page.module.changeCount(),
    save: () => callPage(page, 'save'),
    reload: () => page.module.reload?.(),
  });
}

/**
 * 建出设置页目录中的一张子页与它的入口
 * @param meta 页面清单里的一项
 * @param slot 标签条容器
 * @return {HTMLElement} 插件往里渲染的容器
 */
function mountSettingsPage(meta, slot) {
  const button = el('button', 'pill');
  button.type = 'button';
  button.dataset.tab = meta.id;
  button.textContent = meta.displayName;
  button.addEventListener('click', () => switchTab(meta.id));
  slot.appendChild(button);

  const section = el('section', 'pgpage');
  section.id = meta.id;
  $('#page-sections').appendChild(section);
  return section;
}

/**
 * 导航图标的外壳
 *
 * 插件只给壳里面那几笔形状，外壳由这里统一套上：笔画粗细与取色因此与内置那几条一模一样，
 * 插件写不进 stroke-width，也就画不出一条比别条粗的入口。
 */
const NAV_ICON_SHELL = '<svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.4">';

/**
 * 没给图标、或给的图标没过白名单时画的那一个
 *
 * 空着不行：内置四条都是「图标＋文字」，空着的那条文字会顶到最左边，
 * 六条入口的文字于是彼此错开——那正是这次要修的毛病本身。
 */
const NAV_ICON_DEFAULT = '<rect x="2.9" y="2.9" width="10.2" height="10.2" rx="2.6"/>';

/**
 * 一条导航入口的图标：插件给了形状就画它，没给就画中性缺省图标
 *
 * 这一串会拼进页面，而它出自插件——白名单不在这里，在服务端那一侧：
 * 元素与属性都过了关口才随清单发下来，不合规的在那里就退成了空串，
 * 那一行「是哪一页、为什么」也写在那边的日志里。两处各设一道的话，
 * 前面那道死掉的那天，后面这道会替它把红藏起来。
 * @param meta 页面清单里的一项
 * @return {string} 连外壳的一整段 svg
 */
function navIcon(meta) {
  const shape = typeof meta.icon === 'string' ? meta.icon.trim() : '';
  return NAV_ICON_SHELL + (shape || NAV_ICON_DEFAULT) + '</svg>';
}

/** 主导航与侧栏菜单里对当前账号开放的入口。 */
function navEntry(id) {
  const link = id === 'api-tokens' ? $('#side-api-tokens') : $('#nav')?.querySelector('[data-page="' + id + '"]');
  return link && !link.hidden && link.style.display !== 'none' ? link : null;
}

/** 角色与单主播视图定好入口后，再决定哪些插件页使用父入口。 */
function groupTopPageLinks() {
  const candidates = store.pages.filter(meta => meta.slot === SLOT_TOP && meta.parent && navEntry(meta.parent));
  // 先收齐候选页再移除入口，避免两级归属或互指受清单顺序影响。
  const ids = new Set(candidates.map(meta => meta.id));
  for (const meta of candidates) {
    if (!ids.has(meta.parent)) navEntry(meta.id)?.remove();
  }
}

/**
 * 整页容器追加到主区，入口按清单顺序排在首页与连接之间。
 *
 * 入口是「图标在前、文字在后」，与内置四条同形：先写图标再补文字，
 * 反过来写的话，后一句会把前一句整块换掉，而屏幕上只是又少了一个图标。
 * @param meta 页面清单里的一项
 * @return {HTMLElement} 插件往里渲染的容器
 */
function mountTopPage(meta) {
  topPageIds.add(meta.id);

  const nav = $('#nav');
  if (nav) {
    const link = el('a');
    link.href = '#/' + meta.id;
    link.dataset.page = meta.id;
    link.innerHTML = navIcon(meta);
    link.append(meta.displayName);

    nav.insertBefore(link, nav.querySelector('[data-page="links"]'));
    // 动态入口也支持再点当前项时刷新。
    link.addEventListener('click', () => { if (location.hash === link.getAttribute('href')) applyRoute(); });
  }

  const section = el('section', 'page');
  section.id = 'page-' + meta.id;
  $('#main').appendChild(section);
  return section;
}

/**
 * 建出首页一张卡，按清单顺序挂进通用插件卡容器
 * @param meta 页面清单里的一项
 * @return {HTMLElement} 插件往里渲染的容器
 */
function mountHomeCard(meta) {
  const card = el('div', 'nv-card hcard');
  card.id = meta.id;
  const heading = el('h3');
  heading.textContent = meta.displayName;
  card.appendChild(heading);
  const body = el('div');
  card.appendChild(body);

  const slot = $('#home-plugin-cards');
  if (slot) slot.appendChild(card);
  return body;
}

/**
 * 调某一页的钩子，它抛出来只算它自己那一页出事
 *
 * 钩子里跑的是插件的代码。不拦在这里的话，一页抛出去会当场中断整轮遍历——
 * 排在它后面的页就都不再刷新，而调用方那一趟整体载入也跟着失败，
 * 屏幕上只剩一句与出事那一页毫无关系的「载入失败」。
 * @return {boolean} 这个钩子成没成。成了是 true；抛了是 false，
 *         那句「页出错」已经写在状态栏上，调用方别再拿自己的话盖它
 */
function callPage(page, hook, ...args) {
  try {
    // 路由据异步绘制任务的完成时机释放临时高度。
    page.renderTask = page.module[hook]?.(...args);
    return true;
  } catch (e) {
    say(page.meta.displayName + ' 页面发生错误：' + e.message, 'err');
    return false;
  }
}

/**
 * 让各插件页画一遍自己那一页；带上页标识就只画那一页
 *
 * 经 callPage 去调每一页的 refresh：钩子里跑的是插件的代码，抛出来只算它那一页出事。
 * 只画一个用在「放弃」那条路上：那条路只让这一页自己重取，重画也只该动它自己，
 * 别的页手上有没存的改动，不该由这条路惊动。
 *
 * 调的时机不止一处：进页、整体载入、设置页存完之后的重取都会来一遍——有草稿的页
 * 也会被调到。因此 refresh 得按内存里那份状态重画并留住草稿，不能按「刚重取过」想当然
 * （这一条也写在 mountPages 的说明里，插件页的作者两处都看得到）。
 * @param {string} [id] 页标识，与 store.tab 同一个值；不带即每一页各画一遍
 * @return {boolean} 每一页都画成了没有。有哪一页抛了就是 false
 */
export function refreshPages(id) {
  let ok = true;
  pages.forEach(page => {
    if (id && page.meta.id !== id) return;
    if (!callPage(page, 'refresh')) ok = false;
  });
  return ok;
}

/**
 * 把运行状态转给各插件页，由它们自己挑要用的部分
 */
export function pageStatus(data) {
  pages.forEach(page => callPage(page, 'status', data));
}

/**
 * 把连接面上写死的中性词换成插件申报的带名版
 *
 * HTML 里只留中性兜底，启动后再填：核心自身零词表时屏幕上仍是「机器人」，
 * 装了适配器才出现实现名。取不到词表不弹条，保留 HTML 里那一版。
 */
function applyConnectionVocab() {
  const title = $('#card-bot .lc-hd b');
  if (title) {
    title.textContent = phrase('bot.impl', v => v, '机器人');
  }
  const hint = $('#bot-intro');
  if (hint) {
    hint.innerHTML = phrase('bot.impl.hint', v => '机器人指 ' + esc(v), '机器人指机器人程序')
      + phrase('bot.platform', v => '，NovaBot 通过它将消息发送到 ' + esc(v), '，NovaBot 通过它将消息发送到聊天平台')
      + '。';
  }
  const entryHint = $('#bot-entry p.hint');
  if (entryHint) {
    entryHint.innerHTML = phrase('bot.platform', v => '扫码登录 ' + esc(v), '扫码登录聊天平台')
      + '、查看运行日志等操作需在'
      + phrase('bot.program', v => ' ' + esc(v) + ' 界面', '机器人界面')
      + '中完成。已登录本控制台时<b>无需再次登录</b>，打开时将自动完成登录。';
  }
  const open = $('#bot-open');
  if (open) {
    open.textContent = phrase('bot.program', v => '打开 ' + v + ' 界面 ↗', '打开机器人界面 ↗');
  }
}

/**
 * 整体载入：设置值重取、设置页草稿清零，各供数方那一份按 how 圈着取
 *
 * @param {{keepDrafts?: boolean, sentDrafts?: Object}} [how] keepDrafts 传给 reloadChangeSources：
 *         保存、放弃只动当前那一页时带 {keepDrafts: true}，别页此刻有没存改动的留着不重取。
 *         初次载入不带，全部取。sentDrafts 是设置页保存那一趟真发出去的草稿：
 *         回包之前又被改的项没随那一趟存上，照旧算没保存的改动（见下面对账的那几行）
 * @return {string} 对账有话要交代时的那句话（机密项在保存途中改回了留空，还原不出来），
 *         交给调用方去说：保存那一趟末尾还要说一句「已保存」，在这里写状态栏会被它盖掉。没话时为空串
 */
export async function load(how) {
  say('加载中…');
  const notes = [];
  try {
    if (store.role !== 'MEMBER') {
      const [s, v, channels] = await Promise.all([
        api('/schema'), api('/values'),
        api('/alert/channels').catch(() => ({channels: []})),
      ]);
      store.alertChannels = channels.channels || [];
      store.schema = s.groups || [];
      // 归不了组的那几项在设置页单独成组，见 store.ungrouped
      store.ungrouped = s.ungrouped || [];
      // 生效时机摊平成一张表：底部改动条要按键查，而字段表是按分组套着的
      store.effects = {};
      for (const g of store.schema) {
        for (const f of g.fields) store.effects[f.name] = f.effect;
      }
      // 发出之前这台机器上已经存下的值：下面对账「发出之后又改回原值」要按它还原。
      // 必须赶在 store.values 换掉之前取，换掉之后取到的已经是发出去的那一份
      const priorValues = store.values || {};
      store.values = v.values || {};
      // 哪几项是按旧位置生效的，要跟着值一起进来：值与它的出处分开取，两次之间配置一变就对不上了
      store.legacy = v.legacy || {};
      store.locked = v.locked || {};
      store.fontTables = v.fontTables || {};
      // 设置页保存那一趟会把它真发出去的那份草稿带进来（sentDrafts）：此刻的草稿与那份
      // 逐项对账——对得上的已经存上、清掉；对不上的（发出之后又改的）没存上，照旧算
      // 没保存的改动，重画出来、下次保存再发。不带这一位（初次载入、放弃）时草稿照旧整个清零
      const sentDrafts = how && how.sentDrafts;
      const kept = {};
      if (sentDrafts) {
        for (const name of Object.keys(store.dirty)) {
          if (store.dirty[name] !== sentDrafts[name]) kept[name] = store.dirty[name];
        }
        // 发出去的这几项此刻草稿里没有的，是使用者在回包之前改回了发出前的值（或者撤回了清除）：
        // 服务端此刻存的是发出去的那一份，那一下改回去的不算数，发出前的值要重新算作草稿——
        // 留进 kept、改动条照常数它、屏上画成它、下次保存把它发出去
        const fieldNamed = name => {
          for (const g of store.schema) {
            for (const f of g.fields) if (f.name === name) return f;
          }
          for (const f of store.ungrouped) if (f.name === name) return f;
          return null;
        };
        for (const name of Object.keys(sentDrafts)) {
          // 草稿里还挂着值的（回包前改成第三个值）是本人刚敲进去的，不在这条对账的范围里
          if (store.dirty[name] !== undefined) continue;
          const field = fieldNamed(name);
          // 机密项改回留空是另一回事：留空＝没动，可发出去的那个值已经存上了。
          // 旧值界面手里根本没有（后端只给遮罩），还原不出来——不留草稿，只说清存上的是哪一份
          if (field && field.sensitive && sentDrafts[name] !== CLEAR) {
            notes.push('「' + (field.label || name) + '」在保存过程中被改回留空，已保存的是提交时的值；'
              + '如需恢复原值，请重新填写。');
            continue;
          }
          // 还原成发出前的值：已存的值原样，没存过时按默认值。与 settings.js 里 valuesOf
          // 那把尺同口径——对不上的话，还原出来的草稿与那一行原来显示的字就不一样
          kept[name] = priorValues[name] !== undefined && priorValues[name] !== null
            ? String(priorValues[name])
            : (field && field.defaultValue !== null && field.defaultValue !== undefined
              ? defaultValue(field) : '');
        }
      }
      store.dirty = kept;
      const here = parseHash();
      renderGeneral();
      // 保存、放弃时设置分组由 renderGeneral 保留，地址里可能仍是进页时的旧落点。
      if (here.name !== 'settings' || !how) focusCard(here.name, here.card);
    }

    // 各供数方那一份与这一趟并行取：它们要赶在下面 refreshPages 之前进来，
    // 晚一步的话页面先按空的画一遍，而没有任何东西会再画第二遍。
    // how 由调用方圈：保存、放弃只动当前那一页时，别页有草稿的那几位不跟着重取
    const sources = reloadChangeSources(how);
    // 能添加哪些平台的主播由已注册的数据源服务决定，界面不替任何一个平台作主。
    // 这一趟自己记成败、完了就叫向导一声，不与 /status、/handlers 合成一批批结果：
    // 合成一批时别处一失败整批都废，清单其实到了也没人接，向导那一步就一直「正在载入」；
    // 取失败也要叫一声，那一步好把话换成「没取到、可以怎么办」（见 setup-streamer.js）
    const platformsLoad = api('/platforms').then(
      p => {
        store.platforms = p.platforms || [];
        // 这一趟成了，上一趟的「没取到」到此为止
        store.platformsError = '';
        notePlatformsArrived();
      },
      e => {
        store.platformsError = e.message;
        notePlatformsArrived();
      });
    // platforms 那一位只跟着等它办完：成与败都已在上面记下并叫过向导了
    const [st, h] = await Promise.all([api('/status'), api('/handlers'), platformsLoad]);
    // 上一次保存留下的「还欠一次重启」也在这一趟里进来，见 renderStatus
    renderStatus(st);
    if (store.role !== 'MEMBER') renderConfigPath(st.configPath);

    store.handlerList = h.handlers || [];
    store.senderList = st.senders || [];
    store.senderAdapters = st.senderAdapters || {};
    store.senderDisplayNames = st.senderDisplayNames || {};
    store.botChannel = st.botChannel || null;
    // 某一位取回来的东西有问题时那句话由它自己说，这里只记一位「别替它清状态栏」：
    // 末尾那句 say('') 会把状态栏清空，不记的话那条提示刚显示就被自己抹掉
    const quiet = await sources;
    try {
      store.vocab = (await api('/vocab')).terms || {};
    } catch (e) {
      store.vocab = {};
    }
    applyConnectionVocab();
    refreshPages();
    // 首页要四份数据一起算，与这一趟里的 /status 各取各的：它那一趟晚一点回来，
    // 画出来的是更新的一份，不会与这里的运行状态互相矛盾
    refreshHome();
    if (store.role !== 'MEMBER') fillBotForms();

    if (quiet) say('');
  } catch (e) {
    for (const id of ['cfg-path', 'home-health-summary']) {
      const box = $('#' + id);
      if (box?.querySelector('.content-loading')) box.textContent = '未获取到';
    }
    clearLoading($('#page-home'));
    clearLoading($('#page-settings'));
    say('加载失败：' + e.message, 'err');
  }
  markDirty();
  return notes.join(' ');
}

/**
 * 主导航的路由名 → 该页当家的那个旧页签
 *
 * store.tab 仍取旧页签名，没有跟着改成路由名：它是插件页读得到的东西
 * （带扫码登录的那类插件页据 `store.tab === 'overview'` 决定要不要接着轮询二维码），
 * 换一套取值就是悄悄改了对插件的约定，而表现是那张二维码扫完不自己变。
 *
 * 一页装下两个旧页签时，取有草稿态的那个：底部保存按钮照 store.tab 决定存去哪
 * （见 saveTarget）。「群与成员」改完立刻落盘，不占这一位。
 */
const PAGE_TAB = {
  home: 'overview',
  log: 'log', links: 'bot', settings: 'settings', setup: 'setup',
  'api-tokens': 'api-tokens',
};

/**
 * 旧页签名 → 它现在所在的地址
 *
 * 调用方只知道自己要去的那个页签叫什么，这张表因此由这里维护，调用点一处未改。
 *
 * {@code sessions} 那一条是旧页签名的一次性转址；目标页现由插件提供，
 * 插件缺席时 parseHash 认不出那个名字，自然回落首页。
 */
const TAB_HASH = {
  overview: '#/home', sessions: '#/push',
  log: '#/log', bot: '#/links', tokens: '#/api-tokens', settings: '#/settings', setup: '#/setup',
};

/** 上一次落在哪个路由。离开某页时要收的尾巴据此判断 */
let route = '';
let routeIdentity = '';

// 只在这一轮重画期间保高：同步绘制等布局稳定，异步绘制等回包后的绘制完成。
// 两秒后无论如何释放，让真正变短的内容自然收回页底，并恢复浏览器的滚动锚定。
function holdPageHeight(task) {
  if (task === false) {
    holdPageHeight.current?.release();
    return;
  }
  if (arguments.length) {
    holdPageHeight.current?.track(task);
    return;
  }
  const page = document.querySelector('.page.on');
  if (!page) return;
  if (holdPageHeight.current?.page === page) {
    holdPageHeight.current.settle();
    return;
  }
  holdPageHeight.current?.release();
  const minHeight = page.style.minHeight;
  const overflowAnchor = page.style.overflowAnchor;
  let pending = 0;
  let frame = 0;
  let timer;
  let active = true;
  const release = () => {
    if (!active) return;
    active = false;
    clearTimeout(timer);
    cancelAnimationFrame(frame);
    observer.disconnect();
    page.style.overflowAnchor = overflowAnchor;
    page.style.minHeight = minHeight;
    holdPageHeight.current = null;
  };
  const settle = () => {
    cancelAnimationFrame(frame);
    if (!active || pending) return;
    // 留两帧给 hashchange、ResizeObserver 和绘制后补入的内容。
    frame = requestAnimationFrame(() => { frame = requestAnimationFrame(release); });
  };
  const track = promise => {
    if (!active || !promise?.then) return;
    pending++;
    cancelAnimationFrame(frame);
    const done = () => { pending--; settle(); };
    Promise.resolve(promise).then(done, done);
  };
  const observer = new MutationObserver(settle);
  page.style.minHeight = page.getBoundingClientRect().height + 'px';
  page.style.overflowAnchor = 'none';
  observer.observe(page, {childList: true, subtree: true, attributes: true, characterData: true});
  holdPageHeight.current = {page, release, settle, track};
  // 给浏览器调度留一点余量，不把保护拖过两秒。
  timer = setTimeout(release, 1800);
  settle();
}
for (const type of ['click', 'input', 'change']) {
  document.addEventListener(type, event => {
    if (event.target.closest?.('.page.on')) holdPageHeight();
  }, true);
}

/**
 * 使用者按过「稍后再说」没有
 *
 * 按过之后不再把他从首页转去初始设置页。<b>只记在这一趟里</b>，刷新之后重新拦一次——
 * 而这只影响五步一件都还没做的机器。刷新一次又被拦住，
 * 说的正是「这台机器上一件事也还没配」。
 */
let later = false;

/**
 * 最近一次 /api/status 与 /api/login，供进首页时问五步做了没
 *
 * 还没取到时为 null：按「没配过」拦的话，已经配好的机器会先闪一下初始设置页。
 */
let homeStatus = null;
let homeLogin = null;

/**
 * 解析地址栏。认不出来的路由一律当首页，不留白屏
 *
 * 页签时代的旧地址（#/tokens、#/bot 这类）不当作认不出来：收藏夹与旧文档里留着它们，
 * 掉回首页的表现是「点进去到了别的地方」，而那看起来像是收藏错了。此处转到它现在所在的页。
 *
 * 问号后面那一段是「进去之后看哪一块」（#/links?card=platform），不参与认页——
 * 拿它一起去查路由表的话，带参数的地址一律认不出来，于是全掉回首页。
 * @return {{name: string, sub: string, tail: string, card: string, redirect: string}}
 *         路由名、子路由（插件页标识 / 主播）、第三段（通道号）、要看的那一块、旧地址该转去哪
 */
function parseHash() {
  const raw = (location.hash || '').replace(/^#\/?/, '');
  const cut = raw.indexOf('?');
  const path = cut < 0 ? raw : raw.slice(0, cut);
  const query = cut < 0 ? '' : raw.slice(cut + 1);

  const parts = path.split('/').filter(Boolean);
  const name = parts[0] || 'home';
  const card = /^card=([A-Za-z0-9_-]+)$/.exec(query);
  const known = PAGE_TAB[name] || topPageIds.has(name);
  if (store.role === 'MEMBER' && (!accessiblePages.has(name)
    || (!MEMBER_BUILTIN_PAGES.has(name) && !topPageIds.has(name)))) {
    return {name: 'home', sub: '', tail: '', card: '', redirect: store.singleStreamer?.detailHash || '#/home'};
  }

  const single = store.singleStreamer;
  if (single?.detailHash && (name === 'home' || ((name === 'streamers' || name === 'push') && !parts[1]))) {
    return {name, sub: '', tail: '', card: '', redirect: name === 'push' ? '#/push/' + single.uid : single.detailHash};
  }

  return {
    name: known ? name : 'home',
    sub: parts[1] || '',
    // 有的插件页有三段：#/<页标识>/<第二段>/<第三段>。第三段只个别页用得上，
    // 但解析放在这里而不是那一页自己再切一遍地址栏——两处各切一遍的话，
    // 「认页」与「认页里的哪一个」会按两套规则来
    tail: parts[2] || '',
    card: card ? card[1] : '',
    // 名字不叫 legacy：那个词是 store 上一份共享状态的名字（按旧位置生效的配置项），
    // 在界面文件里裸着出现即为 ReferenceError，因此有一条判据在盯着它——它当场逮住了这一处
    redirect: !known && TAB_HASH[name] ? TAB_HASH[name] : '',
  };
}

/**
 * 按地址栏滚到「要看的那一块」
 *
 * 连接页的卡、首页健康自检、设置页的某一组，问的都是地址栏里的 card。
 * 首屏整体载入会再画一次设置页分组，因此 load 在画完之后也走这里——
 * 只在切页时滚的话，从收藏夹打开带 card 的设置页地址会停在页顶。
 * @param fresh 地址栏换过来、设置页按新地址画完的那一趟（applyRoute 末尾）为真：设置页先清掉旧搜索再落点。
 *   只在这一处带：取数之前那一趟落在旧画面上，跟着清的话两处各清一遍，少了哪一处都看不出来。
 *   载入（含保存、放弃后的重画）不带它，正在搜着的人不丢搜索词
 */
function focusCard(name, card, fresh) {
  focusStation(name === 'links' ? card : '');
  if (name === 'home' && card === 'probes') {
    const box = $('#' + PROBE_ANCHOR);
    if (box) {
      const detail = box.querySelector('details');
      if (detail) detail.open = true;
      box.scrollIntoView({block: 'start', behavior: 'smooth'});
    }
  }
  // 点名跳来的那一组，里面的卡一并展开（首页「告警有死角 → 去配」落到告警卡上）
  if (name === 'settings' && card) focusGroup(card, true, fresh);
}

/**
 * 记下这一趟首页用的两份回包，并在「五步全没做、正要画首页、没点稍后再说」时转到初始设置
 * @param status /api/status 回包
 * @param login /api/login 回包
 * @return {boolean} 已经改了地址、调用方不该再画首页
 */
export function considerSetupRedirect(status, login) {
  if (store.role === 'MEMBER') return false;
  homeStatus = status || null;
  homeLogin = login || null;
  const {name} = parseHash();
  if (store.role !== 'MEMBER' && shouldOpenSetup(homeStatus, homeLogin) && name === 'home' && !later) {
    location.hash = '#/setup';
    return true;
  }
  return false;
}

/**
 * 按地址栏切页
 *
 * 只认地址栏、不认「谁点了哪个链接」：刷新、收藏、后退三种进法走的都是这一条路，
 * 各写一套的话，从地址栏直接进 #/settings 与点侧栏进去会渲染出两种结果。
 * @param withData 是否顺带重取本页的数据。首屏那一次只摆版式，数据由随后的整体载入取
 */
function applyRoute(withData = true) {
  if (store.authReady === false) return;
  // 认地址栏原文，不认解析后落到哪一页：认不出的地址会被画成首页，
  // 说明若跟着去首页那一章，点进去就不是这一页的章
  const manual = $('#side-manual');
  if (manual) manual.href = manualHref(location.hash);

  const {name, sub, tail, card, redirect} = parseHash();

  // 旧地址转到它现在所在的页。改地址会再触发一次 hashchange，这一趟到此为止
  if (redirect) {
    location.hash = redirect;
    return;
  }

  // 从没配过的机器上，首页与根地址一律转初始设置页。
  //
  // 只拦这两处，不拦别的：使用者从初始设置页点去连接页看一眼再回来，是正当走法，
  // 拦下来的表现是「除了第一步哪儿也去不了」。而 home 是默认落点——认不出来的地址
  // 也归到它，所以拦住它就等于拦住了「随手打开控制台」这条路。
  //
  // 看的是五步完成了 0 步，不是配置文件在不在。同意协议会写出 application.yml，
  // 按文件在不在判的话，刚装好的机器会停在空首页。
  if (store.role !== 'MEMBER' && shouldOpenSetup(homeStatus, homeLogin) && name === 'home' && !later) {
    location.hash = '#/setup';
    return;
  }

  // 设置页目录里的插件页只在落到设置页的那一档里找：落在连接页上的那些是卡不是页，
  // 一起找的话，#/settings/<平台标识> 会打开一张空的子页，而那张卡明明在连接页上。
  // 顶级页走 #/<id>，高亮与开关靠下面 .page／data-page 那两句，不另写一套
  const plugin = name === 'settings' && sub
    ? pages.find(item => item.meta.id === sub && item.meta.slot === SLOT_SETTINGS) : null;
  const topPage = pages.find(item => item.meta.slot === SLOT_TOP && item.meta.id === name);
  // 顶级插件页用路径区分主播、场次、通道；问号后面只记本页视图。
  // 日志的时间线与工程日志也是同一页里的视图。
  const identity = topPage ? location.hash.split('?')[0] : name + (plugin ? '/' + sub : '');
  const changingPage = routeIdentity !== identity;
  if (changingPage) holdPageHeight(false);
  else holdPageHeight();
  routeIdentity = identity;

  // 离开访问令牌页就把刚签发的明文从 DOM 里抹掉。
  if (route === 'api-tokens' && name !== 'api-tokens') clearIssuedApiToken();
  // 离开日志页就停掉工程日志那个「跟随最新」：留着的话，使用者在别的页上待一夜，
  // 它还在每 3 秒读一次日志文件
  if (route === 'log' && name !== 'log') stopFollow();
  // 离开初始设置页就停掉那一页等扫码的轮询：不停的话，使用者点去连接页看一眼，
  // 那一页还在每 3 秒问一次登录状态，而它已经不在屏幕上了
  if (route === 'setup' && name !== 'setup') stopSetupPolling();
  // 离开设置页时结束这次分组浏览，重进时从默认组开始
  if (route === 'settings' && name !== 'settings') leaveSettings();
  // 离开顶级插件页时通知它自己收尾巴（报告图临时地址这类）。核心不认识任何一页的内部状态
  if (route && route !== name) {
    const leavingTop = pages.find(item => item.meta.slot === SLOT_TOP && item.meta.id === route);
    if (leavingTop) callPage(leavingTop, 'leave');
  }
  route = name;

  const parent = topPage?.meta.parent;
  let navPage = parent && !navEntry(name) && navEntry(parent) ? parent : name;
  if (name === 'api-tokens' && store.role !== 'MEMBER') navPage = 'settings';
  document.querySelectorAll('#nav a').forEach(a => {
    if (!a.dataset.page) return;
    if (a.dataset.page === navPage) a.setAttribute('aria-current', 'page');
    else a.removeAttribute('aria-current');
  });
  // 成员的「访问令牌」在侧栏底部，选中标记另记一次
  document.querySelectorAll('#side-api-tokens').forEach(a => {
    if (navPage === 'api-tokens') a.setAttribute('aria-current', 'page');
    else a.removeAttribute('aria-current');
  });
  document.querySelectorAll('.page').forEach(x => x.classList.toggle('on', x.id === 'page-' + name));
  document.querySelectorAll('.pgpage').forEach(x => x.classList.toggle('on', !!plugin && x.id === plugin.meta.id));
  document.querySelectorAll('#page-tabs button').forEach(button => {
    const active = !!plugin && button.dataset.tab === plugin.meta.id;
    button.classList.toggle('on', active);
    button.setAttribute('aria-current', active ? 'page' : 'false');
  });
  // 初始设置页是独立版式：这台机器可能还没上锁，「退出登录」无从谈起
  document.documentElement.classList.toggle('chromeless', name === 'setup');
  // 日志页有两半（时间线与工程日志），哪一半该显示由地址栏定，与取不取数据无关——
  // 合进下面那一趟的话，直接打开 #/log/eng 会先闪一下时间线那一半
  if (name === 'log') syncLogView();
  store.tab = plugin ? plugin.meta.id : (topPage ? topPage.meta.id : PAGE_TAB[name]);

  // 窄屏上导航是横向滚动的，靠右的项会落在视野外。选中却看不见等于没有选中标记
  const nav = $('#nav');
  const selected = $('#nav a[aria-current="page"]');
  if (nav && selected && nav.scrollWidth > nav.clientWidth) {
    nav.scrollLeft = selected.offsetLeft - (nav.clientWidth - selected.offsetWidth) / 2;
  }

  // 要看哪一块得赶在取数之前记下：真正滚过去是在卡画完之后，
  // 此刻卡上还是上一刻的高度，滚了也白滚
  if (name !== 'settings') focusCard(name, card);

  markDirty();
  if (!withData) return;

  clearTimeout(store.accountTimer);
  // 首页四份数据一起取，见 refreshHome
  if (name === 'home') { holdPageHeight(refreshHome()); refreshPages(); }
  // 卡片状态与名单一起重取，避免用旧名单向已经不在的群发送测试消息。
  else if (name === 'links') { holdPageHeight(refreshLinks(true)); refreshPages(); }
  // 翻天、改筛选、进出工程日志走的都是改地址栏这一条路，因此每次进来都重取：
  // 日志页的「现在是哪一天、筛了什么」全部只存在地址栏里，本页自己不记
  else if (name === 'log') loadLog();
  // 每次进入都重问一遍这台机器现在什么样：上一趟离开之后使用者可能去别处上了锁、加了主播，
  // 缓存的画面会把已经做完的那一步画成没做，而那正是这一页唯一要回答的问题
  else if (name === 'setup') holdPageHeight(openSetup());
  // 每次进入都重取：别处可能刚吊销过，或者这一把刚过期
  else if (name === 'api-tokens') holdPageHeight(loadApiTokens());
  else if (topPage) {
    if (store.singleStreamer && name === 'streamers') refreshHome();
    else api('/status').then(renderStatus);
    callPage(topPage, 'refresh', {sub, tail});
    holdPageHeight(topPage.renderTask);
  }
  else if (plugin) {
    clearFilters();
    filterSettings();
    api('/status').then(renderStatus); callPage(plugin, 'refresh');
    holdPageHeight(plugin.renderTask);
  }
  // 每次进入都按当下的 store.values 重画一遍：首页那个推送总开关改完不刷新就切过来时，
  // 这一页画的还是启动那一刻的值，而屏幕上看不出它是旧的
  else if (name === 'settings') { renderGeneral(!card); focusCard(name, card, true); }

  // 点名要看某一块时不回顶：滚到顶再滚下去，屏幕会先跳一下
  if (!card && changingPage) window.scrollTo(0, 0);
}

/**
 * 跳到某个旧页签现在所在的位置
 * @param name 旧页签名，或插件页标识
 */
function switchTab(name) {
  const hash = TAB_HASH[name] || (pages.some(item => item.meta.id === name) ? '#/settings/' + name : '#/home');
  // 地址没变就不会有 hashchange，此时直接走一遍——否则点第二次「前往」毫无反应
  if (location.hash === hash) applyRoute();
  else location.hash = hash;
}

// 包一层：事件回调的第一个参数是 HashChangeEvent，直接挂上去会被当成 withData
window.addEventListener('hashchange', () => applyRoute());

// 点已经选中的那一项，地址没变就不会有 hashchange。页签时代点同一个页签是会重取的，
// 这里把那个动作接回来——不接的话，「再点一下看看最新的」这条路会悄悄消失
document.querySelectorAll('#nav a').forEach(a => {
  if (!a.dataset.page) return;
  a.addEventListener('click', () => { if (location.hash === a.getAttribute('href')) applyRoute(); });
});

// 保存栏折行或隐藏时，用它的实际高度调整正文留白和默认模板保存栏的位置。
const changeBar = $('#changebar');
if (typeof ResizeObserver === 'function') {
  new ResizeObserver(() => {
    document.documentElement.style.setProperty('--changebar-height', changeBar.getBoundingClientRect().height + 'px');
  }).observe(changeBar, {box: 'border-box'});
}

// 存去哪问的是改动条那份供数方名单，不另走一条 pages.find：两份名单分叉的那天，
// 保存按钮会在一页上显示着却点了不管用，而两处的代码看起来都对
$('#save').addEventListener('click', () => {
  const source = currentChangeSource();
  if (source) {
    source.save();
    return;
  }
  save();
});
$('#discard').addEventListener('click', discard);
$('#cfg-path').addEventListener('click', copyConfigPath);
$('#test-send').addEventListener('click', sendTestMessage);
// 「稍后再说」：地址由 href 带去首页，这里只记下别再把他转回来。
// 记在这里而不是 setup.js 里，是因为拦人的那一条判断也在这里——两处各记一份的话，
// 记下了却仍被转回来，表现是这个链接点了没反应
$('#setup-later').addEventListener('click', () => { later = true; });
// 让机器人重新去问一遍：群是随时会变的，而缓存住的名单会让人对着一个已经退了的群发测试消息
$('#test-refresh').addEventListener('click', () => loadTargets(true));
$('#selftest-run').addEventListener('click', runSelfTest);
// 插件页自己建出来的控件不在这里接线：它们不写在 index.html 上，
// 在这里按 id 取只会取到 null。那些页的接线由页自己在 render 里做
// 搜索与「只看改过的」只改可见性，不重绘：重绘会丢掉正在编辑的那一格，
// 而使用者常常是一边改一边搜下一项
$('#set-search').addEventListener('input', filterSettings);
$('#only-changed').addEventListener('change', filterSettings);
$('#show-keys').addEventListener('change', toggleKeyNames);

bindMineMenu($('#mine-toggle'), $('#mine-panel'));

$('#logout-all').addEventListener('click', async () => {
  if (!await ask({title: '退出全部设备？',
    body: (hasUnsavedChanges() ? '有未保存的改动，退出后将丢失。' : '')
      + '所有设备上的控制台登录都将失效，包括当前设备。'})) return;
  await api('/auth/logout?all=true', {method: 'POST'});
  location.reload();
});
// 机器人自己的界面入口。凭据没配好、或适配器不在场就不显示这一块——
// 显示了点进去才报错，比不显示更难懂。地址由适配器在 /api/bot/console 回包里给。
let botHref = '';
function loadBotConsole() {
  return api('/bot/console')
    .then(state => {
      if (state.configured && state.href) {
        botHref = state.href;
        $('#bot-entry').style.display = '';
      }
    })
    .catch(() => {});
}
$('#bot-open').addEventListener('click', () => { if (botHref) location.href = botHref; });

// 根据当前身份与本次启动请求更新规则提醒
let execNoticeVersion = 0;
let execNoticeRefreshedAt = -Infinity;
function loadExecNotice(attempt = startupAttempt, role) {
  const version = ++execNoticeVersion;
  if (!attempt?.active) return Promise.resolve();
  execNoticeRefreshedAt = performance.now();
  const options = {signal: attempt.controller.signal};
  const identity = role === undefined ? api('/auth/state', options).then(state => state.role) : Promise.resolve(role);
  const current = () => attempt.active && version === execNoticeVersion;
  return identity.then(role => {
    if (!current()) return;
    if (role !== 'ADMIN') {
      renderExecNotice($('#exec-notice'), null);
      return;
    }
    return api('/exec/notice', options).then(data => {
      if (current()) renderExecNotice($('#exec-notice'), data);
    });
  }).catch(() => {
    if (current()) renderExecNotice($('#exec-notice'), null);
  });
}

// 登录态必须先于正式载入取到：CSRF 令牌从这里来，缺了它所有写请求都会被拒。
// 取不到也照常载入——未启用口令登录时本就没有令牌，读接口不受影响
let startupAttempt;
function startConsole() {
  if (startupAttempt) {
    startupAttempt.active = false;
    clearTimeout(startupAttempt.timer);
    startupAttempt.controller.abort();
  }
  const attempt = {active: true, controller: new AbortController()};
  startupAttempt = attempt;
  store.authReady = false;
  $('#startup').style.display = '';
  $('#startup-message').textContent = '正在加载…';
  $('#startup-retry').style.display = 'none';
  attempt.timer = setTimeout(() => {
    if (!attempt.active) return;
    $('#startup-message').textContent = '控制台没加载出来，请刷新页面重试。';
    $('#startup-retry').style.display = '';
  }, 15000);
  return api('/auth/state', {signal: attempt.controller.signal})
    .then(state => {
      if (!attempt.active) return;
      store.role = state.role;
      loadExecNotice(attempt, state.role);
      applyRoleView();
      store.csrfToken = state.csrfToken || '';
      store.totpRequired = !!state.totpRequired;
      // 配置文件在不在。进首页该不该转到初始设置不看这一位（看五步），仍收下以免别处读它
      store.setupDone = typeof state.setupDone === 'boolean' ? state.setupDone : null;
      $('#auth-actions').style.display = state.enabled ? '' : 'none';
      // 「登录与安全」那一组要按这几位决定摆哪一版（改口令还是重设口令、开关在哪一档），
      // 因此必须赶在下面那趟整体载入之前交进去——那一趟里就要画它了
      setAuthState(state);
      setMemberAuthState(state);
      renderPersonalMenu($('#personal-menu'), state);
      // 从后门进来的那一次，控制台顶上常驻一条。它不随翻页消失：
      // 那道门开着这件事没有任何其它现象
      $('#op-banner').style.display = state.operatorSession ? '' : 'none';
      $('#session-check-notice').style.display = state.role === 'ADMIN' && state.sessionCheckSetupNeeded ? '' : 'none';
      $('#oidc-callback-notice').style.display = state.role === 'ADMIN' && state.oidcCallbackSetupNeeded ? '' : 'none';
    })
    .catch(() => {
      if (attempt.active) loadExecNotice(attempt, null);
    })
    // 五步做了没要 /status 与 /login。跟登录态一起取，applyRoute 才问得着「该不该落到初始设置」
    .then(() => {
      if (!attempt.active) return;
      // 身份请求报错时仍沿用原来的兼容行为。
      applyRoleView();
      if (store.role !== 'MEMBER') {
        $('#bot-form').innerHTML = botFormHtml('bot');
        bindBotForm('bot');
        loadBotConsole();
      }
      return Promise.all([
        api('/status', {signal: attempt.controller.signal}).catch(() => null),
        store.role === 'MEMBER' ? Promise.resolve(null) : api('/login', {signal: attempt.controller.signal}).catch(() => null),
        store.role === 'MEMBER' ? api('/streamers', {signal: attempt.controller.signal}).catch(() => null) : Promise.resolve(null),
      ]).then(([status, login, visible]) => {
        if (!attempt.active) return;
        homeStatus = status;
        homeLogin = login;
        store.singleStreamer = visible?.streamers?.length === 1 ? {...visible.streamers[0]} : null;
      });
    })
    // 插件页要先挂上去，随后那一趟整体载入才有东西可刷
    .finally(async () => {
      if (!attempt.active) return;
      await mountPages(attempt);
      if (!attempt.active) return;
      applySingleStreamerView();
      groupTopPageLinks();
      clearTimeout(attempt.timer);
      $('#startup').style.display = 'none';
      store.authReady = true;
      applyRoute();
      load();
    });
}
$('#startup-retry').addEventListener('click', startConsole);
startConsole();
// 切回页面立即刷新。点击、按键隔 30 秒才刷一次，打字时不至于每个字都发请求。
// 不听窗口 focus：没人操作时它也会来，切回页面已由 visibilitychange 管住
document.addEventListener('visibilitychange', () => {
  if (document.visibilityState !== 'hidden') loadExecNotice();
});
const refreshExecNoticeOnActivity = () => {
  if (performance.now() - execNoticeRefreshedAt >= 30000) loadExecNotice();
};
document.addEventListener('click', refreshExecNoticeOnActivity);
document.addEventListener('keydown', refreshExecNoticeOnActivity);

// 页面在身份和插件清单到达后由 applyRoute 显示。
