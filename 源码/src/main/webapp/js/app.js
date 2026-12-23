(function () {
  'use strict';

  const API = 'api';
  const $ = (sel) => document.querySelector(sel);

  const TYPE_LABEL = {
    TABLE: 'TABLE', VIEW: 'VIEW', MQT: 'MQT', PROCEDURE: 'PROCEDURE', EXTERNAL: 'EXTERNAL', FIELD: 'FIELD'
  };

  const EDGE_META = {
    DATA: { label: '直接取值 DATA', desc: '视图 / MQT / INSERT SELECT 的字段映射', color: '#2f6bff', dash: false },
    MAPPING: { label: '业务原始来源 MAPPING', desc: '业务口径映射（DB2LOOK 中通常不产生）', color: '#7c4dd6', dash: true },
    VALUE_CONTROL: { label: '取值控制 VALUE_CONTROL', desc: '取值控制规则', color: '#d98324', dash: true },
    FILTER: { label: '筛选条件 FILTER', desc: 'WHERE / HAVING 条件引用', color: '#d94848', dash: true },
    JOIN: { label: '关联条件 JOIN', desc: '外键与 JOIN ON 关联', color: '#0f9d7a', dash: false },
    LOOKUP: { label: '查找条件 LOOKUP', desc: '维表查找（DB2LOOK 中通常不产生）', color: '#b1680d', dash: true },
    CALL: { label: '调用参数 CALL', desc: '存储过程参数传递', color: '#0aa5b4', dash: true }
  };

  const state = {
    ds: null,
    meta: null,
    objects: [],
    data: null,
    focus: null,
    field: null,
    depth: 10,
    dir: 'both',
    tab: 'overview',
    types: null,
    tableGraph: null,
    fieldGraph: null,
    loading: false
  };

  document.addEventListener('DOMContentLoaded', init);

  function init() {
    bindUpload();
    bindSearch();
    bindTabs();
    bindActions();
    bindNodeMenu();
    bindEdgePanels();
    bindGraphTools();
    restorePrefs();

    const params = new URLSearchParams(location.search);
    const ds = params.get('ds');
    if (ds) {
      loadDataset(ds, {
        name: params.get('name'),
        field: params.get('field'),
        depth: parseInt(params.get('depth') || '10', 10),
        dir: params.get('dir') || 'both',
        tab: params.get('tab')
      }).catch(err => {
        toast('加载失败：' + err.message, true);
        showUpload();
      });
    }
  }

  // ------------------------------------------------------------ 基础工具

  function api(path, params) {
    let url = API + path;
    if (params) {
      const qs = new URLSearchParams();
      Object.keys(params).forEach(k => {
        if (params[k] !== undefined && params[k] !== null && params[k] !== '') qs.set(k, params[k]);
      });
      const s = qs.toString();
      if (s) url += (url.includes('?') ? '&' : '?') + s;
    }
    return fetch(url, { headers: { 'Accept': 'application/json' } }).then(async r => {
      const text = await r.text();
      let json;
      try { json = JSON.parse(text); } catch (e) { throw new Error('服务返回异常（HTTP ' + r.status + '）'); }
      if (!json.ok) throw new Error(json.error || '请求失败');
      return json;
    });
  }

  function fmt(n) {
    if (n === null || n === undefined) return '—';
    return Number(n).toLocaleString('zh-CN');
  }

  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, c => ({
      '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
    }[c]));
  }

  function clipText(s, n) {
    s = String(s == null ? '' : s);
    return s.length > n ? s.slice(0, n) + '…' : s;
  }

  function badge(type) {
    const t = TYPE_LABEL[type] || type;
    return `<span class="tbadge ${esc(type)}">${esc(t)}</span>`;
  }

  let toastTimer;
  function toast(msg, isErr) {
    const el = $('#toast');
    el.textContent = msg;
    el.style.background = isErr ? '#8f2727' : '#101d31';
    el.classList.add('show');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => el.classList.remove('show'), 2600);
  }

  function showLoading(text) {
    $('#loadingText').textContent = text || '处理中…';
    $('#loading').classList.add('show');
  }

  function hideLoading() {
    $('#loading').classList.remove('show');
  }

  async function copyText(text, okMsg) {
    try {
      if (navigator.clipboard && window.isSecureContext) {
        await navigator.clipboard.writeText(text);
      } else {
        const ta = document.createElement('textarea');
        ta.value = text;
        ta.style.position = 'fixed';
        ta.style.opacity = '0';
        document.body.appendChild(ta);
        ta.select();
        document.execCommand('copy');
        ta.remove();
      }
      toast(okMsg || '已复制到剪贴板');
    } catch (e) {
      toast('复制失败，请手动复制', true);
    }
  }

  // ------------------------------------------------------------ 血缘图节点右键菜单

  let nodeMenuEl;

  function getNodeMenu() {
    if (!nodeMenuEl) nodeMenuEl = $('#nodeMenu');
    return nodeMenuEl;
  }

  function closeNodeMenu() {
    const menu = getNodeMenu();
    if (menu) menu.classList.remove('show');
  }

  function objectLink(name, field, tab) {
    const p = new URLSearchParams();
    if (state.ds) p.set('ds', state.ds);
    if (name) p.set('name', name);
    if (field) p.set('field', field);
    p.set('depth', state.depth);
    p.set('dir', state.dir);
    p.set('tab', tab || state.tab);
    return location.origin + location.pathname + '?' + p.toString();
  }

  function fieldExpr(node) {
    const d = state.data;
    if (!d) return '';
    if (d.name && node.tableName && d.name.toUpperCase() === node.tableName.toUpperCase()) {
      const col = (d.columns || []).find(c => c.name === node.column);
      if (col && col.expr) return col.expr;
    }
    const fe = (d.fieldGraph && d.fieldGraph.edges) || [];
    const hit = fe.find(e => e.to === node.id && e.expr) || fe.find(e => e.from === node.id && e.expr);
    return hit ? hit.expr : '';
  }

  function showNodeMenu(node, kind, ev) {
    const menu = getNodeMenu();
    if (!menu) return;
    closeEdgeDetail(null, true);
    menu.innerHTML = '';

    const isField = kind === 'field';
    const full = isField ? ((node.tableName || '') + '.' + (node.column || '')).replace(/^\./, '') : (node.name || '');
    const shortName = isField ? (node.column || '') : full.split('.').pop();
    const comment = isField ? (node.columnComment || '') : (node.comment || '');
    const type = isField ? 'FIELD' : (node.type || 'TABLE');

    const head = document.createElement('div');
    head.className = 'node-menu-head';
    head.innerHTML = `<div><span class="tbadge ${esc(type)}">${esc(type)}</span>` +
      `<b class="node-menu-title" title="${esc(full)}">${esc(full)}</b></div>` +
      (comment ? `<div class="node-menu-sub" title="${esc(comment)}">${esc(comment)}</div>` : '');
    menu.appendChild(head);

    const tip = document.createElement('div');
    tip.className = 'node-menu-tip';
    tip.textContent = '左键查看对象 · 右键复制内容，点击下方菜单项即可复制';
    menu.appendChild(tip);

    const addItem = (label, desc, fn, disabled) => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'node-menu-item' + (disabled ? ' disabled' : '');
      btn.disabled = !!disabled;
      btn.innerHTML = `<span class="mi-label">${esc(label)}</span>` +
        (desc ? `<span class="mi-desc">${esc(desc)}</span>` : '');
      btn.addEventListener('click', e => {
        e.stopPropagation();
        if (btn.disabled) return;
        closeNodeMenu();
        fn();
      });
      menu.appendChild(btn);
    };

    const addSep = () => {
      const sep = document.createElement('div');
      sep.className = 'node-menu-sep';
      menu.appendChild(sep);
    };

    if (isField) {
      const expr = fieldExpr(node);
      addItem('复制字段全名', 'TABLE.COLUMN', () => copyText(full, '字段全名已复制'));
      addItem('复制字段名', shortName, () => copyText(shortName, '字段名已复制'));
      addItem('复制字段注释', comment || '无注释', () => copyText(comment || '（无注释）', '字段注释已复制'));
      addItem('复制字段表达式', expr || '当前图中未解析到表达式', () => copyText(expr, '字段表达式已复制'), !expr);
      addItem('复制字段摘要', '表名 · 字段 · 注释', () => copyText(
        `${full}\n表：${node.tableName || ''}\n字段：${node.column || ''}\n注释：${comment || '—'}` +
        (expr ? `\n表达式：${expr}` : ''), '字段摘要已复制'));
      addItem('复制字段链接', '带 field 参数的深链', () => copyText(objectLink(node.tableName, node.column, 'fieldgraph'), '字段链接已复制'));
      addSep();
      addItem('查看所属对象', '进入字段所在的对象视图', () => loadObject(node.tableName, node.column, 'fieldgraph'));
      addItem('查看字段明细', '打开所属对象的字段明细页签', () => loadObject(node.tableName, node.column, 'columns'));
    } else {
      const edges = (state.data && state.data.tableGraph && state.data.tableGraph.edges) || [];
      const direct = edges.filter(e => e.from === node.id || e.to === node.id)
        .map(e => `${e.from} → ${e.to} (${e.type || 'DATA'})`).join('\n');
      addItem('复制对象全名', 'SCHEMA.TABLE', () => copyText(full, '对象全名已复制'));
      addItem('复制短表名', shortName, () => copyText(shortName, '短表名已复制'));
      addItem('复制表注释', comment || '无注释', () => copyText(comment || '（无注释）', '表注释已复制'));
      addItem('复制对象摘要', '类型 · 字段数 · 注释', () => copyText(
        `${full}\n类型：${type}\n字段数：${node.columns == null ? '—' : node.columns}\n注释：${comment || '—'}`,
        '对象摘要已复制'));
      addItem('复制直连关系', '当前图中与该对象直接相连的边', () => copyText(direct || '（当前图中无直接关系）', '直连关系已复制'), !direct);
      addItem('复制对象链接', '带 ds / name / depth 的深链', () => copyText(objectLink(full, '', 'tablegraph'), '对象链接已复制'));
      addSep();
      addItem('查看对象详情', '切换到对象概览', () => loadObject(full, '', 'overview'));
      addItem('查看 SQL 证据', '定位该对象的 DDL / 视图语句', () => loadObject(full, '', 'sql'));
    }

    menu.style.left = '0px';
    menu.style.top = '0px';
    menu.classList.add('show');
    const rect = menu.getBoundingClientRect();
    const x = ev.clientX;
    const y = ev.clientY;
    const left = x + rect.width > window.innerWidth - 8 ? Math.max(8, x - rect.width) : Math.max(8, x);
    const top = y + rect.height > window.innerHeight - 8 ? Math.max(8, y - rect.height) : Math.max(8, y);
    menu.style.left = left + 'px';
    menu.style.top = top + 'px';
  }

  function bindNodeMenu() {
    const menu = getNodeMenu();
    document.addEventListener('mousedown', e => {
      if (!menu.contains(e.target)) closeNodeMenu();
    });
    document.addEventListener('keydown', e => {
      if (e.key === 'Escape') closeNodeMenu();
    });
    window.addEventListener('resize', closeNodeMenu);
    window.addEventListener('scroll', closeNodeMenu, true);
  }

  // ------------------------------------------------------------ 连线关系详情

  function edgePanel(kind) {
    return $(kind === 'field' ? '#fieldEdgeDetail' : '#tableEdgeDetail');
  }

  function closeEdgeDetail(kind, clearGraph) {
    const kinds = kind ? [kind] : ['table', 'field'];
    kinds.forEach(k => {
      const panel = edgePanel(k);
      if (panel) {
        panel.classList.remove('show');
        panel.innerHTML = '';
      }
      if (clearGraph) {
        const graph = k === 'field' ? state.fieldGraph : state.tableGraph;
        if (graph && graph.selectedEdge >= 0) graph.clearEdge(false);
      }
    });
  }

  function splitFieldId(id) {
    const i = String(id || '').lastIndexOf('#');
    return i < 0 ? { table: String(id || ''), column: '' } :
      { table: String(id).slice(0, i), column: String(id).slice(i + 1) };
  }

  function fieldDisplay(id) {
    const f = splitFieldId(id);
    return f.column ? f.table + '.' + f.column : f.table;
  }

  function edgeMeta(type) {
    return EDGE_META[type] || { label: type || 'DATA', desc: '', color: '#8fa0bb' };
  }

  function sqlOf(name) {
    const d = state.data;
    if (!d) return '';
    return (d.sql || []).filter(s => s.name === name && s.statement)
      .map(s => s.statement).join('\n\n');
  }

  function fieldNodeById(id) {
    const d = state.data;
    return ((d && d.fieldGraph && d.fieldGraph.nodes) || []).find(n => n.id === id) || null;
  }

  function tableMappings(from, to) {
    const fe = (state.data && state.data.fieldGraph && state.data.fieldGraph.edges) || [];
    return fe.filter(e => {
      const a = splitFieldId(e.from);
      const b = splitFieldId(e.to);
      return a.table === from && b.table === to;
    });
  }

  function edgeMappingText(mappings) {
    return mappings.map(e => {
      const a = splitFieldId(e.from);
      const b = splitFieldId(e.to);
      return `${a.table}.${a.column} → ${b.table}.${b.column}` + (e.expr ? `  [${e.expr}]` : '');
    }).join('\n');
  }

  function showEdgeDetail(edge, kind, ev) {
    if (!edge) return;
    closeNodeMenu();
    closeEdgeDetail(kind, false);
    const panel = edgePanel(kind);
    if (!panel) return;

    const d = state.data || {};
    const isField = kind === 'field';
    const meta = edgeMeta(edge.type);
    const from = splitFieldId(edge.from);
    const to = splitFieldId(edge.to);
    const fromObj = isField ? from.table : edge.from;
    const toObj = isField ? to.table : edge.to;
    const fromNode = isField ? fieldNodeById(edge.from) :
      ((d.tableGraph && d.tableGraph.nodes) || []).find(n => n.id === edge.from);
    const toNode = isField ? fieldNodeById(edge.to) :
      ((d.tableGraph && d.tableGraph.nodes) || []).find(n => n.id === edge.to);
    const fromComment = fromNode ? (fromNode.columnComment || fromNode.comment || fromNode.tableComment || '') : '';
    const toComment = toNode ? (toNode.columnComment || toNode.comment || toNode.tableComment || '') : '';
    const mappings = isField ? [] : tableMappings(edge.from, edge.to);
    const exprText = edge.expr || '';
    const fromLabel = isField ? fieldDisplay(edge.from) : edge.from;
    const toLabel = isField ? fieldDisplay(edge.to) : edge.to;
    const relationLabel = [meta.label, edge.label].filter(Boolean).join(' · ');
    const overlapCount = ev && ev.edgeOverlap ? Number(ev.edgeOverlap) : 0;
    const targetSql = sqlOf(toObj);
    const sourceSql = sqlOf(fromObj);
    const summary = [
      `${fromLabel} → ${toLabel}`,
      `关系：${relationLabel || edge.type || 'DATA'}`,
      edge.kind ? `对象类型：${edge.kind}` : '',
      exprText ? `表达式：${exprText}` : '',
      mappings.length ? `关联字段：\n${edgeMappingText(mappings)}` : ''
    ].filter(Boolean).join('\n');

    const mappingHtml = mappings.length
      ? `<div class="edge-map-list">${mappings.map(e => {
          const a = splitFieldId(e.from);
          const b = splitFieldId(e.to);
          return `<div class="edge-map-row"><span class="mono">${esc(a.column)}</span>` +
            `<span class="arrow">→</span><span class="mono">${esc(b.column)}</span>` +
            (e.expr ? `<span class="expr" title="${esc(e.expr)}">${esc(e.expr)}</span>` : '') +
            `</div>`;
        }).join('')}</div>`
      : `<div class="edge-note">${isField ? '当前图中未解析到该字段的表达式。' :
          '当前层级未解析到字段级映射，可能是外键、筛选条件或对象级依赖；可查看下方 SQL 证据确认实际关联。'}</div>`;

    const sqlBlocks = [
      targetSql ? `<details open><summary>目标对象：${esc(toObj)}</summary><pre class="edge-code">${esc(targetSql)}</pre></details>` : '',
      sourceSql && sourceSql !== targetSql ? `<details><summary>来源对象：${esc(fromObj)}</summary><pre class="edge-code">${esc(sourceSql)}</pre></details>` : ''
    ].join('');

    panel.innerHTML =
      `<div class="edge-detail-head">` +
        `<div class="edge-detail-headline">` +
          `<span style="flex:0 0 auto;width:8px;height:8px;border-radius:50%;margin-top:4px;background:${meta.color}"></span>` +
          `<div class="edge-detail-title"><b>${esc(fromLabel)}</b> <span class="arrow">→</span> <b>${esc(toLabel)}</b></div>` +
        `</div>` +
        `<div class="edge-detail-sub">${esc(relationLabel || edge.type || 'DATA')}${edge.kind ? ' · ' + esc(edge.kind) : ''}</div>` +
        `<button type="button" class="edge-detail-close" data-edge-act="close" title="关闭">×</button>` +
      `</div>` +
      `<div class="edge-detail-body">` +
        (overlapCount > 1 ? `<div class="edge-note">此处有 ${overlapCount} 条连线重叠，再次点击同一位置可切换到下一条。</div>` : '') +
        `<div class="edge-kv">` +
          `<label>关系类型</label><b>${esc(relationLabel || edge.type || 'DATA')}</b>` +
          `<label>数据方向</label><span>${esc(fromObj)} → ${esc(toObj)}</span>` +
          (isField ? `<label>来源字段</label><span class="mono">${esc(from.column)}${fromComment ? ' · ' + esc(fromComment) : ''}</span>` +
            `<label>目标字段</label><span class="mono">${esc(to.column)}${toComment ? ' · ' + esc(toComment) : ''}</span>` : '') +
          (fromComment && !isField ? `<label>来源说明</label><span>${esc(fromComment)}</span>` : '') +
          (toComment && !isField ? `<label>目标说明</label><span>${esc(toComment)}</span>` : '') +
        `</div>` +
        (isField
          ? `<div class="edge-section"><div class="edge-section-title"><span>字段表达式</span>` +
            (exprText ? `<button class="edge-copy-btn" data-edge-act="copy-expr">复制</button>` : '') +
            `</div>` +
            `<pre class="edge-code">${esc(exprText || '（当前图中未解析到表达式）')}</pre></div>`
          : `<div class="edge-section"><div class="edge-section-title"><span>实际关联字段（${mappings.length}）</span>` +
            (mappings.length ? `<button class="edge-copy-btn" data-edge-act="copy-mappings">复制</button>` : '') +
            `</div>${mappingHtml}</div>`) +
        `<div class="edge-section"><div class="edge-section-title"><span>SQL 证据</span>` +
          (targetSql ? `<button class="edge-copy-btn" data-edge-act="copy-sql">复制目标 SQL</button>` : '') +
          `</div>${sqlBlocks || '<div class="edge-note">当前数据集没有保留该关系的 SQL 原文。</div>'}</div>` +
        `<div class="edge-actions">` +
          (isField
            ? `<button class="edge-action" data-edge-act="from-field">查看来源字段</button>` +
              `<button class="edge-action" data-edge-act="to-field">查看目标字段</button>`
            : `<button class="edge-action" data-edge-act="from-object">查看来源对象</button>` +
              `<button class="edge-action" data-edge-act="to-object">查看目标对象</button>`) +
          `<button class="edge-action" data-edge-act="copy-summary">复制关系摘要</button>` +
        `</div>` +
      `</div>`;

    const actions = {
      'close': () => closeEdgeDetail(kind, true),
      'from-object': () => loadObject(fromObj, '', 'overview'),
      'to-object': () => loadObject(toObj, '', 'overview'),
      'from-field': () => loadObject(from.table, from.column, 'fieldgraph'),
      'to-field': () => loadObject(to.table, to.column, 'fieldgraph'),
      'copy-mappings': () => copyText(edgeMappingText(mappings), '关联字段已复制'),
      'copy-expr': () => copyText(exprText || '（无表达式）', '表达式已复制'),
      'copy-sql': () => copyText(targetSql || '（无 SQL 证据）', '目标 SQL 已复制'),
      'copy-summary': () => copyText(summary, '关系摘要已复制')
    };
    panel.querySelectorAll('[data-edge-act]').forEach(btn => {
      btn.addEventListener('click', e => {
        e.stopPropagation();
        const fn = actions[btn.getAttribute('data-edge-act')];
        if (fn) fn();
      });
    });
    panel.classList.add('show');
  }

  function bindEdgePanels() {
    document.addEventListener('keydown', e => {
      if (e.key === 'Escape') closeEdgeDetail(null, true);
    });
  }

  function downloadUrl(params) {
    const qs = new URLSearchParams(params);
    return API + '/export?' + qs.toString();
  }

  // ------------------------------------------------------------ 上传

  function bindUpload() {
    const drop = $('#dropzone');
    const input = $('#fileInput');

    $('#btnChoose').addEventListener('click', e => { e.stopPropagation(); input.click(); });
    drop.addEventListener('click', () => input.click());
    input.addEventListener('change', () => {
      if (input.files && input.files[0]) uploadFile(input.files[0]);
      input.value = '';
    });

    ['dragenter', 'dragover'].forEach(ev => drop.addEventListener(ev, e => {
      e.preventDefault(); e.stopPropagation(); drop.classList.add('hot');
    }));
    ['dragleave', 'drop'].forEach(ev => drop.addEventListener(ev, e => {
      e.preventDefault(); e.stopPropagation(); drop.classList.remove('hot');
    }));
    drop.addEventListener('drop', e => {
      const f = e.dataTransfer.files && e.dataTransfer.files[0];
      if (f) uploadFile(f);
    });

    $('#btnSample').addEventListener('click', loadDemo);
    $('#btnSampleTop').addEventListener('click', loadDemo);
    $('#btnUploadTop').addEventListener('click', () => {
      if (state.ds) $('#fileInput').click();
      else showUpload();
    });
  }

  async function uploadFile(file) {
    if (file.size > 200 * 1024 * 1024) {
      toast('文件超过 200MB，请拆分后再上传', true);
      return;
    }
    showLoading('正在上传并解析 ' + file.name + ' …');
    try {
      const resp = await fetch(API + '/upload', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/octet-stream',
          'X-File-Name': encodeURIComponent(file.name)
        },
        body: file
      });
      const text = await resp.text();
      let json;
      try { json = JSON.parse(text); } catch (e) { throw new Error('服务返回异常（HTTP ' + resp.status + '）'); }
      if (!json.ok) throw new Error(json.error || '解析失败');
      await loadDataset(json.id, {});
      toast(`解析完成：${fmt(json.objects)} 个对象 · ${fmt(json.statements)} 条语句 · ${json.parseMs} ms`);
    } catch (e) {
      toast('解析失败：' + e.message, true);
    } finally {
      hideLoading();
    }
  }

  async function loadDemo() {
    showLoading('正在加载示例数据…');
    try {
      const j = await api('/demo');
      await loadDataset(j.id, {});
      toast('已加载示例：贷款资产主题血缘');
    } catch (e) {
      toast('示例加载失败：' + e.message, true);
    } finally {
      hideLoading();
    }
  }

  // ------------------------------------------------------------ 数据集

  async function loadDataset(id, opts) {
    opts = opts || {};
    const meta = await api('/dataset', { ds: id });
    state.ds = id;
    state.meta = meta;
    state.objects = meta.objects || [];
    state.depth = opts.depth || state.depth || 10;
    state.dir = opts.dir || state.dir || 'both';
    $('#depthSelect').value = String(state.depth);
    $('#dirSelect').value = state.dir;

    $('#uploadView').style.display = 'none';
    $('#workspace').style.display = '';
    $('#btnSampleTop').style.display = '';
    $('#datasetChip').style.display = '';
    $('#datasetChip').textContent = `${meta.fileName} · ${fmt(meta.stats.objects)} 个对象 · 解析 ${meta.parseMs} ms`;
    $('#datasetChip').title = meta.fileName;

    renderStats(meta.stats);
    renderReport();

    const target = opts.name || meta.suggest || (state.objects[0] && state.objects[0].name);
    if (target) {
      await loadObject(target, opts.field, opts.tab, true);
    } else {
      toast('文件中没有解析到对象（请确认是 db2look 导出的 DDL）', true);
    }
  }

  function showUpload() {
    $('#workspace').style.display = 'none';
    $('#uploadView').style.display = '';
    $('#datasetChip').style.display = 'none';
    $('#btnSampleTop').style.display = 'none';
  }

  function chooseTab(tab) {
    if (!tab) return;
    const btn = document.querySelector('.tab[data-tab="' + tab + '"]');
    if (btn) btn.click();
  }

  // ------------------------------------------------------------ 对象分析

  async function loadObject(name, field, tab, silent) {
    if (!state.ds || !name) return;
    showLoading(silent ? '正在分析…' : '正在加载血缘…');
    try {
      const data = await api('/object', {
        ds: state.ds, name, depth: state.depth, dir: state.dir, field: field || ''
      });
      state.data = data;
      state.focus = data.name;
      state.field = data.focusField || null;
      state.types = null;
      renderAll();
      if (tab) chooseTab(tab);
      updateUrl();
      if (!silent) toast('已分析：' + data.name);
    } catch (e) {
      toast('分析失败：' + e.message, true);
    } finally {
      hideLoading();
    }
  }

  function updateUrl() {
    if (!state.ds) return;
    const p = new URLSearchParams();
    p.set('ds', state.ds);
    if (state.focus) p.set('name', state.focus);
    if (state.field) p.set('field', state.field);
    p.set('depth', state.depth);
    p.set('dir', state.dir);
    p.set('tab', state.tab);
    history.replaceState(null, '', location.pathname + '?' + p.toString());
  }

  function renderAll() {
    const d = state.data;
    if (!d) return;
    renderStats(d.stats);
    renderFocus(d);
    renderChips();
    renderOverview(d);
    renderTableGraph(d);
    renderFieldGraph(d);
    renderColumns(d);
    renderUsage(d);
    renderSql(d);
    renderImpact(d);
    renderReport();
    $('#tabColCount').textContent = d.columnsTruncated
      ? `${d.columnsShown}/${d.columnsTotal}` : (d.columns ? d.columns.length : 0);
    $('#tabUsageCount').textContent = d.usageTruncated
      ? `${d.usageShown}/${d.usageTotal}` : (d.usage ? d.usage.length : 0);
  }

  // ------------------------------------------------------------ 统计卡 / 焦点

  function renderStats(stats) {
    if (!stats) return;
    $('#stCoverage').textContent = (stats.coverage === undefined ? '—' : Number(stats.coverage).toFixed(2) + '%');
    $('#stColumns').textContent = fmt(stats.columns);
    $('#stEdges').textContent = fmt(stats.edges);
    $('#stObjects').textContent = fmt(stats.objects);
    $('#stImpact').textContent = fmt(stats.impact);
  }

  function renderFocus(d) {
    $('#focusType').textContent = d.type;
    $('#focusType').className = 'tbadge ' + d.type;
    $('#focusName').textContent = d.name;
    $('#focusComment').textContent = d.comment || '（无中文注释）';
    const bits = [];
    bits.push(d.schema ? 'Schema ' + d.schema : '无 Schema');
    bits.push(fmt(d.columnCount) + ' 个字段');
    if (state.field) bits.push('当前字段：' + state.field.split('#').pop());
    bits.push('上游 ' + fmt(d.stats.upstream) + ' · 下游 ' + fmt(d.stats.downstream));
    $('#focusExtra').textContent = bits.join('  ·  ');
    const fav = isFav(d.name);
    $('#btnFav').textContent = fav ? '★ 已收藏' : '☆ 收藏';
  }

  // ------------------------------------------------------------ 图例 chips

  function edgeCounts(edges) {
    const m = {};
    (edges || []).forEach(e => { m[e.type] = (m[e.type] || 0) + 1; });
    return m;
  }

  function renderChips() {
    const d = state.data;
    if (!d) return;
    const counts = edgeCounts(d.tableGraph.edges);
    if (!state.types) {
      state.types = new Set(Object.keys(EDGE_META).filter(tp => (counts[tp] || 0) > 0));
    }
    const wrap = $('#chips');
    const html = Object.keys(EDGE_META).map(tp => {
      const meta = EDGE_META[tp];
      const c = counts[tp] || 0;
      const on = state.types.has(tp) && c > 0;
      return `<button class="chip${on ? '' : ' off'}" data-edge="${tp}" data-count="${c}" title="${esc(meta.desc)}">` +
        `<span class="sw" style="background:${meta.color}"></span>${esc(meta.label)} <span class="cnt">${c}</span></button>`;
    }).join('');
    wrap.innerHTML = html;
    wrap.querySelectorAll('.chip').forEach(ch => {
      ch.addEventListener('click', () => {
        if (Number(ch.getAttribute('data-count')) === 0) {
          toast('当前视野中没有该类型的关系边');
          return;
        }
        toggleEdgeType(ch.getAttribute('data-edge'));
      });
    });
    applyEdgeVisibility();
  }

  function toggleEdgeType(tp) {
    if (!state.types) state.types = new Set(Object.keys(EDGE_META));
    if (state.types.has(tp)) state.types.delete(tp);
    else state.types.add(tp);
    applyEdgeVisibility();
  }

  function applyEdgeVisibility() {
    if (!state.types) state.types = new Set(Object.keys(EDGE_META));
    $('#chips').querySelectorAll('.chip').forEach(ch => {
      const tp = ch.getAttribute('data-edge');
      const c = Number(ch.getAttribute('data-count') || 0);
      ch.classList.toggle('off', c === 0 || !state.types.has(tp));
    });
    if (state.tableGraph) state.tableGraph.setVisibleTypes(state.types);
    if (state.fieldGraph) state.fieldGraph.setVisibleTypes(state.types);
    // 侧边图例勾选状态
    document.querySelectorAll('.legend-item input').forEach(cb => {
      cb.checked = state.types.has(cb.value);
    });
  }

  // ------------------------------------------------------------ 概览

  function renderOverview(d) {
    const props = [
      ['对象全名', `<span class="mono">${esc(d.name)}</span>`],
      ['对象类型', badge(d.type)],
      ['Schema', esc(d.schema || '—')],
      ['中文说明', esc(d.comment || '—')],
      ['字段数', fmt(d.columnCount)],
      ['主键字段', d.columns && d.columns.filter(c => c.pk).length ? d.columns.filter(c => c.pk).map(c => `<span class="pill pk">${esc(c.name)}</span>`).join('') : '—'],
      ['上游对象', fmt(d.stats.upstream) + ' 个'],
      ['下游对象', fmt(d.stats.downstream) + ' 个'],
      ['直连血缘边', fmt(d.stats.focusEdges)],
      ['快照文件', esc((state.meta && state.meta.fileName) || '')]
    ];
    $('#objectProps').innerHTML = props.map(p => `<div>${esc(p[0])}</div><div>${p[1]}</div>`).join('');
    $('#overviewNote').textContent = `深度 ${d.depth} 层 · 方向 ${dirLabel(d.direction)}`;

    const edges = (d.tableGraph && d.tableGraph.edges) || [];
    const focusKey = (d.tableGraph && d.tableGraph.focus) || '';
    const neighbors = new Map();
    edges.forEach(e => {
      if (e.to === focusKey) {
        const cur = neighbors.get(e.from) || { dir: 'up', types: [] };
        if (!cur.types.includes(e.type)) cur.types.push(e.type);
        neighbors.set(e.from, cur);
      }
      if (e.from === focusKey) {
        const cur = neighbors.get(e.to) || { dir: 'down', types: [] };
        if (!cur.types.includes(e.type)) cur.types.push(e.type);
        neighbors.set(e.to, cur);
      }
    });
    $('#relCount').textContent = neighbors.size ? `（${neighbors.size} 个对象）` : '';
    if (!neighbors.size) {
      $('#neighborList').innerHTML = '<div class="empty-tip">该对象在 DB2LOOK 中没有解析到直接血缘关系</div>';
      return;
    }
    const rows = Array.from(neighbors.entries()).map(([k, v]) => {
      const node = d.tableGraph.nodes.find(n => n.id === k) || { name: k, type: 'EXTERNAL', comment: '' };
      return `<div class="row">${badge(node.type)}<span class="clickable" data-jump="${esc(node.name)}">${esc(node.name)}</span>` +
        `<span class="small">${v.dir === 'up' ? '上游' : '下游'}</span>` +
        `<span class="pill ${v.dir === 'up' ? 'up' : 'down'}">${v.dir === 'up' ? '来源' : '影响'}</span>` +
        `<span class="small" style="margin-left:auto">${esc(v.types.join(' / '))}</span></div>`;
    }).join('');
    $('#neighborList').innerHTML = rows;
    $('#neighborList').querySelectorAll('[data-jump]').forEach(el => {
      el.addEventListener('click', () => loadObject(el.getAttribute('data-jump')));
    });
  }

  function dirLabel(dir) {
    return dir === 'up' ? '上游' : dir === 'down' ? '下游' : '上下游';
  }

  // ------------------------------------------------------------ 表级血缘图

  function ensureTableGraph() {
    if (!state.tableGraph) {
      state.tableGraph = new LineageGraph($('#tableGraphBox'), { kind: 'table' });
      state.tableGraph.onNodeContext = (n, ev) => showNodeMenu(n, 'table', ev);
      state.tableGraph.onEdgeClick = (e, ev) => showEdgeDetail(e, 'table', ev);
      state.tableGraph.onEdgeClear = () => closeEdgeDetail('table', false);
    }
  }

  function renderTableGraph(d) {
    ensureTableGraph();
    const g = d.tableGraph;
    state.tableGraph.setData({ nodes: g.nodes, edges: g.edges, focus: g.focus });
    state.tableGraph.setVisibleTypes(state.types);
    const counts = edgeCounts(g.edges);
    const shownNodes = g.nodes.length;
    const status = `FOCUS ${esc(d.name)} · 深度 ${d.depth} 层 · 方向 ${dirLabel(d.direction)} · ` +
      `展示 ${shownNodes} 个节点 / ${g.edges.length} 条边；上游共 ${fmt(g.totalUpstream)}，下游共 ${fmt(g.totalDownstream)}` +
      (g.truncated ? '（节点超过 80 个，已截断显示，可缩小深度查看）' : '。');
    $('#tableGraphStatus').innerHTML = status;
    renderLegend('#tableLegend', counts, 'table');
  }

  function renderLegend(selector, counts, which) {
    const holder = $(selector);
    const items = Object.keys(EDGE_META).filter(tp => (counts[tp] || 0) > 0 || ['DATA', 'JOIN', 'FILTER'].includes(tp));
    const html = `<h4>连线图例</h4><label class="legend-item" style="border-bottom:1px dashed #e6ecf6;margin-bottom:6px">` +
      `<input type="checkbox" data-all="1" checked><span>全选 / 全不选</span></label>` +
      items.map(tp => {
        const m = EDGE_META[tp];
        const c = counts[tp] || 0;
        return `<label class="legend-item"><input type="checkbox" value="${tp}" checked>` +
          `<span class="line ${m.dash ? 'dash' : ''}" style="${m.dash ? 'border-color:' + m.color + ';' : 'background:' + m.color}"></span>` +
          `<span>${esc(m.label)} <b style="color:#93a1b8">${c}</b></span></label>`;
      }).join('') +
      `<div class="legend-note">实线表示字段/表之间的直接取值依赖；虚线表示筛选、关联条件等控制依赖。勾选控制当前图的连线显示，不重新查询。</div>` +
      (which === 'table' ? `<div class="legend-note">表级图默认按 FROM / JOIN 关系展开；外键以 JOIN 边呈现；WHERE 谓词以 FILTER 边呈现。</div>` : '');
    holder.innerHTML = html;
    holder.querySelectorAll('input[type=checkbox]').forEach(cb => {
      cb.addEventListener('change', () => {
        if (cb.hasAttribute('data-all')) {
          const on = cb.checked;
          holder.querySelectorAll('input[value]').forEach(x => { x.checked = on; });
          if (!state.types) state.types = new Set();
          holder.querySelectorAll('input[value]').forEach(x => {
            if (on) state.types.add(x.value); else state.types.delete(x.value);
          });
        } else {
          if (!state.types) state.types = new Set(Object.keys(EDGE_META));
          if (cb.checked) state.types.add(cb.value); else state.types.delete(cb.value);
        }
        applyEdgeVisibility();
      });
    });
    if (!state.types) state.types = new Set(Object.keys(EDGE_META));
    holder.querySelectorAll('input[value]').forEach(cb => { cb.checked = state.types.has(cb.value); });
  }

  // ------------------------------------------------------------ 字段级血缘图

  function ensureFieldGraph() {
    if (!state.fieldGraph) {
      state.fieldGraph = new LineageGraph($('#fieldGraphBox'), { kind: 'field' });
      state.fieldGraph.onNodeContext = (n, ev) => showNodeMenu(n, 'field', ev);
      state.fieldGraph.onEdgeClick = (e, ev) => showEdgeDetail(e, 'field', ev);
      state.fieldGraph.onEdgeClear = () => closeEdgeDetail('field', false);
    }
  }

  function renderFieldGraph(d) {
    ensureFieldGraph();
    const g = d.fieldGraph;
    state.fieldGraph.setData({ nodes: g.nodes, edges: g.edges, focus: g.focus || '' });
    state.fieldGraph.setVisibleTypes(state.types);
    const counts = edgeCounts(g.edges);
    const focusTxt = d.focusField ? '当前字段：' + d.focusField.split('#').pop() : '当前表全部字段';
    $('#fieldGraphStatus').innerHTML = `${esc(focusTxt)} · 深度 ${d.depth} 层 · 方向 ${dirLabel(d.direction)} · ` +
      `展示 ${g.nodes.length} 个字段节点 / ${g.edges.length} 条字段级边` +
      (g.truncated ? '（字段节点超过 110 个，已截断显示）' : '。') +
      ` 字段级边来自 SELECT 列表、表达式与聚合函数解析；JOIN 边来自外键与 ON 条件。`;
    renderLegend('#fieldLegend', counts, 'field');
  }

  // ------------------------------------------------------------ 字段明细

  function renderColumns(d) {
    const tbody = $('#columnsTable tbody');
    if (!d.columns || !d.columns.length) {
      tbody.innerHTML = '<tr><td colspan="9"><div class="empty-tip">该对象没有解析到字段（存储过程无字段定义）</div></td></tr>';
      return;
    }
    const rows = d.columns.map((c, i) => {
      const up = (c.up || []).slice(0, 2).map(x => `<span class="pill up" title="${esc(x.table + '.' + x.column)}">${esc(x.table.split('.').pop() + '.' + x.column)}</span>`).join('') + ((c.upCount || 0) > 2 ? `<span class="small">+${c.upCount - 2}</span>` : '');
      const down = (c.down || []).slice(0, 2).map(x => `<span class="pill down" title="${esc(x.table + '.' + x.column)}">${esc(x.table.split('.').pop() + '.' + x.column)}</span>`).join('') + ((c.downCount || 0) > 2 ? `<span class="small">+${c.downCount - 2}</span>` : '');
      const pg = new Map();
      (c.preds || []).forEach(p => {
        const g = pg.get(p.role) || { exprs: [] };
        if (!g.exprs.includes(p.expr)) g.exprs.push(p.expr);
        pg.set(p.role, g);
      });
      const preds = Array.from(pg.entries()).map(([role, g]) =>
        `<span class="pill ${role === 'JOIN' ? 'up' : 'warn'}" title="${esc(g.exprs.join(' | '))}">${role === 'JOIN' ? '关联' : '筛选'}${g.exprs.length > 1 ? ' ×' + g.exprs.length : ''}</span>`).join('');
      return `<tr data-col-row="${i}" title="右键复制字段信息">` +
        `<td class="small">${i + 1}</td>` +
        `<td><strong class="mono">${esc(c.name)}</strong>${preds}</td>` +
        `<td class="small mono">${esc(c.type)}</td>` +
        `<td>${c.pk ? '<span class="pill pk">PK</span>' : ''}${c.nullable ? '' : '<span class="pill">NOT NULL</span>'}</td>` +
        `<td>${esc(c.comment || '')}</td>` +
        `<td>${up || '<span class="small">—</span>'}</td>` +
        `<td>${down || '<span class="small">—</span>'}</td>` +
        `<td class="small mono" title="${esc(c.expr || '')}">${esc(clipText(c.expr || '', 36) || '—')}</td>` +
        `<td><button class="btn mini" data-col="${esc(c.name)}">字段血缘</button>` +
        `<button class="btn mini" data-copy-col="${esc(c.name)}" title="复制字段全名">复制</button></td>` +
        `</tr>`;
    }).join('');
    tbody.innerHTML = rows + (d.columnsTruncated
      ? `<tr><td colspan="9"><div class="empty-tip">字段共 ${fmt(d.columnsTotal)} 个，仅展示前 ${fmt(d.columnsShown)} 个（已截断）</div></td></tr>` : '');
    tbody.querySelectorAll('[data-col]').forEach(btn => {
      btn.addEventListener('click', () => {
        loadObject(d.name, btn.getAttribute('data-col'), 'fieldgraph');
      });
    });
    tbody.querySelectorAll('[data-copy-col]').forEach(btn => {
      btn.addEventListener('click', () => {
        copyText(d.name + '.' + btn.getAttribute('data-copy-col'), '字段全名已复制');
      });
    });
    tbody.querySelectorAll('tr[data-col-row]').forEach(tr => {
      tr.addEventListener('contextmenu', ev => {
        ev.preventDefault();
        const c = (d.columns || [])[Number(tr.getAttribute('data-col-row'))];
        if (!c) return;
        showNodeMenu({
          id: d.name + '#' + c.name,
          tableName: d.name,
          column: c.name,
          columnComment: c.comment || '',
          type: 'FIELD'
        }, 'field', ev);
      });
    });
  }

  // ------------------------------------------------------------ 使用位置

  function renderUsage(d) {
    const list = $('#usageList');
    if (!d.usage || !d.usage.length) {
      list.innerHTML = '<div class="empty-tip">暂无直接引用：该对象没有被视图、外键或存储过程引用</div>';
      return;
    }
    list.innerHTML = (d.usageTruncated
      ? `<div class="empty-tip">使用位置共 ${fmt(d.usageTotal)} 处，仅展示前 ${fmt(d.usageShown)} 处（已截断）</div>` : '')
      + d.usage.map(u => {
      const dirTxt = u.direction === 'up' ? '上游来源' : '下游使用';
      return `<div class="usage-item">` +
        `<div class="head">${badge(u.type)}<b class="clickable" data-jump="${esc(u.name)}">${esc(u.name)}</b>` +
        `<span class="pill ${u.direction === 'up' ? 'up' : 'down'}">${dirTxt}</span>` +
        `<span class="pill">${esc(u.edgeType)}${u.label ? ' · ' + esc(u.label) : ''}</span></div>` +
        `<pre>${esc(u.statement || '（无 SQL 证据）')}</pre></div>`;
    }).join('');
    list.querySelectorAll('[data-jump]').forEach(el => {
      el.addEventListener('click', () => loadObject(el.getAttribute('data-jump')));
    });
  }

  // ------------------------------------------------------------ SQL

  function renderSql(d) {
    const list = $('#sqlList');
    if (!d.sql || !d.sql.length) {
      list.innerHTML = '<div class="empty-tip">没有可展示的 SQL 证据</div>';
      return;
    }
    list.innerHTML = (d.sqlTruncated
      ? `<div class="empty-tip">SQL 证据共 ${fmt(d.sqlTotal)} 份，仅展示前 ${fmt(d.sqlShown)} 份（已截断）</div>` : '')
      + d.sql.map((s, i) => {
      return `<div class="sqlblock">` +
        `<div class="head">${badge(s.type)}<b>${esc(s.name)}</b>` +
        `<span class="small">${s.role === 'focus' ? '当前对象定义' : '关联对象定义'}</span>` +
        `<button class="btn mini" data-copy-sql="${i}">复制 SQL</button></div>` +
        `<pre>${esc(s.statement || '（无语句）')}</pre></div>`;
    }).join('');
    list.querySelectorAll('[data-copy-sql]').forEach(btn => {
      btn.addEventListener('click', () => copyText(d.sql[Number(btn.getAttribute('data-copy-sql'))].statement, 'SQL 已复制'));
    });
  }

  // ------------------------------------------------------------ 影响范围

  function renderImpact(d) {
    const imp = d.impact || { downstream: [], upstream: [] };
    $('#impactDownCount').textContent = `共 ${fmt(imp.downstreamTotal || 0)} 个对象`
      + (imp.downstreamTruncated ? `（仅展示前 ${fmt(imp.downstreamShown)} 个，已截断）` : '');
    $('#impactUpCount').textContent = `共 ${fmt(imp.upstreamTotal || 0)} 个对象`
      + (imp.upstreamTruncated ? `（仅展示前 ${fmt(imp.upstreamShown)} 个，已截断）` : '');
    renderImpactList($('#impactDown'), imp.downstream, '下游');
    renderImpactList($('#impactUp'), imp.upstream, '上游');
  }

  function renderImpactList(holder, rows, label) {
    if (!rows || !rows.length) {
      holder.innerHTML = `<div class="empty-tip">没有${label}对象</div>`;
      return;
    }
    holder.innerHTML = rows.map(r => `<div class="impact-row" data-jump="${esc(r.name)}">` +
      `<span class="depth-badge">${label === '下游' ? '+' : '-'}${r.depth}</span>` +
      `${badge(r.type)}<span class="nm">${esc(r.name)}</span>` +
      `<span class="small" style="margin-left:auto">${esc(r.comment || '')}</span></div>`).join('');
    holder.querySelectorAll('[data-jump]').forEach(el => {
      el.addEventListener('click', () => loadObject(el.getAttribute('data-jump')));
    });
  }

  // ------------------------------------------------------------ 解析报告

  function renderReport() {
    const meta = state.meta;
    if (!meta) return;
    const s = meta.stats;
    const warnings = meta.warnings || [];
    $('#reportBody').innerHTML = `<div class="report-grid">` +
      cell('解析语句', fmt(meta.statementCount)) +
      cell('跳过语句', fmt(meta.skippedStatements || 0)) +
      cell('动态 SQL', fmt(meta.dynamicSqlStatements || 0)) +
      cell('对象总数', fmt(s.objects)) +
      (meta.objectsTruncated ? cell('对象列表', `展示 ${fmt(meta.objectsShown)}/${fmt(meta.objectsTotal)}（已截断，搜索仍覆盖全部）`) : '') +
      cell('表', fmt(s.tables)) +
      cell('视图', fmt(s.views)) +
      cell('MQT / 物化视图', fmt(s.mqts)) +
      cell('存储过程', fmt(s.procedures)) +
      cell('字段总数', fmt(s.columns)) +
      cell('字段级映射', fmt(s.mappedColumns)) +
      cell('表级边', fmt(s.tableEdges)) +
      cell('字段级边', fmt(s.fieldEdges)) +
      cell('解析用时', fmt(meta.parseMs) + ' ms') +
      cell('文件编码', esc(meta.encoding || 'UTF-8')) +
      `</div>` +
      `<div class="kv-card" style="margin-bottom:14px"><h4>解析口径</h4><div class="kv-list">` +
      `<div>表级血缘</div><div>CREATE VIEW / MQT / CREATE TABLE AS / INSERT ... SELECT（含省略 INTO）/ UPDATE / DELETE / MERGE / 触发器 / 动态 SQL / ALTER TABLE 外键与列变更 / 别名映射；两遍解析，引用顺序无关</div>` +
      `<div>动态 SQL</div><div>${fmt(meta.dynamicSqlStatements || 0)} 条：完整还原 ${fmt(meta.dynamicSqlResolved || 0)}、部分提取 ${fmt(meta.dynamicSqlPartial || 0)}、未解析 ${fmt(meta.dynamicSqlUnresolved || 0)}（未解析部分血缘未纳入分析）</div>` +
      `<div>字段级血缘</div><div>SELECT 列表（含别名、表达式、聚合函数、CASE、COALESCE）、* 展开、视图列清单映射</div>` +
      `<div>条件依赖</div><div>WHERE / HAVING 记为 FILTER；JOIN ON 与外键记为 JOIN</div>` +
      `<div>字段覆盖率</div><div>存在上游 DATA 映射的目标字段 / 全部字段（含视图与维表）</div>` +
      `<div>未解析引用</div><div>${fmt(meta.unresolved)} 个（引用对象未在本文件中定义）</div>` +
      `<div>跳过语句</div><div>${(meta.skippedStatements || 0)
        ? fmt(meta.skippedStatements) + ' 条未解析（' + Object.keys(meta.skippedByType || {}).map(k => esc(k) + ' × ' + fmt(meta.skippedByType[k])).join('、') + '），这部分血缘未纳入分析'
        : '无，所有语句类型均已解析'}</div>` +
      `</div></div>` +
      `<div class="kv-card"><h4>解析告警 ${warnings.length ? '(' + warnings.length + ')' : ''}</h4>` +
      (warnings.length
        ? `<div style="padding:10px 14px">${warnings.map(w => `<div class="warn-item">⚠ ${esc(w)}</div>`).join('')}</div>`
        : `<div class="empty-tip">${(meta.skippedStatements || 0) ? '无解析告警，但有 ' + fmt(meta.skippedStatements) + ' 条语句被跳过（见上方跳过语句）' : '无告警，所有语句均按预期解析'}</div>`) +
      `</div>`;
  }

  function cell(k, v) {
    return `<div class="report-cell"><label>${esc(k)}</label><b>${v}</b></div>`;
  }

  // ------------------------------------------------------------ 搜索

  function bindSearch() {
    const input = $('#searchInput');
    const box = $('#suggest');
    let timer;

    input.addEventListener('input', () => {
      clearTimeout(timer);
      const q = input.value.trim();
      if (!q) { box.style.display = 'none'; return; }
      timer = setTimeout(() => suggest(q), 200);
    });
    input.addEventListener('focus', () => {
      if (input.value.trim()) suggest(input.value.trim());
    });
    input.addEventListener('keydown', e => {
      if (e.key === 'Enter') {
        clearTimeout(timer);
        analyzeTyped();
      }
      if (e.key === 'Escape') box.style.display = 'none';
    });
    document.addEventListener('click', e => {
      if (!e.target.closest('.searchcard')) box.style.display = 'none';
    });
    $('#btnAnalyze').addEventListener('click', analyzeTyped);
    $('#depthSelect').addEventListener('change', () => {
      state.depth = parseInt($('#depthSelect').value, 10);
      localStorage.setItem('db2look_depth', String(state.depth));
      if (state.focus) loadObject(state.focus, state.field);
    });
    $('#dirSelect').addEventListener('change', () => {
      state.dir = $('#dirSelect').value;
      localStorage.setItem('db2look_dir', state.dir);
      if (state.focus) loadObject(state.focus, state.field);
    });
  }

  function suggest(q) {
    if (!state.ds) return;
    const type = $('#searchType').value;
    api('/search', { ds: state.ds, q, type }).then(j => {
      const box = $('#suggest');
      if (!j.items.length) {
        box.innerHTML = '<div class="empty">没有匹配的对象或字段</div>';
        box.style.display = 'block';
        return;
      }
      box.innerHTML = j.items.map(it => {
        if (it.type === 'FIELD') {
          return `<div class="item" data-table="${esc(it.table)}" data-col="${esc(it.column)}">` +
            `${badge('FIELD')}<div><b class="mono">${esc(it.column)}</b> <span class="small">${esc(it.table)}</span>` +
            `<div class="small">${esc(it.comment || it.tableComment || '')}</div></div></div>`;
        }
        return `<div class="item" data-name="${esc(it.name)}">${badge(it.type)}` +
          `<div><b>${esc(it.name)}</b><div class="small">${esc(it.comment || '')} · ${it.columnCount || 0} 字段</div></div></div>`;
      }).join('');
      box.style.display = 'block';
      box.querySelectorAll('.item').forEach(item => {
        item.addEventListener('click', () => {
          box.style.display = 'none';
          if (item.hasAttribute('data-table')) {
            const t = item.getAttribute('data-table');
            const c = item.getAttribute('data-col');
            $('#searchInput').value = t + '.' + c;
            loadObject(t, c, 'fieldgraph');
          } else {
            const n = item.getAttribute('data-name');
            $('#searchInput').value = n;
            loadObject(n);
          }
        });
      });
    }).catch(() => {});
  }

  async function analyzeTyped() {
    const q = $('#searchInput').value.trim();
    $('#suggest').style.display = 'none';
    if (!q) { toast('请输入表 / 字段 / 视图 / 存储过程名称', true); return; }
    try {
      const j = await api('/search', { ds: state.ds, q, type: $('#searchType').value });
      if (!j.items.length) { toast('未找到匹配对象：' + q, true); return; }
      const first = j.items[0];
      if (first.type === 'FIELD') loadObject(first.table, first.column, 'fieldgraph');
      else loadObject(first.name);
    } catch (e) {
      toast('查询失败：' + e.message, true);
    }
  }

  // ------------------------------------------------------------ 页签

  function bindTabs() {
    document.querySelectorAll('.tab').forEach(btn => {
      btn.addEventListener('click', () => {
        const tab = btn.getAttribute('data-tab');
        closeNodeMenu();
        closeEdgeDetail(null, true);
        state.tab = tab;
        document.querySelectorAll('.tab').forEach(b => b.classList.toggle('active', b === btn));
        document.querySelectorAll('.panel').forEach(p => p.classList.toggle('active', p.id === 'panel-' + tab));
        updateUrl();
        if (tab === 'tablegraph' && state.tableGraph) setTimeout(() => state.tableGraph.fit(), 60);
        if (tab === 'fieldgraph' && state.fieldGraph) setTimeout(() => state.fieldGraph.fit(), 60);
      });
    });
  }

  // ------------------------------------------------------------ 操作按钮

  function bindActions() {
    $('#btnCopyName').addEventListener('click', () => {
      if (state.data) copyText(state.data.name, '对象全名已复制');
    });
    $('#focusName').addEventListener('contextmenu', ev => {
      if (!state.data) return;
      ev.preventDefault();
      showNodeMenu({
        id: state.data.name,
        name: state.data.name,
        type: state.data.type,
        comment: state.data.comment || '',
        columns: state.data.columnCount
      }, 'table', ev);
    });
    $('#btnCopyLink').addEventListener('click', () => {
      if (!state.ds) return;
      const p = new URLSearchParams();
      p.set('ds', state.ds);
      if (state.focus) p.set('name', state.focus);
      if (state.field) p.set('field', state.field);
      p.set('depth', state.depth);
      p.set('dir', state.dir);
      p.set('tab', state.tab);
      const url = location.origin + location.pathname + '?' + p.toString();
      copyText(url, '分析链接已复制');
    });
    $('#btnSaveView').addEventListener('click', () => {
      if (!state.data) return;
      const views = JSON.parse(localStorage.getItem('db2look_views') || '[]');
      views.unshift({
        ds: state.ds, name: state.data.name, field: state.field, depth: state.depth,
        dir: state.dir, tab: state.tab, time: Date.now()
      });
      localStorage.setItem('db2look_views', JSON.stringify(views.slice(0, 30)));
      toast('视图已保存到本地（浏览器）');
    });
    $('#btnFav').addEventListener('click', () => {
      if (!state.data) return;
      const favs = JSON.parse(localStorage.getItem('db2look_favs') || '[]');
      const name = state.data.name;
      const idx = favs.indexOf(name);
      if (idx >= 0) favs.splice(idx, 1); else favs.unshift(name);
      localStorage.setItem('db2look_favs', JSON.stringify(favs.slice(0, 60)));
      renderFocus(state.data);
      toast(idx >= 0 ? '已取消收藏' : '已收藏：' + name);
    });
    $('#btnCopySummary').addEventListener('click', () => {
      if (!state.data) return;
      const d = state.data;
      let text = `# ${d.name} 血缘摘要\n\n- 类型：${d.type}\n- 说明：${d.comment || '—'}\n- 字段数：${d.columnCount}\n- 上游：${d.stats.upstream}，下游：${d.stats.downstream}\n\n## 直接关系\n`;
      (d.tableGraph.edges || []).forEach(e => { text += `- ${e.from} → ${e.to} (${e.type})\n`; });
      copyText(text, '血缘摘要已复制');
    });
    $('#btnPdf').addEventListener('click', () => {
      const panel = document.querySelector('.panel.active');
      if (panel) panel.classList.add('printing');
      setTimeout(() => {
        window.print();
        setTimeout(() => panel && panel.classList.remove('printing'), 400);
      }, 60);
    });
    document.querySelectorAll('[data-export]').forEach(btn => {
      btn.addEventListener('click', () => {
        if (!state.ds || !state.focus) return;
        const kind = btn.getAttribute('data-export');
        const url = downloadUrl({
          ds: state.ds, name: state.focus, depth: state.depth, dir: state.dir, kind
        });
        const a = document.createElement('a');
        a.href = url;
        a.download = '';
        document.body.appendChild(a);
        a.click();
        a.remove();
      });
    });
  }

  function isFav(name) {
    const favs = JSON.parse(localStorage.getItem('db2look_favs') || '[]');
    return favs.indexOf(name) >= 0;
  }

  function restorePrefs() {
    const depth = localStorage.getItem('db2look_depth');
    if (depth) { state.depth = parseInt(depth, 10); $('#depthSelect').value = depth; }
    const dir = localStorage.getItem('db2look_dir');
    if (dir) { state.dir = dir; $('#dirSelect').value = dir; }
  }

  // ------------------------------------------------------------ 图工具

  function bindGraphTools() {
    document.querySelectorAll('[data-graph]').forEach(btn => {
      btn.addEventListener('click', () => {
        const which = btn.getAttribute('data-graph');
        const act = btn.getAttribute('data-act');
        const g = which === 'table' ? state.tableGraph : state.fieldGraph;
        if (!g) return;
        if (act === 'fit') g.fit();
        else if (act === 'in') g.zoom(1 / 1.2);
        else if (act === 'out') g.zoom(1.2);
        else if (act === 'orient') { g.vertical = !(g.vertical === true); g.render(); setTimeout(() => g.fit(), 30); }
      });
    });
  }
})();
