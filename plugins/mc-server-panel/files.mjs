import { API, copy, esc, formatBytes, formatDateTime, formatDuration, setLoading } from './util.mjs';
import { openSftpToken } from './sftp.mjs';
import { getCsrf } from '/assets/js/api.js';

const MAX_UPLOAD = 300 * 1024 * 1024;

export async function openFileManager(ctx, instance, onChange, container = null) {
  const content = document.createElement('div');
  content.className = 'mcp-file-app';
  content.innerHTML = ctx.ui.loadingBlock('正在读取目录…');
  if (container) container.append(content);
  let path = '';
  let data = null;
  let selected = new Set();
  let uploading = false;
  let sftpToken = null;
  let sftpExpiresAt = 0;
  let sftpTicker = null;

  const modal = container ? null : ctx.ui.openModal({
    title: `文件管理 · ${instance.name}`,
    content,
    size: 'xl',
    actions: [{ label: '关闭', className: 'btn-ghost' }],
  });

  async function load(nextPath = path, { keepSelection = false } = {}) {
    path = nextPath || '';
    if (!keepSelection) selected = new Set();
    content.innerHTML = ctx.ui.loadingBlock('正在读取目录…');
    try {
      data = await ctx.api.get(`${API}/admin/files`, { instance: instance.id, path });
      render();
    } catch (error) {
      content.innerHTML = `
        <div class="empty-state compact">
          <span class="empty-icon">${ctx.icon('folder')}</span>
          <p>${esc(error.message)}</p>
          <button class="btn btn-ghost btn-sm" data-retry>重试</button>
        </div>`;
      content.querySelector('[data-retry]')?.addEventListener('click', () => load(path));
    }
  }

  function breadcrumbs() {
    const parts = path ? path.split('/') : [];
    return `
      <nav class="mcp-crumbs">
        <button class="mcp-crumb" data-go="">${ctx.icon('home')}根目录</button>
        ${parts
          .map((part, index) => {
            const target = parts.slice(0, index + 1).join('/');
            return `${ctx.icon('chevron')}<button class="mcp-crumb" data-go="${esc(target)}">${esc(part)}</button>`;
          })
          .join('')}
      </nav>`;
  }

  function render() {
    const entries = data?.entries || [];
    const selectedEntries = entries.filter((item) => selected.has(item.path));
    content.innerHTML = `
      <div class="mcp-file-toolbar">
        <div class="mcp-file-nav">
          <button class="icon-btn" data-up title="返回上级" ${path ? '' : 'disabled'}>${ctx.icon('arrow')}</button>
          ${breadcrumbs()}
        </div>
        <div class="mcp-file-actions">
          <button class="btn btn-ghost btn-sm" data-refresh>${ctx.icon('refresh')}刷新</button>
          <button class="btn btn-ghost btn-sm" data-sftp>${ctx.icon('sftp')}临时 SFTP</button>
          <button class="btn btn-ghost btn-sm" data-new-folder>${ctx.icon('folder')}新建目录</button>
          <button class="btn btn-primary btn-sm" data-upload>${ctx.icon('upload')}上传文件</button>
          <input type="file" multiple hidden data-upload-input />
        </div>
      </div>
      <div class="mcp-upload-status" data-upload-status hidden></div>
      <div class="mcp-file-bulk ${selected.size ? 'is-active' : ''}">
        <span>已选择 <strong data-selected-count>${selected.size}</strong> 项</span>
        <div>
          <button class="btn btn-ghost btn-sm" data-bulk-download ${selected.size !== 1 ? 'disabled' : ''}>${ctx.icon('download')}下载</button>
          <button class="btn btn-ghost btn-sm" data-bulk-move ${selected.size ? '' : 'disabled'}>${ctx.icon('arrow')}移动</button>
          <button class="btn btn-ghost btn-sm" data-bulk-compress ${selected.size ? '' : 'disabled'}>${ctx.icon('archive')}压缩</button>
          <button class="btn btn-ghost btn-sm danger-text" data-bulk-delete ${selected.size ? '' : 'disabled'}>${ctx.icon('trash')}删除</button>
        </div>
      </div>
      <div class="mcp-file-table-wrap">
        ${
          entries.length
            ? `<table class="data-table mcp-file-table">
                <thead><tr>
                  <th class="mcp-check-col"><input type="checkbox" data-check-all ${selected.size && selected.size === entries.length ? 'checked' : ''} /></th>
                  <th>名称</th><th>大小</th><th>修改日期</th><th>类型</th><th class="table-actions-col">操作</th>
                </tr></thead>
                <tbody>${entries.map(rowHtml).join('')}</tbody>
              </table>`
            : `<div class="empty-state compact"><span class="empty-icon">${ctx.icon('folder')}</span><p>这个目录是空的，上传服务端文件或新建目录开始。</p></div>`
        }
      </div>
      <div class="mcp-file-foot">
        <span>${entries.length} 项 · 网页下载上限 512 MB</span>
        <span>目录：${esc(data?.path || '/')}</span>
      </div>
      <div class="mcp-sftp-inline-slot" data-sftp-inline hidden></div>
    `;
    bind();
    renderSftpInline();
    if (sftpToken) startSftpTicker();
  }

  function rowHtml(item) {
    const isDir = item.type === 'dir';
    const icon = isDir ? 'folder' : item.archive ? 'archive' : 'file';
    return `
      <tr data-path="${esc(item.path)}" class="${selected.has(item.path) ? 'is-selected' : ''}">
        <td class="mcp-check-col"><input type="checkbox" data-check="${esc(item.path)}" ${selected.has(item.path) ? 'checked' : ''} /></td>
        <td data-label="名称">
          <button class="mcp-file-name" data-file-open="${esc(item.path)}">
            ${ctx.icon(icon)}
            <span>${esc(item.name)}</span>
            ${item.type === 'link' ? '<span class="type-pill muted">链接</span>' : ''}
            ${item.large ? '<span class="type-pill muted">大文件</span>' : ''}
          </button>
        </td>
        <td data-label="大小">${isDir ? '—' : formatBytes(item.size)}</td>
        <td data-label="修改日期"><span class="mcp-file-date">${esc(formatDateTime(item.modified))}</span></td>
        <td data-label="类型">${esc(typeLabel(item))}</td>
        <td data-label="操作" class="table-actions">
          ${
            isDir
              ? `<button class="btn btn-ghost btn-sm" data-file-open="${esc(item.path)}">${ctx.icon('folder')}打开</button>`
              : `<button class="btn btn-ghost btn-sm" data-download="${esc(item.path)}">${ctx.icon('download')}下载</button>`
          }
          ${
            item.editable
              ? `<button class="btn btn-ghost btn-sm" data-edit="${esc(item.path)}">${ctx.icon('edit')}编辑</button>`
              : ''
          }
          ${
            item.archive
              ? `<button class="btn btn-ghost btn-sm" data-decompress="${esc(item.path)}">${ctx.icon('archive')}解压</button>`
              : ''
          }
          <button class="btn btn-ghost btn-sm danger-text" data-delete="${esc(item.path)}">${ctx.icon('trash')}删除</button>
        </td>
      </tr>`;
  }

  function typeLabel(item) {
    if (item.type === 'dir') return '文件夹';
    if (item.type === 'link') return '符号链接';
    const ext = item.extension ? item.extension.toUpperCase() : '文件';
    return item.archive ? `${ext} 压缩包` : ext;
  }

  /**
   * 勾选只更新选中状态与批量操作栏，不重建表格。
   * 重建 innerHTML 会把滚动容器清零，导致选中文件后列表跳回顶部。
   */
  function updateSelectionUi() {
    const entries = data?.entries || [];
    content.querySelectorAll('tr[data-path]').forEach((row) => {
      row.classList.toggle('is-selected', selected.has(row.dataset.path));
    });
    content.querySelectorAll('[data-check]').forEach((input) => {
      input.checked = selected.has(input.dataset.check);
    });
    const checkAll = content.querySelector('[data-check-all]');
    if (checkAll) {
      checkAll.checked = entries.length > 0 && selected.size === entries.length;
      checkAll.indeterminate = selected.size > 0 && selected.size < entries.length;
    }
    const bulk = content.querySelector('.mcp-file-bulk');
    bulk?.classList.toggle('is-active', selected.size > 0);
    const count = content.querySelector('[data-selected-count]');
    if (count) count.textContent = String(selected.size);
    const bulkDownload = content.querySelector('[data-bulk-download]');
    if (bulkDownload) bulkDownload.disabled = selected.size !== 1;
    for (const action of ['move', 'compress', 'delete']) {
      const button = content.querySelector(`[data-bulk-${action}]`);
      if (button) button.disabled = selected.size === 0;
    }
  }

  function bind() {
    content.querySelector('[data-refresh]')?.addEventListener('click', () => load(path, { keepSelection: true }));
    content.querySelector('[data-up]')?.addEventListener('click', () => {
      if (!path) return;
      load(data?.parent || '');
    });
    content.querySelectorAll('[data-go]').forEach((button) => {
      button.addEventListener('click', () => load(button.dataset.go));
    });
    content.querySelectorAll('[data-file-open]').forEach((button) => {
      button.addEventListener('click', () => {
        const item = (data?.entries || []).find((entry) => entry.path === button.dataset.fileOpen);
        if (!item) return;
        if (item.type === 'dir') load(item.path);
        else editFile(item);
      });
    });
    content.querySelectorAll('[data-check]').forEach((input) => {
      input.addEventListener('change', () => {
        if (input.checked) selected.add(input.dataset.check);
        else selected.delete(input.dataset.check);
        updateSelectionUi();
      });
    });
    content.querySelector('[data-check-all]')?.addEventListener('change', (event) => {
      selected = event.target.checked ? new Set((data?.entries || []).map((item) => item.path)) : new Set();
      updateSelectionUi();
    });
    content.querySelectorAll('[data-download]').forEach((button) => {
      button.addEventListener('click', () => {
        const item = (data?.entries || []).find((entry) => entry.path === button.dataset.download);
        if (item) download(item);
      });
    });
    content.querySelectorAll('[data-edit]').forEach((button) => {
      button.addEventListener('click', () => {
        const item = (data?.entries || []).find((entry) => entry.path === button.dataset.edit);
        if (item) editFile(item);
      });
    });
    content.querySelectorAll('[data-decompress]').forEach((button) => {
      button.addEventListener('click', () => decompress(button.dataset.decompress));
    });
    content.querySelectorAll('[data-delete]').forEach((button) => {
      button.addEventListener('click', () => remove([button.dataset.delete]));
    });
    content.querySelector('[data-sftp]')?.addEventListener('click', requestSftpToken);
    content.querySelector('[data-new-folder]')?.addEventListener('click', newFolder);
    content.querySelector('[data-upload]')?.addEventListener('click', () => {
      if (uploading) return;
      content.querySelector('[data-upload-input]')?.click();
    });
    const uploadInput = content.querySelector('[data-upload-input]');
    uploadInput?.addEventListener('change', () => {
      uploadFiles([...uploadInput.files]);
      uploadInput.value = '';
    });
    content.querySelector('[data-bulk-download]')?.addEventListener('click', () => {
      const item = (data?.entries || []).find((entry) => selected.has(entry.path) && entry.downloadable);
      if (item) download(item);
    });
    content.querySelector('[data-bulk-move]')?.addEventListener('click', moveSelected);
    content.querySelector('[data-bulk-compress]')?.addEventListener('click', compressSelected);
    content.querySelector('[data-bulk-delete]')?.addEventListener('click', () => remove([...selected]));
  }

  function download(item) {
    if (item.large) {
      requestSftpToken();
      return;
    }
    const query = new URLSearchParams({ instance: instance.id, path: item.path });
    const anchor = document.createElement('a');
    anchor.href = `/api${API}/admin/files/download?${query.toString()}`;
    anchor.download = item.name;
    document.body.append(anchor);
    anchor.click();
    anchor.remove();
  }

  function newFolder() {
    const form = document.createElement('div');
    form.innerHTML = `
      <form class="form-stack">
        <label class="field"><span>目录名称</span><input name="name" required maxlength="200" placeholder="例如 plugins 或 mods/config" /></label>
        <p class="field-hint">支持填写多级目录，例如 <code>config/star</code>。</p>
      </form>`;
    ctx.ui.openModal({
      title: '新建目录',
      content: form,
      size: 'sm',
      actions: [
        { label: '取消', className: 'btn-ghost' },
        {
          label: '创建',
          className: 'btn-primary',
          onClick: async ({ button }) => {
            const name = form.querySelector('input[name="name"]').value.trim();
            if (!name) return false;
            setLoading(ctx, button, true, '创建中…');
            try {
              await ctx.api.post(`${API}/admin/files/mkdir`, {
                instance: instance.id,
                path: joinPath(path, name),
              });
              ctx.toast('目录已创建', 'success');
              await load(path, { keepSelection: true });
              return true;
            } catch (error) {
              ctx.toast(error.message, 'error');
              setLoading(ctx, button, false);
              return false;
            }
          },
        },
      ],
    });
  }

  async function editFile(item) {
    setLoading(ctx, null, true);
    try {
      const file = await ctx.api.get(`${API}/admin/files/read`, {
        instance: instance.id,
        path: item.path,
      });
      const contentBox = document.createElement('div');
      contentBox.innerHTML = `
        <div class="mcp-editor-head">
          <span>${esc(file.path)}</span>
          <span>${formatBytes(file.size)} · ${esc(formatDateTime(file.modified))}</span>
        </div>
        <textarea class="mcp-code-editor" spellcheck="false" data-editor>${esc(file.content)}</textarea>
        <p class="field-hint">最大编辑 2 MB。保存 server.properties 时会自动把 server-port 强制改回 ${instance.port}。</p>
      `;
      ctx.ui.openModal({
        title: `编辑 · ${item.name}`,
        content: contentBox,
        size: 'xl',
        actions: [
          { label: '取消', className: 'btn-ghost' },
          {
            label: '保存文件',
            className: 'btn-primary',
            onClick: async ({ button }) => {
              setLoading(ctx, button, true, '保存中…');
              try {
                await ctx.api.put(`${API}/admin/files/write`, {
                  instance: instance.id,
                  path: item.path,
                  content: contentBox.querySelector('[data-editor]').value,
                });
                ctx.toast('文件已保存', 'success');
                await load(path, { keepSelection: true });
                return true;
              } catch (error) {
                ctx.toast(error.message, 'error');
                setLoading(ctx, button, false);
                return false;
              }
            },
          },
        ],
      });
    } catch (error) {
      ctx.toast(`无法以文本打开：${error.message}`, 'error', 6000);
    }
  }

  function requestSftpToken() {
    openSftpToken(ctx, instance, (token) => {
      sftpToken = token;
      sftpExpiresAt = Date.parse(token.expiresAt);
      if (!Number.isFinite(sftpExpiresAt)) {
        sftpExpiresAt = Date.now() + Number(token.minutes || 30) * 60000;
      }
      renderSftpInline();
      startSftpTicker();
      ctx.toast('SFTP 令牌已生成，凭证显示在文件列表下方', 'success', 5000);
    });
  }

  function stopSftpTicker() {
    if (sftpTicker) {
      clearInterval(sftpTicker);
      sftpTicker = null;
    }
  }

  function startSftpTicker() {
    stopSftpTicker();
    if (!sftpToken) return;
    const tick = () => {
      const host = content.querySelector('[data-sftp-inline]');
      if (!host || host.hidden) {
        stopSftpTicker();
        return;
      }
      const left = sftpExpiresAt - Date.now();
      const countdown = host.querySelector('[data-sftp-countdown]');
      if (countdown) countdown.textContent = formatDuration(Math.max(0, left));
      const bar = host.querySelector('[data-sftp-progress]');
      if (bar) {
        const total = Math.max(1, Number(sftpToken.minutes || 30) * 60000);
        bar.style.width = `${Math.max(0, Math.min(100, (left / total) * 100))}%`;
      }
      if (left <= 0) {
        stopSftpTicker();
        sftpToken = null;
        renderSftpInline(true);
      }
    };
    tick();
    sftpTicker = setInterval(tick, 1000);
  }

  function renderSftpInline(expired = false) {
    const host = content.querySelector('[data-sftp-inline]');
    if (!host) return;
    if (expired) {
      host.hidden = false;
      host.innerHTML = `
        <div class="mcp-sftp-inline is-expired">
          <div class="mcp-sftp-inline-head">
            <div><span class="mcp-sftp-inline-badge">${ctx.icon('sftp')}</span><strong>临时 SFTP 令牌已到期</strong><small>需要继续传输时请重新生成。</small></div>
            <button class="btn btn-ghost btn-sm" data-sftp-again>${ctx.icon('refresh')}重新生成</button>
          </div>
        </div>`;
      host.querySelector('[data-sftp-again]')?.addEventListener('click', requestSftpToken);
      return;
    }
    if (!sftpToken) {
      host.hidden = true;
      host.innerHTML = '';
      return;
    }
    const token = sftpToken;
    host.hidden = false;
    host.innerHTML = `
      <div class="mcp-sftp-inline">
        <div class="mcp-sftp-inline-head">
          <div>
            <span class="mcp-sftp-inline-badge">${ctx.icon('sftp')}</span>
            <strong>临时 SFTP 已开通</strong>
            <small>凭证常驻显示，到期后自动失效。</small>
          </div>
          <div class="mcp-sftp-inline-count">
            <span>剩余</span>
            <b data-sftp-countdown>--</b>
            <small>${esc(formatDateTime(token.expiresAt))} 到期</small>
          </div>
        </div>
        <div class="mcp-sftp-inline-progress"><i data-sftp-progress></i></div>
        <dl class="mcp-sftp-inline-grid">
          <div><dt>服务器</dt><dd><code>${esc(token.host)}</code></dd></div>
          <div><dt>端口</dt><dd><code>${esc(token.port)}</code></dd></div>
          <div><dt>用户名</dt><dd><code>${esc(token.username)}</code></dd></div>
          <div><dt>密码</dt><dd><code class="mcp-token-password">${esc(token.password)}</code></dd></div>
        </dl>
        <div class="mcp-sftp-inline-actions">
          <button class="btn btn-ghost btn-sm" data-copy-sftp-password>${ctx.icon('copy')}复制密码</button>
          <button class="btn btn-ghost btn-sm" data-copy-sftp-command>${ctx.icon('copy')}复制连接命令</button>
          <span>实例目录：${esc(token.instance)}</span>
        </div>
      </div>`;
    host.querySelector('[data-copy-sftp-password]')?.addEventListener('click', () => copy(ctx, token.password, '密码已复制'));
    host.querySelector('[data-copy-sftp-command]')?.addEventListener('click', () => copy(ctx, token.command, 'SFTP 命令已复制'));
  }

  function moveSelected() {
    const form = document.createElement('div');
    form.innerHTML = `
      <form class="form-stack">
        <label class="field"><span>目标目录</span><input name="target" maxlength="1000" placeholder="留空移动到实例根目录" /></label>
        <p class="field-hint">目标目录不存在时会自动创建。目录不能移动到自身内部。</p>
      </form>`;
    ctx.ui.openModal({
      title: `移动 ${selected.size} 项`,
      content: form,
      size: 'sm',
      actions: [
        { label: '取消', className: 'btn-ghost' },
        {
          label: '移动',
          className: 'btn-primary',
          onClick: async ({ button }) => {
            setLoading(ctx, button, true, '移动中…');
            try {
              await ctx.api.post(`${API}/admin/files/move`, {
                instance: instance.id,
                paths: [...selected],
                target: form.querySelector('input[name="target"]').value.trim(),
              });
              ctx.toast('文件已移动', 'success');
              selected = new Set();
              await load(path);
              return true;
            } catch (error) {
              ctx.toast(error.message, 'error');
              setLoading(ctx, button, false);
              return false;
            }
          },
        },
      ],
    });
  }

  function compressSelected() {
    const form = document.createElement('div');
    form.innerHTML = `
      <form class="form-stack">
        <label class="field"><span>压缩包名称</span><input name="name" maxlength="200" placeholder="留空自动命名" /></label>
        <label class="field"><span>输出目录</span><input name="target" maxlength="1000" value="${esc(path)}" placeholder="留空为根目录" /></label>
        <p class="field-hint">默认压缩为 zip。压缩源目录时会保留目录内部结构。</p>
      </form>`;
    ctx.ui.openModal({
      title: `压缩 ${selected.size} 项`,
      content: form,
      size: 'sm',
      actions: [
        { label: '取消', className: 'btn-ghost' },
        {
          label: '开始压缩',
          className: 'btn-primary',
          onClick: async ({ button }) => {
            setLoading(ctx, button, true, '压缩中…');
            try {
              await ctx.api.post(`${API}/admin/files/compress`, {
                instance: instance.id,
                paths: [...selected],
                name: form.querySelector('input[name="name"]').value.trim(),
                target: form.querySelector('input[name="target"]').value.trim(),
              });
              ctx.toast('压缩完成', 'success');
              selected = new Set();
              await load(path);
              return true;
            } catch (error) {
              ctx.toast(error.message, 'error');
              setLoading(ctx, button, false);
              return false;
            }
          },
        },
      ],
    });
  }

  async function decompress(filePath) {
    const ok = await ctx.confirm({
      title: '解压文件',
      message: '压缩包内容会直接解压到它所在目录，不额外创建同名文件夹。继续吗？',
      confirmText: '开始解压',
    });
    if (!ok) return;
    try {
      await ctx.api.post(`${API}/admin/files/decompress`, {
        instance: instance.id,
        path: filePath,
        target: parentPath(filePath),
      });
      ctx.toast('解压完成', 'success');
      await load(path, { keepSelection: true });
      onChange?.();
    } catch (error) {
      ctx.toast(error.message, 'error');
    }
  }

  async function remove(paths) {
    if (!paths.length) return;
    const ok = await ctx.confirm({
      title: '删除文件',
      message: `即将删除 ${paths.length} 项内容，目录会连同内部文件一起删除，此操作不可撤销。`,
      confirmText: '删除',
      danger: true,
    });
    if (!ok) return;
    try {
      await ctx.api.post(`${API}/admin/files/delete`, {
        instance: instance.id,
        paths,
      });
      ctx.toast('已删除', 'success');
      selected = new Set();
      await load(path);
      onChange?.();
    } catch (error) {
      ctx.toast(error.message, 'error');
    }
  }

  let uploadFrame = 0;

  function renderUploadStatus(jobs) {
    const status = content.querySelector('[data-upload-status]');
    if (!status) return;
    const totalBytes = jobs.reduce((sum, job) => sum + (job.total || job.file.size), 0);
    const loadedBytes = jobs.reduce((sum, job) => sum + (job.loaded || 0), 0);
    const percent = totalBytes
      ? Math.min(100, Math.round((loadedBytes / totalBytes) * 100))
      : Math.round((jobs.filter((job) => job.state === 'done').length / jobs.length) * 100);
    const done = jobs.filter((job) => job.state === 'done').length;
    const failed = jobs.filter((job) => job.state === 'error').length;
    const working = jobs.filter((job) => job.state === 'uploading').length;
    const title = failed
      ? `${done} 个完成，${failed} 个失败`
      : done === jobs.length
        ? '上传完成'
        : `正在上传 ${jobs.length} 个文件${working ? ` · ${working} 个进行中` : ''}`;
    status.hidden = false;
    status.innerHTML = `
      <div class="mcp-upload-head">
        ${ctx.icon(failed ? 'close' : done === jobs.length ? 'check' : 'upload')}
        <span>${title}</span>
        <strong>${percent}%</strong>
      </div>
      <div class="mcp-upload-list">
        ${jobs
          .map((job) => {
            const jobPercent = job.total
              ? Math.min(100, Math.round(((job.loaded || 0) / job.total) * 100))
              : job.state === 'done'
                ? 100
                : 0;
            return `
              <div class="mcp-upload-file ${job.state === 'error' ? 'is-error' : ''}">
                <div class="mcp-upload-file-head">
                  <span>${esc(job.file.name)}</span>
                  <small>${
                    job.state === 'error'
                      ? esc(job.error || '上传失败')
                      : job.state === 'queued'
                        ? '等待中'
                        : `${jobPercent}% · ${formatBytes(job.loaded || 0)} / ${formatBytes(
                            job.total || job.file.size
                          )}`
                  }</small>
                </div>
                <div class="mcp-upload-progress"><i style="width:${jobPercent}%"></i></div>
              </div>`;
          })
          .join('')}
      </div>`;
  }

  function scheduleUploadStatus(jobs) {
    if (uploadFrame) return;
    uploadFrame = requestAnimationFrame(() => {
      uploadFrame = 0;
      renderUploadStatus(jobs);
    });
  }

  async function uploadFiles(files) {
    if (!files.length) return;
    if (files.length > 5) {
      ctx.toast('同时最多上传 5 个文件', 'error');
      return;
    }
    const oversized = files.find((file) => file.size > MAX_UPLOAD);
    if (oversized) {
      ctx.toast(`${oversized.name} 超过 300 MB，请使用 SFTP 上传`, 'error');
      return;
    }
    uploading = true;
    const jobs = files.map((file) => ({
      file,
      total: file.size,
      loaded: 0,
      state: 'queued',
      error: '',
    }));
    renderUploadStatus(jobs);
    const results = [];
    const queue = [...jobs];
    async function worker() {
      while (queue.length) {
        const job = queue.shift();
        if (!job) break;
        job.state = 'uploading';
        renderUploadStatus(jobs);
        try {
          await uploadWithProgress(
            `${API}/admin/files/upload?instance=${encodeURIComponent(instance.id)}&path=${encodeURIComponent(
              path
            )}&name=${encodeURIComponent(job.file.name)}`,
            job.file,
            (loaded, total) => {
              job.loaded = loaded;
              if (total) job.total = total;
              scheduleUploadStatus(jobs);
            }
          );
          job.state = 'done';
          job.loaded = job.total;
          results.push({ file: job.file.name, ok: true });
        } catch (error) {
          job.state = 'error';
          job.error = error.message;
          results.push({ file: job.file.name, ok: false, message: error.message });
        }
        renderUploadStatus(jobs);
      }
    }
    await Promise.all([worker(), worker(), worker(), worker(), worker()]);
    renderUploadStatus(jobs);
    await new Promise((resolve) => setTimeout(resolve, 700));
    uploading = false;
    const failed = results.filter((item) => !item.ok);
    if (failed.length) {
      ctx.toast(`${failed.length} 个文件上传失败：${failed[0].message || failed[0].file}`, 'error', 6000);
    } else {
      ctx.toast(`${files.length} 个文件上传完成`, 'success');
    }
    const status = content.querySelector('[data-upload-status]');
    if (status) status.hidden = true;
    await load(path, { keepSelection: true });
    onChange?.();
  }

  await load('');
  return () => {
    stopSftpTicker();
    if (modal) modal.close?.();
    else content.remove();
  };
}

function uploadWithProgress(path, file, onProgress) {
  return new Promise((resolve, reject) => {
    const url = path.startsWith('/api') ? path : `/api${path}`;
    const xhr = new XMLHttpRequest();
    xhr.open('POST', url);
    xhr.withCredentials = true;
    const token = getCsrf();
    if (token) xhr.setRequestHeader('X-CSRF-Token', token);
    xhr.setRequestHeader('Content-Type', file.type || 'application/octet-stream');
    xhr.upload.addEventListener('progress', (event) => {
      if (!event.lengthComputable) return;
      onProgress(event.loaded, event.total);
    });
    xhr.addEventListener('load', () => {
      let data = null;
      try {
        data = JSON.parse(xhr.responseText || 'null');
      } catch {
        data = null;
      }
      if (xhr.status >= 200 && xhr.status < 300) {
        resolve(data?.data ?? data);
        return;
      }
      if (xhr.status === 401) {
        window.dispatchEvent(new CustomEvent('auth:expired'));
      }
      reject(new Error(data?.error?.message || `上传失败（${xhr.status}）`));
    });
    xhr.addEventListener('error', () => reject(new Error('网络连接失败')));
    xhr.addEventListener('abort', () => reject(new Error('上传已取消')));
    xhr.send(file);
  });
}

function joinPath(base, name) {
  const clean = String(name || '')
    .replace(/\\/g, '/')
    .replace(/^\/+|\/+$/g, '');
  return base ? `${base}/${clean}` : clean;
}

function parentPath(value) {
  const clean = String(value || '').replace(/\\/g, '/');
  const index = clean.lastIndexOf('/');
  return index < 0 ? '' : clean.slice(0, index);
}
