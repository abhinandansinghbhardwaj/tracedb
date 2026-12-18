const txSlots = {
  a: null,
  b: null
};

let latestState = null;

async function api(url, method = 'GET', body = null) {
  const opts = { method, headers: {} };
  if (body !== null) {
    opts.headers['Content-Type'] = 'application/json';
    opts.body = JSON.stringify(body);
  }
  const res = await fetch(url, opts);
  const data = await res.json();
  if (!res.ok) {
    throw new Error(data.error || 'Request failed');
  }
  return data;
}

function showToast(msg) {
  const el = document.getElementById('toast');
  el.textContent = msg;
  el.classList.remove('hidden');
  clearTimeout(window.__toastTimer);
  window.__toastTimer = setTimeout(() => el.classList.add('hidden'), 3200);
}

async function refreshState() {
  try {
    latestState = await api('/api/state');
    renderStats(latestState.stats);
    renderEntries(latestState.entries);
    renderBTree(latestState.btree);
    renderTxSlots(latestState.transactions);
    renderWaitForGraph(latestState.transactions, latestState.waitForGraph, latestState.locks);
    renderTraces(latestState.traces);
    renderWal(latestState.walPreview);
  } catch (err) {
    console.error('State refresh error:', err);
  }
}

function renderStats(s) {
  document.getElementById('stat-keys').textContent = s.activeKeys;
  document.getElementById('stat-height').textContent = s.btreeHeight;
  document.getElementById('stat-nodes').textContent = `${s.btreeNodes} / ${s.btreeSplits}`;
  document.getElementById('stat-wal').textContent = `${s.walSizeBytes} B (${s.walRecords})`;
  document.getElementById('stat-version').textContent = `v${s.globalVersion}`;
}

function renderEntries(entries) {
  const tbody = document.getElementById('entries-body');
  if (!entries || entries.length === 0) {
    tbody.innerHTML = '<tr><td colspan="4" class="empty">No keys yet. Click "Seed Demo Data" or run SET.</td></tr>';
    return;
  }
  tbody.innerHTML = entries.map(e => `
    <tr onclick="fillKv(${JSON.stringify(e.key).replace(/"/g, '&quot;')}, ${JSON.stringify(e.value).replace(/"/g, '&quot;')})">
      <td class="mono">${escHtml(e.key)}</td>
      <td class="mono">${escHtml(e.value)}</td>
      <td class="mono">v${e.version} (${e.versionsCount})</td>
      <td class="mono">@${e.offset}</td>
    </tr>
  `).join('');
}

function fillKv(k, v) {
  document.getElementById('kv-key').value = k;
  document.getElementById('kv-val').value = v;
}

async function kvSet() {
  const key = document.getElementById('kv-key').value.trim();
  const value = document.getElementById('kv-val').value;
  if (!key) return showToast('Please enter a key.');
  try {
    const res = await api('/api/set', 'POST', { key, value });
    document.getElementById('kv-result').textContent = `SET '${key}' = '${value}' -> OK (persisted @ WAL byte ${res.offset})`;
    await refreshState();
  } catch (e) {
    document.getElementById('kv-result').textContent = `ERROR: ${e.message}`;
    showToast(e.message);
  }
}

async function kvGet() {
  const key = document.getElementById('kv-key').value.trim();
  if (!key) return showToast('Please enter a key to lookup.');
  try {
    const res = await api('/api/get?key=' + encodeURIComponent(key));
    if (res.found) {
      document.getElementById('kv-result').textContent =
        `GET '${key}' -> "${res.value}" (B-Tree -> WAL offset @${res.offset} in ${res.latencyUs} us)`;
    } else {
      document.getElementById('kv-result').textContent = `GET '${key}' -> (nil) [${res.latencyUs} us]`;
    }
  } catch (e) {
    showToast(e.message);
  }
}

async function kvDelete() {
  const key = document.getElementById('kv-key').value.trim();
  if (!key) return showToast('Please enter a key to delete.');
  try {
    const res = await api('/api/delete', 'POST', { key });
    document.getElementById('kv-result').textContent =
      res.deleted ? `DEL '${key}' -> Tombstone written & key removed from B-Tree.` : `DEL '${key}' -> (not found)`;
    await refreshState();
  } catch (e) {
    showToast(e.message);
  }
}

async function seedDemo() {
  await api('/api/seed', 'POST', {});
  showToast('Seeded 8 demo records (watch B-Tree split!)');
  await refreshState();
}

async function compactWal() {
  const res = await api('/api/compact', 'POST', {});
  showToast(`WAL compacted! Reclaimed ${res.reclaimedBytes} bytes.`);
  await refreshState();
}

async function resetDb() {
  await api('/api/reset', 'POST', {});
  txSlots.a = null;
  txSlots.b = null;
  document.getElementById('tx-a-log').textContent = 'Waiting for commands...';
  document.getElementById('tx-b-log').textContent = 'Waiting for commands...';
  document.getElementById('bench-box').classList.add('hidden');
  showToast('Database & WAL reset.');
  await refreshState();
}

async function runBenchmark() {
  showToast('Running 20,000-record Linear Scan vs B-Tree benchmark...');
  try {
    const r = await api('/api/benchmark', 'POST', {});
    const box = document.getElementById('bench-box');
    const maxMs = Math.max(r.linearScanMs, r.btreeLookupMs, 1);
    const linPct = Math.max(4, (r.linearScanMs / maxMs) * 100);
    const btPct = Math.max(3, (r.btreeLookupMs / maxMs) * 100);
    box.innerHTML = `
      <div style="display:flex;justify-content:space-between;font-size:12px;">
        <strong>Benchmark (${r.recordCount.toLocaleString()} keys, ${r.queryCount.toLocaleString()} lookups)</strong>
        <span style="color:#6ee7b7;font-family:var(--mono);">${r.speedupFactor}x faster (${r.latencyReductionPct}% less latency)</span>
      </div>
      <div class="bench-bar-row">
        <span>Linear Scan</span>
        <div class="bench-track"><div class="bench-fill-linear" style="width:${linPct}%"></div></div>
        <span>${r.linearScanMs} ms</span>
      </div>
      <div class="bench-bar-row">
        <span>B-Tree Index</span>
        <div class="bench-track"><div class="bench-fill-btree" style="width:${btPct}%"></div></div>
        <span>${r.btreeLookupMs} ms</span>
      </div>
      <div style="font-size:11px;color:var(--muted);font-family:var(--mono);">
        Insert Throughput: ${Number(r.writesPerSec).toLocaleString()} writes/sec | Tree Height: ${r.btreeHeight} | Splits: ${r.btreeSplits}
      </div>
    `;
    box.classList.remove('hidden');
    showToast(`Benchmark complete: B-Tree was ${r.speedupFactor}x faster!`);
  } catch (e) {
    showToast('Benchmark error: ' + e.message);
  }
}

// --- Transaction Lab ---

async function txBegin(slot) {
  const tx = await api('/api/tx/begin', 'POST', {});
  txSlots[slot] = tx.txId;
  document.getElementById(`tx-${slot}-log`).textContent =
    `Started TX-${tx.txId} with MVCC snapshot @ v${tx.readSnapshotTs}`;
  await refreshState();
}

async function txGet(slot) {
  const txId = txSlots[slot];
  if (!txId) return showToast(`Click BEGIN on Slot ${slot.toUpperCase()} first.`);
  const key = document.getElementById(`tx-${slot}-key`).value.trim();
  const res = await api('/api/tx/get', 'POST', { txId, key });
  document.getElementById(`tx-${slot}-log`).textContent =
    `[${res.status}] GET '${key}' => ${res.value !== null ? '"' + res.value + '"' : '(nil)'} | ${res.message}`;
  await refreshState();
}

async function txSet(slot) {
  const txId = txSlots[slot];
  if (!txId) return showToast(`Click BEGIN on Slot ${slot.toUpperCase()} first.`);
  const key = document.getElementById(`tx-${slot}-key`).value.trim();
  const value = document.getElementById(`tx-${slot}-val`).value;
  const res = await api('/api/tx/set', 'POST', { txId, key, value });
  document.getElementById(`tx-${slot}-log`).textContent = `[${res.status}] ${res.message}`;
  if (res.status === 'DEADLOCK_ABORTED') {
    showToast(`DEADLOCK CAUGHT! Aborted TX-${txId}.`);
  }
  await refreshState();
}

async function txCommit(slot) {
  const txId = txSlots[slot];
  if (!txId) return showToast(`No active TX in Slot ${slot.toUpperCase()}.`);
  const res = await api('/api/tx/commit', 'POST', { txId });
  document.getElementById(`tx-${slot}-log`).textContent = `[${res.status}] ${res.message}`;
  await refreshState();
}

async function txRollback(slot) {
  const txId = txSlots[slot];
  if (!txId) return showToast(`No active TX in Slot ${slot.toUpperCase()}.`);
  const res = await api('/api/tx/rollback', 'POST', { txId });
  document.getElementById(`tx-${slot}-log`).textContent = `[${res.status}] ${res.message}`;
  await refreshState();
}

function renderTxSlots(transactions) {
  const byId = {};
  (transactions || []).forEach(t => { byId[t.txId] = t; });

  ['a', 'b'].forEach(slot => {
    const id = txSlots[slot];
    const tx = id ? byId[id] : null;
    const titleEl = document.getElementById(`tx-${slot}-title`);
    const statusEl = document.getElementById(`tx-${slot}-status`);
    const metaEl = document.getElementById(`tx-${slot}-meta`);

    if (!tx) {
      titleEl.textContent = `Slot ${slot.toUpperCase()} (No Active TX)`;
      statusEl.textContent = 'IDLE';
      statusEl.className = 'status-dot';
      metaEl.textContent = 'Click BEGIN to open an MVCC snapshot';
      return;
    }

    titleEl.textContent = `Slot ${slot.toUpperCase()} -> TX-${tx.txId}`;
    let stateLabel = tx.status;
    let css = tx.status.toLowerCase();
    if (tx.status === 'ACTIVE' && tx.waitingOnKey) {
      stateLabel = 'WAITING';
      css = 'waiting';
    }
    statusEl.textContent = stateLabel;
    statusEl.className = `status-dot ${css}`;

    const locksText = tx.heldLocks.length ? `Locks: [${tx.heldLocks.join(', ')}]` : 'Locks: none';
    metaEl.textContent = `Snapshot @ v${tx.readSnapshotTs} | ${locksText}`;
  });
}

// Guided 1-Click Demos

async function runMvccDemo() {
  showToast('Running MVCC Snapshot Isolation Demo...');
  await api('/api/set', 'POST', { key: 'account:alice', value: '1000' });
  const txA = await api('/api/tx/begin', 'POST', {});
  const txB = await api('/api/tx/begin', 'POST', {});
  txSlots.a = txA.txId;
  txSlots.b = txB.txId;

  document.getElementById('tx-a-key').value = 'account:alice';
  document.getElementById('tx-b-key').value = 'account:alice';
  document.getElementById('tx-b-val').value = '2500';

  // TX-B updates alice to 2500 and commits
  await api('/api/tx/set', 'POST', { txId: txB.txId, key: 'account:alice', value: '2500' });
  const commitB = await api('/api/tx/commit', 'POST', { txId: txB.txId });
  document.getElementById('tx-b-log').textContent =
    `[COMMITTED] Updated account:alice -> 2500 (${commitB.message})`;

  // TX-A reads alice under its older snapshot!
  const readA = await api('/api/tx/get', 'POST', { txId: txA.txId, key: 'account:alice' });
  document.getElementById('tx-a-log').textContent =
    `[MVCC ISOLATED] Read account:alice = "${readA.value}"! ${readA.message}`;

  await refreshState();
  showToast('MVCC Proof: TX-A still sees 1000 even after TX-B committed 2500!');
}

async function runDeadlockDemo() {
  showToast('Running Live Deadlock Cycle Demo...');
  await api('/api/set', 'POST', { key: 'account:alice', value: '1000' });
  await api('/api/set', 'POST', { key: 'account:bob', value: '2500' });

  const txA = await api('/api/tx/begin', 'POST', {});
  const txB = await api('/api/tx/begin', 'POST', {});
  txSlots.a = txA.txId;
  txSlots.b = txB.txId;

  document.getElementById('tx-a-key').value = 'account:bob';
  document.getElementById('tx-a-val').value = '999';
  document.getElementById('tx-b-key').value = 'account:alice';
  document.getElementById('tx-b-val').value = '888';

  // Step 1: TX-A locks alice, TX-B locks bob
  await api('/api/tx/set', 'POST', { txId: txA.txId, key: 'account:alice', value: '900' });
  await api('/api/tx/set', 'POST', { txId: txB.txId, key: 'account:bob', value: '2400' });

  // Step 2: TX-A requests bob -> WAITING on TX-B
  const waitA = await api('/api/tx/set', 'POST', { txId: txA.txId, key: 'account:bob', value: '999' });
  document.getElementById('tx-a-log').textContent = `[${waitA.status}] ${waitA.message}`;

  // Step 3: TX-B requests alice -> DEADLOCK CYCLE detected by DFS!
  const dlB = await api('/api/tx/set', 'POST', { txId: txB.txId, key: 'account:alice', value: '888' });
  document.getElementById('tx-b-log').textContent = `[${dlB.status}] ${dlB.message}`;

  await refreshState();
  showToast('DFS detected circular wait and aborted TX-B automatically!');
}

// --- SVG B-Tree Renderer ---

function renderBTree(root) {
  const svg = document.getElementById('btree-svg');
  if (!root || !root.keys || root.keys.length === 0) {
    svg.innerHTML = `<text x="410" y="160" text-anchor="middle" fill="#64748b" font-size="14" font-family="monospace">
      B-Tree is empty. Insert keys or click "Seed Demo Data".
    </text>`;
    return;
  }

  // Group nodes by depth level
  const levels = [];
  function collect(node, depth, parentRef) {
    if (!levels[depth]) levels[depth] = [];
    const entry = { node, depth, parentRef, x: 0, y: 0, width: 0 };
    levels[depth].push(entry);
    if (node.children) {
      node.children.forEach(c => collect(c, depth + 1, entry));
    }
  }
  collect(root, 0, null);

  const levelHeight = 86;
  const paddingX = 24;
  const maxWidth = 820;

  // Measure each level width and assign coordinates
  let svgWidth = maxWidth;
  levels.forEach((lvl, depth) => {
    const nodeWidths = lvl.map(item => Math.max(82, item.node.keys.reduce((acc, k) => acc + Math.max(44, k.length * 7.2 + 16), 0)));
    const totalRowW = nodeWidths.reduce((a, b) => a + b, 0) + (lvl.length + 1) * 18;
    if (totalRowW > svgWidth) svgWidth = totalRowW + paddingX;
  });

  const svgHeight = Math.max(280, levels.length * levelHeight + 48);
  svg.setAttribute('viewBox', `0 0 ${svgWidth} ${svgHeight}`);

  levels.forEach((lvl, depth) => {
    const widths = lvl.map(item => Math.max(82, item.node.keys.reduce((acc, k) => acc + Math.max(44, k.length * 7.2 + 16), 0)));
    const totalW = widths.reduce((a, b) => a + b, 0);
    const gap = Math.max(16, (svgWidth - totalW) / (lvl.length + 1));
    let cursorX = gap;

    lvl.forEach((item, idx) => {
      item.width = widths[idx];
      item.x = cursorX + item.width / 2;
      item.y = 42 + depth * levelHeight;
      cursorX += item.width + gap;
    });
  });

  let markup = '';

  // Draw edges first
  levels.forEach(lvl => {
    lvl.forEach(item => {
      if (item.parentRef) {
        const x1 = item.parentRef.x;
        const y1 = item.parentRef.y + 18;
        const x2 = item.x;
        const y2 = item.y - 18;
        const midY = (y1 + y2) / 2;
        markup += `<path d="M ${x1} ${y1} C ${x1} ${midY}, ${x2} ${midY}, ${x2} ${y2}" fill="none" stroke="#334155" stroke-width="2" />`;
      }
    });
  });

  // Draw nodes
  levels.forEach(lvl => {
    lvl.forEach(item => {
      const left = item.x - item.width / 2;
      const top = item.y - 17;
      const h = 34;
      const fill = item.node.leaf ? '#13263a' : '#1f1d3a';
      const stroke = item.node.leaf ? '#06b6d4' : '#a855f7';

      markup += `<rect x="${left}" y="${top}" width="${item.width}" height="${h}" rx="7" fill="${fill}" stroke="${stroke}" stroke-width="1.6" />`;
      markup += `<text x="${left + 5}" y="${top - 5}" fill="#64748b" font-size="9" font-family="monospace">#${item.node.id} ${item.node.leaf ? 'LEAF' : 'INT'}</text>`;

      let cx = left;
      const keys = item.node.keys;
      const cellWidths = keys.map(k => Math.max(44, k.length * 7.2 + 16));
      const sumCell = cellWidths.reduce((a, b) => a + b, 0);
      const scale = item.width / sumCell;

      keys.forEach((k, idx) => {
        const cw = cellWidths[idx] * scale;
        if (idx > 0) {
          markup += `<line x1="${cx}" y1="${top}" x2="${cx}" y2="${top + h}" stroke="${stroke}" stroke-opacity="0.45" stroke-width="1" />`;
        }
        const label = k.length > 14 ? k.slice(0, 12) + '..' : k;
        markup += `<text x="${cx + cw / 2}" y="${top + 21}" text-anchor="middle" fill="#e2e8f0" font-size="11" font-family="monospace">${escHtml(label)}</text>`;
        cx += cw;
      });
    });
  });

  svg.innerHTML = markup;
}

// --- SVG Wait-For Graph Renderer ---

function renderWaitForGraph(transactions, wfg, locks) {
  const svg = document.getElementById('wfg-svg');
  const pill = document.getElementById('deadlock-pill');
  const banner = document.getElementById('deadlock-banner');
  const locksStrip = document.getElementById('locks-strip');

  const activeTxs = (transactions || []).filter(t => t.status === 'ACTIVE');
  const edges = (wfg && wfg.edges) ? wfg.edges : [];
  const lastCycle = (wfg && wfg.lastCycle) ? wfg.lastCycle : [];

  if (lastCycle.length > 0) {
    pill.textContent = 'Deadlock Caught!';
    pill.classList.add('pill-danger');
    banner.textContent = `DFS Deadlock Cycle Detected: ${lastCycle.map(id => 'TX-' + id).join(' -> ')} (victim aborted automatically)`;
    banner.classList.remove('hidden');
  } else {
    pill.textContent = edges.length > 0 ? `${edges.length} Wait Edge(s)` : 'Acyclic (Healthy)';
    pill.classList.remove('pill-danger');
    banner.classList.add('hidden');
  }

  // Render active locks strip
  const lockEntries = Object.entries(locks || {});
  if (lockEntries.length === 0) {
    locksStrip.innerHTML = '<span class="empty" style="padding:4px 0;font-size:12px;">No exclusive write locks currently held.</span>';
  } else {
    locksStrip.innerHTML = lockEntries.map(([k, txId]) =>
      `<span class="lock-chip">${escHtml(k)} &larr; TX-${txId}</span>`
    ).join('');
  }

  // Collect nodes to display (active txs + any ids in edges or lastCycle)
  const nodeSet = new Set();
  activeTxs.forEach(t => nodeSet.add(t.txId));
  edges.forEach(e => { nodeSet.add(e.from); nodeSet.add(e.to); });
  if (activeTxs.length === 0 && lastCycle.length > 0) {
    lastCycle.forEach(id => nodeSet.add(id));
  }
  const nodes = Array.from(nodeSet);

  if (nodes.length === 0) {
    svg.innerHTML = `<text x="300" y="92" text-anchor="middle" fill="#64748b" font-size="13" font-family="monospace">
      No active transactions. Start TX-A &amp; TX-B or click "Demo: Trigger Deadlock".
    </text>`;
    return;
  }

  const pos = {};
  const cx = 300, cy = 90;
  nodes.forEach((id, idx) => {
    if (nodes.length === 1) {
      pos[id] = { x: cx, y: cy };
    } else if (nodes.length === 2) {
      pos[id] = { x: idx === 0 ? 190 : 410, y: cy };
    } else {
      const angle = (2 * Math.PI * idx) / nodes.length - Math.PI / 2;
      pos[id] = { x: cx + 125 * Math.cos(angle), y: cy + 55 * Math.sin(angle) };
    }
  });

  let markup = `
    <defs>
      <marker id="arrow-warn" markerWidth="10" markerHeight="10" refX="8" refY="3" orient="auto">
        <path d="M0,0 L0,6 L9,3 z" fill="#f59e0b" />
      </marker>
      <marker id="arrow-red" markerWidth="10" markerHeight="10" refX="8" refY="3" orient="auto">
        <path d="M0,0 L0,6 L9,3 z" fill="#ef4444" />
      </marker>
    </defs>
  `;

  // Draw active wait edges
  edges.forEach(e => {
    const a = pos[e.from], b = pos[e.to];
    if (!a || !b) return;
    markup += drawCurvedEdge(a, b, '#f59e0b', 'url(#arrow-warn)', 18);
  });

  // Highlight last detected deadlock cycle in red if present
  if (lastCycle.length >= 3) {
    for (let i = 0; i < lastCycle.length - 1; i++) {
      const a = pos[lastCycle[i]], b = pos[lastCycle[i + 1]];
      if (a && b) {
        markup += drawCurvedEdge(a, b, '#ef4444', 'url(#arrow-red)', i % 2 === 0 ? -24 : 24, true);
      }
    }
  }

  // Draw TX circles
  const cycleSet = new Set(lastCycle);
  nodes.forEach(id => {
    const p = pos[id];
    const inCycle = cycleSet.has(id);
    const fill = inCycle ? 'rgba(239, 68, 68, 0.25)' : '#17253d';
    const stroke = inCycle ? '#ef4444' : '#3b82f6';
    markup += `<circle cx="${p.x}" cy="${p.y}" r="26" fill="${fill}" stroke="${stroke}" stroke-width="2.2" />`;
    markup += `<text x="${p.x}" y="${p.y + 4}" text-anchor="middle" fill="#fff" font-size="12" font-weight="700" font-family="monospace">TX-${id}</text>`;
  });

  svg.innerHTML = markup;
}

function drawCurvedEdge(a, b, color, marker, curveOffset, dashed = false) {
  const dx = b.x - a.x;
  const dy = b.y - a.y;
  const dist = Math.hypot(dx, dy) || 1;
  const ux = dx / dist;
  const uy = dy / dist;
  const sx = a.x + ux * 28;
  const sy = a.y + uy * 28;
  const ex = b.x - ux * 32;
  const ey = b.y - uy * 32;
  const mx = (sx + ex) / 2 - uy * curveOffset;
  const my = (sy + ey) / 2 + ux * curveOffset;
  const dashAttr = dashed ? 'stroke-dasharray="5,4"' : '';
  return `<path d="M ${sx} ${sy} Q ${mx} ${my} ${ex} ${ey}" fill="none" stroke="${color}" stroke-width="2.2" ${dashAttr} marker-end="${marker}" />`;
}

// --- Trace Stream & WAL Table ---

function renderTraces(traces) {
  const list = document.getElementById('trace-list');
  if (!traces || traces.length === 0) {
    list.innerHTML = '<div class="empty">No engine events logged yet.</div>';
    return;
  }
  list.innerHTML = traces.map(t => `
    <div class="trace-item">
      <div class="trace-top">
        <span class="trace-time">${escHtml(t.timestamp)}</span>
        <span class="trace-tag tag-${escHtml(t.type)}">${escHtml(t.type)}</span>
        <span>${escHtml(t.message)}</span>
      </div>
      ${t.details ? `<div class="trace-detail">${escHtml(t.details)}</div>` : ''}
    </div>
  `).join('');
}

function renderWal(records) {
  const tbody = document.getElementById('wal-body');
  if (!records || records.length === 0) {
    tbody.innerHTML = '<tr><td colspan="5" class="empty">WAL is currently empty.</td></tr>';
    return;
  }
  tbody.innerHTML = records.map(r => `
    <tr>
      <td class="mono">@${r.offset}</td>
      <td class="mono">${escHtml(r.operation)}</td>
      <td class="mono">v${r.version}</td>
      <td class="mono">${escHtml(r.key)}${r.operation === 'SET' ? ' = ' + escHtml(r.value) : ' (tombstone)'}</td>
      <td class="mono" style="color:#6ee7b7;">${escHtml(r.crc32)}</td>
    </tr>
  `).join('');
}

function escHtml(str) {
  return String(str ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

// Initial load
refreshState();
