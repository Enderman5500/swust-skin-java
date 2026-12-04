import { API, esc, setLoading } from './util.mjs';

const COLORS = [
  ['0', '#000000', '黑色'],
  ['1', '#0000aa', '深蓝'],
  ['2', '#00aa00', '深绿'],
  ['3', '#00aaaa', '深青'],
  ['4', '#aa0000', '深红'],
  ['5', '#aa00aa', '紫色'],
  ['6', '#ffaa00', '金色'],
  ['7', '#aaaaaa', '灰色'],
  ['8', '#555555', '深灰'],
  ['9', '#5555ff', '蓝色'],
  ['a', '#55ff55', '绿色'],
  ['b', '#55ffff', '青色'],
  ['c', '#ff5555', '红色'],
  ['d', '#ff55ff', '粉色'],
  ['e', '#ffff55', '黄色'],
  ['f', '#ffffff', '白色'],
];

const FORMATS = [
  ['l', '粗体', 'B'],
  ['o', '斜体', 'I'],
  ['n', '下划线', 'U'],
  ['m', '删除线', 'S'],
  ['k', '乱码', 'K'],
  ['r', '重置', 'R'],
];

export async function openConfig(ctx, instance, onChange, container = null) {
  if (container) container.innerHTML = ctx.ui.loadingBlock('正在读取服务器配置…');
  let data;
  try {
    data = await ctx.api.get(`${API}/admin/config`, { instance: instance.id });
  } catch (error) {
    if (container) {
      container.innerHTML = `<div class="empty-state compact"><p>${esc(error.message)}</p></div>`;
    } else {
      ctx.toast(error.message, 'error');
    }
    return;
  }
  const content = document.createElement('div');
  content.className = 'mcp-config';
  if (container) {
    container.innerHTML = '';
    container.append(content);
  }

  async function saveConfig(button) {
    if (!data.exists) {
      ctx.toast('请先创建配置文件', 'error');
      return false;
    }
    setLoading(ctx, button, true, '保存中…');
    try {
      const values = collectValues();
      data = await ctx.api.put(`${API}/admin/config`, { instance: instance.id, values });
      ctx.toast('服务器配置已保存', 'success');
      render();
      onChange?.(data);
      return true;
    } catch (error) {
      ctx.toast(error.message, 'error');
      return false;
    } finally {
      setLoading(ctx, button, false);
    }
  }

  const modal = container ? null : ctx.ui.openModal({
    title: `服务器配置 · ${instance.name}`,
    content,
    size: 'lg',
    actions: [
      { label: '取消', className: 'btn-ghost' },
      {
        label: '保存配置',
        className: 'btn-primary',
        onClick: ({ button }) => saveConfig(button),
      },
    ],
  });

  function collectValues() {
    const values = {};
    content.querySelectorAll('[data-config-key]').forEach((input) => {
      const key = input.dataset.configKey;
      if (!key || input.disabled) return;
      if (input.type === 'checkbox') values[key] = input.checked ? 'true' : 'false';
      else values[key] = input.value;
    });
    return values;
  }

  function render() {
    if (!data.exists) {
      content.innerHTML = `
        <div class="mcp-config-empty">
          <span class="empty-icon">${ctx.icon('settings')}</span>
          <h3>还没有 server.properties</h3>
          <p>创建一份带常用说明的默认配置后，服务器启动时会使用这里的设置。端口会被强制写为 <code>${instance.port}</code>，不能从面板修改。</p>
          <button class="btn btn-primary" data-create-config>${ctx.icon('plus')}创建默认配置</button>
        </div>`;
      content.querySelector('[data-create-config]')?.addEventListener('click', async (event) => {
        setLoading(ctx, event.currentTarget, true, '创建中…');
        try {
          data = await ctx.api.post(`${API}/admin/config/create`, { instance: instance.id });
          ctx.toast('配置文件已创建', 'success');
          render();
          onChange?.(data);
        } catch (error) {
          ctx.toast(error.message, 'error');
          setLoading(ctx, event.currentTarget, false);
        }
      });
      return;
    }

    const properties = data.properties || [];
    const common = properties.filter((item) => item.common);
    const groups = new Map();
    for (const item of properties) {
      if (item.common) continue;
      if (!groups.has(item.group)) groups.set(item.group, []);
      groups.get(item.group).push(item);
    }
    content.innerHTML = `
      <div class="mcp-config-banner">
        ${ctx.icon('shield')}
        <div>
          <strong>端口由实例统一管理</strong>
          <span>server-port 已固定为 ${instance.port}，保存、编辑或上传配置文件时都会自动纠正。</span>
        </div>
      </div>
      <section class="mcp-config-group is-common">
        <header><div><p class="eyebrow">FREQUENTLY USED</p><h3>常用设置</h3></div><span>${common.length} 项</span></header>
        <div class="mcp-config-list">${common.map((item) => propertyHtml(item)).join('')}</div>
      </section>
      ${[...groups.entries()]
        .map(
          ([group, items]) => `
        <section class="mcp-config-group">
          <header><div><h3>${esc(group)}</h3></div><span>${items.length} 项</span></header>
          <div class="mcp-config-list">${items.map((item) => propertyHtml(item)).join('')}</div>
        </section>`
        )
        .join('')}
      ${
        container
          ? `<div class="mcp-subpage-savebar">
              <span>修改后点击保存，server-port 会自动保持为 ${instance.port}</span>
              <button class="btn btn-primary" type="button" data-save-config>${ctx.icon('check')}保存配置</button>
            </div>`
          : ''
      }
    `;
    bind();
  }

  function propertyHtml(item) {
    const meta = `
      <span class="mcp-config-desc">${esc(item.description)}</span>
      <span class="mcp-config-default">默认：${esc(item.default === '' ? '空' : item.default)}</span>
    `;
    let control;
    if (item.readonly) {
      control = `<input class="mcp-config-input" value="${esc(item.value)}" disabled />`;
    } else if (item.key === 'motd') {
      control = `<div class="mcp-motd-field">
        <textarea hidden data-config-key="${esc(item.key)}">${esc(item.value)}</textarea>
        <div class="mcp-motd-preview" data-motd-preview>${motdPreview(item.value)}</div>
        <button class="btn btn-ghost btn-sm" type="button" data-motd-edit>${ctx.icon('edit')}打开 MOTD 编辑器</button>
      </div>`;
    } else if (item.type === 'boolean') {
      control = `<label class="mcp-switch">
        <input type="checkbox" data-config-key="${esc(item.key)}" ${item.value === 'true' ? 'checked' : ''} />
        <i></i><span data-switch-text>${item.value === 'true' ? '开启' : '关闭'}</span>
      </label>`;
    } else if (item.type === 'int' || item.type === 'float') {
      control = `<input class="mcp-config-input" type="number" step="${item.type === 'int' ? '1' : 'any'}" data-config-key="${esc(
        item.key
      )}" value="${esc(item.value)}" />`;
    } else if (item.type === 'enum') {
      control = `<select class="mcp-config-input" data-config-key="${esc(item.key)}">${item.options
        .map(
          (option) =>
            `<option value="${esc(option)}" ${String(item.value) === String(option) ? 'selected' : ''}>${esc(
              option
            )}</option>`
        )
        .join('')}</select>`;
    } else {
      control = `<input class="mcp-config-input" data-config-key="${esc(item.key)}" value="${esc(item.value)}" ${
        item.key === 'server-port' ? 'disabled' : ''
      } />`;
    }
    return `
      <div class="mcp-config-row ${item.readonly ? 'is-readonly' : ''}">
        <div class="mcp-config-label">
          <div><strong>${esc(item.key)}</strong>${item.readonly ? '<span class="type-pill muted">只读</span>' : ''}</div>
          ${meta}
        </div>
        <div class="mcp-config-control">${control}</div>
      </div>`;
  }

  function bind() {
    content.querySelectorAll('.mcp-switch input').forEach((input) => {
      input.addEventListener('change', () => {
        const label = input.closest('.mcp-switch')?.querySelector('[data-switch-text]');
        if (label) label.textContent = input.checked ? '开启' : '关闭';
      });
    });
    content.querySelectorAll('[data-motd-edit]').forEach((button) => {
      button.addEventListener('click', () => {
        const field = button.closest('.mcp-motd-field');
        const input = field.querySelector('[data-config-key="motd"]');
        openMotdEditor(ctx, input.value, (value) => {
          input.value = value;
          const preview = field.querySelector('[data-motd-preview]');
          if (preview) preview.innerHTML = motdPreview(value);
        });
      });
    });
    content.querySelectorAll('[data-save-config]').forEach((button) => {
      button.addEventListener('click', () => saveConfig(button));
    });
  }

  render();
  return modal;
}

function openMotdEditor(ctx, initial, onSave) {
  const content = document.createElement('div');
  content.className = 'mcp-motd-editor';
  content.innerHTML = `
    <div class="mcp-motd-toolbar">
      <div class="mcp-motd-colors">
        ${COLORS.map(
          ([code, color, label]) =>
            `<button type="button" class="mcp-color-swatch" style="--swatch:${color}" data-code="${code}" title="${label}"></button>`
        ).join('')}
      </div>
      <div class="mcp-motd-formats">
        ${FORMATS.map(
          ([code, label, short]) =>
            `<button type="button" class="mcp-format-btn" data-code="${code}" title="${label}">${short}</button>`
        ).join('')}
      </div>
    </div>
    <div class="mcp-motd-grid">
      <label class="field"><span>MOTD 内容</span>
        <textarea rows="8" data-motd-text>${esc(initial)}</textarea>
      </label>
      <div class="mcp-motd-live">
        <span>游戏内预览</span>
        <div class="mcp-motd-server-preview">
          <div class="mcp-motd-server-name">${esc(ctx.settings?.site_name || 'Minecraft Server')}</div>
          <div class="mcp-motd-lines" data-motd-live>${motdPreview(initial)}</div>
          <div class="mcp-motd-players">${ctx.icon('users')} 0 / 20</div>
        </div>
      </div>
    </div>
    <p class="field-hint">支持 § 颜色代码；换行会写入 server.properties 的 \\n 转义。第一行通常会显示在服务器列表中。</p>
  `;
  const textarea = content.querySelector('[data-motd-text]');
  const live = content.querySelector('[data-motd-live]');
  const update = () => {
    live.innerHTML = motdPreview(textarea.value);
  };
  const insert = (code) => {
    const start = textarea.selectionStart ?? textarea.value.length;
    const end = textarea.selectionEnd ?? start;
    const token = `§${code}`;
    textarea.setRangeText(token, start, end, 'end');
    textarea.focus();
    update();
  };
  textarea.addEventListener('input', update);
  content.querySelectorAll('[data-code]').forEach((button) => {
    button.addEventListener('click', () => insert(button.dataset.code));
  });
  ctx.ui.openModal({
    title: 'Minecraft MOTD 编辑器',
    content,
    size: 'lg',
    actions: [
      { label: '取消', className: 'btn-ghost' },
      {
        label: '应用 MOTD',
        className: 'btn-primary',
        onClick: () => {
          onSave(textarea.value);
          return true;
        },
      },
    ],
  });
}

function motdPreview(value) {
  const text = String(value ?? '');
  const lines = text.split(/\r?\n/);
  return lines
    .map((line) => {
      let html = '';
      let color = null;
      let bold = false;
      let italic = false;
      let underline = false;
      let strike = false;
      let obfuscated = false;
      const flush = (chunk) => {
        if (!chunk) return;
        const classes = ['mcp-motd-chunk'];
        if (color) classes.push(`mc-color-${color}`);
        if (bold) classes.push('mc-bold');
        if (italic) classes.push('mc-italic');
        if (underline) classes.push('mc-underline');
        if (strike) classes.push('mc-strike');
        if (obfuscated) classes.push('mc-obfuscated');
        html += `<span class="${classes.join(' ')}">${esc(chunk)}</span>`;
      };
      let buffer = '';
      for (let i = 0; i < line.length; i += 1) {
        const ch = line[i];
        if (ch === '§' && i + 1 < line.length) {
          flush(buffer);
          buffer = '';
          const code = line[i + 1].toLowerCase();
          i += 1;
          if (COLORS.some(([value]) => value === code)) {
            color = code;
            bold = italic = underline = strike = obfuscated = false;
          } else if (code === 'l') bold = true;
          else if (code === 'o') italic = true;
          else if (code === 'n') underline = true;
          else if (code === 'm') strike = true;
          else if (code === 'k') obfuscated = true;
          else if (code === 'r') {
            color = null;
            bold = italic = underline = strike = obfuscated = false;
          }
          continue;
        }
        buffer += ch;
      }
      flush(buffer);
      return `<div class="mcp-motd-line">${html || '&nbsp;'}</div>`;
    })
    .join('');
}
