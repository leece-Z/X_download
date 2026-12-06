/* X 媒体下载 —— 本地 WebView 前端 */

const $ = (id) => document.getElementById(id);
const pending = new Map();

const state = {
  tweets: [],
  selected: new Set(),      // "ti:ii"
  tasks: [],
  taskSelected: new Set(),  // key
  total: 0,
  done: 0,
  failed: 0,
  tab: 'parse'
};

/* ------------------------------------------------------------ 原生桥封装 */

function call(method, ...args) {
  return new Promise((resolve, reject) => {
    if (!window.Native || typeof window.Native[method] !== 'function') {
      reject(new Error('原生桥不可用，请在 App 内使用'));
      return;
    }
    const id = window.Native[method](...args);
    if (typeof id !== 'string') {
      reject(new Error('调用失败：' + method));
      return;
    }
    pending.set(id, { resolve, reject });
  });
}

window.__native = {
  onEvent(raw) {
    let evt;
    try { evt = JSON.parse(raw); } catch (e) { return; }
    const type = evt.type;
    const payload = evt.payload || {};

    if (type === 'progress') return onTask(payload);
    if (type === 'task') return onTask(payload);
    if (type === 'batch') return onBatch(payload);
    if (type === 'tasksDeleted') return scheduleTasksRefresh();

    const entry = pending.get(payload.id);
    if (entry) {
      pending.delete(payload.id);
      payload.ok ? entry.resolve(payload) : entry.reject(new Error(payload.error || '操作失败'));
    }
  },

  setInput(text) {
    switchTab('parse');
    appendToInput(text);
    toast('已接收分享内容');
  }
};

/* ---------------------------------------------------------------- 工具函数 */

let toastTimer = null;
function toast(message) {
  const el = $('toast');
  el.textContent = message;
  el.classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.remove('show'), 2600);
}

function formatSize(bytes) {
  const n = Number(bytes) || 0;
  if (n <= 0) return '0 B';
  if (n < 1024) return n + ' B';
  if (n < 1048576) return (n / 1024).toFixed(1) + ' KB';
  if (n < 1073741824) return (n / 1048576).toFixed(1) + ' MB';
  return (n / 1073741824).toFixed(2) + ' GB';
}

function thumbUrl(url) {
  if (!url) return '';
  return url + (url.includes('?') ? '&' : '?') + 'name=small';
}

function escapeHtml(s) {
  return String(s == null ? '' : s).replace(/[&<>"']/g, (c) => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
  }[c]));
}

/* ------------------------------------------------------------------ 弹窗 */

function modal({ title, body, actions }) {
  return new Promise((resolve) => {
    $('modalTitle').textContent = title;
    $('modalBody').textContent = body;

    const box = $('modalActions');
    box.innerHTML = '';

    const close = () => $('modal').classList.remove('show');

    actions.forEach((a) => {
      const btn = document.createElement('button');
      btn.className = 'btn ' + (a.primary ? 'primary' : a.danger ? 'danger' : 'default-safe');
      btn.textContent = a.label;
      btn.addEventListener('click', () => {
        close();
        resolve(a.value);
      });
      box.appendChild(btn);
      if (a.safe) setTimeout(() => btn.focus(), 40);
    });

    $('modal').classList.add('show');
  });
}

/* ------------------------------------------------------------------ Tab */

function switchTab(name) {
  state.tab = name;
  document.querySelectorAll('.tab').forEach((t) => {
    t.classList.toggle('active', t.dataset.tab === name);
  });
  ['parse', 'tasks'].forEach((n) => {
    const panel = $('panel-' + n);
    if (panel) panel.classList.toggle('active', n === name);
  });
  $('panel-settings').classList.remove('active');
  $('dock').classList.remove('hidden');
  $('dockParse').classList.toggle('hidden', name !== 'parse');
  $('dockTasks').classList.toggle('hidden', name !== 'tasks');
  if (name === 'tasks') renderTasks();
  syncDockPadding();
}

function syncDockPadding() {
  const dock = $('dock');
  const visible = dock && !dock.classList.contains('hidden');
  document.body.style.paddingBottom = visible ? (dock.offsetHeight + 16) + 'px' : '16px';
}

document.querySelectorAll('.tab').forEach((tab) => {
  tab.addEventListener('click', () => switchTab(tab.dataset.tab));
});

/* 左右滑动切换：左滑进入下载列表，右滑回到解析 */
(function bindSwipe() {
  const main = document.querySelector('main');
  let startX = 0;
  let startY = 0;
  let tracking = false;

  main.addEventListener('touchstart', (e) => {
    if (e.target.closest('textarea, input, select')) {
      tracking = false;
      return;
    }
    const t = e.touches[0];
    startX = t.clientX;
    startY = t.clientY;
    tracking = true;
  }, { passive: true });

  main.addEventListener('touchend', (e) => {
    if (!tracking) return;
    tracking = false;
    const t = e.changedTouches[0];
    const dx = t.clientX - startX;
    const dy = t.clientY - startY;
    if (Math.abs(dx) < 70 || Math.abs(dx) < Math.abs(dy) * 1.6) return;
    if (dx < 0 && state.tab === 'parse') switchTab('tasks');
    else if (dx > 0 && state.tab === 'tasks') switchTab('parse');
  }, { passive: true });
})();

$('btnSettings').addEventListener('click', () => {
  const panel = $('panel-settings');
  const showing = panel.classList.toggle('active');
  if (showing) {
    ['parse', 'tasks'].forEach((n) => $('panel-' + n).classList.remove('active'));
    $('dock').classList.add('hidden');
  } else {
    $('dock').classList.remove('hidden');
    switchTab('parse');
  }
  syncDockPadding();
});

/* -------------------------------------------------------------- 输入工具 */

/* 追加到输入框：内容后面始终补一个换行，方便连续粘贴 */
function appendToInput(text) {
  const box = $('inputLinks');
  const clean = (text || '').trim();
  if (!clean) return false;
  const addition = clean.endsWith('\n') ? clean : clean + '\n';
  const existing = box.value.trim();
  box.value = existing ? existing + '\n' + addition : addition;
  return true;
}

$('btnPaste').addEventListener('click', () => {
  if (!window.Native || !window.Native.readClipboard) return;
  const text = window.Native.readClipboard() || '';
  if (!appendToInput(text)) return toast('剪贴板为空');
  toast('已粘贴');
});

$('btnClear').addEventListener('click', () => {
  $('inputLinks').value = '';
  state.tweets = [];
  state.selected.clear();
  $('resultArea').innerHTML = '';
  $('emptyParse').classList.remove('hidden');
  $('selectBar').classList.add('hidden');
});

/* ---------------------------------------------------------------- 解析 */

$('btnResolve').addEventListener('click', async () => {
  const input = $('inputLinks').value.trim();
  if (!input) return toast('请先粘贴推文链接');

  const btn = $('btnResolve');
  btn.disabled = true;
  btn.textContent = '解析中…';
  try {
    const res = await call('resolveBatch', input);
    renderTweets(res.tweets || [], res.errors || []);
  } catch (e) {
    toast(e.message);
  } finally {
    btn.disabled = false;
    btn.textContent = '解析';
  }
});

function renderTweets(tweets, errors) {
  state.tweets = tweets;
  state.selected = new Set();
  tweets.forEach((t, ti) => (t.items || []).forEach((_, ii) => state.selected.add(`${ti}:${ii}`)));

  const area = $('resultArea');
  area.innerHTML = '';
  const remoteEntries = [];
  const states = taskStateMap();

  if (!tweets.length && !errors.length) {
    $('emptyParse').classList.remove('hidden');
    $('selectBar').classList.add('hidden');
    return;
  }

  $('emptyParse').classList.toggle('hidden', tweets.length > 0);

  tweets.forEach((tweet, ti) => {
    const card = document.createElement('div');
    card.className = 'tweet-card slim';

    const grid = document.createElement('div');
    grid.className = 'media-grid';

    (tweet.items || []).forEach((item, ii) => {
      const key = `${ti}:${ii}`;
      const cell = document.createElement('div');
      cell.className = 'media-cell' + (state.selected.has(key) ? ' selected' : '');
      cell.dataset.url = item.url;

      if (item.kind === 'photo') {
        const img = document.createElement('img');
        img.dataset.remote = key;
        img.onerror = () => { img.style.visibility = 'hidden'; };
        cell.appendChild(img);
        remoteEntries.push({ id: key, url: smallUrl(item.url) });
      } else {
        // 视频/动图：有封面就加载封面，再叠加播放图标
        if (item.thumbUrl) {
          const img = document.createElement('img');
          img.dataset.remote = key;
          img.onerror = () => { img.style.visibility = 'hidden'; };
          cell.appendChild(img);
          remoteEntries.push({ id: key, url: smallUrl(item.thumbUrl) });
        }
        const play = document.createElement('div');
        play.className = 'play';
        play.textContent = '▶';
        cell.appendChild(play);
      }

      const tag = document.createElement('span');
      tag.className = 'tag';
      tag.textContent = item.kind === 'photo' ? '图片' : (item.kind === 'gif' ? 'GIF' : '视频');
      cell.appendChild(tag);

      const st = states[item.url];
      const dotClass = st === 'done' ? 'ok'
        : st === 'failed' ? 'fail'
        : st === 'cancelled' ? 'cancel'
        : (st ? 'run' : 'idle');
      const dot = document.createElement('button');
      dot.type = 'button';
      dot.className = 'status-dot ' + dotClass;
      dot.setAttribute('aria-label', '状态');
      dot.addEventListener('click', (e) => {
        e.stopPropagation();
        if (!st || st === 'done' || st === 'run') return;
        showRemoteTaskStatus(item, st);
      });
      cell.appendChild(dot);

      const check = document.createElement('span');
      check.className = 'check';
      check.textContent = '✓';
      cell.appendChild(check);

      cell.addEventListener('click', () => {
        if (state.selected.has(key)) state.selected.delete(key); else state.selected.add(key);
        cell.classList.toggle('selected', state.selected.has(key));
        updateSelectionUi();
      });

      grid.appendChild(cell);
    });

    if (!(tweet.items || []).length) {
      const empty = document.createElement('div');
      empty.className = 'empty';
      empty.textContent = '这条推文没有可下载的图片或视频';
      card.appendChild(empty);
    } else {
      card.appendChild(grid);
    }

    area.appendChild(card);
  });

  errors.forEach((err) => {
    const card = document.createElement('div');
    card.className = 'tweet-card';
    card.innerHTML = `<div class="card-meta">解析失败：${escapeHtml(err.id)} · ${escapeHtml(err.error)}</div>`;
    area.appendChild(card);
  });

  updateSelectionUi();
  requestRemoteThumbs(remoteEntries);
}

/* 解析页缩略图：由原生下载并转 base64，绕开 WebView 对图片 CDN 的网络限制 */
function smallUrl(url) {
  try {
    const u = new URL(url);
    // 只有 /media/ 图片支持 name 缩放参数；
    // amplify_video_thumb 等视频封面路径加了 name 会返回异常图（白图/空图），必须原样请求
    if (!u.pathname.includes('/media/')) return url;
    u.searchParams.set('name', 'small');
    return u.toString();
  } catch (e) {
    return url;
  }
}

/* 解析页状态点：URL → 已有任务状态 */
function taskStateMap() {
  if (!window.Native || !window.Native.getTaskStates) return {};
  try {
    return JSON.parse(window.Native.getTaskStates() || '{}');
  } catch (e) {
    return {};
  }
}

async function showRemoteTaskStatus(item, st) {
  const choice = await modal({
    title: st === 'failed' ? '下载失败' : '已取消',
    body: '该链接此前没有下载成功。\n是否重新下载？',
    actions: [
      { label: '重试', value: 'retry', primary: true },
      { label: '取消', value: 'cancel', safe: true }
    ]
  });
  if (choice !== 'retry') return;
  if (!window.Native || !window.Native.retryTaskByUrl) return;
  const ok = window.Native.retryTaskByUrl(item.url);
  toast(ok ? '已重新入队（断点续传）' : '无法重试该链接');
  scheduleTasksRefresh();
}

function requestRemoteThumbs(entries) {
  if (!entries || !entries.length) return;
  const chunk = 6;
  for (let i = 0; i < entries.length; i += chunk) {
    const batch = entries.slice(i, i + chunk);
    call('loadRemoteThumbs', JSON.stringify(batch)).then((res) => {
      const map = res.map || {};
      Object.keys(map).forEach((id) => {
        const img = document.querySelector(`#resultArea img[data-remote="${CSS.escape(id)}"]`);
        if (img) img.src = map[id];
      });
      // 拿不到图的项移除 src，让 CSS 隐藏掉，露出深色底与播放图标
      batch.forEach((item) => {
        if (map[item.id]) return;
        const img = document.querySelector(`#resultArea img[data-remote="${CSS.escape(item.id)}"]`);
        if (img) img.removeAttribute('src');
      });
    }).catch(() => {});
  }
}

/* ------------------------------------------------------------ 选择与下载 */

function totalMediaCount() {
  return state.tweets.reduce((sum, t) => sum + ((t.items || []).length), 0);
}

function updateSelectionUi() {
  const total = totalMediaCount();
  const picked = state.selected.size;
  $('selectedCount').textContent = `已选 ${picked} / ${total}`;
  $('selectBar').classList.toggle('hidden', total === 0);
  const all = $('checkAll');
  all.checked = total > 0 && picked === total;
  all.indeterminate = picked > 0 && picked < total;
  syncDockPadding();
}

$('checkAll').addEventListener('change', (e) => {
  const on = e.target.checked;
  state.selected = new Set();
  if (on) {
    state.tweets.forEach((t, ti) => (t.items || []).forEach((_, ii) => state.selected.add(`${ti}:${ii}`)));
  }
  document.querySelectorAll('#resultArea .tweet-card').forEach((card, ti) => {
    const cells = card.querySelectorAll('.media-cell');
    cells.forEach((cell, ii) => {
      cell.classList.toggle('selected', state.selected.has(`${ti}:${ii}`));
    });
  });
  updateSelectionUi();
});

function collectSelected() {
  const items = [];
  state.tweets.forEach((tweet, ti) => {
    (tweet.items || []).forEach((item, ii) => {
      if (!state.selected.has(`${ti}:${ii}`)) return;
      items.push({
        url: item.url,
        filename: item.filename,
        mime: item.mime,
        kind: item.kind,
        tweetId: tweet.tweetId,
        group: '@' + (tweet.author || 'unknown')
      });
    });
  });
  return items;
}

$('btnDownloadSelected').addEventListener('click', async () => {
  let items = collectSelected();
  if (!items.length) return toast('请至少勾选一项');

  if (window.Native && window.Native.getCompletedUrls) {
    let completed = [];
    try { completed = JSON.parse(window.Native.getCompletedUrls() || '[]'); } catch (e) {}
    const doneSet = new Set(completed);
    const dup = items.filter((i) => doneSet.has(i.url));

    if (dup.length > 0) {
      const allDup = dup.length === items.length;
      const choice = await modal({
        title: '检测到重复下载',
        body: allDup
          ? `${items.length} 项都已在下载记录中。\n是否重新下载（会新生成一份文件）？`
          : `有 ${dup.length} 项已经下载过。\n是否跳过重复项，继续下载其余 ${items.length - dup.length} 项？`,
        actions: allDup
          ? [
              { label: '仍然重新下载', value: 'ok', primary: true },
              { label: '取消', value: 'cancel', safe: true }
            ]
          : [
              { label: '跳过重复并继续', value: 'ok', primary: true },
              { label: '取消', value: 'cancel', safe: true }
            ]
      });
      if (choice !== 'ok') return;

      if (allDup) {
        // 重新下载：连旧文件一起删掉，避免生成 "xxx (1).gif" 副本
        const tasks = JSON.parse((window.Native.getTasks && window.Native.getTasks()) || '[]');
        const dupUrls = new Set(dup.map((d) => d.url));
        const keys = tasks.filter((t) => dupUrls.has(t.url)).map((t) => t.key);
        if (keys.length && window.Native.deleteTasks) {
          window.Native.deleteTasks(JSON.stringify(keys), true);
        }
      } else {
        items = items.filter((i) => !doneSet.has(i.url));
      }
    }
  }

  const btn = $('btnDownloadSelected');
  const original = btn.textContent;
  btn.disabled = true;
  btn.textContent = '加入中…';

  try {
    const res = await call('download', JSON.stringify(items));
    const count = res.count || items.length;
    btn.textContent = `已加入 ${count} 项`;
    toast(`已加入 ${count} 个下载任务`);
    setTimeout(() => { btn.textContent = original; }, 1200);
  } catch (e) {
    btn.textContent = original;
    toast(e.message);
  } finally {
    setTimeout(() => { btn.disabled = false; }, 350);
  }
});

/* ------------------------------------------------------- 任务事件（无进度区） */

function onTask(payload) {
  const key = payload.key;
  if (!key) return;

  // 下载中/进度：只更新对应格子的状态点，不重建列表
  if (payload.state === 'running' || payload.state === 'progress') {
    updateCellDot(key, 'run');
    return;
  }

  updateCellDot(key, payload.state);
  scheduleTasksRefresh();
}

function dotClassFor(stateName) {
  return stateName === 'done' ? 'ok'
    : stateName === 'failed' ? 'fail'
    : stateName === 'cancelled' ? 'cancel'
    : (stateName ? 'run' : 'idle');
}

function updateCellDot(key, stateName) {
  const cell = document.querySelector(`#historyList .thumb-cell[data-key="${CSS.escape(key)}"]`);
  if (!cell) return;
  const dot = cell.querySelector('.status-dot');
  if (dot) dot.className = 'status-dot ' + dotClassFor(stateName);
}

function refreshParseDots() {
  const cells = document.querySelectorAll('#resultArea .media-cell');
  if (!cells.length) return;
  const states = taskStateMap();
  cells.forEach((cell) => {
    const dot = cell.querySelector('.status-dot');
    if (!dot) return;
    dot.className = 'status-dot ' + dotClassFor(states[cell.dataset.url]);
  });
}

function onBatch(payload) {
  if (payload.state === 'finished') {
    const ok = (payload.total || 0) - (payload.failed || 0);
    toast(`完成 ${ok}/${payload.total}` + ((payload.failed || 0) > 0 ? `（失败 ${payload.failed}）` : ''));
    scheduleTasksRefresh();
  } else if (payload.state === 'cancelled') {
    toast('已取消，进度已保存');
    scheduleTasksRefresh();
  }
}

/* -------------------------------------------------------------- 下载列表 */

let tasksTimer = null;
function scheduleTasksRefresh() {
  clearTimeout(tasksTimer);
  tasksTimer = setTimeout(() => {
    if (state.tab === 'tasks') renderTasks();
    refreshParseDots();
  }, 400);
}

function renderTasks() {
  if (!window.Native || !window.Native.getTasks) return;

  if (window.Native.hasMediaPermission) {
    const granted = window.Native.hasMediaPermission();
    $('permHint').classList.toggle('hidden', granted);
  }

  let list = [];
  try {
    list = JSON.parse(window.Native.getTasks() || '[]');
    if (!Array.isArray(list)) throw new Error('bad payload');
  } catch (e) {
    $('btnRefreshTasks').classList.remove('hidden');
    return;
  }

  // 显示最近一次 GIF 转码实际使用的解码引擎，便于排查颜色问题
  const engineEl = $('engineHint');
  if (engineEl) {
    const hit = list.find((t) => (t.error || '').indexOf('转码引擎') >= 0);
    engineEl.textContent = hit ? hit.error : '';
    engineEl.classList.toggle('hidden', !hit);
  }

  state.tasks = list;
  const validKeys = new Set(list.map((t) => t.key));
  state.taskSelected.forEach((k) => { if (!validKeys.has(k)) state.taskSelected.delete(k); });

  const box = $('historyList');
  if (!list.length) {
    box.innerHTML = '<div class="empty">还没有下载记录</div>';
    $('taskSummary').textContent = '—';
    updateTaskSelectionUi();
    return;
  }

  const done = list.filter((t) => t.state === 'done').length;
  const failed = list.filter((t) => t.state === 'failed').length;
  const running = list.filter((t) => t.state === 'running').length;
  $('taskSummary').textContent = `共 ${list.length} · 完成 ${done} · 失败 ${failed}` +
    (running ? ` · 进行中 ${running}` : '');

  box.innerHTML = `<div class="thumb-grid">${list.slice(0, 500).map((t) => {
    const isVideo = (t.mime || '').startsWith('video');
    const hasThumb = t.state === 'done' && !!t.uri;
    const cls = t.state === 'failed' ? 'failed' : '';
    const selected = state.taskSelected.has(t.key) ? ' selected' : '';
    const dotClass = t.state === 'done' ? 'ok'
      : t.state === 'failed' ? 'fail'
      : t.state === 'cancelled' ? 'cancel' : 'run';
    const placeholder = t.state === 'failed' ? '!'
      : (t.state === 'cancelled' ? '—' : '…');
    let thumb;
    if (hasThumb) {
      const fallback = t.thumbUrl ? escapeHtml(smallUrl(t.thumbUrl)) : '';
      thumb = `<img data-thumb="${escapeHtml(t.key)}" data-fallback="${fallback}" onerror="this.style.visibility='hidden'" alt="" />`;
    } else if (t.thumbUrl) {
      // 未完成时用远程封面占位
      thumb = `<img data-remote-thumb="${escapeHtml(t.key)}" data-url="${escapeHtml(smallUrl(t.thumbUrl))}" onerror="this.style.visibility='hidden'" alt="" />`;
    } else {
      thumb = `<div class="ph">${placeholder}</div>`;
    }

    return `<div class="thumb-cell ${cls}${selected}" data-key="${escapeHtml(t.key)}" title="${escapeHtml(t.filename)}">
      ${thumb}
      ${isVideo ? '<span class="badge">▶</span>' : ''}
      <button class="status-dot ${dotClass}" data-dot="${escapeHtml(t.key)}" aria-label="状态"></button>
      <button class="thumb-check" data-task="${escapeHtml(t.key)}" aria-label="选择"></button>
    </div>`;
  }).join('')}</div>`;

  box.querySelectorAll('.thumb-cell').forEach((cell, idx) => {
    const task = list[idx];
    if (task) bindRowEvents(cell, task);
  });

  updateTaskSelectionUi();
  requestThumbnails();
  requestRemoteTaskThumbs();
}

/* 未完成任务用远程封面占位 */
function requestRemoteTaskThumbs() {
  const entries = [];
  document.querySelectorAll('#historyList img[data-remote-thumb]').forEach((img) => {
    if (img.dataset.loaded) return;
    const id = img.dataset.remoteThumb;
    const url = img.dataset.url;
    if (id && url) entries.push({ id, url });
  });
  if (!entries.length) return;

  const chunk = 6;
  for (let i = 0; i < entries.length; i += chunk) {
    const batch = entries.slice(i, i + chunk);
    call('loadRemoteThumbs', JSON.stringify(batch)).then((res) => {
      const map = res.map || {};
      Object.keys(map).forEach((id) => {
        const img = document.querySelector(`#historyList img[data-remote-thumb="${CSS.escape(id)}"]`);
        if (img) {
          img.dataset.loaded = '1';
          img.src = map[id];
        }
      });
    }).catch(() => {});
  }
}

/* 缩略图由原生解码后以 base64 回传，分批加载避免一次性大 JSON */
function requestThumbnails() {
  const keys = [];
  document.querySelectorAll('#historyList img[data-thumb]').forEach((img) => {
    if (!img.dataset.loaded) keys.push(img.dataset.thumb);
  });
  if (!keys.length) return;

  const chunkSize = 40;
  for (let i = 0; i < keys.length; i += chunkSize) {
    const batch = keys.slice(i, i + chunkSize);
    call('loadThumbnails', JSON.stringify(batch)).then((res) => {
      const map = res.map || {};
      const missing = [];

      batch.forEach((key) => {
        const img = document.querySelector(`#historyList img[data-thumb="${CSS.escape(key)}"]`);
        if (!img) return;
        if (map[key]) {
          img.dataset.loaded = '1';
          img.src = map[key];
        } else if (img.dataset.fallback) {
          // 本地解码失败（权限/编码不支持）时退回远程封面
          missing.push({ id: key, url: img.dataset.fallback });
        }
      });

      if (!missing.length) return;
      call('loadRemoteThumbs', JSON.stringify(missing.slice(0, 40))).then((r2) => {
        const m2 = r2.map || {};
        Object.keys(m2).forEach((id) => {
          const img = document.querySelector(`#historyList img[data-thumb="${CSS.escape(id)}"]`);
          if (img) {
            img.dataset.loaded = '1';
            img.src = m2[id];
          }
        });
      }).catch(() => {});
    }).catch(() => {});
  }
}

/* 点击预览 · 长按定位 */
function bindRowEvents(row, task) {
  let timer = null;
  let longPressed = false;
  let startX = 0;
  let startY = 0;

  const clearTimer = () => {
    if (timer) {
      clearTimeout(timer);
      timer = null;
    }
  };

  const dot = row.querySelector('.status-dot');
  if (dot) {
    dot.addEventListener('click', (e) => {
      e.stopPropagation();
      if (task.state === 'done' && !task.error) return;
      showTaskStatus(task);
    });
  }

  row.addEventListener('touchstart', (e) => {
    if (e.target.closest('.thumb-check, .status-dot, input')) return;
    const t = e.touches[0];
    startX = t.clientX;
    startY = t.clientY;
    longPressed = false;
    clearTimer();
    timer = setTimeout(() => {
      longPressed = true;
      locateTask(task);
    }, 550);
  }, { passive: true });

  row.addEventListener('touchmove', (e) => {
    const t = e.touches[0];
    if (Math.abs(t.clientX - startX) > 12 || Math.abs(t.clientY - startY) > 12) clearTimer();
  }, { passive: true });

  row.addEventListener('touchend', clearTimer);

  const check = row.querySelector('.thumb-check');
  if (check) {
    check.addEventListener('click', (e) => {
      e.stopPropagation();
      if (state.taskSelected.has(task.key)) state.taskSelected.delete(task.key);
      else state.taskSelected.add(task.key);
      row.classList.toggle('selected', state.taskSelected.has(task.key));
      updateTaskSelectionUi();
    });
  }

  row.addEventListener('click', (e) => {
    if (e.target.closest('.thumb-check, input')) return;
    if (longPressed) {
      longPressed = false;
      return;
    }
    previewTask(task);
  });

  row.addEventListener('contextmenu', (e) => {
    e.preventDefault();
    locateTask(task);
  });
}

async function showTaskStatus(task) {
  const failed = task.state === 'failed';
  const cancelled = task.state === 'cancelled';
  const done = task.state === 'done';
  const detail = failed
    ? (task.error || '未知错误')
    : (cancelled
      ? '该任务已取消，已下载的部分会保留。'
      : (done ? (task.error || '文件已保存。') : '任务正在进行中。'));

  const choice = await modal({
    title: failed ? '下载失败' : (cancelled ? '已取消' : (done ? '下载完成' : '下载中')),
    body: detail + '\n\n是否重新处理该任务？',
    actions: [
      { label: done ? '重新下载' : '重试', value: 'retry', primary: true },
      { label: '关闭', value: 'cancel', safe: true }
    ]
  });
  if (choice !== 'retry') return;
  if (!window.Native || !window.Native.retryTask) return;
  const ok = window.Native.retryTask(task.key);
  toast(ok ? '已重新入队（断点续传）' : '无法重试该任务');
  scheduleTasksRefresh();
}

function previewTask(task) {
  if (!window.Native || !window.Native.previewTask) return;
  if (task.state !== 'done') return toast('文件还没下载完成');
  const ok = window.Native.previewTask(task.key);
  if (!ok) toast('无法预览该文件');
}

async function locateTask(task) {
  if (!window.Native || !window.Native.openTaskLocation) return;
  const choice = await modal({
    title: '定位文件',
    body: `是否跳转到该文件所在的文件夹？\n${task.filename}`,
    actions: [
      { label: '跳转到文件夹', value: 'ok', primary: true },
      { label: '取消', value: 'cancel', safe: true }
    ]
  });
  if (choice !== 'ok') return;
  const ok = window.Native.openTaskLocation(task.key);
  if (!ok) toast('该记录还没有可定位的文件');
}

function updateTaskSelectionUi() {
  const total = state.tasks.length;
  const picked = state.taskSelected.size;
  $('taskSelectedCount').textContent = `已选 ${picked} / ${total}`;
  const all = $('checkAllTasks');
  all.checked = total > 0 && picked === total;
  all.indeterminate = picked > 0 && picked < total;
}

$('checkAllTasks').addEventListener('change', (e) => {
  state.taskSelected = new Set();
  if (e.target.checked) state.tasks.forEach((t) => state.taskSelected.add(t.key));
  renderTasks();
});

$('btnRefreshTasks').addEventListener('click', () => {
  renderTasks();
  $('btnRefreshTasks').classList.add('hidden');
});

/* 自动刷新：默认无需手动点击；只有读取异常时才显示「刷新」按钮 */
let autoTimer = null;

function startAutoRefresh() {
  if (autoTimer) return;
  autoTimer = setInterval(() => {
    if (state.tab !== 'tasks') return;
    let list;
    try {
      list = JSON.parse(window.Native.getTasks() || '[]');
      if (!Array.isArray(list)) throw new Error('bad payload');
    } catch (e) {
      $('btnRefreshTasks').classList.remove('hidden');
      return;
    }
    if (list.some((t) => t.state === 'running' || t.state === 'pending')) {
      refreshTaskListLight(list);
    }
  }, 1500);
}

/** 只更新状态点与补缩略图，避免整表重建引起闪烁 */
function refreshTaskListLight(list) {
  const cells = document.querySelectorAll('#historyList .thumb-cell');
  const sameLength = cells.length === list.length;
  const sameKeys = sameLength && list.every((t, i) => cells[i].dataset.key === t.key);
  if (!sameKeys) {
    renderTasks();
    return;
  }

  let needThumb = false;
  list.forEach((t, i) => {
    const cell = cells[i];
    const dot = cell.querySelector('.status-dot');
    if (dot) dot.className = 'status-dot ' + dotClassFor(t.state);

    if (t.state === 'done' && t.uri && !cell.querySelector('img[data-thumb]')) {
      const ph = cell.querySelector('.ph');
      if (ph) {
        const fallback = t.thumbUrl ? escapeHtml(smallUrl(t.thumbUrl)) : '';
        ph.outerHTML = `<img data-thumb="${escapeHtml(t.key)}" data-fallback="${fallback}" alt="" />`;
        needThumb = true;
      }
    }
  });

  if (needThumb) requestThumbnails();
}

$('btnDeleteTasks').addEventListener('click', async () => {
  const keys = [...state.taskSelected];
  if (!keys.length) return toast('请先勾选记录');

  const step1 = await modal({
    title: `删除 ${keys.length} 条记录`,
    body: '是否同时删除已下载的文件？\n未完成的记录删除后无法继续续传。',
    actions: [
      { label: '仅删除记录', value: 'record' },
      { label: '连同文件一起删除', value: 'files', danger: true },
      { label: '取消', value: 'cancel', safe: true }
    ]
  });
  if (step1 === 'cancel') return;

  if (step1 === 'files') {
    const step2 = await modal({
      title: '二次确认',
      body: `将永久删除 ${keys.length} 条记录对应的文件，操作不可恢复。\n确定要继续吗？`,
      actions: [
        { label: '确认删除文件', value: 'yes', danger: true },
        { label: '取消', value: 'no', safe: true }
      ]
    });
    if (step2 !== 'yes') return;
  }

  const removed = window.Native.deleteTasks(JSON.stringify(keys), step1 === 'files');
  state.taskSelected.clear();
  renderTasks();
  toast(`已删除 ${removed} 条记录${step1 === 'files' ? '（含文件）' : ''}`);
});

$('btnRetryFailed').addEventListener('click', () => {
  if (!window.Native || !window.Native.retryFailed) return;
  const count = window.Native.retryFailed();
  if (!count) return toast('没有需要重试的任务');
  toast(`已重新入队 ${count} 个任务（断点续传）`);
  scheduleTasksRefresh();
});

$('btnClearDone').addEventListener('click', async () => {
  if (!window.Native || !window.Native.clearFinished) return;
  const choice = await modal({
    title: '清空已完成记录',
    body: '仅删除记录，不会删除已下载的文件。确定继续？',
    actions: [
      { label: '确定清空', value: 'ok', primary: true },
      { label: '取消', value: 'cancel', safe: true }
    ]
  });
  if (choice !== 'ok') return;
  const removed = window.Native.clearFinished();
  renderTasks();
  toast(removed ? `已清理 ${removed} 条已完成记录` : '没有可清理的记录');
});

/* ------------------------------------------------------------------ 设置 */

function loadSettings() {
  if (!window.Native || !window.Native.getSettings) return;
  try {
    const cfg = JSON.parse(window.Native.getSettings());
    $('inputPicturesDir').value = cfg.picturesDir || 'Download/Twitter_download/pictures';
    $('inputMoviesDir').value = cfg.moviesDir || 'Download/Twitter_download/movies';
    $('versionText').textContent = '版本 ' + (cfg.version || '1.3.0');
  } catch (e) { /* ignore */ }
}

$('btnSaveSettings').addEventListener('click', () => {
  if (!window.Native || !window.Native.saveSettings) return;
  const ok = window.Native.saveSettings(JSON.stringify({
    picturesDir: $('inputPicturesDir').value.trim(),
    moviesDir: $('inputMoviesDir').value.trim()
  }));
  if (ok) loadSettings();
  toast(ok ? '设置已保存' : '保存失败');
});

/* ------------------------------------------------------------------ 启动 */

loadSettings();
renderTasks();
switchTab('parse');
startAutoRefresh();
setTimeout(syncDockPadding, 80);
window.addEventListener('resize', syncDockPadding);
