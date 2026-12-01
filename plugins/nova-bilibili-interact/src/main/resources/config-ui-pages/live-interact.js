/** 管理员使用的直播间互动页。 */

import {api, esc, markDirty} from './core.js';
import {store} from './store.js';

let root = null;
let state = null;
let loadError = '';
let request = 0;
let pageRequest = 0;
let stateVersion = 0;
let summaryErrorRequest = 0;
const summaryWarning = '设置已保存，但上面的摘要没能更新。刷新页面可重新读取。';
let target = null;
let pageActive = false;
let view = '';
let room = null;
const sendsInFlight = new Set();
const limits = {};
const limitRequests = new Map();
let draft = null;
let defaultTemplates = {};
let settingsRequest = 0;
let historyRequest = 0;
let page = 1;
const settingsDrafts = new Map();
const settingsSaves = new Map();
let savingSettings = false;
const initialEffects = store.effects;
let initialReloadDone = false;
const unknownSendResult = '没有收到 NovaBot 的发送结果，不确定有没有发出。请去发送记录或直播间确认。';
const outcomes = {SENT: '已发出', NOT_SENT: '没发出', UNCERTAIN: '不确定', DROPPED: '已跳过'};
const thanksKinds = {
  gift: {label: '礼物答谢', extra: '{礼物}', window: 'giftWindowSeconds', min: 3, max: 60},
  membership: {label: '上舰答谢', extra: '{等级}'},
  superChat: {label: '醒目留言答谢'},
  follow: {label: '关注答谢', extra: '{人数}', window: 'followWindowSeconds', min: 10, max: 120},
  share: {label: '分享答谢', extra: '{人数}', window: 'shareWindowSeconds', min: 10, max: 120},
};

const welcomeKinds = {
  guardWelcome: {label: '欢迎大航海进房', extra: '{等级}', template: 'guardTemplate'},
  listedWelcome: {label: '欢迎指定的人进房', template: 'listedTemplate'},
};
const templateKinds = {...thanksKinds, ...welcomeKinds};
const keywordKind = {label: '关键词回复', fields: ['{用户}', '{主播}']};
const pkKind = {label: 'PK 对手信息播报', fields: ['{对手}', '{粉丝}', '{舰队}', '{高能}', '{主播}']};
const pkFanKind = {label: 'PK 串门欢迎', title: 'PK 时欢迎对方粉丝来串门', fields: ['{用户}', '{对手}', '{牌子}', '{主播}']};
const pkKinds = {pkOpponent: pkKind, pkFanWelcome: pkFanKind};
const messageKinds = {...templateKinds, keywordReply: keywordKind, ...pkKinds};
const blankText = text => /^[\p{White_Space}\x1C-\x1F\uFEFF]*$/u.test(text);

const part = id => root && root.querySelector('#' + id);

/**
 * 按字算长度：一个汉字、一个表情都算一个字，与服务端同一个算法
 */
const lengthOf = text => [...String(text || '').trim()].length;

export function render(section) {
  root = section;
  section.innerHTML = `
    <style>
      #page-live-interact {overflow-wrap:anywhere}
      .li-wrap {display:grid;gap:16px}
      .li-wrap h2 {margin:0}
      .li-head {display:grid;gap:8px}
      .li-back:empty {display:none}
      .li-content {display:grid;gap:16px;min-width:0}
      .li-streamer {display:flex;flex-wrap:wrap;justify-content:space-between;gap:4px 16px;
        padding:10px 0;border-top:1px solid var(--line)}
      .li-streamer small {color:var(--dim);text-decoration:none}
      .li-wrap,.li-card,.li-form {min-width:0}
      .li-summary {margin:0;padding:10px 14px;border-inline-start:3px solid var(--accent);background:var(--ground)}
      .li-summary a {margin-inline-start:.5em;color:var(--accent-text);white-space:nowrap}
      .li-fields,.li-plan {display:grid;gap:12px;min-width:0;margin:0}
      .li-fields {padding:0;border:0}
      .li-fields:disabled {opacity:.55}
      .li-plan {padding:12px;border:1px solid var(--line);border-radius:var(--r-ctl)}
      .li-plan legend {padding:0 5px;font-weight:600}
      .li-thanks {min-width:0;margin:0;padding:12px;border:1px solid var(--line);border-radius:var(--r-ctl)}
      .li-thanks legend {padding:0 5px;font-weight:600}
      .li-thanks .li-row {margin-bottom:10px}
      .li-thanks .li-row input[type=number] {max-width:10rem}
      .li-template {display:grid;grid-template-columns:1fr 1fr;align-items:start;gap:8px 16px}
      .li-template > * {min-width:0}
      .li-people {display:grid;gap:12px;margin-block:12px}
      .li-person {min-width:0;margin:0;padding:10px 12px;border:1px solid var(--line);border-radius:var(--r-ctl)}
      .li-person .li-row > label {flex:1 1 10rem}
      .li-person button {margin-top:8px}
      .li-example {border-inline-start:2px solid var(--line);padding-inline-start:10px}
      .li-example p {white-space:pre-wrap}
      .li-row {display:flex;align-items:end;flex-wrap:wrap;gap:10px 16px}
      .li-row > label {min-width:0}
      .li-form label.li-check {display:flex;align-items:center;gap:8px}
      .li-form .li-check input {width:auto}
      .li-form textarea {width:100%;box-sizing:border-box;min-height:4.5em;resize:vertical;font:inherit;
        padding:8px;color:var(--text);background:var(--ground);border:1px solid var(--line);border-radius:var(--r-ctl)}
      .li-record {display:grid;gap:4px;padding:10px 0;border-bottom:1px solid var(--line)}
      .li-record small {color:var(--dim)}
      .li-record p,.li-form p {margin:0}
      .li-pages {display:flex;align-items:center;gap:12px;flex-wrap:wrap}
      .li-card {padding:18px}
      .li-card h3 {margin:0 0 10px}
      .li-form {display:grid;gap:12px}
      .li-form label {display:grid;gap:4px}
      .li-form select,.li-form input {width:100%;min-width:0;box-sizing:border-box;padding:8px;font:inherit;color:var(--text);
        background:var(--ground);border:1px solid var(--line);border-radius:var(--r-ctl)}
      .li-count {font-size:var(--fs-sm);color:var(--dim)}
      .li-count.over {color:var(--err)}
      .li-actions {display:flex;flex-wrap:wrap;gap:10px;align-items:center}
      .li-result {font-size:var(--fs-sm);line-height:1.6}
      .li-result.ok {color:var(--ok)}
      .li-result.warn {color:var(--warn)}
      .li-result.err {color:var(--err)}
      @media(max-width:680px) {
        .li-card {padding:12px}
        .li-actions button {width:100%}
        .li-template {grid-template-columns:1fr}
      }
    </style>
    <div class="li-wrap">
      <header class="li-head">
        <div class="li-back" id="li-back"></div>
        <h2 id="li-title">直播间互动</h2>
      </header>
      <p class="li-summary" id="li-summary">
        <span id="li-summary-text" role="status">正在读取发送账号与主播设置…</span>
        <a class="lnkbtn" href="#/links">去连接页改 →</a>
      </p>
      <p class="hint" id="li-load-error" role="status" hidden></p>
      <p class="hint" id="li-drafts" role="status" hidden></p>
      <div class="li-content" id="li-content"></div>
    </div>`;
}

function editorMarkup() {
  return `
      <div class="note n-warn" id="li-reminder">试发的内容直播间里所有人都看得见。发弹幕走的是非官方途径，账号可能被平台限制，请只在自己有权管理的直播间使用。</div>
      <section class="nv-card li-card" id="li-test">
        <h3>试发一条</h3>
        <div class="li-form">
          <label>弹幕内容<input id="li-text" type="text" autocomplete="off" placeholder="写一句话，只能一行"></label>
          <div class="li-count" id="li-count" aria-live="polite"></div>
          <div class="li-actions"><button type="button" class="primary" id="li-send">发送</button></div>
          <p class="li-result" id="li-result" role="status"></p>
        </div>
      </section>
      <section class="nv-card li-card">
        <h3>按主播设置</h3>
        <div class="li-form">
          <p class="hint" id="li-other-drafts" role="status" hidden></p>
          <fieldset class="li-fields" id="li-editor" disabled>
            <label class="li-check"><input id="li-enabled" type="checkbox">自动发弹幕</label>
            <p class="hint" id="li-off-note">总开关已关闭，这位主播的所有自动弹幕都已停用。</p>
            <fieldset class="li-fields" id="li-features">
              <label>每分钟最多自动发送（条）<input type="number" min="1" max="20" id="li-per-minute"></label>
              <label class="li-check"><input id="li-timed" type="checkbox">定时弹幕</label>
              <div class="li-fields" id="li-plans"></div>
              <div><button type="button" class="ghost sm" id="li-add">添加计划</button></div>
              <div class="li-fields" id="li-thanks"></div>
              <p class="hint">监听账号没登录时，平台可能遮住观众身份，两项进房欢迎都可能不起作用。</p>
              <div class="li-fields" id="li-welcomes"></div>
              <fieldset class="li-thanks"><legend><label class="li-check">
                <input id="li-keywordReply" type="checkbox">关键词回复</label></legend>
                <p class="hint">按顺序匹配第一条启用的规则。同一位观众每 30 秒最多收到一次回复。</p>
                <div class="li-people" id="li-rules"></div>
                <button type="button" class="ghost sm" id="li-rule-add">添加规则</button> <small class="li-count">最多 30 条规则</small>
              </fieldset>
              <div class="li-fields" id="li-pk"></div>
              <fieldset class="li-thanks"><legend><label class="li-check">
                <input id="li-pauseActivities" type="checkbox">天选、红包期间暂停自动弹幕</label></legend>
                <p class="hint">本房天选期间或红包开启后 60 秒内跳过自动弹幕，活动重叠时等到全部结束，试发照常。</p>
              </fieldset>
            </fieldset>
          </fieldset>
          <p class="li-result" id="li-settings-result" role="status"></p>
        </div>
      </section>`;
}

function historyMarkup() {
  return `
      <section class="nv-card li-card">
        <h3>发送记录</h3>
        <div class="li-form">
          <div class="li-row">
            <label>结果<select id="li-outcome"><option value="">全部结果</option>
              ${Object.entries(outcomes).map(([value, label]) => '<option value="' + value + '">' + label + '</option>').join('')}
            </select></label>
            <button type="button" class="ghost sm" id="li-reload">刷新记录</button>
          </div>
          <div id="li-history" aria-live="polite"></div>
          <div class="li-pages"><button type="button" class="ghost sm" id="li-prev">上一页</button><span id="li-page"></span>
            <button type="button" class="ghost sm" id="li-next">下一页</button></div>
        </div>
      </section>`;
}

function bindSend() {
  part('li-text').addEventListener('input', drawCount);
  part('li-text').addEventListener('keydown', event => {
    if (event.key === 'Enter') {
      event.preventDefault?.();
      send();
    }
  });
  part('li-send').addEventListener('click', send);
}

const onPage = () => /^#\/?live-interact(?:[/?]|$)/.test(location.hash || '');

function routeFromHash() {
  const path = location.hash.replace(/^#\/?/, '').split('?')[0];
  const [, sub = '', tail = ''] = path.split('/').filter(Boolean);
  return {sub, tail};
}

function decodeSegment(value = '') {
  try { return decodeURIComponent(value); }
  catch { return value; }
}

const streamerRoute = ({sub, tail}) => ({platform: decodeSegment(sub), uid: decodeSegment(tail)});
const sameTarget = (left, right) => left?.platform === right.platform && left.uid === right.uid;

function isCurrentTarget(expected) {
  // 地址先于宿主的 refresh 变化，同页切换主播时也要核对地址。
  return pageActive && onPage() && sameTarget(target, expected) && sameTarget(streamerRoute(routeFromHash()), expected);
}

function streamerHash(id, platform, uid) {
  return '#/' + id + '/' + encodeURIComponent(platform) + '/' + encodeURIComponent(uid);
}

const isList = () => !target.platform && !target.uid;
const isBilibiliUid = () => target.platform === 'bilibili' && /^[0-9]+$/.test(target.uid);
const hasStreamersPage = () => (store.pages ?? []).some(page => page.id === 'streamers');

/** 进页和整体载入都按当前地址取数，未保存的设置按主播保留。 */
export function refresh(route) {
  if (!onPage()) return;
  pageActive = true;
  const next = streamerRoute(typeof route?.sub === 'string' ? route : routeFromHash());
  if (!sameTarget(target, next)) {
    replaceView('loading', '<p class="hint">正在读取直播间互动…</p>');
    target = next;
    room = null;
    drawLoadError('');
    drawHeading();
    drawOtherDrafts();
  }
  return load();
}

export function leave() {
  collectCurrentChanges();
  pageActive = false;
}

function replaceView(next, markup) {
  collectCurrentChanges();
  view = next;
  settingsRequest++;
  historyRequest++;
  draft = null;
  page = 1;
  part('li-content').innerHTML = markup;
}

export function changeCount() {
  return settingsDrafts.size;
}

export async function reload() {
  // 宿主首轮整体载入会先换配置项表，再调用 reload。互动表单可能更早就可编辑。
  if (!initialReloadDone && store.effects !== initialEffects) {
    initialReloadDone = true;
    return;
  }
  if (!pageActive || !onPage() || !changeCount()) return;
  settingsDrafts.clear();
  drawOtherDrafts();
  markDirty();
  if (room && isCurrentTarget(target) && !settingsSaves.get(target.uid)?.pending) await readSettings();
}

function drawOtherDrafts() {
  const settingsNote = part('li-other-drafts');
  const pageNote = part('li-drafts');
  const note = settingsNote || pageNote;
  const links = [];
  for (const [uid, change] of settingsDrafts) {
    if (uid === room?.uid && settingsNote) continue;
    links.push('<a class="lnkbtn" href="' + streamerHash('live-interact', 'bilibili', uid) + '">' + esc(change.name)
      + '</a>' + (change.error ? '（' + esc(change.error) + '）' : ''));
  }
  pageNote.hidden = true;
  note.hidden = !links.length;
  note.innerHTML = links.length ? '另有未保存的互动设置：' + links.join('、') : '';
}

async function load({refreshSettings = true} = {}) {
  const requested = target;
  const mine = ++request;
  pageRequest = mine;
  let res;
  let failure;
  try {
    res = await api('/interact/danmaku/state');
  } catch (e) {
    failure = '没取到直播间互动的状态：' + e.message;
  }
  if (mine !== pageRequest || !isCurrentTarget(requested)) return;
  if (res?.success) {
    loadError = '';
    // 只刷新摘要的请求可以和页面载入并行；迟到的状态不能盖过已显示的更新。
    if (mine > stateVersion) {
      clearLimitsOnAccountChange(state, res);
      state = res;
      stateVersion = mine;
      if (mine > summaryErrorRequest) summaryErrorRequest = 0;
      drawSummary();
    }
  } else {
    loadError = failure || res?.message || '没取到直播间互动的状态';
  }
  draw(refreshSettings);
}

async function refreshSavedSummary() {
  const requested = target;
  const mine = ++request;
  const currentPageRequest = pageRequest;
  const canUpdate = () => currentPageRequest === pageRequest && isCurrentTarget(requested) && mine > stateVersion;
  try {
    const res = await api('/interact/danmaku/state');
    if (!canUpdate()) return;
    if (res?.success && Array.isArray(res.rooms) && Array.isArray(res.historyRooms)) {
      const previous = state;
      state = res;
      try {
        drawSummary();
        if (mine > summaryErrorRequest) summaryErrorRequest = 0;
        if (view === 'list') draw();
        else drawLoadError();
        clearLimitsOnAccountChange(previous, res);
        stateVersion = mine;
        return;
      } catch {
        state = previous;
        if (state) {
          drawSummary();
          if (view === 'list') draw();
        }
      }
    }
  } catch {
    // 保存已成功，摘要读取或重画出错时仍显示摘要提示。
  }
  if (!canUpdate()) return;
  summaryErrorRequest = Math.max(mine, summaryErrorRequest);
  drawLoadError();
}

function clearLimitsOnAccountChange(previous, next) {
  if (previous && (previous.choice !== next.choice || previous.account?.uid !== next.account?.uid)) {
    Object.keys(limits).forEach(uid => delete limits[uid]);
    limitRequests.clear();
  }
}

function drawSummary() {
  const account = state.account || {};
  const active = (state.rooms || []).filter(r => r.autoEnabled).map(r => r.name);
  part('li-summary-text').textContent = (account.name || '发送账号') + (account.uid ? ' ' + account.uid : '')
    + ' · ' + (account.pausedSeconds ? '暂停中' : account.usable ? '可用' : '不可用')
    + '　|　自动发弹幕：' + (active.join('、') || '全部关闭');
}

function drawLoadError(message = loadError) {
  const error = part('li-load-error');
  error.textContent = [message, summaryErrorRequest && summaryWarning].filter(Boolean).join(' ');
  error.hidden = !error.textContent;
}

function draw(refreshSettings) {
  drawLoadError();
  if (loadError && view === 'loading') {
    part('li-content').textContent = '';
    return;
  }
  const rooms = state.rooms || [];
  const historyRooms = state.historyRooms || [];
  if (isList()) {
    const removed = historyRooms.filter(past => !rooms.some(current => current.uid === past.uid));
    replaceView('list', listMarkup(rooms, removed));
    drawOtherDrafts();
    return;
  }

  room = isBilibiliUid() ? rooms.find(current => current.uid === target.uid) : null;
  const past = !room && isBilibiliUid() ? historyRooms.find(current => current.uid === target.uid) : null;
  drawHeading(room?.name || (past ? past.name + ' · 已移除' : ''));
  if (!room && !past) {
    const back = hasStreamersPage() ? '' : ' <a class="lnkbtn" href="#/live-interact">‹ 返回互动清单</a>';
    replaceView('unavailable', '<p class="hint">这位主播现在不能设置直播间互动（没有添加、已停用，或还不知道直播间号）。' + back + '</p>');
    drawOtherDrafts();
    return;
  }

  const next = room ? 'settings' : 'history';
  if (view !== next) {
    replaceView(next, (room ? editorMarkup() : '') + historyMarkup());
    if (room) {
      bindSend();
      bindSettings();
    }
    bindHistory();
  }
  if (room) {
    drawSending();
    drawCount();
    const save = settingsSaves.get(target.uid);
    const change = settingsDrafts.get(target.uid);
    if (save?.pending) drawSave(save);
    else if (change) {
      drawDraft(change);
      part('li-editor').disabled = false;
      if (change.error) showSaveResult(change.error);
    } else if (save || !draft || refreshSettings) readSettings(save);
    else drawPreviews();
  }
  drawOtherDrafts();
  readHistory();
}

function drawHeading(name) {
  part('li-title').textContent = '直播间互动' + (name ? ' · ' + name : '');
  const back = !isList() && hasStreamersPage();
  const href = isBilibiliUid() ? streamerHash('streamers', target.platform, target.uid) : '#/streamers';
  part('li-back').innerHTML = back ? '<a class="lnkbtn" href="' + href + '">‹ 返回主播</a>' : '';
}

function listMarkup(rooms, removed) {
  const row = (entry, past) => {
    const href = streamerHash('live-interact', 'bilibili', entry.uid);
    return '<a class="lnkbtn li-streamer" href="' + href + '"><span>'
      + esc(entry.name + (past ? ' · 已移除' : '')) + '</span>'
      + (past ? '' : '<small>自动发弹幕：' + (entry.autoEnabled ? '开' : '关') + '</small>') + '</a>';
  };
  const rows = [...rooms.map(entry => row(entry, false)), ...removed.map(entry => row(entry, true))];
  return `<section class="nv-card li-card">
    <h3>选一位主播</h3>
    ${rooms.length ? '' : '<p class="hint">先到「<a class="lnkbtn" href="#/streamers">主播</a>」页添加一位哔哩哔哩主播，才能试发。</p>'}
    ${rows.join('')}
  </section>`;
}

function drawCount() {
  const count = part('li-count');
  const length = lengthOf(part('li-text').value);
  const known = limits[target.uid];
  if (!known) {
    count.textContent = '已输入 ' + length + ' 字 · 正在查这个房间的字数上限…';
    count.classList.remove('over');
    askLimit();
    return;
  }
  count.textContent = '已输入 ' + length + ' 字 · 这个房间一条最多 ' + known.limit + ' 字'
    + (known.fromPlatform ? '' : '（没能从平台取到，按 ' + known.limit + ' 字算）');
  count.classList.toggle('over', length > known.limit);
}

async function askLimit() {
  const requested = target;
  const {uid} = requested;
  if (limitRequests.has(uid) || !isCurrentTarget(requested)) return;
  const token = {};
  limitRequests.set(uid, token);
  let known;
  try {
    const res = await api('/interact/danmaku/limit?uid=' + encodeURIComponent(uid));
    if (res?.success) known = {limit: res.limit, fromPlatform: !!res.fromPlatform};
  } catch (e) {
    // 使用状态接口提供的默认字数。
  }
  if (limitRequests.get(uid) !== token) return;
  limitRequests.delete(uid);
  if (!isCurrentTarget(requested) || !room) return;
  limits[uid] = known || {limit: state.defaultLimit || 20, fromPlatform: false};
  drawCount();
  drawPreviews();
}

function showResult(id, text, tone) {
  const node = part(id);
  if (!node) return;
  node.textContent = text || '';
  node.className = 'li-result' + (tone ? ' ' + tone : '');
}

function drawSending() {
  const button = part('li-send');
  const sending = sendsInFlight.has(target.uid);
  if (sending) showResult('li-result', '正在发送…');
  else if (button.disabled) showResult('li-result', '');
  button.disabled = sending;
}

/**
 * 试发一条。按钮点一次只发一次：结果回来之前按钮一直是灰的，再点、再按回车都不会多发
 */
async function send() {
  const requested = target;
  const {uid} = requested;
  if (!room || sendsInFlight.has(uid) || !isCurrentTarget(requested)) return;
  const text = part('li-text').value;
  sendsInFlight.add(uid);
  drawSending();
  let res;
  try {
    res = await api('/interact/danmaku/test', {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({uid, text}),
    });
  } catch {
    // 未收到确认时，无法判断弹幕是否已经发出。
  } finally {
    sendsInFlight.delete(uid);
  }
  if (!isCurrentTarget(requested) || !room) return;
  part('li-send').disabled = false;
  if (res?.success === false && res.message) {
    showResult('li-result', res.message, 'err');
  } else if (!res?.success) {
    showResult('li-result', unknownSendResult, 'warn');
  } else if (res.sent) {
    showResult('li-result', res.message || '已发出', 'ok');
  } else {
    showResult('li-result', (res.uncertain ? '不确定是否发出：' : '没发出：') + (res.message || res.failureText || ''),
      res.uncertain ? 'warn' : 'err');
    if (res.failure === 'TOO_LONG') delete limits[uid];
  }
  await load();
}

function bindSettings() {
  part('li-editor').addEventListener('input', rememberSettingsEdit);
  part('li-editor').addEventListener('change', rememberSettingsEdit);
  part('li-enabled').addEventListener('change', enableFields);
  part('li-add').addEventListener('click', () => {
    if (!draft || draft.plans.length >= 10) return;
    collectDraft();
    const id = globalThis.crypto?.randomUUID?.() || 'p-' + Date.now().toString(36) + Math.random().toString(36).slice(2);
    draft.plans.push({id, enabled: true, minutes: 10, texts: [], random: false, skipQuiet: true});
    drawPlans();
    rememberSettingsEdit();
  });
  part('li-rule-add').addEventListener('click', () => {
    if (!draft || draft.keywordRules.length >= 30) return;
    collectRules();
    draft.keywordRules.push({enabled: true, keywords: [''], exact: false, replies: [''], random: false, cooldownSeconds: 60});
    drawRules();
    rememberSettingsEdit();
  });
}

function bindHistory() {
  part('li-outcome').addEventListener('change', () => { page = 1; readHistory(); });
  part('li-reload').addEventListener('click', () => { page = 1; readHistory(); });
  part('li-prev').addEventListener('click', () => { if (page > 1) { page--; readHistory(); } });
  part('li-next').addEventListener('click', () => { page++; readHistory(); });
}

function rememberSettingsEdit() {
  if (!draft || part('li-editor').disabled) return;
  if (part('li-settings-result').classList.contains('ok')) showResult('li-settings-result', '');
  if (!settingsDrafts.has(target.uid)) {
    settingsDrafts.set(target.uid, {name: room.name, settings: draft, templates: defaultTemplates, error: ''});
  }
  markDirty();
}

function collectCurrentChanges() {
  const change = settingsDrafts.get(target?.uid);
  if (change && draft === change.settings && !settingsSaves.get(target.uid)?.pending) collectDraft();
}

function enableFields() {
  const enabled = part('li-enabled').checked;
  part('li-features').disabled = !enabled;
  part('li-off-note').hidden = !!enabled;
}

async function readSettings(completedSave) {
  const requested = target;
  const mine = ++settingsRequest;
  draft = null;
  part('li-editor').disabled = true;
  part('li-plans').innerHTML = '';
  part('li-thanks').innerHTML = '';
  part('li-welcomes').innerHTML = '';
  part('li-rules').innerHTML = '';
  part('li-pk').innerHTML = '';
  showResult('li-settings-result', '正在读取设置…');
  try {
    const res = await api('/interact/danmaku/settings?uid=' + encodeURIComponent(requested.uid));
    if (mine !== settingsRequest || !isCurrentTarget(requested)) return;
    if (!res?.success) throw new Error(res?.message || '读取失败');
    defaultTemplates = {...res.defaultThanksTemplates, ...res.defaultWelcomeTemplates, pkOpponent: res.defaultPkTemplate,
      pkFanWelcome: res.defaultPkFanWelcomeTemplate};
    drawSettings(res.settings);
    part('li-editor').disabled = false;
    if (completedSave) {
      settingsSaves.delete(requested.uid);
      showSaveResult();
    } else showResult('li-settings-result', '');
  } catch (e) {
    if (mine === settingsRequest && isCurrentTarget(requested)) {
      showResult('li-settings-result', '没能读取主播设置：' + e.message, 'err');
    }
  }
}

function drawSettings(settings) {
  draft = settings;
  part('li-pauseActivities').checked = !!draft.features.pauseActivities;
  part('li-enabled').checked = draft.enabled;
  part('li-per-minute').value = draft.perMinute;
  part('li-timed').checked = !!draft.features.timed;
  drawPlans();
  drawFeatures();
  drawRules();
  enableFields();
}

function drawPlans() {
  const box = part('li-plans');
  box.innerHTML = draft.plans.map((_, i) => `<fieldset class="li-plan"><legend>计划 ${i + 1}</legend>
    <label class="li-check"><input class="li-plan-on" type="checkbox">启用这条计划</label>
    <div class="li-row"><label>间隔（分钟）<input class="li-minutes" type="number" min="2"></label>
    <label>发送顺序<select class="li-order"><option value="cycle">轮流</option><option value="random">随机</option></select></label></div>
    <label>弹幕文字（每行一条，可用 {主播}）<textarea class="li-lines" rows="2"></textarea></label>
    <label class="li-check"><input class="li-quiet" type="checkbox">上一条定时弹幕后没有观众发言就跳过</label>
    <div><button class="li-remove danger sm" type="button">删除计划</button></div></fieldset>`).join('');
  box.querySelectorAll('.li-plan').forEach((row, i) => {
    const plan = draft.plans[i];
    row.querySelector('.li-plan-on').checked = plan.enabled;
    row.querySelector('.li-minutes').value = plan.minutes;
    row.querySelector('.li-order').value = plan.random ? 'random' : 'cycle';
    row.querySelector('.li-lines').value = plan.texts.join('\n');
    row.querySelector('.li-quiet').checked = plan.skipQuiet;
    row.querySelector('.li-remove').addEventListener('click', () => {
      collectDraft();
      draft.plans.splice(i, 1);
      drawPlans();
      rememberSettingsEdit();
    });
  });
  part('li-add').disabled = draft.plans.length >= 10;
}

function fieldsFor(kind) {
  return kind.fields || ['{用户}', '{主播}', ...(kind.extra ? [kind.extra] : [])];
}

function templateEditor(key, kind) {
  return `<div class="li-template">
    <label>话术<input id="li-${key}-template" type="text" autocomplete="off">
      <small class="li-count">可用 ${fieldsFor(kind).join(' ')}</small></label>
    <div class="li-example"><small class="li-count">预览</small>
      <p id="li-${key}-preview"></p><small class="li-count" id="li-${key}-count"></small></div></div>`;
}

function featureCard(key, kind, options = '', after = '') {
  return `<fieldset class="li-thanks">
    <legend><label class="li-check"><input id="li-${key}" type="checkbox">${kind.title || kind.label}</label></legend>
    ${options}${templateEditor(key, kind)}${after}</fieldset>`;
}

function drawFeatures() {
  part('li-thanks').innerHTML = Object.entries(thanksKinds).map(([key, kind]) => {
    const windowField = kind.window ? `<label>合并窗口（${kind.min}–${kind.max} 秒）
      <input id="li-${kind.window}" type="number" min="${kind.min}" max="${kind.max}"></label>` : '';
    const giftFields = key === 'gift' ? `<label>最低合计金额（元）
      <input id="li-giftMinYuan" type="number" min="0" step="any"></label>
      <label class="li-check"><input id="li-giftIncludeFree" type="checkbox">答谢免费礼物</label>` : '';
    return featureCard(key, kind, windowField ? '<div class="li-row">' + windowField + giftFields + '</div>' : '');
  }).join('');

  const minimum = `<div class="li-row"><label>从哪一级起欢迎<select id="li-minimumLevel">
    <option value="CAPTAIN">舰长及以上</option><option value="COMMANDER">提督及以上</option>
    <option value="GOVERNOR">只欢迎总督</option></select></label></div>`;
  const people = `<div class="li-people" id="li-people"></div>
    <button type="button" id="li-person-add" class="ghost">添加观众</button> <small class="li-count">最多 50 人</small>`;
  part('li-welcomes').innerHTML = featureCard('guardWelcome', welcomeKinds.guardWelcome, minimum)
    + featureCard('listedWelcome', welcomeKinds.listedWelcome, '', people);
  part('li-minimumLevel').value = draft.welcome.minimumLevel;
  part('li-minimumLevel').addEventListener('change', () => drawPreview('guardWelcome'));
  part('li-person-add').addEventListener('click', () => {
    if (draft.welcome.people.length >= 50) return;
    collectPeople();
    draft.welcome.people.push({uid: '', alias: '', template: ''});
    drawPeople();
    rememberSettingsEdit();
  });
  for (const [key, kind] of Object.entries(templateKinds)) {
    part('li-' + key).checked = !!draft.features[key];
    const template = part('li-' + key + '-template');
    template.placeholder = defaultTemplates[key];
    template.value = (kind.template ? draft.welcome[kind.template] : draft.thanks.templates[key]) || '';
    template.addEventListener('input', () => {
      drawPreview(key);
      if (key === 'listedWelcome') drawPeoplePreviews();
    });
    if (kind.window) part('li-' + kind.window).value = draft.thanks[kind.window];
  }
  part('li-keywordReply').checked = !!draft.features.keywordReply;
  const visitorLimit = `<div class="li-row"><label>每场最多欢迎几位（1–20）
    <input id="li-pkFanWelcomeLimit" type="number" min="1" max="20"></label></div>`;
  part('li-pk').innerHTML = featureCard('pkOpponent', pkKind) + featureCard('pkFanWelcome', pkFanKind, visitorLimit);
  part('li-pkFanWelcomeLimit').value = draft.pkFanWelcomeLimit;
  for (const key of Object.keys(pkKinds)) {
    part('li-' + key).checked = !!draft.features[key];
    const template = part('li-' + key + '-template');
    template.value = key === 'pkOpponent' ? draft.pkTemplate : draft.pkFanWelcomeTemplate;
    template.placeholder = defaultTemplates[key];
    template.addEventListener('input', () => drawPreview(key));
  }
  part('li-giftMinYuan').value = draft.thanks.giftMinYuan;
  part('li-giftIncludeFree').checked = draft.thanks.giftIncludeFree;
  drawPeople();
  drawPreviews();
}

function ruleEditor(rule, i) {
  const replies = rule.replies.map((_, j) => `<div class="li-template li-reply-row">
    <label>回复 ${j + 1}<input class="li-reply" type="text" autocomplete="off"></label>
    <div class="li-example"><small class="li-count">预览</small><p class="li-reply-preview"></p>
      <small class="li-count li-reply-count"></small></div>
    ${rule.replies.length > 1 ? '<div><button type="button" class="li-reply-remove danger sm">删除这句</button></div>' : ''}
    </div>`).join('');
  return `<fieldset class="li-plan li-rule"><legend>规则 ${i + 1}</legend>
    <label class="li-check"><input class="li-rule-on" type="checkbox">启用这条规则</label>
    <label>关键词（每行一个，最多 5 个，每个 1–20 字）<textarea class="li-keywords" rows="2"></textarea></label>
    <div class="li-row"><label>匹配方式<select class="li-match"><option value="contains">包含</option>
      <option value="exact">整句相同</option></select></label>
      <label>冷却（秒）<input class="li-cooldown" type="number" min="10" max="3600"></label>
      <label>回复顺序<select class="li-reply-order"><option value="cycle">轮流</option>
      <option value="random">随机</option></select></label></div>
    <small class="li-count">每句回复 1–60 字，可用 {用户} {主播}</small>${replies}
    <div><button type="button" class="li-reply-add ghost sm">添加回复</button> <small class="li-count">最多 5 句</small></div>
    <div class="li-actions"><button type="button" class="li-rule-up ghost sm">上移</button>
      <button type="button" class="li-rule-down ghost sm">下移</button>
      <button type="button" class="li-rule-remove danger sm">删除规则</button></div></fieldset>`;
}

function collectRules() {
  draft.keywordRules = Array.from(part('li-rules').querySelectorAll('.li-rule'), row => ({
    enabled: !!row.querySelector('.li-rule-on').checked,
    keywords: row.querySelector('.li-keywords').value.split(/\r?\n/),
    exact: row.querySelector('.li-match').value === 'exact',
    cooldownSeconds: row.querySelector('.li-cooldown').value,
    random: row.querySelector('.li-reply-order').value === 'random',
    replies: Array.from(row.querySelectorAll('.li-reply'), input => input.value),
  }));
}

function editRules(change) {
  collectRules();
  change(draft.keywordRules);
  drawRules();
  rememberSettingsEdit();
}

function drawRules() {
  const box = part('li-rules');
  box.innerHTML = draft.keywordRules.map(ruleEditor).join('');
  box.querySelectorAll('.li-rule').forEach((row, i) => {
    const rule = draft.keywordRules[i];
    row.querySelector('.li-rule-on').checked = rule.enabled;
    row.querySelector('.li-keywords').value = rule.keywords.join('\n');
    row.querySelector('.li-match').value = rule.exact ? 'exact' : 'contains';
    row.querySelector('.li-cooldown').value = rule.cooldownSeconds;
    row.querySelector('.li-reply-order').value = rule.random ? 'random' : 'cycle';

    row.querySelectorAll('.li-reply-row').forEach((line, j) => {
      const input = line.querySelector('.li-reply');
      input.value = rule.replies[j];
      input.addEventListener('input', () => drawReplyPreview(line));
      line.querySelector('.li-reply-remove')?.addEventListener('click',
        () => editRules(rules => rules[i].replies.splice(j, 1)));
      drawReplyPreview(line);
    });
    const add = row.querySelector('.li-reply-add');
    add.disabled = rule.replies.length >= 5;
    add.addEventListener('click', () => editRules(rules => rules[i].replies.push('')));
    const up = row.querySelector('.li-rule-up');
    const down = row.querySelector('.li-rule-down');
    up.disabled = i === 0;
    down.disabled = i === draft.keywordRules.length - 1;
    function move(to) {
      editRules(rules => {
        const [moved] = rules.splice(i, 1);
        rules.splice(to, 0, moved);
      });
    }
    up.addEventListener('click', () => move(i - 1));
    down.addEventListener('click', () => move(i + 1));
    row.querySelector('.li-rule-remove').addEventListener('click', () => editRules(rules => rules.splice(i, 1)));
  });
  part('li-rule-add').disabled = draft.keywordRules.length >= 30;
}

function drawReplyPreview(line) {
  const value = line.querySelector('.li-reply').value;
  const counter = line.querySelector('.li-reply-count');
  showPreview('keywordReply', value, '小明', line.querySelector('.li-reply-preview'), counter);
  if (blankText(value) || [...value].length > 60) {
    counter.textContent = blankText(value) ? '请填写回复' : '每句回复最多 60 字';
    counter.classList.add('over');
  }
}

function drawPeople() {
  const box = part('li-people');
  box.innerHTML = draft.welcome.people.map((_, i) => `<fieldset class="li-person"><legend>第 ${i + 1} 行</legend>
    <div class="li-row"><label>UID<input class="li-uid" type="text" inputmode="numeric" autocomplete="off"></label>
      <label>称呼（选填）<input class="li-alias" type="text" placeholder="使用平台名字"></label></div>
    <div class="li-template"><label>单独话术（选填）<input class="li-person-template" placeholder="沿用上方话术"></label>
      <div class="li-example"><small class="li-count">预览</small>
        <p class="li-person-preview"></p><small class="li-count li-person-count"></small></div></div>
    <button type="button" class="li-person-remove danger">删除观众</button></fieldset>`).join('');
  box.querySelectorAll('.li-person').forEach((row, i) => {
    const person = draft.welcome.people[i];
    row.querySelector('.li-uid').value = person.uid;
    row.querySelector('.li-alias').value = person.alias;
    row.querySelector('.li-person-template').value = person.template;
    row.addEventListener('input', () => drawPersonPreview(row));
    row.querySelector('.li-person-remove').addEventListener('click', () => {
      collectPeople();
      draft.welcome.people.splice(i, 1);
      drawPeople();
      rememberSettingsEdit();
    });
    drawPersonPreview(row);
  });
  part('li-person-add').disabled = draft.welcome.people.length >= 50;
}

function collectPeople() {
  draft.welcome.people = Array.from(part('li-people').querySelectorAll('.li-person'), row => ({
    uid: row.querySelector('.li-uid').value,
    alias: row.querySelector('.li-alias').value,
    template: row.querySelector('.li-person-template').value,
  }));
}

function drawPreviews() {
  if (!draft) return;
  for (const key of Object.keys(templateKinds)) drawPreview(key);
  for (const key of Object.keys(pkKinds)) drawPreview(key);
  part('li-rules').querySelectorAll('.li-reply-row').forEach(drawReplyPreview);
  drawPeoplePreviews();
}

function drawPeoplePreviews() {
  part('li-people').querySelectorAll('.li-person').forEach(drawPersonPreview);
}

function drawPersonPreview(row) {
  const alias = row.querySelector('.li-alias').value;
  const chars = [...alias];
  const viewer = blankText(alias) ? '小明' : chars.length > 10 ? chars.slice(0, 10).join('') + '…' : alias;
  const override = row.querySelector('.li-person-template').value;
  showPreview('listedWelcome', blankText(override) ? part('li-listedWelcome-template').value : override, viewer,
    row.querySelector('.li-person-preview'), row.querySelector('.li-person-count'));
}

function drawPreview(key) {
  const viewer = key === 'follow' || key === 'share' ? '小明、小红等 3 人' : '小明';
  showPreview(key, part('li-' + key + '-template').value, viewer, part('li-' + key + '-preview'), part('li-' + key + '-count'));
}

function showPreview(key, override, viewer, output, counter) {
  const template = blankText(override) ? defaultTemplates[key] || '' : override;
  const ranks = {CAPTAIN: '舰长', COMMANDER: '提督', GOVERNOR: '总督'};
  const streamer = room.name;
  const shortStreamer = [...streamer].length > 10 ? [...streamer].slice(0, 10).join('') + '…' : streamer;
  const fields = {'用户': viewer, '主播': key === 'keywordReply' || pkKinds[key] ? shortStreamer : streamer,
    '对手': '小蓝', '牌子': '蓝星', '粉丝': '12.3万', '舰队': '68', '高能': '320',
    '礼物': '小花花x3', '等级': key === 'guardWelcome' ? ranks[part('li-minimumLevel').value] : '舰长', '人数': '3'};
  let invalid = '';
  const preview = template.replace(/\{([^{}]*)}/g, (token, field) => {
    if (fieldsFor(messageKinds[key]).includes(token)) return fields[field];
    invalid = token;
    return token;
  });
  output.textContent = preview;
  counter.classList.toggle('over', !!invalid);
  if (invalid) {
    counter.textContent = messageKinds[key].label + '不能使用占位符 ' + invalid;
    return;
  }
  const count = lengthOf(preview);
  const known = limits[target.uid];
  let detail = '正在查房间字数上限…';
  if (known) {
    const parts = Math.ceil(count / known.limit);
    const split = parts <= 1 ? '一条发完' : parts > 3 ? '拆成 3 条，末尾省略' : '拆成 ' + parts + ' 条';
    detail = '每条最多 ' + known.limit + ' 字' + (known.fromPlatform ? '' : '（估算）') + ' · ' + split;
  }
  counter.textContent = count + ' 字 · ' + detail;
}

function collectDraft() {
  draft.enabled = !!part('li-enabled').checked;
  draft.perMinute = part('li-per-minute').value;
  draft.features.timed = !!part('li-timed').checked;
  for (const [key, kind] of Object.entries(thanksKinds)) {
    draft.features[key] = !!part('li-' + key).checked;
    draft.thanks.templates[key] = part('li-' + key + '-template').value;
    if (kind.window) draft.thanks[kind.window] = part('li-' + kind.window).value;
  }
  for (const [key, kind] of Object.entries(welcomeKinds)) {
    draft.features[key] = !!part('li-' + key).checked;
    draft.welcome[kind.template] = part('li-' + key + '-template').value;
  }
  draft.features.keywordReply = !!part('li-keywordReply').checked;
  draft.features.pkOpponent = !!part('li-pkOpponent').checked;
  draft.pkTemplate = part('li-pkOpponent-template').value;
  draft.features.pkFanWelcome = !!part('li-pkFanWelcome').checked;
  draft.pkFanWelcomeTemplate = part('li-pkFanWelcome-template').value;
  draft.pkFanWelcomeLimit = part('li-pkFanWelcomeLimit').value;
  collectRules();
  draft.welcome.minimumLevel = part('li-minimumLevel').value;
  draft.features.pauseActivities = !!part('li-pauseActivities').checked;
  collectPeople();
  draft.thanks.giftMinYuan = part('li-giftMinYuan').value;
  draft.thanks.giftIncludeFree = !!part('li-giftIncludeFree').checked;
  part('li-plans').querySelectorAll('.li-plan').forEach((row, i) => {
    Object.assign(draft.plans[i], {
      enabled: !!row.querySelector('.li-plan-on').checked,
      minutes: row.querySelector('.li-minutes').value,
      random: row.querySelector('.li-order').value === 'random',
      texts: row.querySelector('.li-lines').value.split(/\r?\n/),
      skipQuiet: !!row.querySelector('.li-quiet').checked,
    });
  });
}

function drawDraft(change) {
  if (draft === change.settings) drawPreviews();
  else {
    defaultTemplates = change.templates;
    drawSettings(change.settings);
  }
}

function drawSave(save) {
  drawDraft(save);
  part('li-editor').disabled = save.pending;
  if (save.pending) {
    showResult('li-settings-result', '正在保存…');
  } else {
    settingsSaves.delete(target.uid);
    showSaveResult(save.error);
  }
}

function showSaveResult(error) {
  if (error) showResult('li-settings-result', '没能确认保存结果：' + error, 'err');
  else showResult('li-settings-result', '已保存，设置已生效。', 'ok');
}

// 草稿里保留表单原样，提交时再转成保存接口使用的值。
function settingsPayload(settings) {
  const thanks = {...settings.thanks, giftMinYuan: Number(settings.thanks.giftMinYuan)};
  for (const {window} of Object.values(thanksKinds)) {
    if (window) thanks[window] = Number(thanks[window]);
  }
  return {...settings, thanks, perMinute: Number(settings.perMinute), pkFanWelcomeLimit: Number(settings.pkFanWelcomeLimit),
    plans: settings.plans.map(plan => ({...plan, minutes: Number(plan.minutes),
      texts: plan.texts.map(text => text.trim()).filter(Boolean)})),
    keywordRules: settings.keywordRules.map(rule => ({...rule, cooldownSeconds: Number(rule.cooldownSeconds)}))};
}

export async function save() {
  if (savingSettings) return;
  savingSettings = true;
  try {
    const refreshes = new Map();
    for (const [uid, change] of [...settingsDrafts]) {
      if (settingsDrafts.get(uid) !== change) continue;
      const refresh = await saveSettings(uid, change);
      if (refresh) refreshes.set(uid, refresh);
    }
    if (refreshes.size && isCurrentTarget(target)) {
      if (refreshes.get(room?.uid) === 'page') await load({refreshSettings: false});
      else await refreshSavedSummary();
    }
  } finally {
    savingSettings = false;
  }
}

async function saveSettings(uid, change) {
  const requested = {platform: 'bilibili', uid};
  collectCurrentChanges();
  const save = {...change, pending: true};
  settingsSaves.set(uid, save);
  if (isCurrentTarget(requested) && room) drawSave(save);
  try {
    const res = await api('/interact/danmaku/settings', {method: 'POST', headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({uid, settings: settingsPayload(save.settings)})});
    if (!res?.success) throw new Error(res?.message || '保存失败');
    save.settings = res.settings;
    save.error = '';
    settingsDrafts.delete(uid);
  } catch (e) {
    change.error = save.error = e?.message || '保存失败';
  }
  save.pending = false;
  markDirty();
  const visible = isCurrentTarget(target);
  if (visible) drawOtherDrafts();
  if (!isCurrentTarget(requested) || !room) {
    // 离页时记下结果，成功的回来时再读取服务端的当前值。
    if (save.error) {
      settingsSaves.delete(uid);
      return;
    }
    settingsSaves.set(uid, {pending: false});
    return 'summary';
  }
  if (save.error && !settingsDrafts.has(uid)) {
    settingsSaves.delete(uid);
    await readSettings();
    return;
  }
  drawSave(save);
  if (!save.error) return 'page';
}

async function readHistory() {
  const requested = target;
  if (!isCurrentTarget(requested)) return;
  const mine = ++historyRequest;
  part('li-prev').disabled = true;
  part('li-next').disabled = true;
  part('li-page').textContent = '';
  const box = part('li-history');
  box.textContent = '正在读取记录…';
  try {
    const outcome = part('li-outcome').value;
    const res = await api('/interact/danmaku/history?uid=' + encodeURIComponent(requested.uid) + '&page=' + page
      + (outcome ? '&outcome=' + encodeURIComponent(outcome) : ''));
    if (mine !== historyRequest || !isCurrentTarget(requested)) return;
    if (!res?.success) throw new Error(res?.message || '读取失败');
    const pages = Math.max(1, Math.ceil(res.total / res.pageSize));
    if (page > pages) { page = pages; return readHistory(); }
    box.innerHTML = res.rows.map(r => '<article class="li-record"><small>'
      + esc(new Date(r.time).toLocaleString()) + ' · ' + esc(r.feature === 'test' ? '试发' : r.feature === 'timed' ? '定时弹幕' : messageKinds[r.feature]?.label || r.feature)
      + '</small><p>' + esc(r.text) + '</p><small>' + esc(outcomes[r.outcome]) + (r.reason && r.reason !== outcomes[r.outcome]
        ? ' · ' + esc(r.reason) : '') + '</small></article>').join('') || '没有符合条件的记录。';
    part('li-page').textContent = '第 ' + page + ' / ' + pages + ' 页 · 共 ' + res.total + ' 条';
    part('li-prev').disabled = page <= 1;
    part('li-next').disabled = page >= pages;
  } catch (e) {
    if (mine === historyRequest && isCurrentTarget(requested)) box.textContent = '没能读取发送记录：' + e.message;
  }
}
