/**
 * 访问令牌页下半那一节：给外部面板签发事件流只读口令（旧方式），以及吊销
 *
 * 只给管理员：签发、名单、吊销三个接口都只有管理员调得了。成员那里整节藏着，名单也不去取。
 *
 * 在此之前这个功能只有机器接口，没有人用的入口——签一把口令的实际操作是拿脚本在终端里
 * 输密码和验证码。那样会把签发权收窄到会写脚本的人手上，主播只能让别人代签再发给他，
 * <b>而那条转交路径上的口令是明文的</b>：端点守得再严，保护也做在了错的那一段。
 *
 * 🔴 <b>口令明文只在这一页的内存里存在</b>：不写 localStorage / sessionStorage、不进地址栏、
 *    不打日志。「离开本页后无法再次查看」是界面上的承诺，{@link clearIssuedToken} 是它的实现——
 *    没有那一句，这行文案就只是句话。ConfigUiFrontendTest 会在每次构建时检查前三条。
 */

import {ask} from './confirm.js';
import {$, api, el, esc, PREFIX} from './core.js';
import {showLinkResult, trackLinkEdits} from './link-feedback.js';
import {bindPasswordReveal} from './password-reveal.js';
import {store} from './store.js';
import {explain, revokeOutcome} from './tokens-model.js';

/**
 * 离开过访问令牌页几次
 *
 * 签发回包到的时候与发出时不同，就是人中途走开过：那把明文不上屏、不另存，随签发那一趟一起丢掉。
 * 只看「此刻在不在这一页」不够——走开又回来之后才到的回包，会把明文写进回来时新画的那一页。
 */
let departures = 0;

/** 名单取过几趟：只画最近那一趟的回包 */
let listLoad = 0;

/**
 * 进访问令牌页时调用：管理员重建签发表单、重取名单；别的身份整节藏起来，名单也不取
 * <p>
 * 每次进入都重建：顺带把上一次留在屏幕上的口令抹掉，
 * 这正是「离开本页后无法再次查看」要的效果。
 * @param state 这一趟访问令牌清单的回包（/api/api-tokens）；按它的 admin 判身份，没取到时按不是管理员
 */
export async function loadTokens(state) {
  const card = $('#card-readonly-tokens');
  if (!card) return;
  if (!state?.admin) {
    card.hidden = true;
    listLoad++;
    $('#token-issue').innerHTML = '';
    $('#token-list').innerHTML = '';
    showLinkResult($('#token-load'));
    return;
  }
  card.hidden = false;
  $('#token-issue').innerHTML = issueFormHtml();
  const fields = [$('#tk-label'), $('#tk-pass'), $('#tk-code')].filter(Boolean);
  const updateDirty = trackLinkEdits(fields, $('#tk-unsaved'));
  $('#tk-issue').addEventListener('click', () => issue(fields, updateDirty));
  $('#tk-label').addEventListener('keydown', e => { if (e.key === 'Enter') $('#tk-pass').focus(); });
  await loadTokenList();
}

/** 取名单并画出来。签发、吊销之后也走这里 */
async function loadTokenList() {
  const request = ++listLoad;
  const status = $('#token-load');
  try {
    const data = await api('/event-tokens');
    if (request !== listLoad) return;
    if (data.success === false) throw new Error(data.message || '读取失败');
    showLinkResult(status);
    renderTokenList(data.tokens || []);
  } catch (e) {
    if (request === listLoad) showLinkResult(status, '只读令牌名单读取失败：' + e.message, 'err');
  }
}

/**
 * 离开访问令牌页时抹掉屏幕上的口令明文，并让还没回来的签发回包作废
 *
 * 不只是好看：这一页可能开在正在直播的机器上，切走之后那串东西不该还留在 DOM 里等着被切回来。
 */
export function clearIssuedToken() {
  departures++;
  const box = $('#token-issued');
  if (box) box.innerHTML = '';
}

function issueFormHtml() {
  return '<div class="lc-fields"><div class="lc-field"><label for="tk-label">令牌名称</label>'
    + '<input id="tk-label" name="label" maxlength="40" placeholder="例如：客厅的电脑" autocomplete="off"></div>'

    // 浏览器把紧挨着密码框的文本框当成登录名。「签给谁」里的名字会原样留在清单里，
    // 而这一页正叮嘱别填带真名的机器名。密码框前面放一个隐藏的用户名框，登录名只进这一框。
    // 这一页的样式表没有登录页那条 .hidden，所以再收成 1 像素：display:none 时有的浏览器直接跳过这一框，
    // 登录名仍会填进上面那个看得见的格子。
    + '<input type="text" name="username" value="novabot" autocomplete="username" class="hidden" readonly'
    + ' tabindex="-1" aria-hidden="true"'
    + ' style="position:absolute;width:1px;height:1px;padding:0;margin:-1px;overflow:hidden;clip:rect(0,0,0,0);border:0">'

    + '<div class="lc-field"><label for="tk-pass">密码</label>'
    + '<input type="password" id="tk-pass" name="password" autocomplete="current-password"></div>'

    // 验证器没绑就不显示这一格。上一次事故正出在这里：说明文字写的是「没开两步验证就直接回车」，
    // 而那台机器的二次验证是开着的，照做必然失败，且使用者没有任何办法自己发现说明写错了
    + (store.totpRequired
        ? '<div class="lc-field"><label for="tk-code">动态验证码</label>'
          + '<input id="tk-code" inputmode="numeric" pattern="[0-9]*" maxlength="6"'
          + ' placeholder="验证器应用中的 6 位数字" autocomplete="one-time-code"></div>'
        : '')

    + '</div><div class="lc-actions"><button type="button" class="primary" id="tk-issue">签发令牌</button>'
    + '<span class="lc-unsaved" id="tk-unsaved" hidden>未保存</span>'
    + '<span class="lc-result" id="tk-msg" role="status" hidden></span></div>'
    + '<div id="token-issued"></div>';
}

async function issue(fields, updateDirty) {
  const [labelInput, passInput, codeInput] = fields;
  const label = labelInput.value.trim();
  const password = passInput.value;
  const code = codeInput ? codeInput.value.trim() : '';
  const result = $('#tk-msg');
  const issued = $('#token-issued');
  const fail = message => showLinkResult(result, message, 'err');

  if (!label) return fail('请填写令牌名称。没有名称就无法单独吊销，只能全部吊销，其他外部面板也将无法再连接');
  if (!password) return fail('请输入控制台密码');
  if (store.totpRequired && !/^\d{6}$/.test(code)) return fail('动态验证码为 6 位数字，请从验证器应用中读取');

  const body = {label, password};
  if (code) body.code = code;
  const trip = departures;
  const button = $('#tk-issue');
  button.disabled = true;
  fields.forEach(field => { field.disabled = true; });
  showLinkResult(result, '正在签发…');
  try {
    const response = await fetch(PREFIX + '/nova/readonly-token', {
      method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body)
    });
    const data = await response.json().catch(() => ({}));
    passInput.value = '';
    if (response.ok && data.token) {
      if (codeInput) codeInput.value = '';
      labelInput.defaultValue = labelInput.value;
      // 人还在这一页、中途没走开过、表单也没重建过，才把明文放上去。
      // 否则那把明文就此丢掉：不写进页面，也不另存，名单里多出的那一条照样能吊销
      if (trip === departures && store.tab === 'api-tokens' && issued === $('#token-issued')) {
        showIssued(issued, data.token);
        showLinkResult(result, '已签发：' + label, 'ok');
      }
      if (store.tab === 'api-tokens') await loadTokenList();
    } else {
      fail(explain(response.status, data, store.vocab));
    }
  } catch (e) {
    fail('无法连接到服务器');
  } finally {
    button.disabled = false;
    fields.forEach(field => { field.disabled = false; });
    updateDirty();
  }
}

function showIssued(box, token) {
  box.innerHTML = '<div class="issued">'
    + '<p>令牌明文<b>仅显示这一次</b>，离开本页后无法再次查看：服务器只保存指纹，不保存明文，'
    + '之后无法再次取回。遗失后只能吊销并重新签发。</p>'
    + '<div class="lc-field"><input id="tk-value" type="password" aria-label="刚签发的令牌" readonly></div>'
    + '<div class="lc-actions"><button type="button" class="ghost" id="tk-reveal">显示</button>'
    + '<button type="button" class="primary" id="tk-copy">复制</button>'
    + '<span class="lc-result" id="tk-copy-msg" role="status" hidden></span>'
    + '</div></div>';

  // 明文直接赋给 value，不拼进 innerHTML：少一次转义与反转义的往返，
  // 也就少一个「口令里恰好含特殊字符」的假设——复制出去的必须与签发的那一把逐字符相同
  const field = $('#tk-value');
  field.value = token;

  const reveal = bindPasswordReveal(field, $('#tk-reveal'), '令牌');

  const copyResult = $('#tk-copy-msg');
  $('#tk-copy').addEventListener('click', async () => {
    showLinkResult(copyResult);
    try {
      await navigator.clipboard.writeText(field.value);
      showLinkResult(copyResult, '已复制到剪贴板', 'ok');
    } catch (e) {
      // 非 https 访问或浏览器不给权限时剪贴板用不了。这里不能只报一句失败：
      // 手上这把口令没有第二次机会，得把它交到人手里
      reveal.setRevealed(true);
      field.select();
      showLinkResult(copyResult, '当前浏览器不允许写入剪贴板，令牌已选中，请按 Ctrl / ⌘ + C 手动复制', 'err');
    }
  });
}

const revokeResults = new Map();
const revoking = new Set();

function renderTokenList(tokens) {
  const box = $('#token-list');
  if (!tokens.length) {
    box.innerHTML = '<p class="hint" style="margin:0">尚未签发只读访问令牌。'
      + '外部面板无法连接时，请先确认此处是否为空。</p>';
    return;
  }

  // 新的在上：要吊销的多半是刚签错的那一把
  const sorted = tokens.slice().sort((a, b) => (b.issuedAt || 0) - (a.issuedAt || 0));

  box.innerHTML = '<div class="tblwrap lc-table" role="region" aria-label="令牌列表" tabindex="0">'
    + '<table aria-label="已签发的令牌"><thead><tr><th>令牌名称</th><th>指纹</th><th>签发时间</th>'
    + '<th>状态</th><th></th></tr></thead><tbody>'
    + sorted.map(token =>
        '<tr' + (token.active ? '' : ' class="revoked"') + '>'
        + '<td data-label="令牌名称">' + esc(token.label) + '</td>'
        + '<td class="fp" data-label="指纹">' + esc(token.fingerprint) + '</td>'
        + '<td data-label="签发时间">' + fmtTime(token.issuedAt) + '</td>'
        + '<td data-label="状态">' + (token.active ? '有效' : '已吊销 · ' + fmtTime(token.revokedAt)) + '</td>'
        + '<td class="act" data-label="操作"><div class="lc-actions" data-fp="' + esc(token.fingerprint) + '">' + (token.active
            ? '<button type="button" class="danger sm"' + (revoking.has(token.fingerprint) ? ' disabled' : '') + '>吊销</button>' : '')
        + '</div></td></tr>').join('')
    + '</tbody></table></div>'
    // 指纹不是秘密（是口令的哈希前缀），列出来是为了对账：鉴权失败的日志里印的就是它，
    // 否则「有个面板连不上」只能靠猜是哪一把
    + '<p class="hint" style="margin:10px 0 0">鉴权失败的日志中会记录指纹，'
    + '可据此确定是哪个令牌无法连接。吊销会<b>立即断开用该令牌认证的所有已有连接</b>，其他连接不受影响。</p>';

  box.querySelectorAll('[data-fp]').forEach(actions => {
    const token = sorted.find(t => t.fingerprint === actions.dataset.fp);
    const result = revokeResults.get(token.fingerprint);
    if (result) actions.appendChild(result);
    const button = actions.querySelector('button');
    button?.addEventListener('click', () => revoke(token, button, actions));
  });
}

async function revoke(token, button, actions) {
  if (!await ask({title: '吊销此令牌？',
    body: '吊销「' + token.label + '」后，该令牌无法再建立新连接，用它认证的所有已有连接也会立即断开。其他连接不受影响。'})) return;

  const fingerprint = token.fingerprint;
  if (revoking.has(fingerprint)) return;
  revoking.add(fingerprint);
  let result = revokeResults.get(fingerprint);
  if (!result) {
    result = el('span', 'lc-result');
    result.setAttribute('role', 'status');
    actions.appendChild(result);
    revokeResults.set(fingerprint, result);
  }
  button.disabled = true;
  showLinkResult(result, '正在吊销…');
  try {
    const response = await api('/event-tokens/' + encodeURIComponent(fingerprint) + '/revoke', {method: 'POST'});
    const outcome = revokeOutcome(response);
    showLinkResult(result, outcome.text, outcome.kind);
    if (outcome.refresh) await loadTokenList();
  } catch (e) {
    showLinkResult(result, '吊销失败：' + e.message, 'err');
  } finally {
    revoking.delete(fingerprint);
    const current = result.parentElement?.querySelector('button');
    if (current) current.disabled = false;
  }
}

function fmtTime(ms) {
  if (!ms) return '—';
  const d = new Date(ms);
  const p = n => String(n).padStart(2, '0');
  // 口令能活很久，只印月日会让「去年那把」和「今天这把」看起来一样新
  return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate())
    + ' ' + p(d.getHours()) + ':' + p(d.getMinutes());
}
