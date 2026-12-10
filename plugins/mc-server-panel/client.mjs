import { API, ensureStyles, esc, formatBytes, formatDateTime, formatDuration, setLoading } from './util.mjs';
import { openFileManager } from './files.mjs';
import { openConfig } from './config.mjs';
import { openInstanceSettings } from './settings.mjs';
import { openJavaManager } from './java.mjs';
import { openSftpSettings, openSftpToken } from './sftp.mjs';

const CONSOLE_INTERVAL = 1500;
const HOME_INTERVAL = 5000;
const LOG_LIMIT = 2200;

const MC_COMMANDS = [
  'advancement', 'attribute', 'ban', 'ban-ip', 'banlist', 'bossbar', 'clear', 'clone',
  'data', 'datapack', 'debug', 'defaultgamemode', 'deop', 'difficulty', 'effect', 'enchant',
  'execute', 'experience', 'fill', 'fillbiome', 'forceload', 'function', 'gamemode', 'gamerule',
  'give', 'help', 'item', 'jfr', 'kick', 'kill', 'list', 'locate', 'loot', 'me', 'msg', 'op',
  'pardon', 'pardon-ip', 'particle', 'perf', 'place', 'playsound', 'profile', 'publish', 'raid',
  'random', 'recipe', 'reload', 'ride', 'save-all', 'save-off', 'save-on', 'say', 'schedule',
  'scoreboard', 'seed', 'setblock', 'setidletimeout', 'setworldspawn', 'spawnpoint', 'spectate',
  'spreadplayers', 'stop', 'stopsound', 'summon', 'tag', 'team', 'teammsg', 'teleport', 'tell',
  'tellraw', 'tick', 'time', 'title', 'tm', 'tp', 'transfer', 'trigger', 'warden', 'weather',
  'whitelist', 'worldborder', 'xp',
];

const MC_ARGUMENTS = {
  gamemode: ['survival', 'creative', 'adventure', 'spectator'],
  defaultgamemode: ['survival', 'creative', 'adventure', 'spectator'],
  difficulty: ['peaceful', 'easy', 'normal', 'hard'],
  weather: ['clear', 'rain', 'thunder'],
  time: ['set', 'add', 'query'],
  'time set': ['day', 'noon', 'night', 'midnight'],
  'time add': ['day', 'noon', 'night', 'midnight'],
  whitelist: ['add', 'remove', 'list', 'on', 'off', 'reload'],
  banlist: ['ips', 'players'],
  'save-all': ['flush'],
  datapack: ['enable', 'disable', 'list'],
  worldborder: ['add', 'center', 'damage', 'get', 'set', 'warning'],
  tag: ['add', 'list', 'remove'],
  team: ['add', 'empty', 'join', 'leave', 'list', 'modify', 'remove'],
  effect: ['give', 'clear'],
  advancement: ['grant', 'revoke'],
  bossbar: ['add', 'get', 'list', 'remove', 'set'],
  locate: ['biome', 'poi', 'structure'],
  loot: ['give', 'insert', 'spawn', 'replace'],
  scoreboard: ['objectives', 'players'],
  execute: ['as', 'at', 'anchored', 'align', 'facing', 'if', 'in', 'on', 'positioned', 'rotated', 'run', 'store', 'summon', 'unless'],
  function: ['with'],
  item: ['modify', 'replace'],
  place: ['feature', 'jigsaw', 'structure', 'template'],
  random: ['reset', 'value'],
  ride: ['dismount', 'mount'],
  schedule: ['clear', 'function'],
  tick: ['freeze', 'rate', 'step', 'unfreeze'],
  title: ['actionbar', 'clear', 'reset', 'subtitle', 'title', 'times'],
};

const MC_PLAYER_ARGS = {
  tp: [0, 1],
  teleport: [0, 1],
  kick: [0],
  op: [0],
  deop: [0],
  ban: [0],
  pardon: [0],
  msg: [0],
  tell: [0],
  give: [0],
  clear: [0],
  effect: [1],
  enchant: [0],
  xp: [0],
  experience: [0],
  gamemode: [1],
  defaultgamemode: [1],
  spawnpoint: [1],
  title: [1],
  playsound: [1],
  stopsound: [1],
  tag: [0],
  team: [1],
  ride: [0],
  spectate: [0],
};

export async function mount(root, ctx) {
  ensureStyles(ctx);
  let disposed = false;
  let mode = 'home';
  let home = null;
  let detail = null;
  let detailId = null;
  let consoleAfter = 0;
  let consoleTimer = null;
  let consoleToken = 0;
  let homeTimer = null;
  let homeLoading = false;
  let logLines = [];
  let generation = 0;
  let subpageCleanup = null;
  const commandHistory = new Map();
  let historyIndex = -1;
  let historyDraft = '';
  let completionState = null;

  root.innerHTML = `<section class="mcp-page">${ctx.ui.loadingBlock('正在读取服务器实例…')}</section>`;

  async function loadHome({ silent = false } = {}) {
    if (disposed || homeLoading) return;
    homeLoading = true;
    if (!silent) {
      const host = root.querySelector('[data-home-body]');
      if (host) host.classList.add('is-loading');
    }
    try {
      const data = await ctx.api.get(`${API}/admin/instances`);
      if (disposed) return;
      home = data;
      if (mode === 'home') renderHome();
    } catch (error) {
      if (disposed) return;
      if (mode === 'home') {
        root.innerHTML = `
          <section class="mcp-page">
            <div class="empty-state">
              <span class="empty-icon">${ctx.icon('server')}</span>
              <h3>服务器面板读取失败</h3>
              <p>${esc(error.message)}</p>
              <button class="btn btn-primary" data-retry>重新加载</button>
            </div>
          </section>`;
      }
    } finally {
      homeLoading = false;
    }
  }

  function renderHome() {
    stopConsole();
    mode = 'home';
    detail = null;
    const summary = home?.summary || {};
    const items = home?.items || [];
    root.innerHTML = `
      <section class="mcp-page">
        <header class="admin-page-head mcp-page-head">
          <div>
            <p class="eyebrow">MINECRAFT CONTROL</p>
            <h2>服务器面板</h2>
            <p>创建和管理 Minecraft Java 服务器实例。端口从“端口管理”的 MC 标记端口池自动分配。</p>
          </div>
          <div class="admin-head-actions">
            <button class="btn btn-ghost" data-home-action="sftp">${ctx.icon('sftp')}SFTP 设置</button>
            <button class="btn btn-ghost" data-home-action="refresh">${ctx.icon('refresh')}刷新</button>
            <button class="btn btn-primary" data-home-action="new">${ctx.icon('plus')}新建实例</button>
          </div>
        </header>
        <div data-home-body>
          <div class="mcp-summary">
            <article class="mcp-summary-card"><span>${ctx.icon('server')}</span><div><strong>${summary.total ?? 0}</strong><small>实例总数</small></div></article>
            <article class="mcp-summary-card"><span class="is-green">${ctx.icon('power')}</span><div><strong>${summary.running ?? 0}</strong><small>运行中</small></div></article>
            <article class="mcp-summary-card"><span class="is-gold">${ctx.icon('users')}</span><div><strong>${summary.players ?? 0}</strong><small>在线玩家</small></div></article>
            <article class="mcp-summary-card"><span>${ctx.icon('cpu')}</span><div><strong>${summary.cpu ?? 0}<em>%</em></strong><small>总 CPU</small></div></article>
            <article class="mcp-summary-card"><span>${ctx.icon('memory')}</span><div><strong>${formatBytes(summary.memory || 0)}</strong><small>总内存</small></div></article>
          </div>
          ${
            items.length
              ? `<div class="mcp-instance-grid">${items.map(cardHtml).join('')}</div>`
              : `<div class="mcp-empty">
                  <span class="empty-icon">${ctx.icon('server')}</span>
                  <h3>还没有服务器实例</h3>
                  <p>新建实例时会自动从已标记的 MC 端口里从小到大分配端口；如果还没有可用端口，请先去「端口管理」开放并标记端口。</p>
                  <div>
                    <button class="btn btn-primary" data-home-action="new">${ctx.icon('plus')}新建实例</button>
                    <a class="btn btn-ghost" href="#/admin/plugin/port-manager">${ctx.icon('server')}前往端口管理</a>
                  </div>
                </div>`
          }
        </div>
      </section>
    `;
    root.querySelector('[data-home-body]')?.classList.remove('is-loading');
  }

  function cardHtml(instance) {
    const runtime = instance.runtime || {};
    const running = Boolean(runtime.running);
    return `
      <article class="mcp-instance-card ${running ? 'is-running' : ''}" data-open-instance="${esc(instance.id)}">
        <div class="mcp-card-top">
          <span class="mcp-state ${running ? 'is-online' : ''}"><i></i>${running ? '运行中' : '已停止'}</span>
          <span class="mcp-card-port"><code>${instance.port}</code><small>TCP</small></span>
        </div>
        <div class="mcp-card-main">
          <h3>${esc(instance.name)}</h3>
          <p>${instance.domain ? esc(instance.domain) : `实例 ${esc(instance.id)}`}</p>
        </div>
        <div class="mcp-card-metrics">
          <div><span>${ctx.icon('cpu')}CPU</span><strong>${running ? `${runtime.cpu ?? 0}%` : '—'}</strong><small>${(instance.cpuCores || 0) * 100}%</small></div>
          <div><span>${ctx.icon('memory')}内存</span><strong>${running ? formatBytes(runtime.memory || 0) : '—'}</strong><small>${formatBytes((instance.maxMemoryMb || 0) * 1024 * 1024)}</small></div>
          <div><span>${ctx.icon('users')}玩家</span><strong>${running ? runtime.playerCount || 0 : '—'}</strong></div>
        </div>
        <div class="mcp-card-foot">
          <span>${running ? `运行 ${formatDuration(runtime.uptimeMs)}` : `创建于 ${formatDateTime(instance.createdAt)}`}</span>
          <div class="mcp-card-actions">
            <button class="icon-btn" data-card-action="detail" data-id="${esc(instance.id)}" title="查看详情" aria-label="查看详情">${ctx.icon('eye')}</button>
            ${
              running
                ? `<button class="icon-btn" data-card-action="stop" data-id="${esc(instance.id)}" title="停止实例" aria-label="停止实例">${ctx.icon('stopCircle')}</button>`
                : `<button class="icon-btn" data-card-action="start" data-id="${esc(instance.id)}" title="开启实例" aria-label="开启实例">${ctx.icon('play')}</button>`
            }
            <button class="icon-btn" data-card-action="restart" data-id="${esc(instance.id)}" title="重启" aria-label="重启" ${running ? '' : 'disabled'}>${ctx.icon('restart')}</button>
            <button class="icon-btn danger-text" data-card-action="kill" data-id="${esc(instance.id)}" title="强杀" aria-label="强杀" ${running ? '' : 'disabled'}>${ctx.icon('zap')}</button>
            <button class="icon-btn danger-text" data-card-action="delete" data-id="${esc(instance.id)}" title="删除" aria-label="删除">${ctx.icon('trash')}</button>
          </div>
        </div>
      </article>`;
  }

  async function openDetail(id, { silent = false } = {}) {
    stopConsole();
    const myGeneration = ++generation;
    if (!silent) {
      root.innerHTML = `<section class="mcp-page">${ctx.ui.loadingBlock('正在读取实例详情…')}</section>`;
    }
    try {
      detail = await ctx.api.get(`${API}/admin/instance`, { instance: id });
      if (disposed || myGeneration !== generation) return;
      detailId = id;
      mode = 'detail';
      consoleAfter = 0;
      logLines = [];
      historyIndex = -1;
      historyDraft = '';
      completionState = null;
      renderDetail();
      startConsole();
    } catch (error) {
      if (myGeneration !== generation) return;
      ctx.toast(error.message, 'error');
      renderHome();
    }
  }

  function renderDetail() {
    const instance = detail;
    const runtime = instance.runtime || {};
    root.innerHTML = `
      <section class="mcp-page mcp-detail">
        <header class="mcp-detail-head">
          <button class="btn btn-ghost btn-sm" data-back-home>${ctx.icon('arrow')}返回实例</button>
          <div class="mcp-detail-title">
            <div>
              <p class="eyebrow">INSTANCE / ${esc(instance.id)}</p>
              <h2>${esc(instance.name)}</h2>
            </div>
            <div class="mcp-detail-badges">
              <span class="mcp-port-badge">${ctx.icon('server')}端口 <code>${instance.port}</code></span>
              <span class="mcp-state ${runtime.running ? 'is-online' : ''}" data-detail-state><i></i><span>${
                runtime.running ? '运行中' : '已停止'
              }</span></span>
            </div>
          </div>
          <div class="mcp-detail-actions">
            <button class="btn btn-primary" data-detail-action="start" data-state="stopped" ${runtime.running ? 'hidden' : ''}>${
              ctx.icon('play')
            }开启实例</button>
            <button class="btn btn-ghost" data-detail-action="stop" data-state="running" ${runtime.running ? '' : 'hidden'}>${
              ctx.icon('stopCircle')
            }停止实例</button>
            <button class="btn btn-ghost" data-detail-action="restart" ${runtime.running ? '' : 'disabled'}>${
              ctx.icon('restart')
            }重启</button>
            <button class="btn btn-ghost danger-text" data-detail-action="kill" ${runtime.running ? '' : 'disabled'}>${
              ctx.icon('zap')
            }强杀</button>
            <button class="btn btn-ghost danger-text" data-detail-action="delete">${ctx.icon('trash')}删除</button>
          </div>
        </header>

        <div class="mcp-detail-stats">
          <article><span>${ctx.icon('cpu')}CPU</span><strong data-stat="cpu">${runtime.running ? `${runtime.cpu ?? 0}%` : '—'}</strong><small data-stat="maxCpu">${(instance.cpuCores || 0) * 100}%</small></article>
          <article><span>${ctx.icon('memory')}内存</span><strong data-stat="memory">${
            runtime.running ? formatBytes(runtime.memory || 0) : '—'
          }</strong><small data-stat="maxMemory">${formatBytes((instance.maxMemoryMb || 0) * 1024 * 1024)}</small></article>
          <article><span>${ctx.icon('clock')}运行时长</span><strong data-stat="uptime">${
            runtime.running ? formatDuration(runtime.uptimeMs) : '—'
          }</strong></article>
          <article><span>${ctx.icon('users')}在线玩家</span><strong data-stat="players">${
            runtime.running ? runtime.playerCount || 0 : '—'
          }</strong></article>
        </div>

        <div class="mcp-console-layout">
          <section class="mcp-terminal-card">
            <header>
              <div><span class="mcp-terminal-dot"></span><strong>服务器终端</strong><span class="mcp-terminal-meta">实时日志</span></div>
              <button class="btn btn-ghost btn-sm" data-clear-console>${ctx.icon('refresh')}清屏</button>
            </header>
            <div class="mcp-terminal" data-console>
              <div class="mcp-console-empty">正在连接服务器控制台…</div>
            </div>
            <div class="mcp-command-suggest" data-command-suggest hidden></div>
            <form class="mcp-command-form" data-command-form>
              <span>&gt;</span>
              <input data-command-input autocomplete="off" spellcheck="false" placeholder="输入服务器指令，例如 list、say 你好、save-all" />
              <button class="btn btn-primary btn-sm" type="submit" data-send-command>${ctx.icon('arrow')}发送</button>
            </form>
          </section>

          <aside class="mcp-player-panel">
            <header><div><span>${ctx.icon('users')}</span><strong>在线玩家</strong></div><span data-player-count>${
              runtime.playerCount || 0
            }</span></header>
            <div class="mcp-player-list" data-player-list>${playersHtml(runtime.players || [])}</div>
            <p class="mcp-player-tip">点击玩家名会填入指令框，不会自动发送。</p>
            <div class="mcp-quick-commands">
              <button data-fill-command="list">list</button>
              <button data-fill-command="save-all">save-all</button>
              <button data-fill-command="say ">say</button>
            </div>
          </aside>
        </div>

        <div class="mcp-feature-grid">
          <button class="mcp-feature-card" data-feature="files">
            <span>${ctx.icon('folder')}</span>
            <div><strong>文件管理</strong><small>上传、编辑、压缩、解压、下载与临时 SFTP</small></div>
            ${ctx.icon('chevron')}
          </button>
          <button class="mcp-feature-card" data-feature="config">
            <span>${ctx.icon('settings')}</span>
            <div><strong>服务器配置</strong><small>server.properties · 常用设置与 MOTD 编辑器</small></div>
            ${ctx.icon('chevron')}
          </button>
          <button class="mcp-feature-card" data-feature="settings">
            <span>${ctx.icon('server')}</span>
            <div><strong>实例设置</strong><small>名称、启动命令、CPU、内存、端口与域名</small></div>
            ${ctx.icon('chevron')}
          </button>
          <button class="mcp-feature-card" data-feature="java">
            <span>${ctx.icon('cpu')}</span>
            <div><strong>Java 设置</strong><small>识别、手动添加、下载并选择运行实例的 Java</small></div>
            ${ctx.icon('chevron')}
          </button>
          <button class="mcp-feature-card" data-feature="addons">
            <span>${ctx.icon('plugin')}</span>
            <div><strong>模组 / 插件</strong><small>查看实例 plugins 与 mods 目录中已安装内容</small></div>
            ${ctx.icon('chevron')}
          </button>
        </div>
        <div class="mcp-detail-foot">
          <span>实例目录：<code>${esc(instance.directory || '')}</code></span>
          <span>主端口 <code>${instance.port}</code> · 启动命令中的 java 会在启动时自动替换</span>
        </div>
      </section>
    `;
    restoreLogs();
    applyRuntime(runtime);
  }

  function restoreLogs() {
    const box = root.querySelector('[data-console]');
    if (!box) return;
    box.innerHTML = '';
    for (const line of logLines) appendLogLine(box, line, false);
    scrollConsole(true);
  }

  function startConsole() {
    stopConsole();
    const id = detailId;
    const myGeneration = generation;
    const token = ++consoleToken;
    let busy = false;
    const tick = async () => {
      if (busy || token !== consoleToken) return;
      if (disposed || mode !== 'detail' || detailId !== id || myGeneration !== generation) return;
      busy = true;
      try {
        const data = await ctx.api.get(`${API}/admin/console`, {
          instance: id,
          after: consoleAfter,
        });
        if (token !== consoleToken) return;
        if (disposed || mode !== 'detail' || detailId !== id || myGeneration !== generation) return;
        const box = root.querySelector('[data-console]');
        if (!box) return;
        if (data.truncated) {
          logLines = [];
          box.innerHTML = '';
        }
        for (const line of data.lines || []) {
          logLines.push(line);
          appendLogLine(box, line, false);
        }
        if (logLines.length > LOG_LIMIT) {
          const remove = logLines.length - LOG_LIMIT;
          logLines = logLines.slice(remove);
          for (let index = 0; index < remove; index += 1) box.querySelector('.mcp-log-line')?.remove();
        }
        consoleAfter = Number(data.next || consoleAfter);
        // 控制台响应外层只有 running/players，CPU、内存、运行时长在 status 子对象里。
        applyRuntime(data.status || data);
        renderPlayers(data.players || []);
        scrollConsole();
      } catch (error) {
        if (token !== consoleToken) return;
        const empty = root.querySelector('.mcp-console-empty');
        if (empty) empty.textContent = `控制台读取失败：${error.message}`;
      } finally {
        busy = false;
      }
    };
    tick();
    consoleTimer = setInterval(tick, CONSOLE_INTERVAL);
  }

  function stopConsole() {
    consoleToken += 1;
    if (consoleTimer) clearInterval(consoleTimer);
    consoleTimer = null;
  }

  function appendLogLine(box, line, scroll = true) {
    const empty = box.querySelector('.mcp-console-empty');
    if (empty) empty.remove();
    const row = document.createElement('div');
    row.className = `mcp-log-line ${line.system ? 'is-system' : ''}`;
    const time = document.createElement('span');
    time.className = 'mcp-log-time';
    const date = new Date(line.time || Date.now());
    time.textContent = Number.isNaN(date.getTime())
      ? ''
      : `${String(date.getHours()).padStart(2, '0')}:${String(date.getMinutes()).padStart(2, '0')}:${String(
          date.getSeconds()
        ).padStart(2, '0')}`;
    const text = document.createElement('span');
    text.className = 'mcp-log-text';
    text.textContent = stripAnsi(line.text);
    row.append(time, text);
    box.append(row);
    if (scroll) scrollConsole();
  }

  function scrollConsole(force = false) {
    const box = root.querySelector('[data-console]');
    if (!box) return;
    const nearBottom = box.scrollHeight - box.scrollTop - box.clientHeight < 60;
    if (force || nearBottom) box.scrollTop = box.scrollHeight;
  }

  function renderPlayers(players) {
    const host = root.querySelector('[data-player-list]');
    if (host) host.innerHTML = playersHtml(players);
    const count = root.querySelector('[data-player-count]');
    if (count) count.textContent = String(players.length);
  }

  function playersHtml(players) {
    if (!players?.length) {
      return `<div class="mcp-player-empty">${ctx.icon('users')}<span>暂无在线玩家</span></div>`;
    }
    return players
      .map(
        (name) => `<button class="mcp-player-chip" data-player="${esc(name)}">${ctx.icon('user')}<span>${esc(
          name
        )}</span></button>`
      )
      .join('');
  }

  function applyRuntime(runtime) {
    if (!runtime) return;
    if (detail) detail.runtime = { ...(detail.runtime || {}), ...runtime };
    const running = Boolean(runtime.running);
    const state = root.querySelector('[data-detail-state]');
    if (state) {
      state.classList.toggle('is-online', running);
      state.innerHTML = `<i></i><span>${running ? '运行中' : '已停止'}</span>`;
    }
    setText('[data-stat="cpu"]', running ? `${runtime.cpu ?? 0}%` : '—');
    setText('[data-stat="memory"]', running ? formatBytes(runtime.memory || 0) : '—');
    setText('[data-stat="uptime"]', running ? formatDuration(runtime.uptimeMs) : '—');
    setText('[data-stat="players"]', running ? runtime.playerCount || 0 : '—');
    setText('[data-player-count]', runtime.playerCount || 0);
    root.querySelectorAll('[data-detail-action="start"]').forEach((button) => {
      button.hidden = running;
    });
    root.querySelectorAll('[data-detail-action="stop"]').forEach((button) => {
      button.hidden = !running;
    });
    for (const action of ['restart', 'kill']) {
      root.querySelectorAll(`[data-detail-action="${action}"]`).forEach((button) => {
        button.disabled = !running;
      });
    }
  }

  function setText(selector, value) {
    const element = root.querySelector(selector);
    if (element) element.textContent = String(value);
  }

  async function performAction(id, action, button) {
    if (action === 'delete') {
      const ok = await ctx.confirm({
        title: '删除实例',
        message: '删除实例会移除实例目录、自动备份和所有服务器文件，此操作不可撤销。请先下载需要保留的备份。',
        confirmText: '删除实例',
        danger: true,
      });
      if (!ok) return;
    }
    if (action === 'kill') {
      const ok = await ctx.confirm({
        title: '强制结束实例',
        message: '强杀会立即结束进程，世界数据可能来不及保存。确定继续吗？',
        confirmText: '强杀',
        danger: true,
      });
      if (!ok) return;
    }
    setLoading(ctx, button, true, action === 'delete' ? '删除中…' : '处理中…');
    try {
      if (action === 'delete') {
        await ctx.api.del(`${API}/admin/instance?instance=${encodeURIComponent(id)}`);
        ctx.toast('实例已删除', 'success');
        if (mode === 'detail' && detailId === id) {
          detailId = null;
          await loadHome();
          renderHome();
        } else {
          await loadHome({ silent: true });
        }
        return;
      }
      const result = await ctx.api.post(`${API}/admin/instance/${action}`, { instance: id });
      const labels = { start: '实例已开启', stop: '停止指令已发送', restart: '实例正在重启', kill: '实例已强杀' };
      ctx.toast(labels[action] || '操作完成', 'success');
      if (mode === 'detail' && detailId === id) {
        if (result.instance && result.instance.runtime) {
          applyRuntime(result.instance.runtime);
          if (result.instance.port && detail) {
            detail.port = result.instance.port;
          }
        } else if (result.runtime) {
          applyRuntime(result.runtime);
        }
        if (action === 'start' || action === 'restart') {
          logLines = [];
          consoleAfter = 0;
          const box = root.querySelector('[data-console]');
          if (box) {
            box.innerHTML = '<div class="mcp-console-empty">正在等待服务器日志…</div>';
          }
          // 作废启动前仍在途的旧轮询，避免旧日志在清空后又被追加回来。
          startConsole();
        }
        await refreshDetailMeta(true);
      } else {
        await loadHome({ silent: true });
      }
    } catch (error) {
      ctx.toast(error.message, 'error');
    } finally {
      setLoading(ctx, button, false);
    }
  }

  async function refreshDetailMeta(keepConsole = true) {
    if (!detailId) return;
    try {
      const fresh = await ctx.api.get(`${API}/admin/instance`, { instance: detailId });
      if (!fresh || mode !== 'detail' || detailId !== fresh.id) return;
      detail = fresh;
      if (keepConsole) {
        // 只更新会变化的头部与功能区域，不打断终端滚动和输入。
        const name = root.querySelector('.mcp-detail-title h2');
        if (name) name.textContent = detail.name;
        const port = root.querySelector('.mcp-port-badge code');
        if (port) port.textContent = String(detail.port);
        const maxCpu = root.querySelector('[data-stat="maxCpu"]');
        if (maxCpu) maxCpu.textContent = `${(detail.cpuCores || 0) * 100}%`;
        const max = root.querySelector('[data-stat="maxMemory"]');
        if (max) max.textContent = formatBytes(detail.maxMemoryMb * 1024 * 1024);
        applyRuntime(detail.runtime || {});
        renderPlayers(detail.runtime?.players || []);
      }
    } catch {
      // 轮询期间保留旧状态
    }
  }

  async function openAddons(instance, body) {
    let active = 'plugin';
    let tabPicked = false;
    let data = { plugins: [], mods: [], size: 0 };
    const items = () => (active === 'plugin' ? data.plugins : data.mods);
    const card = (item) => {
      const fallbackIcon = ctx.icon(item.type === 'plugin' ? 'plugin' : 'archive');
      const icon = item.icon ? `<img src="${esc(item.icon)}" alt="" loading="lazy" />` : fallbackIcon;
      const name = item.displayName || item.name || item.file;
      const version = item.version ? `<span>v${esc(item.version)}</span>` : '';
      return `
        <article class="mcp-addon-card ${item.enabled ? '' : 'is-disabled'}">
          <div class="mcp-addon-cover ${item.icon ? 'has-image' : ''}">${icon}</div>
          <div class="mcp-addon-info">
            <div class="mcp-addon-heading"><strong title="${esc(name)}">${esc(name)}</strong>${version}</div>
            <p>${esc(item.description || item.file)}</p>
            <div class="mcp-addon-meta">
              <span>${esc(item.loader || (item.type === 'plugin' ? '插件' : '模组'))}</span>
              <span title="${esc(item.file)}">${esc(item.file)}</span>
              <span>${formatBytes(item.size)}</span>
              <span>${formatDateTime(item.modified)}</span>
            </div>
          </div>
          <div class="mcp-addon-actions">
            <label class="mcp-switch" title="${item.enabled ? '停用' : '启用'}">
              <input type="checkbox" data-addons-toggle data-file="${esc(item.file)}" data-type="${esc(item.type)}" ${item.enabled ? 'checked' : ''} />
              <i></i><span>${item.enabled ? '开启' : '关闭'}</span>
            </label>
            <button class="icon-btn danger-text" data-addons-delete data-file="${esc(item.file)}" data-type="${esc(item.type)}" title="删除" aria-label="删除">${ctx.icon('trash')}</button>
          </div>
        </article>`;
    };
    const render = () => {
      const current = items();
      body.innerHTML = `
        <div class="mcp-addon-toolbar">
          <div class="mcp-addon-tabs">
            <button class="mcp-addon-tab ${active === 'plugin' ? 'is-active' : ''}" data-addons-tab="plugin">
              ${ctx.icon('plugin')}插件 <span>${data.plugins.length}</span>
            </button>
            <button class="mcp-addon-tab ${active === 'mod' ? 'is-active' : ''}" data-addons-tab="mod">
              ${ctx.icon('archive')}模组 <span>${data.mods.length}</span>
            </button>
          </div>
          <div class="mcp-addon-tools">
            <span>合计 ${formatBytes(data.size || 0)}</span>
            <button class="btn btn-ghost btn-sm" data-addons-refresh>${ctx.icon('refresh')}刷新</button>
          </div>
        </div>
        <div class="mcp-addon-list">
          ${current.length ? current.map(card).join('') : `<div class="mcp-addon-empty">没有找到${active === 'plugin' ? '插件' : '模组'}文件</div>`}
        </div>`;
    };
    const load = async () => {
      body.innerHTML = '<div class="mcp-subpage-loading">正在读取模组与插件…</div>';
      try {
        const result = await ctx.api.get(`${API}/admin/addons`, { instance: instance.id });
        data = {
          plugins: result.plugins || [],
          mods: result.mods || [],
          size: Number(result.size) || 0,
        };
        if (!tabPicked) {
          active = data.plugins.length ? 'plugin' : data.mods.length ? 'mod' : 'plugin';
          tabPicked = true;
        }
        render();
      } catch (error) {
        body.innerHTML = `<div class="empty-state compact"><p>${esc(error.message)}</p></div>`;
      }
    };
    const toggle = async (input) => {
      input.disabled = true;
      const file = input.dataset.file;
      const target = input.checked;
      try {
        const result = await ctx.api.post(`${API}/admin/addons/toggle`, {
          instance: instance.id,
          type: input.dataset.type,
          file,
          enabled: target,
        });
        const changed = String(result.file || file).replace(/\.disabled$/i, '');
        ctx.toast(`${target ? '已启用' : '已停用'} ${changed}${result.restartRequired ? '，重启服务器后生效' : ''}`, 'success');
        await load();
      } catch (error) {
        input.checked = !target;
        input.disabled = false;
        ctx.toast(error.message, 'error');
      }
    };
    const remove = async (button) => {
      const file = button.dataset.file;
      const ok = await ctx.confirm({
        title: '删除附加内容',
        message: `确定删除 ${file} 吗？此操作不可撤销。${
          instance.runtime?.running ? '当前实例正在运行，删除后需要重启服务器。' : ''
        }`,
        confirmText: '删除',
        danger: true,
      });
      if (!ok) return;
      try {
        const result = await ctx.api.post(`${API}/admin/addons/delete`, {
          instance: instance.id,
          type: button.dataset.type,
          file,
        });
        ctx.toast(`已删除 ${file}${result.restartRequired ? '，重启服务器后生效' : ''}`, 'success');
        await load();
      } catch (error) {
        ctx.toast(error.message, 'error');
      }
    };
    body.addEventListener('click', (event) => {
      const tab = event.target.closest('[data-addons-tab]');
      if (tab) {
        active = tab.dataset.addonsTab;
        render();
        return;
      }
      if (event.target.closest('[data-addons-refresh]')) {
        load();
        return;
      }
      const removeButton = event.target.closest('[data-addons-delete]');
      if (removeButton) remove(removeButton);
    });
    body.addEventListener('change', (event) => {
      const input = event.target.closest('[data-addons-toggle]');
      if (input) toggle(input);
    });
    await load();
  }

  async function openFeaturePage(feature) {
    if (!detail) return;
    const meta = {
      files: {
        title: '文件管理',
        eyebrow: 'FILES',
        description: '浏览实例目录、上传服务端文件、编辑配置与开通临时 SFTP。',
      },
      config: {
        title: '服务器配置',
        eyebrow: 'SERVER PROPERTIES',
        description: '按分类维护 server.properties，常用项置顶，端口由实例统一锁定。',
      },
      settings: {
        title: '实例设置',
        eyebrow: 'INSTANCE SETTINGS',
        description: '修改实例名称、启动参数、端口协议、附加端口和域名。',
      },
      java: {
        title: 'Java 设置',
        eyebrow: 'JAVA RUNTIME',
        description: '识别、添加或下载 Java，并选择实例启动时使用的版本。',
      },
      addons: {
        title: '模组 / 插件',
        eyebrow: 'ADDONS',
        description: '查看实例 plugins 与 mods 目录中已安装的插件和模组。',
      },
    }[feature];
    if (!meta) return;
    stopConsole();
    generation += 1;
    mode = 'subpage';
    const instance = detail;
    root.innerHTML = `
      <section class="mcp-page mcp-subpage">
        <header class="mcp-subpage-head">
          <button class="btn btn-ghost btn-sm" data-subpage-back>${ctx.icon('arrow')}返回实例</button>
          <div class="mcp-subpage-title">
            <p class="eyebrow">${meta.eyebrow} / ${esc(instance.id)}</p>
            <h2>${meta.title}</h2>
            <p>${meta.description}</p>
          </div>
          <span class="mcp-port-badge">${ctx.icon('server')}${esc(instance.name)} · <code>${instance.port}</code></span>
        </header>
        <div class="mcp-subpage-body" data-subpage-body></div>
      </section>`;
    const body = root.querySelector('[data-subpage-body]');
    try {
      let cleanup = null;
      if (feature === 'files') {
        cleanup = await openFileManager(ctx, instance, () => {}, body);
      } else if (feature === 'config') {
        await openConfig(ctx, instance, () => {}, body);
      } else if (feature === 'settings') {
        await openInstanceSettings(ctx, instance, instance, (updated) => {
          if (updated) detail = { ...detail, ...updated };
        }, body);
      } else if (feature === 'java') {
        cleanup = await openJavaManager(ctx, instance, (updated) => {
          if (updated) detail = { ...detail, ...updated };
        }, body);
      } else if (feature === 'addons') {
        await openAddons(instance, body);
      }
      subpageCleanup = typeof cleanup === 'function' ? cleanup : null;
    } catch (error) {
      body.innerHTML = `<div class="empty-state compact"><p>${esc(error.message)}</p></div>`;
    }
  }

  function closeFeaturePage() {
    if (subpageCleanup) {
      try {
        subpageCleanup();
      } catch {
        // 页面退出时忽略清理异常
      }
      subpageCleanup = null;
    }
    mode = 'detail';
    renderDetail();
    startConsole();
  }

  async function createInstance() {
    const form = document.createElement('div');
    form.innerHTML = `
      <form class="form-stack mcp-create-form">
        <div class="mcp-create-note">
          ${ctx.icon('sparkles')}
          <div><strong>端口自动分配</strong><span>系统会从“可用于 MC”的已登记端口中按从小到大分配，并自动写入 server.properties。</span></div>
        </div>
        <label class="field"><span>服务器名称</span><input name="name" required maxlength="64" placeholder="例如 星空社生存服" /></label>
        <label class="field"><span>启动命令</span><textarea name="startup" rows="3" spellcheck="false">java -Xms512M -Xmx1024M -jar server.jar nogui</textarea></label>
        <div class="form-grid two">
          <label class="field"><span>CPU 计算核心数</span><input name="cpuCores" type="number" min="1" max="256" value="1" /></label>
          <label class="field"><span>最大内存（MB）</span><input name="maxMemoryMb" type="number" min="256" max="65536" step="1" value="1024" /></label>
        </div>
        <p class="field-hint">创建后可通过文件管理上传服务端 jar；启动前请确认 eula.txt 已同意。端口和常用配置可在实例设置与服务器配置中调整。</p>
      </form>`;
    ctx.ui.openModal({
      title: '新建服务器实例',
      content: form,
      size: 'md',
      actions: [
        { label: '取消', className: 'btn-ghost' },
        {
          label: '创建实例',
          className: 'btn-primary',
          onClick: async ({ close, button }) => {
            const fields = form.querySelector('form');
            if (!fields.reportValidity()) return false;
            setLoading(ctx, button, true, '创建中…');
            try {
              const result = await ctx.api.post(`${API}/admin/instances`, {
                name: fields.elements.name.value.trim(),
                startup: fields.elements.startup.value.trim(),
                cpuCores: Number(fields.elements.cpuCores.value),
                maxMemoryMb: Number(fields.elements.maxMemoryMb.value),
              });
              ctx.toast(`实例已创建，分配端口 ${result.allocatedPort}`, 'success');
              close();
              await loadHome({ silent: true });
            } catch (error) {
              ctx.toast(error.message, 'error');
              setLoading(ctx, button, false);
              return false;
            }
            return true;
          },
        },
      ],
    });
    setTimeout(() => form.querySelector('input[name="name"]')?.focus(), 40);
  }

  function commandHistoryList() {
    const key = detailId || 'default';
    let list = commandHistory.get(key);
    if (!list) {
      list = [];
      commandHistory.set(key, list);
    }
    return list;
  }

  function hideCommandSuggestions() {
    const box = root.querySelector('[data-command-suggest]');
    if (box) {
      box.hidden = true;
      box.innerHTML = '';
    }
    completionState = null;
  }

  function computeCommandCompletion(value, cursor) {
    const before = value.slice(0, cursor);
    const start = before.lastIndexOf(' ') + 1;
    let token = before.slice(start);
    const after = value.slice(cursor);
    const preceding = value.slice(0, start).trim();
    const parts = preceding ? preceding.split(/\s+/) : [];
    let slash = '';
    if (!parts.length && token.startsWith('/')) {
      slash = '/';
      token = token.slice(1);
    }
    if (!parts.length) {
      const prefix = token.toLowerCase();
      if (!prefix && !slash) return null;
      const matches = MC_COMMANDS.filter((command) => command.startsWith(prefix));
      if (!matches.length) return null;
      return {
        start: start + slash.length,
        end: cursor,
        before: value.slice(0, start + slash.length),
        after,
        matches,
        isCommand: true,
      };
    }
    const command = parts[0].replace(/^\//, '');
    const argIndex = parts.length - 1;
    const pathKey = [command, ...parts.slice(1)].join(' ');
    let values = MC_ARGUMENTS[pathKey]
      || (argIndex === 0 ? MC_ARGUMENTS[command] : null)
      || [];
    if (MC_PLAYER_ARGS[command]?.includes(argIndex)) {
      values = values.concat(detail?.runtime?.players || [], ['@a', '@p', '@r', '@s']);
    }
    const prefix = token.toLowerCase();
    const matches = [...new Set(values)].filter((entry) => !prefix || String(entry).toLowerCase().startsWith(prefix));
    if (!matches.length) return null;
    return {
      start,
      end: cursor,
      before: value.slice(0, start),
      after,
      matches,
      isCommand: false,
    };
  }

  function applyCommandCompletion(input, state, index) {
    if (!state || !state.matches.length) return;
    const match = state.matches[index];
    const next = state.before + match + ' ' + state.after.replace(/^\s+/, '');
    input.value = next;
    const caret = state.before.length + match.length + 1;
    input.setSelectionRange(caret, caret);
    state.appliedValue = next;
    state.index = index;
    completionState = state.matches.length > 1 ? state : null;
    renderCommandSuggestions(state, index);
    input.focus();
  }

  function renderCommandSuggestions(state, activeIndex = -1) {
    const box = root.querySelector('[data-command-suggest]');
    if (!box) return;
    if (!state || !state.matches.length) {
      box.hidden = true;
      box.innerHTML = '';
      return;
    }
    const shown = state.matches.slice(0, 12);
    box.hidden = false;
    box.innerHTML = `
      <div class="mcp-command-suggest-head"><span>Tab 补全</span><small>${state.matches.length} 个匹配</small></div>
      <div class="mcp-command-suggest-list">
        ${shown.map((match, index) => `
          <button type="button" class="mcp-command-suggest-item ${index === activeIndex ? 'is-active' : ''}" data-command-complete="${esc(match)}">${esc(match)}</button>
        `).join('')}
        ${state.matches.length > shown.length ? `<span class="mcp-command-suggest-more">还有 ${state.matches.length - shown.length} 个…</span>` : ''}
      </div>`;
  }

  function onCommandInput(event) {
    const input = event.target.closest('[data-command-input]');
    if (!input) return;
    historyIndex = -1;
    historyDraft = input.value;
    const state = computeCommandCompletion(input.value, input.selectionStart);
    completionState = state;
    renderCommandSuggestions(state, state ? 0 : -1);
  }

  function onCommandKeydown(event) {
    const input = event.target.closest('[data-command-input]');
    if (!input) return;
    if (event.key === 'ArrowUp' || event.key === 'ArrowDown') {
      const list = commandHistoryList();
      if (!list.length) return;
      event.preventDefault();
      if (event.key === 'ArrowUp') {
        if (historyIndex === -1) {
          historyDraft = input.value;
          historyIndex = list.length - 1;
        } else {
          historyIndex = Math.max(0, historyIndex - 1);
        }
        input.value = list[historyIndex];
      } else {
        if (historyIndex === -1) return;
        if (historyIndex < list.length - 1) {
          historyIndex += 1;
          input.value = list[historyIndex];
        } else {
          historyIndex = -1;
          input.value = historyDraft;
        }
      }
      const caret = input.value.length;
      input.setSelectionRange(caret, caret);
      hideCommandSuggestions();
      return;
    }
    if (event.key === 'Tab') {
      let state = completionState;
      if (state && state.appliedValue === input.value) {
        event.preventDefault();
        applyCommandCompletion(input, state, (state.index + 1) % state.matches.length);
        return;
      }
      state = computeCommandCompletion(input.value, input.selectionStart);
      if (!state || !state.matches.length) return;
      event.preventDefault();
      applyCommandCompletion(input, state, 0);
      return;
    }
    if (event.key === 'Escape') hideCommandSuggestions();
  }

  function onCommandPick(event) {
    const button = event.target.closest('[data-command-complete]');
    if (!button) return;
    const input = root.querySelector('[data-command-input]');
    if (!input) return;
    let state = completionState || computeCommandCompletion(input.value, input.selectionStart);
    if (!state) return;
    const index = state.matches.indexOf(button.dataset.commandComplete);
    if (index < 0) return;
    event.preventDefault();
    applyCommandCompletion(input, state, index);
    hideCommandSuggestions();
  }

  async function sendCommand(input) {
    const value = input?.value.trim();
    if (!value || !detailId) return;
    try {
      await ctx.api.post(`${API}/admin/console`, { instance: detailId, command: value });
      const list = commandHistoryList();
      if (list[list.length - 1] !== value) list.push(value);
      if (list.length > 200) list.shift();
      historyIndex = -1;
      historyDraft = '';
      hideCommandSuggestions();
      input.value = '';
      input.focus();
    } catch (error) {
      ctx.toast(error.message, 'error');
    }
  }

  function onRootClick(event) {
    const target = event.target.closest('button, article, a');
    if (!target) return;
    if (target.dataset.retry !== undefined) {
      loadHome();
      return;
    }
    if (target.dataset.homeAction) {
      const action = target.dataset.homeAction;
      if (action === 'new') createInstance();
      else if (action === 'refresh') loadHome();
      else if (action === 'sftp') openSftpSettings(ctx);
      return;
    }
    if (target.dataset.openInstance) {
      openDetail(target.dataset.openInstance);
      return;
    }
    if (target.dataset.cardAction) {
      const id = target.dataset.id;
      const action = target.dataset.cardAction;
      if (action === 'detail') {
        openDetail(id);
        return;
      }
      performAction(id, action, target);
      return;
    }
    if (target.dataset.backHome === '') {
      detailId = null;
      stopConsole();
      renderHome();
      loadHome({ silent: true });
      return;
    }
    if (target.dataset.detailAction) {
      performAction(detailId, target.dataset.detailAction, target);
      return;
    }
    if (target.dataset.player) {
      const input = root.querySelector('[data-command-input]');
      if (input) {
        input.value = target.dataset.player;
        input.focus();
      }
      return;
    }
    if (target.dataset.fillCommand !== undefined) {
      const input = root.querySelector('[data-command-input]');
      if (input) {
        input.value = target.dataset.fillCommand;
        input.focus();
        input.setSelectionRange(input.value.length, input.value.length);
      }
      return;
    }
    if (target.dataset.clearConsole !== undefined) {
      logLines = [];
      const box = root.querySelector('[data-console]');
      if (box) box.innerHTML = '';
      return;
    }
    if (target.dataset.subpageBack !== undefined) {
      closeFeaturePage();
      return;
    }
    if (target.dataset.feature && detail) {
      openFeaturePage(target.dataset.feature);
    }
  }

  function onRootSubmit(event) {
    const form = event.target.closest('[data-command-form]');
    if (!form) return;
    event.preventDefault();
    sendCommand(form.querySelector('[data-command-input]'));
  }

  root.addEventListener('click', onRootClick);
  root.addEventListener('submit', onRootSubmit);
  root.addEventListener('keydown', onCommandKeydown);
  root.addEventListener('input', onCommandInput);
  root.addEventListener('mousedown', onCommandPick);
  await loadHome();
  homeTimer = setInterval(() => {
    if (mode === 'home' && !document.hidden) loadHome({ silent: true });
  }, HOME_INTERVAL);

  return () => {
    disposed = true;
    generation += 1;
    stopConsole();
    if (subpageCleanup) {
      try {
        subpageCleanup();
      } catch {
        // 忽略退出清理异常
      }
      subpageCleanup = null;
    }
    if (homeTimer) clearInterval(homeTimer);
    root.removeEventListener('click', onRootClick);
    root.removeEventListener('submit', onRootSubmit);
  };
}

function stripAnsi(value) {
  return String(value ?? '').replace(/\u001b\[[0-9;]*m/g, '').replace(/§./g, '');
}
