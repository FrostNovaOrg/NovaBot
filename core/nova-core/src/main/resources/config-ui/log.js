/**
 * 日志页：一条按天翻的时间线，以及它的子页「工程日志」
 *
 * 本文件只管把东西摆上屏幕。地址栏怎么读怎么写、哪句空态说哪一句、工程日志怎么分段与筛，
 * 一律在 log-model.js 里判——判断留在这里的话，「贴出去的地址打开还是不是同一张画面」
 * 就只能靠人手点，而手点点不出「关键词里带 & 号」这类分支。
 *
 * 时间线的筛与搜都在服务端做（/api/timeline），界面这一侧一条都不筛：
 * 两处各筛一遍的话，翻页那一路会先取回二十条再自己扔掉十九条，
 * 而页脚那句「共 N 条」说的还是服务端那个数——屏幕上的两个数字对不上。
 */

import {$, api, clock, el, esc, phrase, say, today} from './core.js';
import {
  ENG_LEVELS, catBarItems, clearEngBlock, emptyStateView, engAtBottom, engCopyText, engEmptyChips,
  engEmptyText, engFootText, engFollowing, engQuery, engSegments, hasFilter, logHash, newerDay,
  olderDay, parseLogHash, timelineQuery,
} from './log-model.js';

/** 当前筛选状态，真源是地址栏，见 syncFromHash */
let filters = parseLogHash('', today());

let searchTimer = 0;
let searchComposing = false;
let timelinePath = null;
let timelineRequest = 0;

/** 有记录的日期，来自 /api/timeline/days，最近的在前 */
let calendar = [];

/**
 * 各日条数，来自同一趟 /api/timeline/days
 *
 * 空态那句话要靠它分辨「这一天什么都没发生」与「筛得太狠了」，而这个数<b>不能</b>
 * 拿本次查询的命中数来代替——那个数本身就是筛过的，两句话会因此永远只出一句。
 */
let dayCounts = {};

/** 事件类型闭集，由接口给出——界面自己写的那张表漏一项的表现是筛选框里少一个选项 */
let catalog = [];

/**
 * 大类闭集，由接口给出，且只含有类型归属的那些
 *
 * 药丸那一排照它画。界面自己写死一排的话，多出来的那几枚点下去必然是空的，
 * 而使用者会把空结果读成「这台机器没发生过这类事」。
 */
let categories = [];

/** 保留天数，来自同一趟 /api/timeline/days */
let retention = 0;

/**
 * 告警开着没有，来自 /api/timeline 的每一趟查询
 *
 * 只为答空态那一句「告警已关，这里不会有记录」。留空表示接口没说——
 * 猜着说是关了，比不说话更坏。
 */
let alertOn;

/** 接着往更旧翻的位置，空表示没有更早的了。它是「翻到哪儿了」，不是筛选，因此不进地址栏 */
let cursor = '';

/** 工程日志：四档级别各自开着没有，与搜索词。这两样只在本页内有效，不进地址栏 */
const engLevels = {error: true, warn: true, info: true, debug: true};

let engSearch = '';

/** 工程日志上一次读回来的原文行，改筛选时不必再读一遍盘 */
let engLines = [];

/**
 * 工程日志读到那份文件的哪个字节了
 *
 * 「跟随最新」从这里接着读，只取新写进去的那几行——每 3 秒把几百行重取一遍，
 * 在一台开着控制台过夜的机器上是几十兆的无谓流量，而画出来的画面一模一样。
 */
let engOffset = -1;

/** 要高亮的是第几行原文（从日志页跳过来时由服务端给），不高亮时为 -1 */
let engHighlight = -1;

/** 跟随最新开着没有。默认开：进这一页多半就是要看最新那几行 */
let engFollow = true;

/** 跟随最新那个定时器。离开本页要停掉，否则它会一直问下去 */
let engTimer = 0;

/** 每隔多久去尾读一次 */
const FOLLOW_MS = 3000;

/**
 * 把地址栏读进筛选状态，并决定显示哪一半
 *
 * 只认地址栏、不认「刚才点了哪个控件」：刷新、收藏、后退三种进法走的都是这一条路。
 *
 * 与取数据分开一个口子，是为了首屏那一次：路由先摆版式、随后才载入数据，
 * 两件事合成一个函数的话，直接打开 #/log/eng 会先闪一下时间线那一半。
 * @return {boolean} 落在工程日志子页时为 true
 */
export function syncLogView() {
  clearTimeout(searchTimer);
  searchComposing = false;
  filters = parseLogHash(location.hash, today());
  logSearch.value = filters.q;
  const eng = filters.view === 'eng';
  timelinePath = eng ? null : location.hash.split('?')[0];
  $('#log').style.display = eng ? 'none' : '';
  $('#logeng').style.display = eng ? '' : 'none';
  $('#log-back').setAttribute('href', logHash(Object.assign({}, filters, {view: 'timeline'}), today()));
  $('#log-eng-open').setAttribute('href', logHash(Object.assign({}, filters, {view: 'eng'}), today()));
  return eng;
}

/**
 * 把筛选状态写回地址栏
 *
 * 用 replaceState 而不是改 location.hash：后者会触发 hashchange，
 * 于是每敲一个字都整页重来一遍，而输入框会在重绘时丢掉光标。
 * 这也意味着改筛选不进浏览器的后退历史——按后退是「回上一页」，不是「撤销上一次筛选」。
 */
function writeHash() {
  try {
    history.replaceState(null, '', logHash(filters, today()));
  } catch (e) {
    // 某些浏览器在 file:// 下不许改地址栏。筛选照常生效，只是这一次贴不出去
  }
}

/** 进入本页：读日历与第一页，或读日志文件尾部 */
export function loadLog() {
  // 每次进来都先停掉上一趟的跟随：改筛选、翻日子走的都是这一条路，
  // 不停的话，同一页上会有两个定时器各读各的，屏幕上的行随之重复
  stopFollow();
  if (syncLogView()) {
    renderEngTools();
    renderBotLogEntry();
    loadEng();
    return;
  }
  loadTimeline();
}

/**
 * 离开日志页时停掉跟随和待执行的搜索
 *
 * 由路由在离开时调（与「离开连接页抹掉口令」同一处）。留着不停的话，
 * 使用者在别的页上待一夜，这个定时器还在每 3 秒读一次日志文件。
 */
export function stopFollow() {
  clearTimeout(searchTimer);
  timelinePath = null;
  clearInterval(engTimer);
  engTimer = 0;
}

// ============ 时间线 ============

async function loadTimeline() {
  const current = filters;
  const active = () => current === filters && timelinePath === location.hash.split('?')[0];
  try {
    const list = await api('/timeline/days');
    if (!active()) return;
    calendar = (list.days || []).map(item => item.date);
    dayCounts = {};
    for (const item of list.days || []) dayCounts[item.date] = item.count;
    catalog = list.types || [];
    categories = list.categories || [];
    retention = list.retentionDays || 0;
    renderDayBar();
  } catch (e) {
    if (active()) say('日志日期加载失败：' + e.message, 'err');
    return;
  }
  cursor = '';
  await loadEvents(false);
}

/**
 * 取一页事件
 * @param append true 表示接着上一页往更旧的取
 */
async function loadEvents(append) {
  const request = ++timelineRequest;
  const hash = location.hash;
  let found;
  try {
    found = await api('/timeline' + timelineQuery(filters, 0, append ? cursor : ''));
  } catch (e) {
    found = {success: false, message: '日志加载失败：' + e.message};
  }
  if (request !== timelineRequest || hash !== location.hash) return;
  if (!found.success) {
    say(found.message || '日志加载失败', 'err');
    return;
  }

  cursor = found.nextCursor || '';
  // 大类那一排的条数按「这一天」算，由查询这一趟带回来：日期清单那一趟没有它，
  // 而它不跟着别的筛选缩水，因此随手拿本次命中的事件去凑会凑出错的数
  if (found.categories) categories = found.categories;
  if (found.alertEnabled !== undefined) alertOn = found.alertEnabled;
  renderFilterBar(found);
  renderEvents(found.events || [], append);
  renderFoot(found);
}

/**
 * 日期条：前一天、这一天、后一天，以及这一天有几条
 *
 * 改完筛选也要重画：那两个链接里带着当前筛选，不重画的话，
 * 筛完再点「前一天」会跳到一张<b>没筛过</b>的页，而使用者以为自己只是换了一天。
 */
function renderDayBar() {
  const bar = $('#log-daybar');
  const older = olderDay(calendar, filters.date);
  const newer = newerDay(calendar, filters.date);

  bar.innerHTML = step('‹ 前一天', older) + '<b>' + esc(filters.date)
    + (filters.date === today() ? '（今天）' : '') + '</b>' + step('后一天 ›', newer)
    + '<span class="dim">' + esc(dayCount() ? dayCount() + ' 条' : '当天没有记录') + '</span>';

  // 保留期是这一页的边界：不写出来的话，「再往前没有了」看起来像是那几天什么都没发生
  $('#log-retention').textContent = retention > 0
    ? '仅保留最近 ' + retention + ' 天的记录，更早的整日记录将自动删除。'
    : '当前配置不自动清理，记录将一直保留。';
}

/** 翻到某一天的按钮。没有那一天时是个按不动的按钮，而不是干脆不画——位置得留着 */
function step(label, date) {
  return date
    ? '<a class="nv-btn2 sm" href="' + esc(logHash(Object.assign({}, filters, {date}), today())) + '">'
      + esc(label) + '</a>'
    : '<button type="button" class="ghost sm" disabled>' + esc(label) + '</button>';
}

/** 这一天一共有几条（不看筛选），供空态那句话分辨「空日」与「筛没了」 */
function dayCount() {
  return dayCounts[filters.date] || 0;
}

/** 只看问题、类别、主播与通道，以及清除筛选按钮 */
function renderFilterBar(found) {
  $('#log-only').checked = filters.only;

  renderCatBar();
  fillSelect($('#log-streamer'), '全部主播',
    (found.streamers || []).map(name => [name, name]), filters.streamer);
  fillSelect($('#log-channel'), '全部通道',
    (found.channels || []).map(name => [name, name]), filters.channel);

  $('#log-clear').style.display = hasFilter(filters) ? '' : 'none';
}

/**
 * 大类药丸：全部，加上有事件归属的那几类
 *
 * 每枚带上这一天的条数，一条没有的那几枚置灰但仍点得动：看的人一眼看得出
 * 「今天哪几类有事」，而点开一枚空的药丸仍是正当动作——看看这一天别的类里有什么。
 *
 * 旧地址里带着 type= 时在末尾补一枚可摘掉的药丸。不补的话，那一项<b>筛着而屏幕上没有
 * 任何控件显示它</b>——使用者看到的是一张莫名其妙少了很多条的页，
 * 而它与「今天就发生了这么多」长得一模一样。
 */
function renderCatBar() {
  const bar = $('#log-cats');
  bar.innerHTML = '';

  // 「全部」不带条数：它不是某一类，写上那个总数会与旁边几枚的数对不上口径
  const items = [{name: '', text: '全部', label: '全部', dim: false}].concat(catBarItems(categories));

  for (const item of items) {
    const pill = el('button', item.dim ? 'pill lgpill dim' : 'pill lgpill');
    pill.type = 'button';
    pill.textContent = item.label;
    pill.setAttribute('aria-pressed', filters.cat === item.name ? 'true' : 'false');
    pill.addEventListener('click', () => changed({cat: item.name}));
    bar.appendChild(pill);
  }

  if (!filters.type) return;
  const known = catalog.find(item => item.name === filters.type);
  const chip = el('button', 'pill lgpill');
  chip.type = 'button';
  chip.textContent = '类型：' + (known ? known.text : filters.type) + ' ✕';
  chip.setAttribute('aria-pressed', 'true');
  chip.addEventListener('click', () => changed({type: ''}));
  bar.appendChild(chip);
}

/**
 * 填一个下拉框
 *
 * 选中的那一项不在清单里时<b>补一行进去</b>：贴过来的地址可以带着一位今天没出现过的主播，
 * 此时下拉框若显示「全部主播」，屏幕上就是「明明筛着、看起来却没筛」。
 */
function fillSelect(box, blank, options, chosen) {
  const all = options.slice();
  if (chosen && !all.some(([value]) => value === chosen)) all.push([chosen, chosen + '（当天无记录）']);

  box.innerHTML = '<option value="">' + esc(blank) + '</option>'
    + all.map(([value, label]) => '<option value="' + esc(value) + '"'
      + (value === chosen ? ' selected' : '') + '>' + esc(label) + '</option>').join('');
}

/** 一行一事：时刻、色点、正文、主播与通道，详情折叠 */
function renderEvents(events, append) {
  const box = $('#log-list');
  if (!append) box.innerHTML = '';

  if (!events.length && !append) {
    const view = emptyStateView(filters, dayCount(), alertOn);
    const wrap = el('div', 'empty');
    const lead = el('div');
    lead.textContent = view.lead;
    wrap.appendChild(lead);

    // 筛没了才点名：这一天一条都没有时，清掉筛选也长不出记录来。
    // 每枚芯片只清它自己那一项，「清除全部筛选」与上面那颗按钮同一条路
    if (dayCount() && hasFilter(filters)) {
      const row = el('div', 'empty-chips');
      for (const item of view.chips) {
        const chip = el('button', 'pill lgpill');
        chip.type = 'button';
        chip.textContent = item.label + ' ✕';
        chip.addEventListener('click', () => changed({[item.key]: item.key === 'only' ? false : ''}));
        row.appendChild(chip);
      }
      const all = el('button', 'pill lgpill');
      all.type = 'button';
      all.textContent = '清除全部筛选';
      all.addEventListener('click', () => changed({
        only: false, cat: '', type: '', streamer: '', channel: '', q: '',
      }));
      row.appendChild(all);
      wrap.appendChild(row);
    }

    if (view.hint) {
      const hint = el('p', 'empty-hint');
      hint.textContent = view.hint;
      wrap.appendChild(hint);
    }
    box.appendChild(wrap);
    return;
  }

  box.insertAdjacentHTML('beforeend', events.map(item => {
    const level = item.level === 'error' ? 'error' : (item.level === 'warn' ? 'warn' : 'info');
    const tone = level === 'error' ? ' r-err' : (level === 'warn' ? ' r-warn' : '');
    const where = [item.streamer, item.channel].filter(Boolean).join(' · ');
    const detail = Object.entries(item.detail || {}).filter(([, value]) => value !== null);

    // 「看这一刻」带着这一条的时刻跳去工程日志。时刻取自同一个 clock()，
    // 与这一行左边显示的那个是同一个值——各算各的话，跳过去高亮的是另一分钟
    const jump = logHash(Object.assign({}, filters,
      {view: 'eng', at: clock(item.at)}), today());

    return '<details class="tl-row tl-event' + tone + '"><summary>'
      + '<span class="tl-t">' + esc(clock(item.at)) + '</span>'
      + '<span class="tl-rail"><span class="d ' + level + '"></span><span class="l"></span></span>'
      + '<span class="tl-c"><span class="tl-hd"><span>' + esc(item.text || item.typeText) + '</span>'
      + '<span class="tl-x">' + esc(item.typeText) + '</span>'
      + (where ? '<span class="tl-x">' + esc(where) + '</span>' : '')
      + '</span></span></summary><div class="tl-detail">'
      + (detail.length ? '<dl class="kv">'
        + detail.map(([key, value]) => '<dt>' + esc(key) + '</dt><dd>' + esc(value) + '</dd>').join('')
        + '</dl>' : '')
      + '<a class="tl-go" href="' + esc(jump) + '">在工程日志中查看此刻 →</a>'
      + '</div></details>';
  }).join(''));
}

/** 页脚：命中多少、还有没有更早的 */
function renderFoot(found) {
  const foot = $('#log-more');
  const shown = $('#log-list').querySelectorAll('.tl-row').length;

  foot.innerHTML = '';
  if (!found.matched) return;

  const count = el('span', 'dim');
  count.textContent = '共 ' + found.matched + ' 条，已显示 ' + shown + ' 条';
  foot.appendChild(count);
  if (!found.truncated) return;

  const more = el('button', 'ghost sm');
  more.type = 'button';
  more.textContent = '加载更早的记录';
  more.addEventListener('click', () => loadEvents(true));
  foot.appendChild(more);
}

/** 改了某一项筛选：写回地址栏，重画日期条上那两个带筛选的链接，回到第一页重取 */
function changed(patch, {keepSearchText = false} = {}) {
  if (!keepSearchText && Object.hasOwn(patch, 'q')) {
    clearTimeout(searchTimer);
    logSearch.value = patch.q;
  }
  Object.assign(filters, patch);
  cursor = '';
  writeHash();
  timelinePath = location.hash.split('?')[0];
  renderDayBar();
  loadEvents(false);
}

function applyLogSearch() {
  clearTimeout(searchTimer);
  if (timelinePath !== location.hash.split('?')[0]) return;
  const q = logSearch.value.trim();
  if (q !== filters.q) changed({q}, {keepSearchText: true});
}

function queueLogSearch() {
  clearTimeout(searchTimer);
  searchTimer = setTimeout(applyLogSearch, 300);
}

// ============ 工程日志 ============

/** 级别药丸、搜索、翻日子、行数、跟随、复制、重读 */
function renderEngTools() {
  // 这一天那个格子每次进来都要对一遍：翻日子走的是地址栏，而输入框里还留着上一天
  $('#eng-date').value = filters.date;
  $('#eng-follow').checked = engFollow;

  const pills = $('#eng-levels');
  if (pills.childElementCount) return;

  for (const [level, label] of ENG_LEVELS) {
    const pill = el('button', 'pill lgpill');
    pill.type = 'button';
    pill.textContent = label;
    pill.setAttribute('aria-pressed', 'true');
    pill.addEventListener('click', () => {
      engLevels[level] = !engLevels[level];
      pill.setAttribute('aria-pressed', engLevels[level] ? 'true' : 'false');
      // 重读一遍，不是就地筛一遍：只剩问题档时改由服务端从这一天整份里找，
      // 而手上这一份只是尾巴那几行——就地筛的话，散在一天里的那几条永远不在屏幕上
      loadEng();
    });
    pills.appendChild(pill);
  }
}

async function loadEng() {
  let found;
  try {
    found = await api('/engineering-log' + engQuery(filters, limitOf(), -1, engLevels));
  } catch (e) {
    say('工程日志加载失败：' + e.message, 'err');
    return;
  }

  // 「读不到」与「没有日志」是两回事，后者是个正当状态，前者是这一页此刻什么都没量到
  if (!found.success || !found.available) {
    engLines = [];
    engOffset = -1;
    $('#eng-body').innerHTML = '<div class="empty">' + esc(found.message || '无法读取日志文件') + '</div>';
    $('#eng-foot').textContent = '';
    renderEngJump(null);
    return;
  }

  engLines = found.lines || [];
  engHighlight = typeof found.highlight === 'number' ? found.highlight : -1;
  engOffset = typeof found.offset === 'number' ? found.offset : -1;
  $('#eng-foot').dataset.more = found.more ? '1' : '';
  $('#eng-foot').dataset.path = found.path || '';
  // 整天找撞到回扫上限时服务端会说扫到几点几分，页脚据此写明「更早的没有扫」
  $('#eng-foot').dataset.scannedTo = found.scannedTo || '';
  renderEngJump(found);
  renderEngList();
  startFollow();
}

/** 读多少行 */
function limitOf() {
  return Number($('#eng-limit').value) || 0;
}

/**
 * 从日志页跳过来时那条横幅
 *
 * 那一分钟没有记录时<b>必须说</b>：屏幕上照样高亮着一行，而它不是使用者点过来要看的那一行。
 */
function renderEngJump(found) {
  const bar = $('#eng-jump');
  bar.innerHTML = '';
  if (!filters.at || !found) {
    bar.style.display = 'none';
    return;
  }

  bar.style.display = '';
  bar.className = found.exact ? 'note' : 'note n-warn';
  const text = el('div');
  text.textContent = found.exact
    ? '已定位到 ' + filters.at + ' · 来自日志页'
    : (found.message || '该分钟没有记录。') + ' · 来自日志页';
  bar.appendChild(text);

  const back = el('div');
  const toList = el('a', 'lnkbtn');
  toList.textContent = '‹ 返回日志';
  toList.setAttribute('href', logHash(Object.assign({}, filters, {view: 'timeline', at: ''}), today()));
  const toLatest = el('a', 'lnkbtn');
  toLatest.textContent = '返回最新';
  toLatest.setAttribute('href', logHash(Object.assign({}, filters, {at: ''}), today()));
  toLatest.style.marginLeft = '8px';
  back.style.marginTop = '8px';
  back.appendChild(toList);
  back.appendChild(toLatest);
  bar.appendChild(back);
}

/** 级别药丸的按下态跟上 engLevels。清掉「级别」那一枚芯片时，药丸要一起亮回来 */
function syncEngLevelPills() {
  const pills = $('#eng-levels');
  if (!pills) return;
  const buttons = pills.querySelectorAll('button');
  ENG_LEVELS.forEach(([name], index) => {
    const pill = buttons[index];
    if (pill) pill.setAttribute('aria-pressed', engLevels[name] ? 'true' : 'false');
  });
}

/**
 * 清掉挡住的一项，或一次全部清掉
 *
 * 搜索只在已经读进来的这几段里筛，清掉就地重画。级别与定位会改要向服务端要的那一份，
 * 清掉就重读。定位写在地址栏上，抹掉它走地址栏那一条路，贴出去的地址不再带着那一分钟。
 * @param key levels / q / at；全部清掉时传空串
 */
function applyEngClear(key) {
  const next = clearEngBlock(key, engLevels, engSearch, filters.at);
  const levelsChanged = ENG_LEVELS.some(([name]) => engLevels[name] !== next.levels[name]);
  for (const [name] of ENG_LEVELS) engLevels[name] = next.levels[name];
  engSearch = next.q;
  const search = $('#eng-q');
  if (search) search.value = next.q;
  syncEngLevelPills();
  if ((next.at || '') !== (filters.at || '')) {
    try {
      location.hash = logHash(Object.assign({}, filters, {at: next.at}), today());
    } catch (e) {
      filters.at = next.at;
      loadEng();
    }
    return;
  }
  if (levelsChanged) loadEng();
  else renderEngList();
}

/** 一枚芯片。点下去只清它自己那一项 */
function engChip(label, onClick) {
  const chip = el('button', 'pill lgpill');
  chip.type = 'button';
  chip.textContent = label;
  chip.addEventListener('click', onClick);
  return chip;
}

/**
 * 一行都没显示时：那句话，再加上挡住的那几项
 * @param total 读到几段
 * @param shown 屏幕上几段
 * @return 空态那一块
 */
function engEmptyView(total, shown) {
  const wrap = el('div', 'empty');
  const lead = el('div');
  lead.textContent = engEmptyText(filters, today(), total);
  wrap.appendChild(lead);
  // 筛没了才点名。每枚芯片只清它自己那一项，「清除全部筛选」一次清掉这三样，日子不动
  const chips = engEmptyChips(filters, engLevels, engSearch, total, shown);
  if (!chips.length) return wrap;
  const row = el('div', 'empty-chips');
  for (const item of chips) {
    row.appendChild(engChip(item.label + ' ✕', () => applyEngClear(item.key)));
  }
  row.appendChild(engChip('清除全部筛选', () => applyEngClear('')));
  wrap.appendChild(row);
  return wrap;
}

function renderEngList() {
  const box = $('#eng-body');
  // 与「复制这一段」问的是同一个口子：各筛各的话，剪贴板里会是一份没在屏幕上出现过的日志
  const {all, shown} = engSegments(engLines, engHighlight, engLevels, engSearch);

  if (shown.length) {
    box.innerHTML = shown.map(entry => '<div class="er' + (entry.level ? ' ' + entry.level : '')
      + (entry.hl ? ' hl' : '') + '">' + esc(entry.text) + '</div>').join('');
  } else {
    box.innerHTML = '';
    box.appendChild(engEmptyView(all.length, shown.length));
  }

  // 定位过来时停在高亮那一行上，否则停在最下面——排障要看的几乎总是刚发生的那几行
  const target = box.querySelector('.er.hl');
  if (target) box.scrollTop = Math.max(0, target.offsetTop - box.offsetTop - 60);
  else box.scrollTop = box.scrollHeight;

  const foot = $('#eng-foot');
  foot.textContent = engFootText(filters, shown.length, all.length, foot.dataset.more === '1',
    foot.dataset.scannedTo || '')
    + (foot.dataset.path ? ' · ' + foot.dataset.path : '');
}

/**
 * 跟随最新：每 3 秒问一次「刚才之后又写了什么」
 *
 * 只在视窗停在底部时才追加，见 engFollowing。定时器本身照常转——转与不转的差别
 * 只在那一次要不要发请求，而开关与滚动位置随时都会变。
 */
function startFollow() {
  clearInterval(engTimer);
  engTimer = setInterval(followTick, FOLLOW_MS);
}

async function followTick() {
  const box = $('#eng-body');
  const atBottom = engAtBottom(box.scrollTop, box.clientHeight, box.scrollHeight);
  if (engOffset < 0 || filters.view !== 'eng'
      || !engFollowing(engFollow, atBottom, filters, today())) {
    return;
  }

  let found;
  try {
    found = await api('/engineering-log' + engQuery(filters, limitOf(), engOffset, engLevels));
  } catch (e) {
    // 停下来并说一声：不说的话，这一页会安静地不再更新，而开关看起来还开着
    engFollow = false;
    $('#eng-follow').checked = false;
    say('读取日志失败，已停止跟随最新：' + e.message, 'err');
    return;
  }
  if (!found.success || !found.available) return;

  // 文件换过了（滚动、清空）就整段重取：接着追加的话，屏幕上会从头长出一整份日志
  if (found.reset) {
    loadEng();
    return;
  }

  engOffset = typeof found.offset === 'number' ? found.offset : engOffset;
  const fresh = found.lines || [];
  if (!fresh.length) return;

  engLines = engLines.concat(fresh);
  // 攒够了就丢最旧的：开着一夜之后，这一页会攒下几十万行，而看的人只要最近这些
  const cap = limitOf() || 300;
  if (engLines.length > cap) engLines = engLines.slice(engLines.length - cap);
  renderEngList();
}

/**
 * 复制这一段：屏幕上此刻显示的那几段
 *
 * 剪贴板接口只在安全上下文（https 或 localhost）里存在，而面板常经内网 http 访问——
 * 那里 navigator.clipboard 直接是 undefined。兜底是替使用者选中，
 * 而不是让按钮点下去毫无反应。
 */
async function copyEng() {
  const {shown} = engSegments(engLines, engHighlight, engLevels, engSearch);
  const text = engCopyText(shown);
  if (!text) {
    say('没有可复制的日志行', 'err');
    return;
  }

  try {
    await navigator.clipboard.writeText(text);
    say('已复制当前显示的日志（' + shown.length + ' 段）', 'ok');
  } catch (e) {
    const range = document.createRange();
    range.selectNodeContents($('#eng-body'));
    const selection = window.getSelection();
    selection.removeAllRanges();
    selection.addRange(range);
    say('浏览器不允许脚本写入剪贴板，已选中日志，请按 Ctrl/⌘+C 复制', 'err');
  }
}

/**
 * 机器人自己的日志不在这里，只留一个去它自己界面的入口——凭据没配好就只剩那句话
 *
 * 头一次真进到这个子页时才问一趟。摆在模块加载处的话，从没打开过日志页的人
 * 也会在每次载入控制台时多打一个请求，而这一整块他一眼都看不到。
 */
async function renderBotLogEntry() {
  const box = $('#eng-bot');
  if (box.childElementCount || box.textContent) return;

  box.textContent = phrase('bot.impl',
    v => phrase('bot.platform', p => p + ' 机器人（' + v + '）', '机器人（' + v + '）')
      + '的日志不在此处，请在其自身的界面中查看。',
    '机器人的日志不在此处，请在机器人自身的界面中查看。');
  let state;
  try {
    state = await api('/bot/console');
    if (!state.configured || !state.href) return;
  } catch (e) {
    return;
  }
  box.insertAdjacentHTML('beforeend',
    ' <a class="lnkbtn" id="eng-bot-open" '
    + 'href="' + esc(state.href) + '" target="_blank" rel="noopener noreferrer">'
    + phrase('bot.impl', v => '打开 ' + v + ' 界面 ↗', '打开机器人界面 ↗')
    + '</a>');
}

// ============ 绑定 ============

$('#log-only').addEventListener('change', event => changed({only: event.target.checked}));
$('#log-streamer').addEventListener('change', event => changed({streamer: event.target.value}));
$('#log-channel').addEventListener('change', event => changed({channel: event.target.value}));
const logSearch = $('#log-q');
logSearch.addEventListener('compositionstart', () => {
  searchComposing = true;
  clearTimeout(searchTimer);
});
logSearch.addEventListener('compositionend', () => {
  searchComposing = false;
  queueLogSearch();
});
logSearch.addEventListener('input', event => {
  if (!searchComposing && !event.isComposing) queueLogSearch();
});
logSearch.addEventListener('keydown', event => {
  // 有的浏览器在用回车选词时已结束组合，仍会给这次按键 229。
  if (event.key === 'Enter' && !searchComposing && !event.isComposing && event.keyCode !== 229) applyLogSearch();
});
$('#log-clear').addEventListener('click', () => changed({
  only: false, cat: '', type: '', streamer: '', channel: '', q: '',
}));
// 绑 input 不绑 change：这一格只在已经读进来的那几段里筛，不出网，边打字边出结果才对
$('#eng-q').addEventListener('input', event => { engSearch = event.target.value; renderEngList(); });
$('#eng-limit').addEventListener('change', loadEng);
$('#eng-reload').addEventListener('click', loadEng);
$('#eng-copy').addEventListener('click', copyEng);
$('#eng-follow').addEventListener('change', event => { engFollow = event.target.checked; });
// 翻日子改的是地址栏那一段，与筛选同一条路：贴出去的地址得落在同一天
$('#eng-date').addEventListener('change', event => {
  const day = event.target.value;
  if (!day) return;
  // 换了一天就不再定住上一天那一刻：那一分钟在这一天多半没有记录，
  // 而横幅会照常说「已定位到」
  location.hash = logHash(Object.assign({}, filters, {date: day, at: ''}), today());
});
