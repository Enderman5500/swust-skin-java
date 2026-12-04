import { API, esc, formatBytes, javaName, setLoading } from './util.mjs';

export async function openJavaManager(ctx, instance, onChange, container = null) {
  const content = document.createElement('div');
  content.innerHTML = ctx.ui.loadingBlock('正在扫描 Java 运行时…');
  if (container) container.append(content);
  let data = null;
  let timer = null;
  if (!container) {
    ctx.ui.openModal({
      title: `Java 设置 · ${instance.name}`,
      content,
      size: 'lg',
      onClose: () => {
        if (timer) clearInterval(timer);
        timer = null;
      },
      actions: [{ label: '关闭', className: 'btn-ghost' }],
    });
  }

  async function load() {
    try {
      data = await ctx.api.get(`${API}/admin/java`);
      render();
    } catch (error) {
      content.innerHTML = `<div class="empty-state compact"><p>${esc(error.message)}</p></div>`;
    }
  }

  function render() {
    const items = data.items || [];
    const selected = instance.javaPath || '';
    content.innerHTML = `
      <section class="mcp-java-section">
        <div class="mcp-section-head">
          <div>
            <p class="eyebrow">RUNTIME</p>
            <h3>选择 Java 版本</h3>
            <p>不单独选择时使用检测到的最高版本。启动命令中的 java 会被替换为这里的路径。</p>
          </div>
          <span class="type-pill muted">当前默认 Java ${esc(items[0]?.major || '—')}</span>
        </div>
        <div class="mcp-java-list">
          <label class="mcp-java-option ${selected === '' ? 'is-selected' : ''}">
            <input type="radio" name="java-path" value="" ${selected === '' ? 'checked' : ''} />
            <span class="mcp-java-mark">${ctx.icon('sparkles')}</span>
            <span class="mcp-java-info"><strong>自动选择最高版本</strong><small>${
              items[0] ? esc(javaName(items[0])) : '暂无可用 Java'
            }</small></span>
            <span class="type-pill muted">推荐</span>
          </label>
          ${items
            .map(
              (item) => `
            <label class="mcp-java-option ${selected === item.path ? 'is-selected' : ''}">
              <input type="radio" name="java-path" value="${esc(item.path)}" ${
                selected === item.path ? 'checked' : ''
              } />
              <span class="mcp-java-mark">${ctx.icon('cpu')}</span>
              <span class="mcp-java-info"><strong>${esc(javaName(item))}</strong><small>${esc(item.path)}</small></span>
              <span class="mcp-java-source">${esc(item.source)}</span>
            </label>`
            )
            .join('')}
        </div>
        <div class="mcp-actions-row">
          <button class="btn btn-primary" data-save-java>${ctx.icon('check')}应用到实例</button>
          <span class="field-hint">运行中的实例会在下次启动时使用新 Java。</span>
        </div>
      </section>

      <section class="mcp-java-section">
        <div class="mcp-section-head">
          <div><h3>手动添加 Java</h3><p>填写服务器上 java 可执行文件的绝对路径。</p></div>
        </div>
        <div class="mcp-inline-form">
          <input class="mcp-text-input" data-manual-path placeholder="/usr/lib/jvm/java-21/bin/java" />
          <button class="btn btn-ghost" data-add-manual>${ctx.icon('plus')}添加</button>
        </div>
        ${
          items.some((item) => item.source === '手动添加')
            ? `<div class="mcp-manual-list">${items
                .filter((item) => item.source === '手动添加')
                .map(
                  (item) => `<div class="mcp-manual-row"><span>${esc(item.path)}</span><button class="btn btn-ghost btn-sm danger-text" data-remove-manual="${esc(
                    item.path
                  )}">${ctx.icon('trash')}移除</button></div>`
                )
                .join('')}</div>`
            : ''
        }
      </section>

      <section class="mcp-java-section">
        <div class="mcp-section-head">
          <div><h3>下载 Java</h3><p>从 Eclipse Adoptium 下载 JRE 并安装到面板私有目录。安装完成后可在上方选择。</p></div>
          <span class="type-pill muted">${esc(data.platform)}</span>
        </div>
        <div class="mcp-java-downloads">
          ${Object.entries(data.versions || {})
            .map(
              ([version, installed]) => `
            <button class="mcp-java-download ${installed ? 'is-installed' : ''}" data-download-java="${version}" ${
                installed ? 'disabled' : ''
              }>
              <span><strong>Java ${esc(version)}</strong><small>${
                installed ? '已安装' : '点击下载 JRE'
              }</small></span>
              ${ctx.icon(installed ? 'check' : 'download')}
            </button>`
            )
            .join('')}
        </div>
        <div class="mcp-job" data-job hidden></div>
      </section>
    `;
    bind();
  }

  function bind() {
    content.querySelectorAll('input[name="java-path"]').forEach((input) => {
      input.addEventListener('change', () => {
        content.querySelectorAll('.mcp-java-option').forEach((label) => {
          label.classList.toggle('is-selected', label.querySelector('input')?.checked);
        });
      });
    });
    content.querySelector('[data-save-java]')?.addEventListener('click', async (event) => {
      const button = event.currentTarget;
      const path = content.querySelector('input[name="java-path"]:checked')?.value || '';
      setLoading(ctx, button, true, '保存中…');
      try {
        const updated = await ctx.api.put(`${API}/admin/instance/settings`, {
          instance: instance.id,
          javaPath: path,
        });
        instance.javaPath = updated.javaPath;
        instance.javaEffective = updated.javaEffective;
        ctx.toast('Java 设置已保存', 'success');
        onChange?.(updated);
      } catch (error) {
        ctx.toast(error.message, 'error');
      } finally {
        setLoading(ctx, button, false);
      }
    });
    content.querySelector('[data-add-manual]')?.addEventListener('click', async (event) => {
      const input = content.querySelector('[data-manual-path]');
      const path = input.value.trim();
      if (!path) {
        ctx.toast('请填写 Java 路径', 'error');
        return;
      }
      setLoading(ctx, event.currentTarget, true, '检测中…');
      try {
        const item = await ctx.api.post(`${API}/admin/java/manual`, { path });
        ctx.toast(`已添加 ${javaName(item)}`, 'success');
        await load();
      } catch (error) {
        ctx.toast(error.message, 'error');
        setLoading(ctx, event.currentTarget, false);
      }
    });
    content.querySelectorAll('[data-remove-manual]').forEach((button) => {
      button.addEventListener('click', async () => {
        try {
          await ctx.api.del(`${API}/admin/java/manual?path=${encodeURIComponent(button.dataset.removeManual)}`);
          ctx.toast('已移除手动 Java 路径', 'success');
          await load();
        } catch (error) {
          ctx.toast(error.message, 'error');
        }
      });
    });
    content.querySelectorAll('[data-download-java]').forEach((button) => {
      button.addEventListener('click', async () => {
        if (button.disabled) return;
        const version = button.dataset.downloadJava;
        setLoading(ctx, button, true, '下载中…');
        try {
          const job = await ctx.api.post(`${API}/admin/java/download`, { version });
          showJob(job);
        } catch (error) {
          ctx.toast(error.message, 'error');
          setLoading(ctx, button, false);
        }
      });
    });
  }

  function showJob(initial) {
    const host = content.querySelector('[data-job]');
    if (!host) return;
    host.hidden = false;
    let job = initial;
    const renderJob = () => {
      const percent = job.total > 0 ? Math.min(100, Math.round((job.downloaded / job.total) * 100)) : 0;
      host.innerHTML = `
        <div class="mcp-job-head">
          <strong>Java ${esc(job.major)} · ${
            job.status === 'done' ? '安装完成' : job.status === 'error' ? '安装失败' : '正在安装'
          }</strong>
          <span>${esc(job.message || '')}</span>
        </div>
        <div class="mcp-progress ${job.status === 'error' ? 'is-error' : ''}">
          <i style="width:${job.status === 'done' ? 100 : percent}%"></i>
        </div>
        <div class="mcp-job-meta">
          <span>${formatBytes(job.downloaded || 0)} / ${job.total ? formatBytes(job.total) : '—'}</span>
          ${job.path ? `<code>${esc(job.path)}</code>` : ''}
        </div>
      `;
    };
    renderJob();
    clearInterval(timer);
    timer = setInterval(async () => {
      try {
        job = await ctx.api.get(`${API}/admin/java/job`, { id: job.id });
        renderJob();
        if (job.done) {
          clearInterval(timer);
          timer = null;
          if (job.status === 'done') {
            ctx.toast('Java 下载安装完成', 'success');
            await load();
          } else {
            ctx.toast(job.message || 'Java 安装失败', 'error');
          }
        }
      } catch (error) {
        clearInterval(timer);
        ctx.toast(error.message, 'error');
      }
    }, 1500);
  }

  await load();
  return () => {
    if (timer) clearInterval(timer);
  };
}
