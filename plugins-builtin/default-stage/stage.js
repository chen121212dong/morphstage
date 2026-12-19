(() => {
  const bootStart = performance.now();
  const RELOAD_STAMP_KEY = 'morphstage.lastHotReloadStart';

  const els = {
    indicator: document.getElementById('ws-indicator'),
    badge: document.getElementById('kernel-badge'),
    state: document.getElementById('status-state'),
    version: document.getElementById('status-version'),
    platform: document.getElementById('status-platform'),
    ws: document.getElementById('status-ws'),
    reloads: document.getElementById('status-reloads'),
    timing: document.getElementById('status-timing'),
    gitBranch: document.getElementById('git-branch'),
    gitHead: document.getElementById('git-head'),
    gitClean: document.getElementById('git-clean'),
    log: document.getElementById('event-log'),
  };

  let ws = null;
  let reconnectTimer = null;
  let reconnectAttempt = 0;
  let darkStatusIcons = false;
  const logLines = [];

  function appendLog(msg) {
    const time = new Date().toLocaleTimeString('zh-CN', { hour12: false });
    logLines.push(`[${time}] ${msg}`);
    if (logLines.length > 30) {
      logLines.shift();
    }
    if (els.log) {
      els.log.textContent = logLines.join('\n');
      els.log.scrollTop = els.log.scrollHeight;
    }
  }

  function getBridge() {
    return typeof window.MorphStageBridge === 'object' && window.MorphStageBridge !== null
      ? window.MorphStageBridge
      : null;
  }

  function recordLoadTiming() {
    const loadMs = Math.max(1, Math.round(performance.now() - bootStart));
    let reloadMsText = '首屏';
    try {
      const prevStamp = sessionStorage.getItem(RELOAD_STAMP_KEY);
      if (prevStamp) {
        sessionStorage.removeItem(RELOAD_STAMP_KEY);
        const reloadMs = Math.max(1, Date.now() - Number.parseInt(prevStamp, 10));
        reloadMsText = `热重载 ${reloadMs} ms`;
        getBridge()?.reportHotReload?.(reloadMs);
      } else {
        getBridge()?.reportStageReady?.(loadMs);
      }
    } catch {
      // Ignore storage errors in restricted contexts
    }
    if (els.timing) {
      els.timing.textContent = `${loadMs} ms（${reloadMsText}）`;
    }
  }

  async function refreshStatus() {
    try {
      const [healthRes, statusRes] = await Promise.all([
        fetch('/api/v1/health', { credentials: 'same-origin', cache: 'no-store' }),
        fetch('/api/v1/status', { credentials: 'same-origin', cache: 'no-store' }),
      ]);

      if (!healthRes.ok || !statusRes.ok) {
        throw new Error(`HTTP ${healthRes.status}/${statusRes.status}`);
      }

      const health = await healthRes.json();
      const status = await statusRes.json();

      if (els.badge) els.badge.textContent = `内核就绪 · ${status.version}`;
      if (els.state) els.state.textContent = `${status.status} (PID ${health.pid})`;
      if (els.version) els.version.textContent = status.version;
      if (els.platform) els.platform.textContent = `${health.platform} / ${health.arch}`;
      if (els.reloads) els.reloads.textContent = String(status.hotReload?.reloadCount ?? 0);
      if (els.gitBranch) els.gitBranch.textContent = status.git?.branch || '—';
      if (els.gitHead) els.gitHead.textContent = status.git?.headCommit ? status.git.headCommit.slice(0, 10) : '—';
      if (els.gitClean) els.gitClean.textContent = status.git?.clean ? '干净' : '有未提交修改';
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      if (els.badge) els.badge.textContent = '内核未授权或离线';
      appendLog(`状态拉取失败: ${msg}`);
    }
  }

  function connectWebSocket() {
    if (reconnectTimer) {
      clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }
    const wsProto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
    const wsUrl = `${wsProto}//${window.location.host}/ws`;

    try {
      ws = new WebSocket(wsUrl);
    } catch (err) {
      appendLog(`WebSocket 初始化失败: ${String(err)}`);
      return;
    }

    ws.addEventListener('open', () => {
      reconnectAttempt = 0;
      if (els.indicator) {
        els.indicator.classList.remove('disconnected');
        els.indicator.classList.add('connected');
      }
      if (els.ws) els.ws.textContent = '已连接';
      appendLog('WS 鉴权握手成功');
    });

    ws.addEventListener('message', (event) => {
      try {
        const envelope = JSON.parse(String(event.data));
        if (envelope.type === 'kernel.ready') {
          appendLog(`收到 kernel.ready (${envelope.payload?.version ?? ''})`);
          void refreshStatus();
          return;
        }
        if (envelope.type === 'pong') {
          appendLog(`收到 pong (serverTime=${envelope.payload?.serverTime ?? ''})`);
          return;
        }
        if (envelope.type === 'stage.reload') {
          if (window.__morphstageReloading) {
            return;
          }
          window.__morphstageReloading = true;
          appendLog(`收到 stage.reload (#${envelope.payload?.reloadCount ?? '?'})，执行热重载...`);
          try {
            sessionStorage.setItem(RELOAD_STAMP_KEY, String(Date.now()));
          } catch {
            // ignore
          }
          // When hosted inside Android MainStageWebView, the native shell owns stage.reload
          // (it refreshes the HttpOnly session cookie first, then reloads the WebView) so we
          // avoid a dual-reload race. Fall back to browser reload only when standalone.
          if (!getBridge()) {
            window.location.reload();
          } else {
            // Safety reset in case native reload is suppressed/retried later.
            setTimeout(() => {
              window.__morphstageReloading = false;
            }, 3000);
          }
          return;
        }
        if (envelope.type === 'git.updated') {
          appendLog(`收到 git.updated (${envelope.payload?.action ?? ''})`);
          void refreshStatus();
        }
      } catch {
        appendLog('收到非 JSON WS 帧');
      }
    });

    ws.addEventListener('close', () => {
      if (els.indicator) {
        els.indicator.classList.remove('connected');
        els.indicator.classList.add('disconnected');
      }
      reconnectAttempt += 1;
      const delayMs = Math.min(15000, 1000 * Math.pow(2, Math.min(reconnectAttempt - 1, 4)));
      if (els.ws) els.ws.textContent = `已断开，${(delayMs / 1000).toFixed(0)}s 后重连`;
      // If repeated reconnects fail inside Android WebView (e.g. 12h cookie expired or kernel restarted),
      // ask the native host bridge to refresh the HttpOnly stage session cookie and reload.
      if (reconnectAttempt > 0 && reconnectAttempt % 4 === 0) {
        const bridge = getBridge();
        if (bridge && typeof bridge.requestStageReload === 'function') {
          appendLog('WS 连续重连失败，请求原生壳刷新主舞台会话...');
          try {
            bridge.requestStageReload();
          } catch {
            // ignore bridge error
          }
        }
      }
      reconnectTimer = setTimeout(connectWebSocket, delayMs);
    });
  }

  document.getElementById('btn-bridge-ping')?.addEventListener('click', () => {
    const bridge = getBridge();
    if (!bridge || typeof bridge.ping !== 'function') {
      appendLog('原生桥未注入（当前可能运行在独立浏览器环境）');
      return;
    }
    const reply = bridge.ping();
    appendLog(`原生桥响应: ${reply}`);
  });

  document.getElementById('btn-statusbar-toggle')?.addEventListener('click', () => {
    darkStatusIcons = !darkStatusIcons;
    const bridge = getBridge();
    if (bridge && typeof bridge.setStatusBarStyle === 'function') {
      bridge.setStatusBarStyle(darkStatusIcons);
      appendLog(`已请求状态栏图标切换: darkIcons=${darkStatusIcons}`);
    } else {
      appendLog('原生状态栏桥不可用（非 Android 主舞台容器）');
    }
  });

  document.getElementById('btn-ws-ping')?.addEventListener('click', () => {
    if (!ws || ws.readyState !== WebSocket.OPEN) {
      appendLog('WS 尚未连接');
      return;
    }
    ws.send(
      JSON.stringify({
        id: `ping_${Date.now()}`,
        type: 'ping',
        timestamp: Date.now(),
        payload: {},
      })
    );
    appendLog('已发送 WS ping');
  });

  document.getElementById('btn-refresh-status')?.addEventListener('click', () => {
    void refreshStatus();
  });

  window.addEventListener('load', () => {
    recordLoadTiming();
    void refreshStatus();
    connectWebSocket();
  });
})();
