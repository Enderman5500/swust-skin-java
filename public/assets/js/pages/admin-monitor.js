import { api } from '../api.js';
import { icon } from '../icons.js';
import * as ui from '../ui.js';

const REFRESH_MS = 3000;
const HISTORY_SIZE = 36;

function formatBytes(value) {
  let bytes = Number(value) || 0;
  if (bytes <= 0) return '0 B';
  const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB', 'PiB'];
  let index = 0;
  while (bytes >= 1024 && index < units.length - 1) {
    bytes /= 1024;
    index += 1;
  }
  return `${bytes >= 100 || index === 0 ? bytes.toFixed(0) : bytes.toFixed(1)} ${units[index]}`;
}

function formatUptime(seconds) {
  const total = Math.max(0, Number(seconds) || 0);
  const days = Math.floor(total / 86400);
  const hours = Math.floor((total % 86400) / 3600);
  const minutes = Math.floor((total % 3600) / 60);
  if (days) return `${days} 天 ${hours} 小时`;
  if (hours) return `${hours} 小时 ${minutes} 分`;
  return `${minutes} 分钟`;
}

function percent(value) {
  const n = Number(value) || 0;
  return Math.max(0, Math.min(100, n));
}

function sparkline(values, color = '#2c4c66') {
  const list = values.length ? values : [0];
  const width = 100;
  const height = 32;
  const max = 100;
  const step = list.length > 1 ? width / (list.length - 1) : width;
  const points = list.map((value, index) => {
    const x = index * step;
    const y = height - 2 - (Math.max(0, Math.min(max, value)) / max) * (height - 4);
    return `${x.toFixed(2)},${y.toFixed(2)}`;
  });
  const area = `0,${height} ${points.join(' ')} ${width},${height}`;
  return `<svg viewBox="0 0 ${width} ${height}" preserveAspectRatio="none" aria-hidden="true">
    <polygon points="${area}" fill="${color}" opacity="0.10"></polygon>
    <polyline points="${points.join(' ')}" fill="none" stroke="${color}" stroke-width="1.6" stroke-linejoin="round" stroke-linecap="round"></polyline>
  </svg>`;
}

export async function render(root, ctx) {
  root.innerHTML = `
    <section class="monitor-page">
      <div class="monitor-page-head">
        <div>
          <p class="eyebrow">SYSTEM MONITOR</p>
          <h2>服务器监控</h2>
          <p>实时查看宿主机 CPU、内存、磁盘与硬件温度；每 ${REFRESH_MS / 1000} 秒自动刷新。</p>
        </div>
        <div class="monitor-head-actions">
          <span class="monitor-updated" data-updated>正在采样…</span>
          <button class="btn btn-ghost btn-sm" type="button" data-refresh>${icon('refresh')}刷新</button>
        </div>
      </div>

      <div class="monitor-error" data-error hidden></div>

      <div class="monitor-grid">
        <article class="monitor-card is-expandable" data-cpu-card tabindex="0" role="button" aria-expanded="false">
          <div class="monitor-card-head">
            <span class="monitor-icon">${icon('cpu')}</span>
            <div class="monitor-card-title"><h3>CPU</h3><small data-cpu-cores>-- 核</small></div>
            <span class="monitor-expand-hint">每核心</span>
            <strong class="monitor-value" data-cpu>--</strong>
          </div>
          <div class="monitor-spark" data-cpu-spark></div>
          <div class="monitor-meta">
            <span>负载 <b data-load>--</b></span>
            <span class="ellipsis" data-cpu-model title=""></span>
          </div>
          <div class="monitor-core-panel" data-core-panel hidden>
            <div class="monitor-core-grid" data-cores></div>
          </div>
        </article>

        <article class="monitor-card">
          <div class="monitor-card-head">
            <span class="monitor-icon">${icon('memory')}</span>
            <div class="monitor-card-title"><h3>内存</h3><small data-mem-total>--</small></div>
            <strong class="monitor-value" data-mem>--</strong>
          </div>
          <div class="monitor-bar"><span data-mem-bar></span></div>
          <div class="monitor-spark" data-mem-spark></div>
          <div class="monitor-meta">
            <span data-mem-detail>--</span>
            <span data-swap>--</span>
          </div>
        </article>

        <article class="monitor-card">
          <div class="monitor-card-head">
            <span class="monitor-icon">${icon('zap')}</span>
            <div class="monitor-card-title"><h3>硬件温度</h3><small data-temp-count>--</small></div>
            <strong class="monitor-value" data-temp-max>--</strong>
          </div>
          <div class="monitor-temp-list" data-temps>
            <div class="monitor-empty">正在读取温度传感器…</div>
          </div>
        </article>

        <article class="monitor-card">
          <div class="monitor-card-head">
            <span class="monitor-icon">${icon('archive')}</span>
            <div class="monitor-card-title"><h3>存储空间</h3><small data-disk-count>--</small></div>
            <strong class="monitor-value" data-disk-total>--</strong>
          </div>
          <div class="monitor-disks" data-disks>
            <div class="monitor-empty">正在读取磁盘…</div>
          </div>
        </article>
      </div>

      <section class="monitor-host">
        <div class="monitor-host-head">
          <span class="monitor-icon">${icon('server')}</span>
          <div><h3>主机信息</h3><small>运行环境与负载概况</small></div>
        </div>
        <div class="monitor-host-grid" data-host></div>
      </section>
    </section>
  `;

  const el = (selector) => root.querySelector(selector);
  const errorEl = el('[data-error]');
  const updatedEl = el('[data-updated]');
  const historyCpu = [];
  const historyMem = [];
  let timer = null;
  let stopped = false;
  let loading = false;
  let coresOpen = false;

  function setCoresOpen(open) {
    coresOpen = open;
    const card = el('[data-cpu-card]');
    const panel = el('[data-core-panel]');
    if (card) {
      card.classList.toggle('is-open', open);
      card.setAttribute('aria-expanded', String(open));
    }
    if (panel) panel.hidden = !open;
  }

  function updateCores(list) {
    const box = el('[data-cores]');
    if (!box) return;
    const values = Array.isArray(list) ? list : [];
    if (!values.length) {
      box.innerHTML = '<div class="monitor-empty">当前运行环境不支持每核心采样（Linux 下读取 /proc/stat）。</div>';
      return;
    }
    box.innerHTML = values
      .map((value, index) => {
        const usage = percent(value);
        const tone = usage >= 90 ? 'danger' : usage >= 70 ? 'warn' : '';
        return `<div class="monitor-core">
          <span class="monitor-core-label">核心 ${index}</span>
          <span class="monitor-core-bar"><span class="${tone}" style="width:${usage}%"></span></span>
          <span class="monitor-core-value">${usage.toFixed(1)}%</span>
        </div>`;
      })
      .join('');
  }

  function setText(selector, value) {
    const node = el(selector);
    if (node) node.textContent = value;
  }

  function updateTemperature(list) {
    const values = Array.isArray(list) ? list : [];
    setText('[data-temp-count]', values.length ? `${values.length} 个传感器` : '无可用传感器');
    if (!values.length) {
      setText('[data-temp-max]', '--');
      el('[data-temps]').innerHTML = '<div class="monitor-empty">系统没有暴露可读的温度传感器，或当前运行环境不支持。</div>';
      return;
    }
    const max = Math.max(...values.map((item) => Number(item.celsius) || 0));
    setText('[data-temp-max]', `${max.toFixed(1)}°C`);
    el('[data-temps]').innerHTML = values
      .map((item) => {
        const value = Number(item.celsius) || 0;
        const tone = value >= 85 ? 'hot' : value >= 70 ? 'warm' : '';
        return `<div class="monitor-temp ${tone}">
          <span class="monitor-temp-name">${ui.escapeHtml(item.label || '温度传感器')}</span>
          <strong>${value.toFixed(1)}°C</strong>
        </div>`;
      })
      .join('');
  }

  function updateDisks(list) {
    const values = Array.isArray(list) ? list : [];
    setText('[data-disk-count]', values.length ? `${values.length} 个挂载点` : '无可用磁盘');
    if (!values.length) {
      setText('[data-disk-total]', '--');
      el('[data-disks]').innerHTML = '<div class="monitor-empty">没有读取到磁盘信息。</div>';
      return;
    }
    setText('[data-disk-total]', formatBytes(values.reduce((sum, item) => sum + (Number(item.total) || 0), 0)));
    el('[data-disks]').innerHTML = values
      .map((item) => {
        const used = Number(item.used) || 0;
        const total = Number(item.total) || 0;
        const percentValue = percent(item.percent);
        const tone = percentValue >= 90 ? 'danger' : percentValue >= 75 ? 'warn' : '';
        return `<div class="monitor-disk">
          <div class="monitor-disk-head">
            <span class="monitor-disk-name" title="${ui.escapeHtml(item.device || item.mount || '')}">${ui.escapeHtml(item.mount || '')}</span>
            <span class="monitor-disk-value">${formatBytes(used)} / ${formatBytes(total)}</span>
          </div>
          <div class="monitor-bar ${tone}"><span style="width:${percentValue}%"></span></div>
          <div class="monitor-disk-foot"><span>${ui.escapeHtml(item.fs || '')}</span><span>${percentValue.toFixed(1)}% · 可用 ${formatBytes(item.free)}</span></div>
        </div>`;
      })
      .join('');
  }

  function updateHost(host, cpu) {
    const items = [
      ['主机名', host?.hostname || '--'],
      ['系统', host?.os || '--'],
      ['内核', host?.kernel || '--'],
      ['架构', host?.arch || '--'],
      ['CPU', host?.cpuModel || cpu?.model || '--'],
      ['核心', host?.cores ? `${host.cores} 核` : '--'],
      ['Java', host?.java || '--'],
      ['运行时间', formatUptime(host?.uptimeSeconds)],
    ];
    el('[data-host]').innerHTML = items
      .map(([label, value]) => `<div class="monitor-host-item"><span>${ui.escapeHtml(label)}</span><strong title="${ui.escapeHtml(
        value
      )}">${ui.escapeHtml(value)}</strong></div>`)
      .join('');
  }

  async function tick() {
    if (loading || stopped) return;
    loading = true;
    try {
      const data = await api.get('/admin/monitor');
      const cpu = data?.cpu || {};
      const memory = data?.memory || {};
      const cpuUsage = percent(cpu.usage);
      const memUsage = percent(memory.percent);
      historyCpu.push(cpuUsage);
      historyMem.push(memUsage);
      if (historyCpu.length > HISTORY_SIZE) historyCpu.shift();
      if (historyMem.length > HISTORY_SIZE) historyMem.shift();

      setText('[data-cpu]', `${cpuUsage.toFixed(1)}%`);
      setText('[data-cpu-cores]', `${cpu.cores || '--'} 核`);
      setText('[data-load]', `${Number(cpu.load1 || 0).toFixed(2)} / ${Number(cpu.load5 || 0).toFixed(2)} / ${Number(cpu.load15 || 0).toFixed(2)}`);
      const cpuModel = el('[data-cpu-model]');
      if (cpuModel) {
        cpuModel.textContent = cpu.model || '';
        cpuModel.title = cpu.model || '';
      }
      el('[data-cpu-spark]').innerHTML = sparkline(historyCpu, '#2c4c66');
      updateCores(cpu.perCore);

      setText('[data-mem]', `${memUsage.toFixed(1)}%`);
      setText('[data-mem-total]', `共 ${formatBytes(memory.total)}`);
      setText('[data-mem-detail]', `已用 ${formatBytes(memory.used)} · 可用 ${formatBytes(memory.available)}`);
      setText(
        '[data-swap]',
        memory.swapTotal > 0
          ? `Swap ${formatBytes(memory.swapUsed)} / ${formatBytes(memory.swapTotal)}`
          : '无 Swap'
      );
      const memBar = el('[data-mem-bar]');
      if (memBar) {
        memBar.style.width = `${memUsage}%`;
        memBar.classList.toggle('warn', memUsage >= 75);
        memBar.classList.toggle('danger', memUsage >= 90);
      }
      el('[data-mem-spark]').innerHTML = sparkline(historyMem, '#35597a');

      updateTemperature(data?.temperatures);
      updateDisks(data?.disks);
      updateHost(data?.host, cpu);
      updatedEl.textContent = `更新于 ${new Date().toLocaleTimeString('zh-CN', { hour12: false })}`;
      updatedEl.classList.remove('is-stale');
      errorEl.hidden = true;
    } catch (e) {
      errorEl.textContent = `监控数据读取失败：${e.message || '未知错误'}`;
      errorEl.hidden = false;
      updatedEl.textContent = '数据已过期';
      updatedEl.classList.add('is-stale');
    } finally {
      loading = false;
    }
  }

  root.querySelector('[data-refresh]')?.addEventListener('click', () => tick());
  const cpuCard = root.querySelector('[data-cpu-card]');
  cpuCard?.addEventListener('click', () => setCoresOpen(!coresOpen));
  cpuCard?.addEventListener('keydown', (event) => {
    if (event.key !== 'Enter' && event.key !== ' ') return;
    event.preventDefault();
    setCoresOpen(!coresOpen);
  });
  await tick();
  if (!stopped) timer = setInterval(() => {
    if (!document.hidden) tick();
  }, REFRESH_MS);

  return () => {
    stopped = true;
    if (timer) clearInterval(timer);
  };
}
