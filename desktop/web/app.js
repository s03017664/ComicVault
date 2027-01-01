const state = {
  tasks: [],
  activeTaskId: null,
  settings: null,
  bookshelf: [],
  selectedShelfPaths: new Set(),
  toolboxFiles: [],
  dragIndex: null,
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

function formatBytes(bytes) {
  if (!bytes || bytes <= 0) return '—';
  const units = ['B', 'KB', 'MB', 'GB'];
  let idx = 0;
  let v = bytes;
  while (v >= 1024 && idx < units.length - 1) {
    v /= 1024;
    idx++;
  }
  return `${v.toFixed(idx === 0 ? 0 : 1)} ${units[idx]}`;
}

function syncPdfBatchPanelVisibility() {
  const isPdf = $('quickOutputMode').value === 'pdf';
  $('pdfBatchModePanel').style.display = isPdf ? 'block' : 'none';
  const isCombined = isPdf && $('quickPdfBatchMode').value === 'combined';
  $('combinedPdfOptions').style.display = isCombined ? 'block' : 'none';
  $('queueCombineBar').style.display = state.tasks.length > 0 ? 'block' : 'none';
}

function openCoverModal(pdfPath, title) {
  $('coverModalTitle').textContent = title || 'PDF 封面預覽';
  $('coverModalImg').src = `/api/pdf/thumbnail?path=${encodeURIComponent(pdfPath)}&size=large`;
  $('coverPreviewModal').style.display = 'flex';
}

function closeCoverModal() {
  $('coverPreviewModal').style.display = 'none';
  $('coverModalImg').src = '';
}

function switchTab(tabName) {
  document.querySelectorAll('.tab-btn').forEach((b) => {
    b.classList.toggle('active', b.dataset.tab === tabName);
  });
  document.querySelectorAll('.tab-panel').forEach((p) => {
    p.classList.toggle('active', p.id === `tab-${tabName}`);
  });
  if (tabName === 'bookshelf') loadBookshelf();
  if (tabName === 'login') loadCookies();
}

function initTabs() {
  document.querySelectorAll('.tab-btn').forEach((btn) => {
    btn.addEventListener('click', () => switchTab(btn.dataset.tab));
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
      } else if (msg.type === 'batch_combined' && msg.result) {
        $('batchCombineStatus').textContent =
          `✅ 合訂本合併成功！共 ${msg.result.page_count} 頁（${msg.result.bookmarks.length} 個章節書籤）→ ${msg.result.output_path}`;
      } else if (msg.type === 'batch_combine_error') {
        $('batchCombineStatus').textContent = `❌ 合訂本合併失敗：${msg.error}`;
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
  $('queueCombineBar').style.display = state.tasks.length > 0 ? 'block' : 'none';
  const container = $('taskList');
  if (!state.tasks.length) {
    container.innerHTML = '<p class="empty-hint">尚未加入任務。請在上方貼上網址並開始解析。</p>';
    return;
  }

  container.innerHTML = state.tasks.map((t, idx) => {
    const parsePct = (t.status === 'parsing' && t.pages_total_hint > 0)
      ? Math.min(100, Math.round((t.pages_crawled / t.pages_total_hint) * 100))
      : 0;
    const dlPct = t.progress_total > 0 ? Math.round((t.progress_current / t.progress_total) * 100) : 0;
    const pct = t.status === 'parsing' ? parsePct : dlPct;
    const activeCls = t.id === state.activeTaskId ? 'active' : '';
    const statusCls = t.status === 'done' ? 'badge-ok' : t.status === 'error' ? 'badge-err' : '';
    const checked = t.include_in_merge !== false ? 'checked' : '';
    const failedHtml = (t.failed_items && t.failed_items.length)
      ? `<div class="failed-box">
          <div style="font-size:12px;font-weight:600;color:var(--danger);">失敗圖片（${t.failed_items.length} 張，可單張補抓）：</div>
          ${t.failed_items.map((fi) => `
            <div class="failed-row">
              <span>#${String(fi.index).padStart(3, '0')} (${escapeHtml(fi.error || '失敗')})</span>
              <button class="btn btn-sm retry-single-btn" data-task-id="${t.id}" data-img-index="${fi.index}" data-img-url="${escapeHtml(fi.url)}" data-img-ref="${escapeHtml(fi.referer || t.url)}">單張補抓</button>
            </div>
          `).join('')}
        </div>`
      : '';

    return `
      <div class="task-item ${activeCls}" data-task-id="${t.id}">
        <div class="task-top-row">
          <input type="checkbox" class="task-include-chk" data-task-id="${t.id}" ${checked} title="納入合訂本 PDF" />
          <div class="task-title">${idx + 1}. ${escapeHtml(t.title || t.url)}</div>
          <div class="task-reorder-btns">
            <button class="btn btn-sm task-up-btn" data-idx="${idx}" ${idx === 0 ? 'disabled' : ''}>↑</button>
            <button class="btn btn-sm task-down-btn" data-idx="${idx}" ${idx === state.tasks.length - 1 ? 'disabled' : ''}>↓</button>
          </div>
        </div>
        <div class="task-url">${escapeHtml(t.url)}</div>
        <div class="task-meta">
          <span class="badge ${statusCls}">${STATUS_LABELS[t.status] || t.status}</span>
          <span>圖片: ${t.images ? t.images.length : 0}（頁數: ${t.pages_crawled || 0}）</span>
          ${t.already_downloaded ? '<span class="badge badge-warn">曾下載過</span>' : ''}
          ${t.success_count ? `<span>成功 ${t.success_count}</span>` : ''}
          ${t.fail_count ? `<span style="color:var(--danger)">失敗 ${t.fail_count}</span>` : ''}
          ${t.status === 'error' ? `<button class="btn btn-sm retry-btn" data-retry="${t.id}">重試</button>` : ''}
        </div>
        ${t.parse_status && t.status === 'parsing' ? `<div style="color:var(--primary);font-size:12px;margin-top:6px;font-weight:600;">${escapeHtml(t.parse_status)}</div>` : ''}
        ${t.error ? `<div style="color:var(--danger);font-size:12px;margin-top:6px;">${escapeHtml(t.error)}</div>` : ''}
        ${t.output_path ? `<div style="color:var(--accent);font-size:12px;margin-top:6px;">輸出：${escapeHtml(t.output_path)}</div>` : ''}
        ${(t.progress_total > 0 || (t.status === 'parsing' && t.pages_total_hint > 0)) ? `<div class="progress-bar"><div class="progress-fill" style="width:${pct}%"></div></div>` : ''}
        ${failedHtml}
      </div>
    `;
  }).join('');

  container.querySelectorAll('.task-item').forEach((el) => {
    el.addEventListener('click', (e) => {
      if (
        e.target.classList.contains('retry-btn') ||
        e.target.classList.contains('retry-single-btn') ||
        e.target.classList.contains('task-include-chk') ||
        e.target.classList.contains('task-up-btn') ||
        e.target.classList.contains('task-down-btn')
      ) return;
      state.activeTaskId = el.dataset.taskId;
      const task = state.tasks.find((t) => t.id === state.activeTaskId);
      renderTasks();
      if (task) renderPreview(task);
    });
  });

  container.querySelectorAll('.task-include-chk').forEach((chk) => {
    chk.addEventListener('change', async (e) => {
      e.stopPropagation();
      await api(`/api/tasks/${chk.dataset.taskId}/include`, {
        method: 'PATCH',
        body: JSON.stringify({ include_in_merge: chk.checked }),
      });
    });
  });

  container.querySelectorAll('.task-up-btn').forEach((btn) => {
    btn.addEventListener('click', async (e) => {
      e.stopPropagation();
      const i = Number(btn.dataset.idx);
      if (i <= 0) return;
      const ids = state.tasks.map((t) => t.id);
      [ids[i - 1], ids[i]] = [ids[i], ids[i - 1]];
      await api('/api/tasks/reorder', { method: 'POST', body: JSON.stringify({ task_ids: ids }) });
    });
  });

  container.querySelectorAll('.task-down-btn').forEach((btn) => {
    btn.addEventListener('click', async (e) => {
      e.stopPropagation();
      const i = Number(btn.dataset.idx);
      if (i >= state.tasks.length - 1) return;
      const ids = state.tasks.map((t) => t.id);
      [ids[i + 1], ids[i]] = [ids[i], ids[i + 1]];
      await api('/api/tasks/reorder', { method: 'POST', body: JSON.stringify({ task_ids: ids }) });
    });
  });

  container.querySelectorAll('.retry-btn').forEach((btn) => {
    btn.addEventListener('click', async (e) => {
      e.stopPropagation();
      await api(`/api/tasks/${btn.dataset.retry}/retry`, { method: 'POST' });
    });
  });

  container.querySelectorAll('.retry-single-btn').forEach((btn) => {
    btn.addEventListener('click', async (e) => {
      e.stopPropagation();
      btn.disabled = true;
      btn.textContent = '補抓中...';
      try {
        await api(`/api/tasks/${btn.dataset.taskId}/retry-image`, {
          method: 'POST',
          body: JSON.stringify({
            index: Number(btn.dataset.imgIndex),
            url: btn.dataset.imgUrl,
            referer: btn.dataset.imgRef,
          }),
        });
      } catch (err) {
        alert(err.message);
        btn.disabled = false;
        btn.textContent = '單張補抓';
      }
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

function renderToolbox() {
  const list = $('toolboxList');
  if (!state.toolboxFiles.length) {
    list.innerHTML = '<p class="empty-hint">尚未加入任何 PDF。請點擊上方「選取本機 PDF」，或從「歷史／書架」直接勾選送入。</p>';
    return;
  }
  list.innerHTML = state.toolboxFiles.map((f, idx) => {
    const thumbUrl = `/api/pdf/thumbnail?path=${encodeURIComponent(f.path)}&size=thumb`;
    return `
      <div class="toolbox-item" draggable="true" data-idx="${idx}">
        <div class="toolbox-order">${idx + 1}</div>
        <div class="toolbox-thumb-wrap" data-path="${escapeHtml(f.path)}" data-name="${escapeHtml(f.name)}" title="點擊放大預覽封面">
          <img src="${thumbUrl}" loading="lazy" onerror="this.style.display='none';this.nextElementSibling.style.display='block';" alt="封面" />
          <span class="toolbox-thumb-fallback" style="display:none;">PDF</span>
        </div>
        <div class="toolbox-info">
          <div class="toolbox-name">${escapeHtml(f.name)}</div>
          <div class="toolbox-sub">${f.page_count} 頁 · ${formatBytes(f.file_size)} · ${escapeHtml(f.path)}</div>
        </div>
        <div class="toolbox-btns">
          <button class="btn btn-sm tb-up" data-idx="${idx}" ${idx === 0 ? 'disabled' : ''}>↑</button>
          <button class="btn btn-sm tb-down" data-idx="${idx}" ${idx === state.toolboxFiles.length - 1 ? 'disabled' : ''}>↓</button>
          <button class="btn btn-sm tb-del" data-idx="${idx}">✕</button>
        </div>
      </div>
    `;
  }).join('');

  list.querySelectorAll('.toolbox-thumb-wrap').forEach((wrap) => {
    wrap.addEventListener('click', (e) => {
      e.stopPropagation();
      openCoverModal(wrap.dataset.path, wrap.dataset.name);
    });
  });

  list.querySelectorAll('.toolbox-item').forEach((item) => {
    item.addEventListener('dragstart', () => {
      state.dragIndex = Number(item.dataset.idx);
      item.classList.add('dragging');
    });
    item.addEventListener('dragend', () => {
      item.classList.remove('dragging');
      state.dragIndex = null;
    });
    item.addEventListener('dragover', (e) => e.preventDefault());
    item.addEventListener('drop', (e) => {
      e.preventDefault();
      const targetIdx = Number(item.dataset.idx);
      if (state.dragIndex === null || state.dragIndex === targetIdx) return;
      const moved = state.toolboxFiles.splice(state.dragIndex, 1)[0];
      state.toolboxFiles.splice(targetIdx, 0, moved);
      renderToolbox();
    });
  });

  list.querySelectorAll('.tb-up').forEach((btn) => {
    btn.addEventListener('click', () => {
      const i = Number(btn.dataset.idx);
      if (i <= 0) return;
      [state.toolboxFiles[i - 1], state.toolboxFiles[i]] = [state.toolboxFiles[i], state.toolboxFiles[i - 1]];
      renderToolbox();
    });
  });
  list.querySelectorAll('.tb-down').forEach((btn) => {
    btn.addEventListener('click', () => {
      const i = Number(btn.dataset.idx);
      if (i >= state.toolboxFiles.length - 1) return;
      [state.toolboxFiles[i + 1], state.toolboxFiles[i]] = [state.toolboxFiles[i], state.toolboxFiles[i + 1]];
      renderToolbox();
    });
  });
  list.querySelectorAll('.tb-del').forEach((btn) => {
    btn.addEventListener('click', () => {
      state.toolboxFiles.splice(Number(btn.dataset.idx), 1);
      renderToolbox();
    });
  });
}

async function loadBookshelf() {
  const items = await api('/api/bookshelf');
  state.bookshelf = items;
  const grid = $('bookshelfGrid');
  if (!items.length) {
    grid.innerHTML = '<p class="empty-hint">尚無已下載項目。</p>';
    return;
  }

  grid.innerHTML = items.map((item, idx) => {
    const isSelected = state.selectedShelfPaths.has(item.output_path);
    const coverUrl = item.is_pdf
      ? `/api/pdf/thumbnail?path=${encodeURIComponent(item.output_path)}&size=thumb`
      : '';
    return `
      <div class="shelf-card ${isSelected ? 'selected' : ''}" data-idx="${idx}">
        <div class="shelf-cover">
          ${item.is_pdf ? `
            <label class="shelf-select-box">
              <input type="checkbox" class="shelf-check" data-path="${escapeHtml(item.output_path)}" ${isSelected ? 'checked' : ''} />
              <span>選取合併</span>
            </label>
            <img src="${coverUrl}" style="cursor:zoom-in;" class="shelf-cover-img" data-path="${escapeHtml(item.output_path)}" data-title="${escapeHtml(item.title)}" onerror="this.style.display='none';this.nextElementSibling.style.display='block';" alt="cover" />
            <span class="shelf-cover-placeholder" style="display:none;">PDF 檔案</span>
          ` : '<span class="shelf-cover-placeholder">圖片資料夾</span>'}
        </div>
        <div class="shelf-body">
          <div class="shelf-title">${escapeHtml(item.title)}</div>
          <div class="shelf-meta">${item.is_pdf ? 'PDF' : '資料夾'} · ${item.page_count} 頁 · ${formatBytes(item.file_size)}</div>
          <div class="shelf-actions">
            <button class="btn btn-primary btn-sm shelf-open-btn" data-path="${escapeHtml(item.output_path)}" style="flex:1;">開啟閱讀</button>
          </div>
        </div>
      </div>
    `;
  }).join('');

  grid.querySelectorAll('.shelf-cover-img').forEach((img) => {
    img.addEventListener('click', () => openCoverModal(img.dataset.path, img.dataset.title));
  });

  grid.querySelectorAll('.shelf-check').forEach((chk) => {
    chk.addEventListener('change', () => {
      const p = chk.dataset.path;
      if (chk.checked) state.selectedShelfPaths.add(p);
      else state.selectedShelfPaths.delete(p);
      chk.closest('.shelf-card').classList.toggle('selected', chk.checked);
    });
  });

  grid.querySelectorAll('.shelf-open-btn').forEach((btn) => {
    btn.addEventListener('click', async () => {
      try {
        await api('/api/bookshelf/open', { method: 'POST', body: JSON.stringify({ path: btn.dataset.path }) });
      } catch (e) {
        alert(e.message);
      }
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
    body: JSON.stringify({
      task_id: task.id,
      selected_urls: selectedUrls,
      output_mode: mode,
      pdf_quality_mode: $('quickPdfQuality').value,
    }),
  });
}

async function loadSettings() {
  const s = await api('/api/settings');
  state.settings = s;
  applyTheme(s.dark_mode);
  $('settingOutputDir').value = s.output_dir;
  $('settingOutputMode').value = s.output_mode;
  $('quickOutputMode').value = s.output_mode;
  $('quickPdfBatchMode').value = s.pdf_batch_mode || 'individual';
  $('settingPdfQuality').value = s.pdf_quality_mode || 'lossless';
  $('quickPdfQuality').value = s.pdf_quality_mode || 'lossless';
  $('settingConcurrency').value = s.concurrency || 3;
  $('settingMaxPages').value = s.max_pages;
  $('settingDelaySec').value = s.request_delay_sec;
  $('settingMinW').value = s.min_image_width;
  $('settingMinH').value = s.min_image_height;
  $('settingCreateSubfolder').checked = s.create_subfolder;
  $('settingDeleteTempPdf').checked = s.delete_temp_after_pdf;
  $('batchDeleteTempCheck').checked = s.delete_temp_after_pdf;
  $('settingSkipPreview').checked = s.skip_preview_for_batch;
  $('skipPreviewCheck').checked = s.skip_preview_for_batch;
  syncPdfBatchPanelVisibility();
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

function escapeHtml(str) {
  return String(str || '').replace(/[&<>"']/g, (c) => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
  }[c]));
}

async function bindEvents() {
  $('coverModalClose').addEventListener('click', closeCoverModal);
  $('coverPreviewModal').addEventListener('click', (e) => {
    if (e.target.id === 'coverPreviewModal') closeCoverModal();
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') closeCoverModal();
  });

  $('quickOutputMode').addEventListener('change', syncPdfBatchPanelVisibility);
  $('quickPdfBatchMode').addEventListener('change', syncPdfBatchPanelVisibility);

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
    if (state.settings) {
      state.settings.output_mode = $('quickOutputMode').value;
      state.settings.pdf_batch_mode = $('quickPdfBatchMode').value;
      state.settings.pdf_quality_mode = $('quickPdfQuality').value;
      state.settings.delete_temp_after_pdf = $('batchDeleteTempCheck').checked;
      await api('/api/settings', { method: 'PUT', body: JSON.stringify(state.settings) });
    }
    $('batchCombineStatus').textContent = '';
    const created = await api('/api/tasks/enqueue', {
      method: 'POST',
      body: JSON.stringify({
        urls: lines,
        skip_preview: $('skipPreviewCheck').checked,
        output_mode: $('quickOutputMode').value,
        pdf_batch_mode: $('quickPdfBatchMode').value,
        combined_pdf_name: $('combinedPdfNameInput').value.trim() || 'ComicVault_Batch_Combined',
        delete_temp_after_pdf: $('batchDeleteTempCheck').checked,
      }),
    });
    if (created.length && !state.activeTaskId) state.activeTaskId = created[0].id;
    $('urlInput').value = '';
  });

  // Track selection on templateUrlInput and wire one-click "{page}" replacement button
  const tplInput = $('templateUrlInput');
  let lastTplSel = { start: 0, end: 0 };
  const recordTplSelection = () => {
    if (typeof tplInput.selectionStart === 'number') {
      lastTplSel = { start: tplInput.selectionStart, end: tplInput.selectionEnd };
    }
  };
  ['select', 'keyup', 'mouseup', 'input', 'click'].forEach((ev) => {
    tplInput.addEventListener(ev, recordTplSelection);
  });

  $('insertPagePlaceholderBtn').addEventListener('click', () => {
    const val = tplInput.value;
    const hasFocus = document.activeElement === tplInput;
    const start = hasFocus && typeof tplInput.selectionStart === 'number'
      ? tplInput.selectionStart
      : lastTplSel.start;
    const end = hasFocus && typeof tplInput.selectionEnd === 'number'
      ? tplInput.selectionEnd
      : lastTplSel.end;
    const s = Math.max(0, Math.min(start, val.length));
    const e = Math.max(s, Math.min(end, val.length));
    const placeholder = '{page}';
    tplInput.value = val.slice(0, s) + placeholder + val.slice(e);
    const nextPos = s + placeholder.length;
    tplInput.focus();
    tplInput.setSelectionRange(nextPos, nextPos);
    lastTplSel = { start: nextPos, end: nextPos };
  });

  $('enqueueTemplateBtn').addEventListener('click', async () => {
    const tpl = $('templateUrlInput').value.trim();
    const startPage = Number($('templateStartPage').value) || 1;
    const endPage = Number($('templateEndPage').value) || startPage;
    if (!tpl || !tpl.includes('{page}')) {
      alert('請輸入包含 {page} 佔位符的網址範本（例如 https://example.com/D/{page}?id=709944）');
      return;
    }
    try {
      const task = await api('/api/tasks/enqueue-template', {
        method: 'POST',
        body: JSON.stringify({
          template_url: tpl,
          start_page: startPage,
          end_page: endPage,
          skip_preview: $('skipPreviewCheck').checked,
          output_mode: $('quickOutputMode').value,
          delete_temp_after_pdf: $('batchDeleteTempCheck').checked,
        }),
      });
      if (task && !state.activeTaskId) state.activeTaskId = task.id;
    } catch (e) {
      alert(e.message);
    }
  });

  $('combineQueuePdfBtn').addEventListener('click', async () => {
    const selectedIds = state.tasks
      .filter((t) => t.include_in_merge !== false)
      .map((t) => t.id);
    if (!selectedIds.length) {
      alert('請至少勾選一條已下載完成的連結。');
      return;
    }
    $('batchCombineStatus').textContent = '正在將已勾選連結依序合併為單一 PDF（含章節書籤）...';
    try {
      const res = await api('/api/tasks/combine-pdf', {
        method: 'POST',
        body: JSON.stringify({
          task_ids: selectedIds,
          output_name: $('combinedPdfNameInput').value.trim() || 'ComicVault_Batch_Combined',
          pdf_quality_mode: $('quickPdfQuality').value,
          delete_temp_files: $('batchDeleteTempCheck').checked,
        }),
      });
      $('batchCombineStatus').textContent =
        `✅ 合訂本合併完成！共 ${res.page_count} 頁（${res.bookmarks.length} 個章節書籤）→ ${res.output_path}`;
    } catch (e) {
      $('batchCombineStatus').textContent = `❌ 合併失敗：${e.message}`;
    }
  });

  $('clearTasksBtn').addEventListener('click', async () => {
    await api('/api/tasks', { method: 'DELETE' });
    state.activeTaskId = null;
    $('batchCombineStatus').textContent = '';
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

  // PDF Toolbox events
  $('pickPdfsBtn').addEventListener('click', async () => {
    const res = await api('/api/pdf-toolbox/pick-files', { method: 'POST' });
    const existing = new Set(state.toolboxFiles.map((f) => f.path));
    for (const f of (res.files || [])) {
      if (f.exists && !existing.has(f.path)) {
        state.toolboxFiles.push(f);
        existing.add(f.path);
      }
    }
    renderToolbox();
  });

  $('clearToolboxBtn').addEventListener('click', () => {
    state.toolboxFiles = [];
    renderToolbox();
  });

  $('mergePdfsBtn').addEventListener('click', async () => {
    if (state.toolboxFiles.length < 2) {
      alert('請至少選取兩個 PDF 檔案進行合併。');
      return;
    }
    $('toolboxStatus').textContent = '正在無損合併並建立章節書籤...';
    try {
      const res = await api('/api/pdf-toolbox/merge', {
        method: 'POST',
        body: JSON.stringify({
          pdf_paths: state.toolboxFiles.map((f) => f.path),
          output_name: $('toolboxOutputName').value.trim() || 'ComicVault_Merged',
          delete_originals: $('toolboxDeleteOriginals').checked,
        }),
      });
      $('toolboxStatus').textContent = `合併成功！共 ${res.page_count} 頁（${res.bookmarks.length} 個章節書籤）→ ${res.output_path}`;
      if ($('toolboxDeleteOriginals').checked) {
        state.toolboxFiles = [];
        renderToolbox();
      }
    } catch (e) {
      $('toolboxStatus').textContent = `合併失敗：${e.message}`;
    }
  });

  // Bookshelf -> PDF Toolbox
  $('sendSelectedToToolboxBtn').addEventListener('click', async () => {
    const paths = Array.from(state.selectedShelfPaths);
    if (!paths.length) {
      alert('請先勾選要合併的 PDF 檔案。');
      return;
    }
    const res = await api('/api/pdf-toolbox/inspect', {
      method: 'POST',
      body: JSON.stringify({ paths }),
    });
    const existing = new Set(state.toolboxFiles.map((f) => f.path));
    for (const f of (res.files || [])) {
      if (f.exists && !existing.has(f.path)) {
        state.toolboxFiles.push(f);
        existing.add(f.path);
      }
    }
    state.selectedShelfPaths.clear();
    renderToolbox();
    switchTab('toolbox');
  });

  $('refreshBookshelfBtn').addEventListener('click', loadBookshelf);
  $('clearHistoryBtn').addEventListener('click', async () => {
    await api('/api/history', { method: 'DELETE' });
    loadBookshelf();
  });

  // Login events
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

  // Settings & Backup
  $('pickFolderBtn').addEventListener('click', async () => {
    const res = await api('/api/pick-folder', { method: 'POST' });
    if (res.path) $('settingOutputDir').value = res.path;
  });

  $('saveSettingsBtn').addEventListener('click', async () => {
    const updated = {
      ...state.settings,
      output_dir: $('settingOutputDir').value.trim(),
      output_mode: $('settingOutputMode').value,
      pdf_batch_mode: $('quickPdfBatchMode').value,
      pdf_quality_mode: $('settingPdfQuality').value,
      concurrency: Math.max(1, Math.min(6, Number($('settingConcurrency').value) || 3)),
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
    $('quickPdfQuality').value = state.settings.pdf_quality_mode;
    $('skipPreviewCheck').checked = state.settings.skip_preview_for_batch;
    $('batchDeleteTempCheck').checked = state.settings.delete_temp_after_pdf;
    syncPdfBatchPanelVisibility();
    $('settingsStatus').textContent = '已儲存設定！';
    setTimeout(() => ($('settingsStatus').textContent = ''), 2500);
  });

  $('exportBackupBtn').addEventListener('click', async () => {
    const inc = $('exportIncludeCookies').checked;
    const data = await api(`/api/backup/export?include_cookies=${inc}`);
    const blob = new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' });
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    a.download = `ComicVault-v1.2.4-backup-${new Date().toISOString().slice(0, 10)}.json`;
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
    await loadBookshelf();
  });
}

(async function boot() {
  initTabs();
  await loadSettings();
  state.tasks = await api('/api/tasks');
  renderTasks();
  renderToolbox();
  await bindEvents();
  connectWebSocket();
  if ('serviceWorker' in navigator) {
    navigator.serviceWorker.register('/sw.js').then((reg) => reg.update()).catch(() => {});
  }
})();
