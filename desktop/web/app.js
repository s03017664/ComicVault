const state = {
  tasks: [],
  activeTaskId: null,
  settings: null,
  history: [],
};

const $ = (id) => document.getElementById(id);

async function api(path, options = {}) {
  const res = await fetch(path, {
    headers: { 'Content-Type': 'application/json', ...(options.headers || {}) },
    ...options,
  });
  if (!res.ok) {
    const err = await res.json().catch(() => ({ detail: res.statusText }));
    throw new Error(err.detail || res.statusText);
  }
  return res.json();
}

function initTabs() {
  document.querySelectorAll('.tab-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      document.querySelectorAll('.tab-btn').forEach((b) => b.classList.remove('active'));
      document.querySelectorAll('.tab-panel').forEach((p) => p.classList.remove('active'));
      btn.classList.add('active');
      $(`tab-${btn.dataset.tab}`).classList.add('active');
      if (btn.dataset.tab === 'history') loadHistory();
      if (btn.dataset.tab === 'login') loadCookies();
    });
  });
}

function applyTheme(mode) {
  const theme = mode === 'light' ? 'light' : 'dark';
  document.documentElement.setAttribute('data-theme', theme);
  $('themeToggleBtn').textContent = theme === 'dark' ? '🌙' : '☀️';
}

function connectWebSocket() {
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  const ws = new WebSocket(`${proto}//${location.host}/ws`);
  ws.onmessage = (ev) => {
    try {
      const msg = JSON.parse(ev.data);
      if (msg.type === 'tasks_updated') {
        state.tasks = msg.tasks || [];
        renderTasks();
      } else if (msg.type === 'task_update' && msg.task) {
        const idx = state.tasks.findIndex((t) => t.id === msg.task.id);
        if (idx >= 0) state.tasks[idx] = msg.task;
        else state.tasks.push(msg.task);
        renderTasks();
        if (state.activeTaskId === msg.task.id) renderPreview(msg.task);
      }
    } catch (_) {}
  };
  ws.onclose = () => setTimeout(connectWebSocket, 2500);
}

const STATUS_LABELS = {
  queued: '排隊中',
  parsing: '解析中...',
  ready_preview: '待預覽下載',
  downloading: '下載中...',
  merging: '合併 PDF 中...',
  done: '已完成',
  error: '失敗',
};

function renderTasks() {
  $('queueCountBadge').textContent = String(state.tasks.length);
  const container = $('taskList');
  if (!state.tasks.length) {
    container.innerHTML = '<p class="empty-hint">尚未加入任務。請在上方貼上網址並開始解析。</p>';
    return;
  }

  container.innerHTML = state.tasks.map((t) => {
    const pct = t.progress_total > 0 ? Math.round((t.progress_current / t.progress_total) * 100) : 0;
    const activeCls = t.id === state.activeTaskId ? 'active' : '';
    const statusCls = t.status === 'done' ? 'badge-ok' : t.status === 'error' ? 'badge-err' : '';
    return `
      <div class="task-item ${activeCls}" data-task-id="${t.id}">
        <div class="task-title">${escapeHtml(t.title || t.url)}</div>
        <div class="task-url">${escapeHtml(t.url)}</div>
        <div class="task-meta">
          <span class="badge ${statusCls}">${STATUS_LABELS[t.status] || t.status}</span>
          <span>圖片: ${t.images ? t.images.length : 0}（頁數: ${t.pages_crawled || 0}）</span>
          ${t.already_downloaded ? '<span class="badge badge-warn">曾下載過</span>' : ''}
          ${t.success_count ? `<span>成功 ${t.success_count}</span>` : ''}
          ${t.fail_count ? `<span style="color:var(--danger)">失敗 ${t.fail_count}</span>` : ''}
          ${t.status === 'error' ? `<button class="btn btn-sm retry-btn" data-retry="${t.id}">重試</button>` : ''}
        </div>
        ${t.error ? `<div style="color:var(--danger);font-size:12px;margin-top:6px;">${escapeHtml(t.error)}</div>` : ''}
        ${t.output_path ? `<div style="color:var(--accent);font-size:12px;margin-top:6px;">輸出：${escapeHtml(t.output_path)}</div>` : ''}
        ${t.progress_total > 0 ? `<div class="progress-bar"><div class="progress-fill" style="width:${pct}%"></div></div>` : ''}
      </div>
    `;
  }).join('');

  container.querySelectorAll('.task-item').forEach((el) => {
    el.addEventListener('click', (e) => {
      if (e.target.classList.contains('retry-btn')) return;
      state.activeTaskId = el.dataset.taskId;
      const task = state.tasks.find((t) => t.id === state.activeTaskId);
      renderTasks();
      if (task) renderPreview(task);
    });
  });

  container.querySelectorAll('.retry-btn').forEach((btn) => {
    btn.addEventListener('click', async (e) => {
      e.stopPropagation();
      await api(`/api/tasks/${btn.dataset.retry}/retry`, { method: 'POST' });
    });
  });
}

function renderPreview(task) {
  $('previewTitle').textContent = task.title || '圖片預覽與篩選';
  const grid = $('previewGrid');
  const toolbar = $('previewToolbar');
  if (!task.images || !task.images.length) {
    toolbar.style.display = 'none';
    $('previewMeta').textContent = '';
    grid.innerHTML = '<p class="empty-hint">此任務尚無可預覽圖片。</p>';
    return;
  }

  toolbar.style.display = 'flex';
  const selectedCount = task.images.filter((i) => i.selected).length;
  $('previewMeta').textContent = `共抓到 ${task.images.length} 張圖片（已勾選 ${selectedCount} 張，掃描 ${task.pages_crawled} 頁）`;

  grid.innerHTML = task.images.map((img, idx) => {
    const proxyUrl = `/api/proxy-image?url=${encodeURIComponent(img.url)}&referer=${encodeURIComponent(img.referer || task.url)}`;
    const dim = img.width && img.height ? `${img.width}×${img.height}` : '原圖';
    return `
      <div class="thumb-card ${img.selected ? 'selected' : ''}" data-idx="${idx}">
        <span class="thumb-check">${img.selected ? '✓' : ''}</span>
        <img src="${proxyUrl}" loading="lazy" alt="#${idx + 1}" />
        <div class="thumb-info">
          <span>#${String(idx + 1).padStart(3, '0')}</span>
          <span>${dim}</span>
        </div>
      </div>
    `;
  }).join('');

  grid.querySelectorAll('.thumb-card').forEach((card) => {
    card.addEventListener('click', () => {
      const i = Number(card.dataset.idx);
      task.images[i].selected = !task.images[i].selected;
      renderPreview(task);
    });
  });
}

async function startDownloadForActive(mode) {
  const task = state.tasks.find((t) => t.id === state.activeTaskId);
  if (!task) return;
  const selectedUrls = task.images.filter((i) => i.selected).map((i) => i.url);
  if (!selectedUrls.length) {
    alert('請至少勾選一張圖片。');
    return;
  }
  await api('/api/tasks/download', {
    method: 'POST',
    body: JSON.stringify({ task_id: task.id, selected_urls: selectedUrls, output_mode: mode }),
  });
}

async function loadSettings() {
  const s = await api('/api/settings');
  state.settings = s;
  applyTheme(s.dark_mode);
  $('settingOutputDir').value = s.output_dir;
  $('settingOutputMode').value = s.output_mode;
  $('quickOutputMode').value = s.output_mode;
  $('settingMaxPages').value = s.max_pages;
  $('settingDelaySec').value = s.request_delay_sec;
  $('settingMinW').value = s.min_image_width;
  $('settingMinH').value = s.min_image_height;
  $('settingCreateSubfolder').checked = s.create_subfolder;
  $('settingDeleteTempPdf').checked = s.delete_temp_after_pdf;
  $('settingSkipPreview').checked = s.skip_preview_for_batch;
  $('skipPreviewCheck').checked = s.skip_preview_for_batch;
}

async function loadCookies() {
  const map = await api('/api/cookies');
  const el = $('cookieList');
  const entries = Object.entries(map);
  if (!entries.length) {
    el.innerHTML = '<p class="empty-hint">尚未手動匯入任何網域 Cookie。</p>';
    return;
  }
  el.innerHTML = entries.map(([domain, val]) => `
    <div class="list-row">
      <div><strong>${escapeHtml(domain)}</strong><div style="color:var(--muted);font-size:12px;">長度 ${val.length} 字元</div></div>
      <button class="btn btn-sm" data-del-domain="${escapeHtml(domain)}">刪除</button>
    </div>
  `).join('');
  el.querySelectorAll('[data-del-domain]').forEach((btn) => {
    btn.addEventListener('click', async () => {
      await api(`/api/cookies?domain=${encodeURIComponent(btn.dataset.delDomain)}`, { method: 'DELETE' });
      loadCookies();
    });
  });
}

async function loadHistory() {
  const records = await api('/api/history');
  const el = $('historyList');
  if (!records.length) {
    el.innerHTML = '<p class="empty-hint">尚無下載紀錄。</p>';
    return;
  }
  el.innerHTML = records.map((r) => `
    <div class="list-row">
      <div>
        <div><strong>${escapeHtml(r.title)}</strong> <span class="badge">${r.output_mode === 'pdf' ? 'PDF' : '資料夾'} · ${r.image_count} 張</span></div>
        <div style="color:var(--muted);font-size:12px;word-break:break-all;">${escapeHtml(r.url)}</div>
        <div style="color:var(--accent);font-size:12px;">${escapeHtml(r.output_path)}</div>
      </div>
      <div style="color:var(--muted);font-size:11px;white-space:nowrap;">${new Date(r.downloaded_at).toLocaleString()}</div>
    </div>
  `).join('');
}

function escapeHtml(str) {
  return String(str || '').replace(/[&<>"']/g, (c) => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
  }[c]));
}

async function bindEvents() {
  $('themeToggleBtn').addEventListener('click', async () => {
    const next = document.documentElement.getAttribute('data-theme') === 'dark' ? 'light' : 'dark';
    applyTheme(next);
    if (state.settings) {
      state.settings.dark_mode = next;
      await api('/api/settings', { method: 'PUT', body: JSON.stringify(state.settings) });
    }
  });

  $('enqueueBtn').addEventListener('click', async () => {
    const lines = $('urlInput').value.split(/\r?\n/).map((l) => l.trim()).filter(Boolean);
    if (!lines.length) return;
    if (state.settings && state.settings.output_mode !== $('quickOutputMode').value) {
      state.settings.output_mode = $('quickOutputMode').value;
      await api('/api/settings', { method: 'PUT', body: JSON.stringify(state.settings) });
    }
    const created = await api('/api/tasks/enqueue', {
      method: 'POST',
      body: JSON.stringify({ urls: lines, skip_preview: $('skipPreviewCheck').checked }),
    });
    if (created.length && !state.activeTaskId) state.activeTaskId = created[0].id;
    $('urlInput').value = '';
  });

  $('clearTasksBtn').addEventListener('click', async () => {
    await api('/api/tasks', { method: 'DELETE' });
    state.activeTaskId = null;
    $('previewToolbar').style.display = 'none';
    $('previewGrid').innerHTML = '<p class="empty-hint">已清空佇列。</p>';
  });

  $('selectAllBtn').addEventListener('click', () => {
    const t = state.tasks.find((x) => x.id === state.activeTaskId);
    if (!t) return;
    t.images.forEach((i) => (i.selected = true));
    renderPreview(t);
  });

  $('deselectAllBtn').addEventListener('click', () => {
    const t = state.tasks.find((x) => x.id === state.activeTaskId);
    if (!t) return;
    t.images.forEach((i) => (i.selected = false));
    renderPreview(t);
  });

  $('filterSmallBtn').addEventListener('click', () => {
    const t = state.tasks.find((x) => x.id === state.activeTaskId);
    if (!t || !state.settings) return;
    const mw = state.settings.min_image_width;
    const mh = state.settings.min_image_height;
    t.images.forEach((i) => {
      if ((i.width > 0 && i.width < mw) || (i.height > 0 && i.height < mh)) i.selected = false;
    });
    renderPreview(t);
  });

  $('confirmFolderBtn').addEventListener('click', () => startDownloadForActive('folder'));
  $('confirmPdfBtn').addEventListener('click', () => startDownloadForActive('pdf'));

  document.querySelectorAll('[data-login-url]').forEach((btn) => {
    btn.addEventListener('click', async () => {
      $('loginStatusMsg').textContent = '正在開啟登入視窗，完成登入後請關閉該瀏覽器視窗...';
      try {
        const res = await api('/api/login/open', {
          method: 'POST',
          body: JSON.stringify({ url: btn.dataset.loginUrl }),
        });
        $('loginStatusMsg').textContent = res.message || '完成';
      } catch (e) {
        $('loginStatusMsg').textContent = e.message;
      }
    });
  });

  $('openCustomLoginBtn').addEventListener('click', async () => {
    const url = $('customLoginUrl').value.trim();
    if (!url) return;
    $('loginStatusMsg').textContent = '正在開啟登入視窗...';
    try {
      const res = await api('/api/login/open', { method: 'POST', body: JSON.stringify({ url }) });
      $('loginStatusMsg').textContent = res.message || '完成';
    } catch (e) {
      $('loginStatusMsg').textContent = e.message;
    }
  });

  $('saveCookieBtn').addEventListener('click', async () => {
    const domain = $('cookieDomainInput').value.trim();
    const cookie = $('cookieValueInput').value.trim();
    if (!domain || !cookie) return;
    await api('/api/cookies', { method: 'POST', body: JSON.stringify({ domain, cookie }) });
    $('cookieDomainInput').value = '';
    $('cookieValueInput').value = '';
    loadCookies();
  });

  $('pickFolderBtn').addEventListener('click', async () => {
    const res = await api('/api/pick-folder', { method: 'POST' });
    if (res.path) $('settingOutputDir').value = res.path;
  });

  $('saveSettingsBtn').addEventListener('click', async () => {
    const updated = {
      ...state.settings,
      output_dir: $('settingOutputDir').value.trim(),
      output_mode: $('settingOutputMode').value,
      max_pages: Number($('settingMaxPages').value) || 10,
      request_delay_sec: Number($('settingDelaySec').value) || 1.5,
      min_image_width: Number($('settingMinW').value) || 300,
      min_image_height: Number($('settingMinH').value) || 300,
      create_subfolder: $('settingCreateSubfolder').checked,
      delete_temp_after_pdf: $('settingDeleteTempPdf').checked,
      skip_preview_for_batch: $('settingSkipPreview').checked,
    };
    state.settings = await api('/api/settings', { method: 'PUT', body: JSON.stringify(updated) });
    $('quickOutputMode').value = state.settings.output_mode;
    $('skipPreviewCheck').checked = state.settings.skip_preview_for_batch;
    $('settingsStatus').textContent = '已儲存設定！';
    setTimeout(() => ($('settingsStatus').textContent = ''), 2500);
  });

  $('clearHistoryBtn').addEventListener('click', async () => {
    await api('/api/history', { method: 'DELETE' });
    loadHistory();
  });

  $('exportBackupBtn').addEventListener('click', async () => {
    const inc = $('exportIncludeCookies').checked;
    const data = await api(`/api/backup/export?include_cookies=${inc}`);
    const blob = new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' });
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    a.download = `ComicVault-backup-${new Date().toISOString().slice(0, 10)}.json`;
    a.click();
    $('backupStatus').textContent = '已匯出備份檔案！';
  });

  $('importBackupInput').addEventListener('change', async (e) => {
    const file = e.target.files[0];
    if (!file) return;
    const text = await file.text();
    const res = await api('/api/backup/import', { method: 'POST', body: text });
    $('backupStatus').textContent = `匯入完成：歷史 +${res.imported_history} 筆、Cookie +${res.imported_cookies} 筆`;
    await loadSettings();
    await loadHistory();
  });
}

(async function boot() {
  initTabs();
  await loadSettings();
  state.tasks = await api('/api/tasks');
  renderTasks();
  await bindEvents();
  connectWebSocket();
  if ('serviceWorker' in navigator) {
    navigator.serviceWorker.register('/sw.js').catch(() => {});
  }
})();
