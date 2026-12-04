const API = '/plugins/port-manager';

function ensureStyles(ctx) {
  if (document.getElementById('port-manager-style')) return;
  const link = document.createElement('link');
  link.id = 'port-manager-style';
  link.rel = 'stylesheet';
  const version = encodeURIComponent(ctx?.plugin?.version || '1.0.2');
  link.href = `/plugin-assets/port-manager/port-manager.css?v=${version}`;
  document.head.append(link);
}

function esc(value) {
  return String(value ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function protoBadges(row) {
  return (row.protocols || [])
    .map((proto) => `<span class="pm-proto pm-proto-${proto}">${proto.toUpperCase()}</span>`)
    .join('');
}

function listenerBadge(row) {
  if (!row.listening) {
    return '<span class="pm-state pm-state-idle"><span></span>未监听</span>';
  }
  if (row.scope === 'local') {
    return '<span class="pm-state pm-state-local"><span></span>仅本机</span>';
  }
  return '<span class="pm-state pm-state-online"><span></span>监听中</span>';
}

function firewallText(info) {
  if (!info) return '';
  if (info.tool === 'firewalld') return 'firewalld 已启用';
  if (info.tool === 'ufw') return 'ufw 已启用';
  return '主机防火墙未启用';
}

export async function mount(root, ctx) {
  ensureStyles(ctx);
  const { api, icon, toast, confirm } = ctx;
  let state = { data: null, loading: false, disposed: false };
  let timer = null;

  root.innerHTML = `<section class="pm-page">${ctx.ui.loadingBlock('正在读取端口列表…')}</section>`;

  async function load(silent = false) {
    if (state.loading || state.disposed) return;
    state.loading = true;
    if (!silent) root.querySelector('[data-pm-body]')?.classList.add('is-loading');
    try {
      const data = await api.get(`${API}/admin/ports`);
      if (state.disposed) return;
      state.data = data;
      render();
    } catch (error) {
      if (state.disposed) return;
      root.innerHTML = `
        <section class="pm-page">
          <div class="empty-state">
            <span class="empty-icon">${icon('server')}</span>
            <h3>端口数据读取失败</h3>
            <p>${esc(error.message)}</p>
            <button class="btn btn-primary" data-action="retry">重新加载</button>
          </div>
        </section>`;
      root.querySelector('[data-action="retry"]')?.addEventListener('click', () => load());
    } finally {
      state.loading = false;
    }
  }

  function groupItems(items) {
    const groups = [];
    for (const item of [...items].sort((a, b) => a.port - b.port)) {
      const signature = JSON.stringify([
        item.registered,
        (item.protocols || []).slice().sort().join(','),
        item.remark || '',
        Boolean(item.minecraft),
        item.enabled !== false,
        Boolean(item.listening),
        item.scope || '',
      ]);
      const last = groups[groups.length - 1];
      if (last && item.port === last.end + 1 && signature === last.signature) {
        last.end = item.port;
        last.ports.push(item);
      } else {
        groups.push({
          ...item,
          start: item.port,
          end: item.port,
          ports: [item],
          signature,
        });
      }
    }
    return groups;
  }

  function render() {
    const data = state.data || {};
    const summary = data.summary || {};
    const firewall = data.firewall || {};
    const items = data.items || [];
    const groups = groupItems(items);
    state.groups = groups;
    const systemOnly = items.filter((item) => !item.registered && item.listening);

    root.innerHTML = `
      <section class="pm-page">
        <header class="admin-page-head">
          <div>
            <p class="eyebrow">PORT REGISTRY</p>
            <h2>端口管理</h2>
            <p>登记服务器开放端口；只有勾选“可用于 MC”的端口，才会被 Minecraft 服务器面板自动分配。</p>
          </div>
          <div class="admin-head-actions">
            <button class="btn btn-ghost" data-action="refresh">${icon('refresh')}刷新</button>
            <button class="btn btn-primary" data-action="add">${icon('plus')}开放端口</button>
          </div>
        </header>

        <div class="pm-stats">
          <article class="pm-stat"><span class="pm-stat-icon">${icon('server')}</span><div><strong>${summary.registered ?? 0}</strong><span>已登记端口</span></div></article>
          <article class="pm-stat"><span class="pm-stat-icon is-gold">${icon('star')}</span><div><strong>${summary.minecraft ?? 0}</strong><span>可用于 MC</span></div></article>
          <article class="pm-stat"><span class="pm-stat-icon is-green">${icon('eye')}</span><div><strong>${summary.listening ?? 0}</strong><span>对外监听中</span></div></article>
          <article class="pm-stat"><span class="pm-stat-icon is-muted">${icon('layers')}</span><div><strong>${summary.system ?? 0}</strong><span>系统监听总数</span></div></article>
        </div>

        <div class="pm-firewall ${firewall.active ? 'is-active' : ''}">
          ${icon(firewall.active ? 'shield' : 'moon')}
          <div>
            <strong>${esc(firewallText(firewall))}</strong>
            <span>${esc(firewall.message || '')}</span>
          </div>
          ${firewall.active ? `<button class="btn btn-ghost btn-sm" data-action="sync-firewall">${icon('refresh')}同步规则</button>` : ''}
        </div>

        <section class="panel table-panel">
          <div class="panel-head">
            <div>
              <p class="eyebrow">OPEN PORTS</p>
              <h3>端口列表</h3>
            </div>
            <span class="type-pill muted">${items.length} 个端口</span>
          </div>
          <div data-pm-body class="pm-table-wrap">
            ${
              items.length
                ? `<table class="data-table pm-table">
                    <thead>
                      <tr>
                        <th>端口</th>
                        <th>协议</th>
                        <th>系统状态</th>
                        <th>备注</th>
                        <th>MC 标记</th>
                        <th>登记状态</th>
                        <th class="table-actions-col">操作</th>
                      </tr>
                    </thead>
                    <tbody>
                      ${groups.map(rowHtml).join('')}
                    </tbody>
                  </table>`
                : `<div class="empty-state compact"><span class="empty-icon">${icon('server')}</span><p>还没有端口记录，点击右上角“开放端口”开始。</p></div>`
            }
          </div>
        </section>

        ${
          systemOnly.length
            ? `<section class="panel pm-system-panel">
                <div class="panel-head">
                  <div><p class="eyebrow">SYSTEM LISTENERS</p><h3>系统正在监听但尚未登记</h3></div>
                  <span class="type-pill muted">${systemOnly.length} 个</span>
                </div>
                <p class="panel-lead">这些端口来自 /proc/net，可能属于 Nginx、SSH 或其他服务。登记后可以添加备注并纳入端口分配。</p>
                <div class="pm-system-chips">
                  ${systemOnly
                    .map(
                      (item) => `<button class="pm-system-chip" data-action="register-system" data-port="${item.port}" title="登记端口 ${item.port}">
                        <strong>${item.port}</strong><span>${(item.protocols || []).join('/').toUpperCase()}</span>${icon('plus')}
                      </button>`
                    )
                    .join('')}
                </div>
              </section>`
            : ''
        }
      </section>
    `;
  }

  function rowHtml(row) {
    const label = row.start === row.end ? String(row.start) : `${row.start}/${row.end}`;
    return `
      <tr class="${row.registered ? '' : 'is-system'}" data-start="${row.start}" data-end="${row.end}">
        <td data-label="端口"><span class="pm-range"><code class="pm-port">${label}</code>${
          row.ports.length > 1 ? `<small>${row.ports.length} 个</small>` : ''
        }</span></td>
        <td data-label="协议"><div class="pm-protos">${protoBadges(row)}</div></td>
        <td data-label="系统状态">${listenerBadge(row)}</td>
        <td data-label="备注"><span class="pm-remark ${row.remark ? '' : 'is-empty'}">${esc(row.remark || '—')}</span></td>
        <td data-label="MC 标记">${
          row.minecraft
            ? `<span class="pm-mc-flag">${icon('check')}可用</span>`
            : '<span class="pm-mc-none">—</span>'
        }</td>
        <td data-label="登记状态">${
          row.registered
            ? `<span class="type-pill muted">${row.enabled === false ? '已停用' : '已登记'}</span>`
            : `<span class="type-pill muted">系统端口</span>`
        }</td>
        <td data-label="操作" class="table-actions">
          ${
            row.registered
              ? `<button class="btn btn-ghost btn-sm" data-action="edit" data-start="${row.start}" data-end="${row.end}">${icon('edit')}备注</button>
                 <button class="btn btn-ghost btn-sm danger-text" data-action="delete" data-start="${row.start}" data-end="${row.end}">${icon('trash')}删除</button>`
              : `<button class="btn btn-ghost btn-sm" data-action="register-system" data-start="${row.start}" data-end="${row.end}">${icon('plus')}登记</button>`
          }
        </td>
      </tr>`;
  }

  function addDialog(prefill = {}) {
    const content = document.createElement('div');
    content.innerHTML = `
      <form class="form-stack pm-form" data-port-form>
        <div class="pm-form-note">${icon('server')}<span>可以一次开放一段连续端口。例如起止都填 25565 表示只开放一个端口，填 25565–25567 表示三个端口。</span></div>
        <div class="form-grid two">
          <label class="field"><span>起始端口</span><input name="start" type="number" min="1" max="65535" required value="${esc(prefill.start || prefill.port || '')}" placeholder="25565" /></label>
          <label class="field"><span>结束端口</span><input name="end" type="number" min="1" max="65535" required value="${esc(prefill.end || prefill.port || '')}" placeholder="25565" /></label>
        </div>
        <div class="pm-checks">
          <label class="pm-check"><input type="checkbox" name="tcp" ${prefill.tcp === false ? '' : 'checked'} /><span><strong>TCP</strong><small>游戏、网页、SSH 等</small></span></label>
          <label class="pm-check"><input type="checkbox" name="udp" ${prefill.udp ? 'checked' : ''} /><span><strong>UDP</strong><small>语音、查询与部分游戏</small></span></label>
        </div>
        <label class="field"><span>备注</span><input name="remark" maxlength="200" placeholder="例如：MC 生存服主端口 / SFTP 网关" /></label>
        <label class="pm-switch-row">
          <span><strong>可用于 Minecraft 服务器</strong><small>只有勾选的端口会被服务器面板自动分配给实例</small></span>
          <input type="checkbox" name="minecraft" ${prefill.minecraft === false ? '' : 'checked'} />
          <i></i>
        </label>
        <p class="field-hint">一次最多处理 256 个连续端口。若系统检测到 firewalld/ufw，会尝试同步开放规则；云安全组仍需在云控制台放行。</p>
      </form>`;
    const modal = ctx.ui.openModal({
      title: prefill.port ? `登记端口 ${prefill.port}` : '开放端口',
      content,
      size: 'md',
      actions: [
        { label: '取消', className: 'btn-ghost' },
        {
          label: '开放端口',
          className: 'btn-primary',
          onClick: async ({ close, button }) => {
            const form = content.querySelector('form');
            if (!form.reportValidity()) return false;
            const tcp = form.elements.tcp.checked;
            const udp = form.elements.udp.checked;
            if (!tcp && !udp) {
              toast('至少选择 TCP 或 UDP', 'error');
              return false;
            }
            const payload = {
              start: Number(form.elements.start.value),
              end: Number(form.elements.end.value),
              tcp,
              udp,
              remark: form.elements.remark.value.trim(),
              minecraft: form.elements.minecraft.checked,
            };
            ctx.ui.setButtonLoading(button, true, '处理中…');
            try {
              const result = await api.post(`${API}/admin/ports`, payload);
              toast(`已登记 ${result.added} 个端口`, 'success');
              if (result.warnings?.length) {
                setTimeout(() => toast(result.warnings[0], 'error', 6000), 300);
              }
              close();
              await load(true);
            } catch (error) {
              ctx.ui.setButtonLoading(button, false);
              toast(error.message, 'error');
              return false;
            }
            return true;
          },
        },
      ],
    });
    setTimeout(() => content.querySelector('input[name="start"]')?.focus(), 40);
    return modal;
  }

  function editDialog(row) {
    const label = row.start === row.end ? String(row.start) : `${row.start}/${row.end}`;
    const content = document.createElement('div');
    content.innerHTML = `
      <form class="form-stack pm-form" data-port-form>
        <div class="pm-edit-port"><strong>${label}</strong><span>${(row.protocols || []).join(' / ').toUpperCase()}${
          row.ports.length > 1 ? ` · ${row.ports.length} 个端口` : ''
        }</span></div>
        <label class="field"><span>备注</span><input name="remark" maxlength="200" value="${esc(row.remark || '')}" placeholder="给这个端口写一个用途说明" /></label>
        <label class="pm-switch-row">
          <span><strong>可用于 Minecraft 服务器</strong><small>取消后，新建实例将不再自动分配这个端口</small></span>
          <input type="checkbox" name="minecraft" ${row.minecraft ? 'checked' : ''} />
          <i></i>
        </label>
        <label class="pm-switch-row">
          <span><strong>启用登记</strong><small>停用只影响分配，不会停止系统监听</small></span>
          <input type="checkbox" name="enabled" ${row.enabled === false ? '' : 'checked'} />
          <i></i>
        </label>
        <p class="field-hint">端口协议由系统/开放时决定；如需调整协议，请删除后重新开放。端口监听状态：${row.listening ? '正在监听' : '当前未监听'}。</p>
      </form>`;
    ctx.ui.openModal({
      title: `编辑端口 ${label}`,
      content,
      size: 'sm',
      actions: [
        { label: '取消', className: 'btn-ghost' },
        {
          label: '保存',
          className: 'btn-primary',
          onClick: async ({ close, button }) => {
            const form = content.querySelector('form');
            ctx.ui.setButtonLoading(button, true, '保存中…');
            try {
              await api.put(`${API}/admin/ports`, {
                ports: row.ports.map((item) => item.port),
                remark: form.elements.remark.value.trim(),
                minecraft: form.elements.minecraft.checked,
                enabled: form.elements.enabled.checked,
              });
              toast('端口设置已保存', 'success');
              close();
              await load(true);
            } catch (error) {
              ctx.ui.setButtonLoading(button, false);
              toast(error.message, 'error');
              return false;
            }
            return true;
          },
        },
      ],
    });
  }

  async function removePort(row) {
    const label = row.start === row.end ? String(row.start) : `${row.start}/${row.end}`;
    const confirmed = await confirm({
      title: '删除端口登记',
      message: `删除端口 ${
        row.ports.length > 1 ? `${label}（共 ${row.ports.length} 个）` : label
      } 的备注和登记后，它们不会再被 Minecraft 面板分配。系统正在监听的端口不会因此停止。`,
      confirmText: '删除登记',
      danger: true,
    });
    if (!confirmed) return;
    try {
      const query =
        row.start === row.end
          ? `port=${row.start}`
          : `start=${row.start}&end=${row.end}`;
      const result = await api.del(`${API}/admin/ports?${query}`);
      toast('端口登记已删除', 'success');
      if (result.warnings?.length) toast(result.warnings[0], 'error', 6000);
      await load(true);
    } catch (error) {
      toast(error.message, 'error');
    }
  }

  async function syncFirewall() {
    try {
      const result = await api.post(`${API}/admin/ports/firewall`, {});
      if (result.warnings?.length) toast(result.warnings[0], 'error', 6000);
      else toast('防火墙规则已同步', 'success');
      await load(true);
    } catch (error) {
      toast(error.message, 'error');
    }
  }

  async function onClick(event) {
    const button = event.target.closest('[data-action]');
    if (!button) return;
    const action = button.dataset.action;
    const port = Number(button.dataset.port || 0);
    const start = Number(button.dataset.start || port || 0);
    const end = Number(button.dataset.end || start || 0);
    const group = (state.groups || []).find((item) => item.start === start && item.end === end);
    const row =
      group || (state.data?.items || []).find((item) => item.port === (port || start));
    if (action === 'refresh') return load();
    if (action === 'add') return addDialog();
    if (action === 'sync-firewall') return syncFirewall();
    if (action === 'register-system') {
      const source = group || row;
      return addDialog({
        start: button.dataset.start ? start : port,
        end: button.dataset.end ? end : port,
        tcp: source?.protocols?.includes('tcp') ?? true,
        udp: source?.protocols?.includes('udp') ?? false,
        minecraft: false,
      });
    }
    if (!row) return;
    if (action === 'edit') return editDialog(row);
    if (action === 'delete') return removePort(row);
  }

  root.addEventListener('click', onClick);
  await load();
  timer = setInterval(() => {
    if (document.hidden) return;
    load(true);
  }, 20000);

  return () => {
    state.disposed = true;
    if (timer) clearInterval(timer);
    root.removeEventListener('click', onClick);
  };
}
