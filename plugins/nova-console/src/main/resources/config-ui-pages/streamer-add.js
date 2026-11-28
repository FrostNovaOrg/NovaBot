import {api, el, esc, say} from './core.js';
import {store} from './store.js';

export const STREAMER_INPUT_HINT = 'uid、直播间号，或粘贴空间／直播间链接';

/** 在抽屉中查询主播，确认后立即保存。 */
export async function mountStreamerAdd({body, dialog}, onSaved) {
  let platformNames = store.platforms;
  if (platformNames == null) {
    const loading = body.appendChild(el('p', 'hint sa-status'));
    loading.setAttribute('role', 'status');
    loading.textContent = '正在加载直播平台列表…';
    try {
      const res = await api('/platforms');
      if (res?.success === false || !Array.isArray(res?.platforms)) {
        throw new Error(res?.message || '服务器未返回平台列表');
      }
      platformNames = res.platforms;
    } catch (e) {
      loading.textContent = '直播平台列表加载失败：' + e.message;
      return;
    }
    if (!dialog.open) return;
    loading.remove();
  }
  if (!platformNames.length) {
    body.appendChild(el('p', 'hint')).textContent = '未加载任何直播平台插件，无法添加主播。';
    return;
  }

  body.appendChild(el('p', 'hint')).textContent = '添加后需为其配置至少一个通道，才会有人收到消息。';
  const form = el('form', 'sa-form');
  const pick = platformNames.length > 1 ? el('select') : null;
  if (pick) {
    pick.setAttribute('aria-label', '主播所属平台');
    pick.innerHTML = platformNames.map(name => '<option value="' + esc(name) + '">' + esc(name) + '</option>').join('');
    form.appendChild(pick);
  }

  const input = el('input');
  input.placeholder = '输入 ' + STREAMER_INPUT_HINT;
  input.setAttribute('aria-label', '主播 UID、直播间号或链接');
  const go = el('button', 'primary');
  go.type = 'submit';
  go.textContent = '查询';
  form.append(input, go);
  const found = el('div');
  const status = el('p', 'hint sa-status');
  status.setAttribute('role', 'status');
  body.append(form, found, status);

  const clearResult = () => {
    found.replaceChildren();
    status.textContent = '';
  };
  input.addEventListener('input', clearResult);
  pick?.addEventListener('change', clearResult);

  const setBusy = busy => {
    go.disabled = input.disabled = busy;
    if (pick) pick.disabled = busy;
  };

  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (go.disabled) return;
    clearResult();
    const value = input.value.trim();
    if (!value) {
      status.textContent = '请先输入 ' + STREAMER_INPUT_HINT + '。';
      return;
    }

    const platform = pick?.value || platformNames[0];
    setBusy(true);
    status.textContent = '查询中…';
    let res;
    try {
      res = await api('/streamer/lookup', {
        method: 'POST', headers: {'Content-Type': 'application/json'},
        body: JSON.stringify({platform, uid: value}),
      });
    } catch (e) {
      status.textContent = '查询失败：' + e.message;
      return;
    } finally {
      setBusy(false);
    }
    if (!res?.success) {
      status.textContent = res?.message || '查询失败';
      return;
    }

    status.textContent = '';
    const identity = el('div', 'sa-found');
    const name = el('b');
    name.textContent = res.uname || String(res.uid);
    const ids = el('span');
    ids.textContent = 'uid ' + res.uid + (res.roomId ? ' · 直播间 ' + res.roomId : '');
    const confirm = el('button', 'primary');
    confirm.type = 'button';
    confirm.textContent = '确认添加';
    identity.append(name, ids, confirm);
    found.appendChild(identity);
    confirm.addEventListener('click', async () => {
      if (confirm.disabled) return;
      confirm.disabled = true;
      setBusy(true);
      status.textContent = '保存中…';
      const user = {uid: res.uid, platform, enabled: true, targets: []};
      let error;
      try {
        const saved = await api('/datasource/users', {
          method: 'POST', headers: {'Content-Type': 'application/json'},
          body: JSON.stringify({user}),
        });
        if (!saved?.success) error = saved?.message || '保存失败';
      } catch (e) {
        error = '保存失败：' + e.message;
      }
      if (!error) {
        await onSaved({platform, uid: res.uid, uname: name.textContent});
        return;
      }
      if (dialog.open) status.textContent = error;
      else say(error, 'err');
      setBusy(false);
      confirm.disabled = false;
    });
  });
}
