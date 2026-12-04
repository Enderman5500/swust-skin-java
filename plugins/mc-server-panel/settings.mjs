import { API, esc, formatDateTime, setLoading } from './util.mjs';

export async function openInstanceSettings(ctx, instance, detail, onChange, container = null) {
  const content = document.createElement('div');
  content.className = 'mcp-settings';
  let ports = detail.availablePorts || [];
  let current = instance;
  let runtime = detail.runtime || current.runtime || {};
  const modal = container ? null : ctx.ui.openModal({
    title: `实例设置 · ${instance.name}`,
    content,
    size: 'lg',
    actions: [{ label: '关闭', className: 'btn-ghost' }],
  });

  function render() {
    const running = Boolean(runtime.running);
    const rows = normalizeRows();
    content.innerHTML = `
      <section class="mcp-settings-section">
        <div class="mcp-section-head">
          <div><p class="eyebrow">BASIC</p><h3>基础设置</h3><p>启动命令中的 java 会在启动时替换为所选 Java，CPU 核心数与最大内存会应用到进程。</p></div>
        </div>
        <form class="form-stack" data-basic-form>
          <div class="form-grid two">
            <label class="field"><span>实例名称</span><input name="name" maxlength="64" required value="${esc(current.name)}" /></label>
            <label class="field"><span>自动分配的主端口</span><input value="${current.port}" disabled /></label>
          </div>
          <label class="field"><span>启动命令</span>
            <textarea name="startup" rows="3" spellcheck="false">${esc(current.startup)}</textarea>
          </label>
          <div class="form-grid two">
            <label class="field"><span>CPU 计算核心数</span><input name="cpuCores" type="number" min="1" max="256" required value="${current.cpuCores}" /></label>
            <label class="field"><span>最大内存（MB）</span><input name="maxMemoryMb" type="number" min="256" max="65536" step="1" required value="${current.maxMemoryMb}" /></label>
          </div>
          <p class="field-hint">最大内存会覆盖启动命令中的 -Xmx；CPU 核心数在 Linux 上通过 taskset 绑定。运行中的实例在下次启动时生效。</p>
          <div><button class="btn btn-primary" type="submit" data-save-basic>${ctx.icon('check')}保存基础设置</button></div>
        </form>
      </section>

      <section class="mcp-settings-section">
          <div class="mcp-section-head">
          <div><p class="eyebrow">PORTS</p><h3>端口设置</h3><p>主端口固定使用 TCP 并写入 server.properties；附加端口可以单独选择同一端口的 TCP 或 UDP。</p></div>
          ${running ? '<span class="status-pill online"><span class="status-dot"></span>运行中不可改</span>' : ''}
        </div>
        <form class="form-stack mcp-port-form" data-port-form>
          <div class="mcp-port-main">
            <label class="field"><span>主端口</span>
              <select name="port" ${running ? 'disabled' : ''}>${mainPortOptions()}</select>
            </label>
            <label class="field"><span>协议</span>
              <select disabled><option>TCP（Java 主端口固定）</option></select>
            </label>
          </div>
          <div class="mcp-port-hint">${running ? '停止实例后可修改端口' : '保存后会自动更新 server.properties'}</div>
          <div class="mcp-extra-ports">
            <div class="mcp-extra-head"><span>附加端口</span><button class="btn btn-ghost btn-sm" type="button" data-add-extra ${
              running || rows.length >= 16 ? 'disabled' : ''
            }>${ctx.icon('plus')}添加端口</button></div>
            <div data-extra-list>
              ${
                rows.length
                  ? rows
                      .map((binding, index) => {
                        const key = bindingKey(binding.port, binding.protocol);
                        const excluded = new Set([
                          primaryBindingKey(),
                          ...rows
                            .map((row) => bindingKey(row.port, row.protocol))
                            .filter((value) => value !== key),
                        ]);
                        return extraRowHtml(binding, index, excluded, running);
                      })
                      .join('')
                  : '<p class="field-hint">没有附加端口。需要 RCON、查询或插件通信时再添加。</p>'
              }
            </div>
          </div>
          <p class="field-hint">附加端口按“端口 + 协议”独立占用：同一端口的 TCP 和 UDP 可以分别分配给不同用途。附加端口不会自动写入 server.properties。</p>
          <div><button class="btn btn-primary" type="submit" data-save-ports ${running ? 'disabled' : ''}>${ctx.icon('check')}保存端口</button></div>
        </form>
      </section>

      <section class="mcp-settings-section">
        <div class="mcp-section-head">
          <div><p class="eyebrow">DOMAIN</p><h3>域名设置</h3><p>仅可绑定一个域名或 IP，用于展示与解析检查。</p></div>
        </div>
        <form class="form-stack" data-domain-form>
          <div class="mcp-inline-form">
            <input class="mcp-text-input" name="domain" maxlength="253" value="${esc(current.domain)}" placeholder="play.example.com 或 192.0.2.10" />
            <button class="btn btn-ghost" type="button" data-check-domain>${ctx.icon('search')}检查解析</button>
            <button class="btn btn-primary" type="submit">${ctx.icon('check')}保存域名</button>
          </div>
          <div class="mcp-domain-result" data-domain-result hidden></div>
          <p class="field-hint">DNS 检查只判断域名是否能解析到地址，不会修改 DNS 记录。</p>
        </form>
      </section>
    `;
    bind();
  }

  function normalizeRows() {
    return (current.extraPorts || [])
      .map((item) => {
        if (item && typeof item === 'object') {
          return { port: Number(item.port), protocol: String(item.protocol || 'tcp').toLowerCase() };
        }
        return { port: Number(item), protocol: 'tcp' };
      })
      .filter((item) => item.port > 0 && (item.protocol === 'tcp' || item.protocol === 'udp'));
  }

  function bindingKey(port, protocol) {
    return `${port}:${protocol}`;
  }

  function primaryBindingKey() {
    return bindingKey(current.port, 'tcp');
  }

  function portLabel(item) {
    return `${item.port}${item.remark ? ` · ${esc(item.remark)}` : ''}${item.usedByCurrent ? ' · 当前' : ''}`;
  }

  function mainPortOptions() {
    const values = new Map();
    for (const item of ports) {
      const protocol = String(item.protocol || 'tcp').toLowerCase();
      if (protocol !== 'tcp') continue;
      if (!item.available && !item.usedByCurrent && item.port !== current.port) continue;
      values.set(item.port, item);
    }
    if (!values.has(current.port)) {
      values.set(current.port, {
        port: current.port,
        remark: '当前主端口',
        usedByCurrent: true,
      });
    }
    return [...values.values()]
      .sort((a, b) => a.port - b.port)
      .map(
        (item) =>
          `<option value="${item.port}" ${item.port === current.port ? 'selected' : ''}>${portLabel(
            item
          )}</option>`
      )
      .join('');
  }

  function portChoices(excludedKeys, selectedPort) {
    const values = new Map();
    for (const item of ports) {
      const protocol = String(item.protocol || 'tcp').toLowerCase();
      const key = bindingKey(item.port, protocol);
      if (excludedKeys.has(key)) continue;
      if (!item.available && !item.usedByCurrent && item.port !== selectedPort) continue;
      const existing = values.get(item.port);
      if (existing) {
        existing.usedByCurrent = existing.usedByCurrent || Boolean(item.usedByCurrent);
        if (!existing.remark && item.remark) existing.remark = item.remark;
      } else {
        values.set(item.port, {
          port: item.port,
          remark: item.remark,
          usedByCurrent: Boolean(item.usedByCurrent),
        });
      }
    }
    if (selectedPort && !values.has(selectedPort)) {
      values.set(selectedPort, { port: selectedPort, remark: '当前附加端口', usedByCurrent: true });
    }
    return [...values.values()].sort((a, b) => a.port - b.port);
  }

  function protocolChoices(port, excludedKeys, selectedProtocol) {
    const values = new Set();
    for (const item of ports) {
      if (item.port !== port) continue;
      const protocol = String(item.protocol || 'tcp').toLowerCase();
      const key = bindingKey(item.port, protocol);
      if (excludedKeys.has(key)) continue;
      if (!item.available && !item.usedByCurrent && protocol !== selectedProtocol) continue;
      values.add(protocol);
    }
    if (selectedProtocol) values.add(selectedProtocol);
    return [...values].sort((a, b) => (a === 'tcp' ? 0 : 1) - (b === 'tcp' ? 0 : 1));
  }

  function extraRowHtml(binding, index, excludedKeys, running) {
    const portsForRow = portChoices(excludedKeys, binding?.port);
    const protocols = binding
      ? protocolChoices(binding.port, excludedKeys, binding.protocol)
      : [];
    return `
      <div class="mcp-extra-row" data-extra-row>
        <label class="field"><span>端口</span>
          <select data-extra-port="${index}" ${running ? 'disabled' : ''}>
            ${!binding ? '<option value="">选择端口</option>' : ''}
            ${portsForRow
              .map(
                (item) =>
                  `<option value="${item.port}" ${item.port === binding?.port ? 'selected' : ''}>${portLabel(
                    item
                  )}</option>`
              )
              .join('')}
          </select>
        </label>
        <label class="field"><span>协议</span>
          <select data-extra-protocol="${index}" ${running || !binding ? 'disabled' : ''}>
            ${
              protocols.length
                ? protocols
                    .map(
                      (protocol) =>
                        `<option value="${protocol}" ${
                          protocol === binding?.protocol ? 'selected' : ''
                        }>${protocol.toUpperCase()}</option>`
                    )
                    .join('')
                : '<option value="">先选择端口</option>'
            }
          </select>
        </label>
        <button class="btn btn-ghost btn-sm danger-text mcp-extra-remove" type="button" data-remove-extra="${index}" ${
          running ? 'disabled' : ''
        }>${ctx.icon('close')}移除</button>
      </div>`;
  }

  function currentRowKeys(exceptRow = null) {
    return [...content.querySelectorAll('[data-extra-row]')]
      .filter((row) => row !== exceptRow)
      .map((row) => {
        const port = Number(row.querySelector('[data-extra-port]')?.value || 0);
        const protocol = row.querySelector('[data-extra-protocol]')?.value || 'tcp';
        return port ? bindingKey(port, protocol) : '';
      })
      .filter(Boolean);
  }

  function refreshProtocolSelect(row) {
    const port = Number(row.querySelector('[data-extra-port]')?.value || 0);
    const select = row.querySelector('[data-extra-protocol]');
    if (!select) return;
    if (!port) {
      select.disabled = true;
      select.innerHTML = '<option value="">先选择端口</option>';
      return;
    }
    const excluded = new Set([primaryBindingKey(), ...currentRowKeys(row)]);
    const previous = select.value;
    const protocols = protocolChoices(port, excluded, previous);
    select.disabled = runtime.running || protocols.length === 0;
    select.innerHTML = protocols.length
      ? protocols
          .map(
            (protocol) =>
              `<option value="${protocol}" ${protocol === previous ? 'selected' : ''}>${protocol.toUpperCase()}</option>`
          )
          .join('')
      : '<option value="">该端口没有可用协议</option>';
  }

  function ensureExtraHint() {
    const list = content.querySelector('[data-extra-list]');
    if (!list) return;
    if (list.querySelector('.mcp-extra-row')) {
      list.querySelector('.field-hint')?.remove();
      return;
    }
    if (!list.querySelector('.field-hint')) {
      list.insertAdjacentHTML(
        'beforeend',
        '<p class="field-hint">没有附加端口。需要 RCON、查询或插件通信时再添加。</p>'
      );
    }
  }

  function bind() {
    content.querySelector('[data-basic-form]')?.addEventListener('submit', async (event) => {
      event.preventDefault();
      const form = event.currentTarget;
      const button = form.querySelector('[data-save-basic]');
      setLoading(ctx, button, true, '保存中…');
      try {
        const updated = await ctx.api.put(`${API}/admin/instance/settings`, {
          instance: current.id,
          name: form.elements.name.value.trim(),
          startup: form.elements.startup.value.trim(),
          cpuCores: Number(form.elements.cpuCores.value),
          maxMemoryMb: Number(form.elements.maxMemoryMb.value),
        });
        current = { ...current, ...updated };
        runtime = updated.runtime || runtime;
        ctx.toast('基础设置已保存', 'success');
        onChange?.(updated);
        render();
      } catch (error) {
        ctx.toast(error.message, 'error');
        setLoading(ctx, button, false);
      }
    });

    content.querySelector('[data-port-form]')?.addEventListener('submit', async (event) => {
      event.preventDefault();
      if (runtime.running) return;
      const form = event.currentTarget;
      const button = form.querySelector('[data-save-ports]');
      const port = Number(form.querySelector('select[name="port"]').value);
      const seen = new Set();
      const extraPorts = [...form.querySelectorAll('[data-extra-row]')]
        .map((row) => {
          const binding = {
            port: Number(row.querySelector('[data-extra-port]')?.value || 0),
            protocol: row.querySelector('[data-extra-protocol]')?.value || 'tcp',
          };
          const key = bindingKey(binding.port, binding.protocol);
          if (!binding.port || seen.has(key)) return null;
          seen.add(key);
          return binding;
        })
        .filter(Boolean);
      setLoading(ctx, button, true, '保存中…');
      try {
        const updated = await ctx.api.put(`${API}/admin/instance/ports`, {
          instance: current.id,
          port,
          extraPorts,
        });
        current = { ...current, ...updated };
        runtime = updated.runtime || runtime;
        ports = updated.availablePorts || ports;
        ctx.toast('端口设置已保存，server.properties 已同步', 'success');
        onChange?.(updated);
        render();
      } catch (error) {
        ctx.toast(error.message, 'error');
        setLoading(ctx, button, false);
      }
    });

    content.querySelectorAll('[data-extra-row]').forEach((row) => {
      row.querySelector('[data-extra-port]')?.addEventListener('change', () => refreshProtocolSelect(row));
      row.querySelector('[data-remove-extra]')?.addEventListener('click', () => {
        if (runtime.running) return;
        row.remove();
        ensureExtraHint();
      });
    });

    content.querySelector('[data-add-extra]')?.addEventListener('click', () => {
      if (runtime.running) return;
      const count = content.querySelectorAll('[data-extra-row]').length;
      if (count >= 16) {
        ctx.toast('附加端口最多 16 个', 'error');
        return;
      }
      const excluded = new Set([primaryBindingKey(), ...currentRowKeys()]);
      if (!portChoices(excluded, null).length) {
        ctx.toast('没有其他可用的端口协议组合', 'error');
        return;
      }
      const list = content.querySelector('[data-extra-list]');
      list?.querySelector('.field-hint')?.remove();
      const wrapper = document.createElement('div');
      wrapper.innerHTML = extraRowHtml(null, count, excluded, Boolean(runtime.running)).trim();
      const row = wrapper.firstElementChild;
      list?.append(row);
      row.querySelector('[data-extra-port]')?.addEventListener('change', () => refreshProtocolSelect(row));
      row.querySelector('[data-remove-extra]')?.addEventListener('click', () => {
        if (runtime.running) return;
        row.remove();
        ensureExtraHint();
      });
    });

    content.querySelector('[data-check-domain]')?.addEventListener('click', async (event) => {
      const input = content.querySelector('[data-domain-form] input[name="domain"]');
      const result = content.querySelector('[data-domain-result]');
      setLoading(ctx, event.currentTarget, true, '检查中…');
      try {
        const checked = await ctx.api.get(`${API}/admin/instance/domain/check`, {
          instance: current.id,
          domain: input.value.trim(),
        });
        result.hidden = false;
        result.className = `mcp-domain-result ${checked.ok ? 'is-ok' : 'is-error'}`;
        result.innerHTML = `
          ${ctx.icon(checked.ok ? 'check' : 'close')}
          <div><strong>${esc(checked.message)}</strong>${
            checked.addresses?.length
              ? `<span>${checked.addresses.map((address) => `<code>${esc(address)}</code>`).join('')}</span>`
              : ''
          }</div>`;
      } catch (error) {
        ctx.toast(error.message, 'error');
      } finally {
        setLoading(ctx, event.currentTarget, false);
      }
    });

    content.querySelector('[data-domain-form]')?.addEventListener('submit', async (event) => {
      event.preventDefault();
      const form = event.currentTarget;
      const button = form.querySelector('button[type="submit"]');
      setLoading(ctx, button, true, '保存中…');
      try {
        const updated = await ctx.api.put(`${API}/admin/instance/domain`, {
          instance: current.id,
          domain: form.elements.domain.value.trim(),
        });
        current = { ...current, domain: updated.domain };
        const result = content.querySelector('[data-domain-result]');
        if (result) {
          result.hidden = false;
          result.className = `mcp-domain-result ${updated.check?.ok ? 'is-ok' : 'is-error'}`;
          result.innerHTML = `${ctx.icon(updated.check?.ok ? 'check' : 'close')}<div><strong>${esc(
            updated.check?.message || '域名已保存'
          )}</strong>${
            updated.check?.addresses?.length
              ? `<span>${updated.check.addresses.map((address) => `<code>${esc(address)}</code>`).join('')}</span>`
              : ''
          }</div>`;
        }
        ctx.toast('域名设置已保存', 'success');
        onChange?.(updated.instance || current);
      } catch (error) {
        ctx.toast(error.message, 'error');
        setLoading(ctx, button, false);
      }
    });
  }

  if (container) container.append(content);
  render();
  return modal;
}
