/**
 * 哔哩哔哩发言账号连接卡：扫码登录、退出登录与选择发送账号
 *
 * 本文件随直播间互动插件走，由控制台在运行时按注册清单装载，落在连接页上成为一张卡。
 * 三个导出就是与控制台之间的全部约定：render 建卡里的内容、refresh 重取本卡数据、
 * status 拿到运行状态后渲染本卡那一块。
 *
 * 卡壳（标题、灯、「已登录 / 未登录」那句话、凭据还能用多久）由控制台按账号状态与本卡的探针画；
 * 插件负责扫码、退出、显示登录失败的原因，以及选择发弹幕用哪个账号。
 *
 * 发言账号平时不备二维码：不点「扫码登录」就不向哔哩哔哩发请求，本卡也不轮询。
 * 只有点过之后、等人扫码的那几分钟里，才每 3 秒问一次登录状态。
 */

import {ask} from './confirm.js';
import {$, api, el, esc} from './core.js';
import {showLinkResult} from './link-feedback.js';
import {refreshLinks} from './links.js';
import {store} from './store.js';

/**
 * 本卡管的那个账号的标识，与插件登记的页标识相同
 */
const ACCOUNT = 'bilibili-speaker';
const SETTING_KEY = 'novabot.bilibili.interact.danmaku.account';

const CHOICE_NOTES = {
  speaker: '在「连接」页的「哔哩哔哩发言账号」卡上另登录一个号。它被平台限制时，监听、开播通知和直播报告照常。',
  listener: '不用另登录。这个号如果因为发弹幕被平台限制，所有主播的监听、开播通知和直播报告会一起受影响。',
};

/**
 * 连接页与首页的页签名（见 store.tab）。人不在这两页上时不轮询
 */
const VISIBLE_TABS = ['bot', 'overview'];

/**
 * 点了「扫码登录」之后，等二维码出现最多等多久，毫秒
 */
const START_WAIT = 30000;

let current = null;
let saved = false;
let waitingSince = 0;
let timer = null;
let request = 0;
let busy = false;
let lastShape = '';
let danmakuState = null;
let danmakuRequest = 0;
let savingChoice = false;

/**
 * 建出卡里的内容
 * @param section 控制台按落位建好的空容器
 */
export function render(section) {
  section.innerHTML = `
    <style>
      #speaker-choices {display:grid;gap:10px}
      .speaker-choice {display:grid;grid-template-columns:auto minmax(0,1fr);gap:4px 10px;align-items:start;
        padding:10px 12px;border:1px solid var(--line);border-radius:var(--r-ctl);cursor:pointer;overflow-wrap:anywhere}
      .speaker-choice input {margin-top:3px}
      .speaker-choice small {grid-column:2;color:var(--dim);font-size:var(--fs-sm);line-height:1.6}
      .speaker-choice .speaker-risk {color:var(--warn)}
      #speaker-status {display:flex;gap:8px;align-items:flex-start;font-size:var(--fs-sm);line-height:1.6}
      #speaker-status .lamp {margin-top:7px}
    </style>
    <p class="hint lc-intro">另一个哔哩哔哩账号，只用来在直播间发弹幕，与监听直播间用的账号分开：它被平台限制时，监听、开播通知和直播报告照常。</p>
    <section class="lc-sub" id="speaker-account">
      <h3 class="lc-h">发言账号</h3>
      <p class="hint">发弹幕走的是非官方途径，账号可能被平台限制，请只在自己有权管理的直播间使用。不登录发言账号时，本插件不向哔哩哔哩发出任何请求。</p>
      <div id="speaker-box"></div>
    </section>
    <section class="lc-sub">
      <h3 class="lc-h" id="speaker-choice-title">发弹幕用哪个账号</h3>
      <div id="speaker-choices" role="radiogroup" aria-labelledby="speaker-choice-title"></div>
      <p id="speaker-status" role="status">正在读取发送账号…</p>
      <div class="lc-result" id="speaker-save-result" role="status"></div>
    </section>`;
}

/**
 * 重取本卡数据。控制台在整体载入时与切到连接页时各调一次
 * 发送账号状态单独读取，扫码和退出无需等它返回。
 */
export function refresh() {
  const login = load();
  loadDanmaku();
  return login;
}

/**
 * 运行状态到了：本卡的探针在不在，说明本机还存不存着这个号的凭据（登录过、没退出）
 * @param data 运行状态
 */
export function status(data) {
  const before = saved;
  saved = (data.health || []).some(h => h.card === ACCOUNT);
  if (before !== saved && current) draw(current);
}

async function load() {
  const mine = ++request;
  try {
    const {accounts} = await api('/login');
    if (mine !== request) return;
    current = (accounts || []).find(a => a.id === ACCOUNT) || null;
    draw(current);
  } catch (e) {
    // 登录信息拉取失败不影响其余状态展示，下次刷新再取
  }
}

async function loadDanmaku() {
  if (savingChoice) return;
  const mine = ++danmakuRequest;
  let res;
  try {
    res = await api('/interact/danmaku/state');
  } catch {
    // 只在发送账号区域提示失败。
  }
  if (mine !== danmakuRequest) return;
  if (!res?.success || res.choice !== danmakuState?.choice) showChoiceResult('');
  danmakuState = res?.success ? res : null;
  drawChoices();
  if (danmakuState) drawStatus();
  else $('#speaker-status').textContent = '没取到发送账号的状态，请刷新后再试。';
}

function drawChoices() {
  const box = $('#speaker-choices');
  const choices = danmakuState?.choices || [];
  box.innerHTML = choices.map(choice => '<label class="speaker-choice">'
    + '<input type="radio" name="speaker-account-choice" value="' + esc(choice.value) + '">'
    + '<span>' + esc(choice.label) + (choice.value === 'speaker' ? '（推荐）' : '') + '</span>'
    + '<small' + (choice.value === 'listener' ? ' class="speaker-risk"' : '') + '>' + esc(CHOICE_NOTES[choice.value] || '') + '</small>'
    + '</label>').join('');
  box.querySelectorAll('input').forEach(input => {
    const value = input.getAttribute('value');
    input.checked = value === danmakuState.choice;
    input.addEventListener('change', () => {
      if (input.checked) choose(value);
    });
  });
}

function drawStatus() {
  const account = danmakuState.account || {};
  const who = account.name + (account.uid ? '（uid ' + account.uid + '）' : '');
  let tone;
  let text;
  if (!account.usable) {
    tone = 'err';
    text = '现在不能用：' + (account.reason || '原因不明');
  } else if (account.pausedSeconds) {
    tone = 'warn';
    text = '现在用的是' + who + '，但它刚被平台限制，暂停发送中，还要等约 ' + wait(account.pausedSeconds) + '，到点自动恢复。';
  } else {
    tone = 'ok';
    text = '现在用的是' + who + '，能用。同一个账号两条之间至少隔 ' + danmakuState.minInterval + ' 秒；平台说太频繁或风控时暂停 '
      + danmakuState.pauseMinutes + ' 分钟。';
  }
  $('#speaker-status').innerHTML = '<span class="lamp ' + tone + '" aria-hidden="true"></span><span>' + esc(text) + '</span>';
}

async function choose(value) {
  if (savingChoice || !danmakuState || value === danmakuState.choice) return;
  savingChoice = true;
  ++danmakuRequest;
  const inputs = $('#speaker-choices').querySelectorAll('input');
  inputs.forEach(input => { input.disabled = true; });
  showChoiceResult('正在保存…');
  try {
    const key = danmakuState.settingKey || SETTING_KEY;
    let res = await saveSetting(key, value, false);
    if (res && !res.success && Array.isArray(res.confirm) && res.confirm.length) {
      const ok = await ask({title: '用监听直播间的账号发弹幕？', body: res.confirm.map(item => item.body).join('\n'),
        danger: true, confirmText: '仍然改用监听账号'});
      if (!ok) {
        showChoiceResult('没有改，仍用' + labelOf(danmakuState.choice) + '。');
        return;
      }
      res = await saveSetting(key, value, true);
    }
    if (res?.success) {
      if (store.values && typeof store.values === 'object') store.values[key] = value;
      danmakuState.choice = value;
      showChoiceResult('已保存，下一条起用' + labelOf(value) + '，不用重启。', 'ok');
    } else {
      showChoiceResult(res?.message || '没能保存', 'err');
    }
  } catch (e) {
    showChoiceResult('没能保存：' + e.message, 'err');
  } finally {
    savingChoice = false;
    inputs.forEach(input => {
      input.checked = input.getAttribute('value') === danmakuState.choice;
      input.disabled = false;
    });
    await loadDanmaku();
  }
}

function saveSetting(key, value, confirmed) {
  return api('/values' + (confirmed ? '?confirmed=true' : ''), {
    method: 'POST',
    headers: {'Content-Type': 'application/json'},
    body: JSON.stringify({[key]: value}),
  });
}

function labelOf(value) {
  const choice = (danmakuState.choices || []).find(item => item.value === value);
  return choice ? '「' + choice.label + '」' : value;
}

function showChoiceResult(text, tone) {
  const node = $('#speaker-save-result');
  node.textContent = text;
  node.className = 'lc-result' + (tone ? ' ' + tone : '');
}

function wait(seconds) {
  const total = Math.max(1, Math.round(seconds));
  const minutes = Math.floor(total / 60);
  const rest = total % 60;
  if (!minutes) return rest + ' 秒';
  return rest ? minutes + ' 分 ' + rest + ' 秒' : minutes + ' 分钟';
}

function draw(account) {
  const box = $('#speaker-box');
  if (!box) return;
  if (!account) {
    box.innerHTML = '<p class="hint">未取到发言账号的状态。</p>';
    return;
  }

  // 有一句「为什么没登上」又没有码：那一轮扫码已经结束，不再等码、不再轮询
  if (account.notice && !account.qrCode) waitingSince = 0;
  const noticeText = account.notice?.replace('请到「直播间互动」页，把「发弹幕用哪个账号」', '请在本卡把「发弹幕用哪个账号」');
  const notice = noticeText ? '<div class="note n-warn">' + esc(noticeText) + '</div>' : '';
  let tip;
  let qr = '';
  let buttons;
  if (account.disabledReason) {
    // 停用了（例如凭据文件与监听账号的是同一个）：扫码与退出都不给，那一句理由已在上面
    waitingSince = 0;
    tip = '发言账号已停用，改好配置并重启后才能使用。';
    buttons = '';
  } else if (account.loggedIn) {
    waitingSince = 0;
    tip = '退出登录会清除本机保存的发言账号凭据，监听账号不受影响。';
    buttons = '<button type="button" class="danger" data-speaker="logout"' + (busy ? ' disabled' : '') + '>退出登录</button>';
  } else if (account.qrCode) {
    tip = '请用打算拿来发言的那个账号（不是监听用的账号）在手机客户端扫码，确认后本页自动显示为已登录。二维码约 3 分钟后过期。';
    qr = '<img alt="发言账号登录二维码" src="data:image/png;base64,' + esc(account.qrCode) + '">';
    buttons = saved ? logoutButton() : '';
  } else if (waiting()) {
    tip = '正在获取二维码，请稍候。';
    buttons = '';
    qr = '<div class="qrwait">正在获取二维码，请稍候</div>';
  } else {
    tip = saved
      ? '发言账号的登录已失效。重新扫码登录，或退出登录清除本机保存的凭据。'
      : '尚未登录发言账号。点「扫码登录」后会生成二维码，不点就不会向哔哩哔哩发出任何请求。';
    buttons = '<button type="button" class="primary" data-speaker="start"' + (busy ? ' disabled' : '') + '>扫码登录</button>'
      + (saved ? logoutButton() : '');
  }

  // 只在形状变了时重画：轮询每 3 秒来一次，原样重画会把刚显示的操作结果冲掉
  const shape = JSON.stringify([account.loggedIn, account.qrCode, account.notice, account.accountId, saved,
    waiting(), busy]);
  if (shape !== lastShape || !box.querySelector('.account')) {
    lastShape = shape;
    box.innerHTML = '<div class="account"><div class="who"><span>' + esc(tip) + '</span></div>'
      + notice + '<div class="lc-actions" data-speaker-actions="1">' + buttons + '</div>' + qr + '</div>';
    box.querySelectorAll('[data-speaker]').forEach(button => {
      button.addEventListener('click', () => (button.dataset.speaker === 'start' ? start(button) : logout(button)));
    });
  }

  schedule(account);
}

function logoutButton() {
  return '<button type="button" class="danger" data-speaker="logout"' + (busy ? ' disabled' : '') + '>退出登录</button>';
}

function waiting() {
  return waitingSince > 0 && Date.now() - waitingSince < START_WAIT;
}

/**
 * 等扫码时轮询；没在等就不轮询
 */
function schedule(account) {
  clearTimeout(timer);
  timer = null;
  const pending = !account.loggedIn && (account.qrCode || waiting());
  if (pending && VISIBLE_TABS.includes(store.tab)) {
    timer = setTimeout(async () => {
      const loggedIn = current?.loggedIn;
      const before = JSON.stringify([current?.loggedIn, !!current?.qrCode]);
      await load();
      const after = JSON.stringify([current?.loggedIn, !!current?.qrCode]);
      // 登上了、或二维码出现／过期了：卡壳上那句也得跟着变
      if (before !== after) refreshLinks();
      if (loggedIn !== current?.loggedIn) loadDanmaku();
    }, 3000);
  }
}

function resultBox() {
  const actions = $('#speaker-box')?.querySelector('[data-speaker-actions]');
  if (!actions) return null;
  let result = actions.querySelector('.lc-result');
  if (!result) {
    result = el('span', 'lc-result');
    result.setAttribute('role', 'status');
    actions.appendChild(result);
  }
  return result;
}

async function start(button) {
  if (busy) return;
  busy = true;
  button.disabled = true;
  const result = resultBox();
  showLinkResult(result, '正在发起扫码登录…');
  try {
    const res = await api('/login/start', {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({platform: 'bilibili', id: ACCOUNT}),
    });
    if (res.success) waitingSince = Date.now();
    showLinkResult(result, res.message || (res.success ? '正在获取二维码' : '发起扫码登录失败'), res.success ? 'ok' : 'err');
  } catch (e) {
    showLinkResult(result, '发起扫码登录失败：' + e.message, 'err');
  } finally {
    busy = false;
    button.disabled = false;
  }
  await refresh();
}

async function logout(button) {
  if (!await ask({title: '退出发言账号？',
    body: '本机保存的发言账号凭据将被清除，之后要发言须重新扫码登录。监听直播间用的账号不受影响。'})) return;
  if (busy) return;
  busy = true;
  button.disabled = true;
  const result = resultBox();
  showLinkResult(result, '正在退出登录…');
  try {
    const res = await api('/login/logout', {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({platform: 'bilibili', id: ACCOUNT}),
    });
    showLinkResult(result, res.message || (res.success ? '已退出登录' : '退出登录失败'), res.success ? 'ok' : 'err');
    if (res.success) {
      waitingSince = 0;
      saved = false;
      await Promise.all([refresh(), refreshLinks()]);
    }
  } catch (e) {
    showLinkResult(result, '退出登录失败：' + e.message, 'err');
  } finally {
    busy = false;
    button.disabled = false;
    // 登录信息刷新后，卡上显示的可能已经是扫码按钮。
    if (current) draw(current);
  }
}
