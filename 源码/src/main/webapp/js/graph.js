(function () {
  const SVGNS = 'http://www.w3.org/2000/svg';

  const TYPE_COLORS = {
    TABLE: '#2f6bff',
    VIEW: '#0f9d7a',
    MQT: '#d98324',
    PROCEDURE: '#7c4dd6',
    EXTERNAL: '#98a5b8',
    FIELD: '#2f6bff'
  };

  const EDGE_COLORS = {
    DATA: '#2f6bff',
    MAPPING: '#7c4dd6',
    VALUE_CONTROL: '#d98324',
    FILTER: '#d94848',
    JOIN: '#0f9d7a',
    LOOKUP: '#b1680d',
    CALL: '#0aa5b4'
  };

  function el(tag, attrs, cls) {
    const n = document.createElementNS(SVGNS, tag);
    if (attrs) Object.keys(attrs).forEach(k => n.setAttribute(k, attrs[k]));
    if (cls) n.setAttribute('class', cls);
    return n;
  }

  function textWidth(s, size) {
    let w = 0;
    for (const ch of String(s)) {
      w += /[\u4e00-\u9fa5\u3000-\u303f\uff00-\uffef]/.test(ch) ? size : size * 0.55;
    }
    return w;
  }

  function clip(s, max, size) {
    s = String(s == null ? '' : s);
    if (textWidth(s, size) <= max) return s;
    let out = '';
    let w = 0;
    for (const ch of s) {
      const cw = /[\u4e00-\u9fa5\u3000-\u303f\uff00-\uffef]/.test(ch) ? size : size * 0.55;
      if (w + cw > max - size * 1.4) break;
      w += cw;
      out += ch;
    }
    return out + '…';
  }

  class LineageGraph {
    constructor(box, opts) {
      this.box = box;
      this.opts = opts || {};
      this.kind = this.opts.kind === 'field' ? 'field' : 'table';
      this.nodes = [];
      this.edges = [];
      this.focusId = '';
      this.visible = null;
      this.scale = 1;
      this.tx = 0;
      this.ty = 0;
      this.drag = null;
      this.onNodeContext = null;
      this.selectedId = '';
      this.initSvg();
    }

    initSvg() {
      this.box.querySelectorAll('svg').forEach(s => s.remove());
      this.svg = el('svg', { width: '100%', height: '100%' });
      this.defs = el('defs');
      this.svg.appendChild(this.defs);
      this.viewport = el('g', { class: 'viewport' });
      this.svg.appendChild(this.viewport);
      this.edgeLayer = el('g', { class: 'edge-layer' });
      this.nodeLayer = el('g', { class: 'node-layer' });
      this.viewport.appendChild(this.edgeLayer);
      this.viewport.appendChild(this.nodeLayer);
      this.box.insertBefore(this.svg, this.box.firstChild);
      this.markerId = 0;
      this.bindEvents();
      this.zoomLabel = this.box.parentElement.querySelector('.zoom-label');
    }

    bindEvents() {
      const svg = this.svg;
      svg.addEventListener('wheel', e => {
        e.preventDefault();
        const rect = svg.getBoundingClientRect();
        const mx = e.clientX - rect.left;
        const my = e.clientY - rect.top;
        const factor = e.deltaY < 0 ? 1.12 : 1 / 1.12;
        const old = this.scale;
        const ns = Math.max(0.18, Math.min(2.6, old * factor));
        if (ns === old) return;
        this.tx = mx - (mx - this.tx) * (ns / old);
        this.ty = my - (my - this.ty) * (ns / old);
        this.scale = ns;
        this.applyTransform();
      }, { passive: false });

      svg.addEventListener('mousedown', e => {
        if (e.target.closest('.node-card')) return;
        this.drag = { x: e.clientX, y: e.clientY, tx: this.tx, ty: this.ty };
        svg.classList.add('dragging');
        e.preventDefault();
      });
      window.addEventListener('mousemove', e => {
        if (!this.drag) return;
        const dx = e.clientX - this.drag.x;
        const dy = e.clientY - this.drag.y;
        this.tx = this.drag.tx + dx;
        this.ty = this.drag.ty + dy;
        this.applyTransform();
      });
      window.addEventListener('mouseup', () => {
        this.drag = null;
        svg.classList.remove('dragging');
      });

      // 图内禁用浏览器默认右键菜单，节点上的右键由业务菜单接管
      svg.addEventListener('contextmenu', e => e.preventDefault());

      // 兜底：节点左键不允许触发任何业务逻辑，即使外部代码绑定了 click/dblclick
      ['click', 'dblclick'].forEach(type => {
        svg.addEventListener(type, e => {
          if (e.target.closest && e.target.closest('.node-card')) e.stopPropagation();
        }, true);
      });
    }

    setData(data) {
      this.nodes = (data.nodes || []).slice();
      this.edges = (data.edges || []).slice();
      this.focusId = data.focus || '';
      this.visible = null;
      this.render();
      setTimeout(() => this.fit(), 60);
    }

    setVisibleTypes(set) {
      this.visible = set;
      this.edgeLayer.querySelectorAll('.edge').forEach(p => {
        const t = p.getAttribute('data-type');
        const on = !this.visible || this.visible.has(t);
        p.style.display = on ? '' : 'none';
      });
    }

    zoom(factor) {
      const rect = this.svg.getBoundingClientRect();
      const mx = rect.width / 2;
      const my = rect.height / 2;
      const old = this.scale;
      const ns = Math.max(0.18, Math.min(2.6, old * factor));
      this.tx = mx - (mx - this.tx) * (ns / old);
      this.ty = my - (my - this.ty) * (ns / old);
      this.scale = ns;
      this.applyTransform();
    }

    applyTransform() {
      this.viewport.setAttribute('transform', `translate(${this.tx},${this.ty}) scale(${this.scale})`);
      if (this.zoomLabel) this.zoomLabel.textContent = Math.round(this.scale * 100) + '%';
    }

    layout() {
      const isField = this.kind === 'field';
      if (!this.nodes.length) return { width: 0, height: 0, boxes: [], levels: [] };

      const byLevel = new Map();
      this.nodes.forEach(n => {
        const lv = Number(n.level || 0);
        if (!byLevel.has(lv)) byLevel.set(lv, []);
        byLevel.get(lv).push(n);
      });
      const levels = Array.from(byLevel.keys()).sort((a, b) => a - b);
      const lc = levels.length;
      const maxPerLevel = Math.max(...levels.map(lv => byLevel.get(lv).length));
      if (this.vertical === null || this.vertical === undefined) {
        this.vertical = lc >= 6 && maxPerLevel <= 2;
      }
      const vertical = this.vertical;

      const nw = isField ? 200 : (vertical ? 224 : (lc <= 3 ? 244 : lc <= 5 ? 224 : lc <= 8 ? 204 : 186));
      const nh = isField ? 48 : 66;
      const gapX = isField ? 22 : (vertical ? 26 : (lc <= 3 ? 140 : lc <= 5 ? 92 : lc <= 8 ? 68 : 52));
      const gapY = isField ? 18 : (vertical ? 26 : 24);

      const neighborMap = new Map();
      this.nodes.forEach(n => neighborMap.set(n.id, []));
      this.edges.forEach(e => {
        if (neighborMap.has(e.from)) neighborMap.get(e.from).push(e.to);
        if (neighborMap.has(e.to)) neighborMap.get(e.to).push(e.from);
      });
      levels.forEach(lv => {
        const arr = byLevel.get(lv);
        arr.sort((a, b) => (a.dir === 'focus' ? -1 : 0) - (b.dir === 'focus' ? -1 : 0) || String(a.name || a.column || a.id).localeCompare(String(b.name || b.column || b.id)));
      });

      const avgPos = (n, pos) => {
        const ids = neighborMap.get(n.id) || [];
        const vals = ids.filter(id => pos.has(id)).map(id => pos.get(id));
        if (!vals.length) return 9999;
        return vals.reduce((a, b) => a + b, 0) / vals.length;
      };

      if (!vertical) {
        levels.forEach((lv, li) => {
          const arr = byLevel.get(lv);
          if (li > 0) {
            const prev = byLevel.get(levels[li - 1]);
            const pos = new Map(prev.map((n, i) => [n.id, i]));
            arr.sort((a, b) => avgPos(a, pos) - avgPos(b, pos));
          }
          const totalH = arr.length * (nh + gapY) - gapY;
          let y = -totalH / 2;
          arr.forEach(n => {
            n._x = li * (nw + gapX);
            n._y = y;
            n._w = nw;
            n._h = nh;
            y += nh + gapY;
          });
        });
      } else {
        levels.forEach((lv, li) => {
          const arr = byLevel.get(lv);
          if (li > 0) {
            const prev = byLevel.get(levels[li - 1]);
            const pos = new Map(prev.map((n, i) => [n.id, i]));
            arr.sort((a, b) => avgPos(a, pos) - avgPos(b, pos));
          }
          const totalW = arr.length * nw + (arr.length - 1) * gapX;
          let x = -totalW / 2;
          arr.forEach(n => {
            n._x = x;
            n._y = li * (nh + gapY);
            n._w = nw;
            n._h = nh;
            x += nw + gapX;
          });
        });
      }

      let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
      this.nodes.forEach(n => {
        minX = Math.min(minX, n._x);
        minY = Math.min(minY, n._y);
        maxX = Math.max(maxX, n._x + nw);
        maxY = Math.max(maxY, n._y + nh);
      });
      this.nodes.forEach(n => { n._x -= minX; n._y -= minY; });

      this.layoutMode = vertical ? 'vertical' : 'horizontal';
      return { width: maxX - minX, height: maxY - minY, levels, vertical, maxPerLevel };
    }

    render() {
      this.edgeLayer.innerHTML = '';
      this.nodeLayer.innerHTML = '';
      this.defs.innerHTML = '';
      const isField = this.kind === 'field';
      if (!this.nodes.length) {
        const t = el('text', { x: 30, y: 46, fill: '#98a5b8', 'font-size': 12 });
        t.textContent = '暂无血缘数据';
        this.nodeLayer.appendChild(t);
        return;
      }
      const size = this.layout();
      const nodeById = new Map(this.nodes.map(n => [n.id, n]));

      // 箭头 marker
      const colors = new Set(this.edges.map(e => e.type || 'DATA'));
      colors.forEach(tp => {
        const color = EDGE_COLORS[tp] || '#8fa0bb';
        const id = 'arrow-' + tp;
        const marker = el('marker', {
          id, viewBox: '0 0 10 10', refX: '9', refY: '5',
          markerWidth: '7', markerHeight: '7', orient: 'auto-start-reverse', markerUnits: 'strokeWidth'
        });
        const path = el('path', { d: 'M 0 0 L 10 5 L 0 10 z', fill: color });
        marker.appendChild(path);
        this.defs.appendChild(marker);
      });

      // 边
      this.edges.forEach(e => {
        const a = nodeById.get(e.from);
        const b = nodeById.get(e.to);
        if (!a || !b) return;
        const color = EDGE_COLORS[e.type] || '#8fa0bb';
        const sidebar = e.type === 'JOIN';
        const dash = e.type === 'FILTER' ? '5 4' : e.type === 'VALUE_CONTROL' ? '7 3' : '';

        // 根据相对位置选择横向/纵向锚点
        const off = e.type === 'FILTER' ? 7 : e.type === 'JOIN' ? -7 : e.type === 'VALUE_CONTROL' ? 13 : 0;
        const dxAbs = Math.abs(b._x + b._w / 2 - (a._x + a._w / 2));
        const dyAbs = Math.abs(b._y + b._h / 2 - (a._y + a._h / 2));
        let x1, y1, x2, y2, d;
        if (dyAbs > dxAbs * 1.15) {
          if (b._y >= a._y) {
            x1 = a._x + a._w / 2; y1 = a._y + a._h;
            x2 = b._x + b._w / 2; y2 = b._y;
          } else {
            x1 = a._x + a._w / 2; y1 = a._y;
            x2 = b._x + b._w / 2; y2 = b._y + b._h;
          }
          const dy = Math.max(36, Math.abs(y2 - y1) / 2);
          x1 += off; x2 += off;
          d = `M ${x1} ${y1} C ${x1} ${y1 + (y2 > y1 ? dy : -dy)}, ${x2} ${y2 - (y2 > y1 ? dy : -dy)}, ${x2} ${y2}`;
        } else {
          if (b._x > a._x + a._w - 20) {
            x1 = a._x + a._w; y1 = a._y + a._h / 2;
            x2 = b._x; y2 = b._y + b._h / 2;
          } else if (b._x + b._w < a._x + 20) {
            x1 = a._x; y1 = a._y + a._h / 2;
            x2 = b._x + b._w; y2 = b._y + b._h / 2;
          } else {
            x1 = a._x + a._w / 2; y1 = a._y + a._h;
            x2 = b._x + b._w / 2; y2 = b._y + b._h;
          }
          const dx = Math.max(36, Math.abs(x2 - x1) / 2);
          y1 += off; y2 += off;
          d = `M ${x1} ${y1} C ${x1 + dx} ${y1 + (y2 - y1) * 0.08}, ${x2 - dx} ${y2 - (y2 - y1) * 0.08}, ${x2} ${y2}`;
        }
        const p = el('path', {
          d, stroke: color, 'stroke-width': e.type === 'JOIN' || e.type === 'FILTER' ? 1.2 : 1.5,
          fill: 'none', 'marker-end': `url(#arrow-${e.type || 'DATA'})`, 'data-type': e.type || 'DATA',
          'data-from': e.from, 'data-to': e.to
        }, 'edge');
        if (dash) p.setAttribute('stroke-dasharray', dash);
        p.style.opacity = 0.85;
        const title = el('title');
        title.textContent = `${e.from} → ${e.to} (${e.type}${e.expr ? ' · ' + e.expr : ''})`;
        p.appendChild(title);
        this.edgeLayer.appendChild(p);
      });

      // 节点
      this.nodes.forEach(n => {
        const g = el('g', { transform: `translate(${n._x},${n._y})`, 'data-id': n.id }, 'node-card');
        const color = TYPE_COLORS[n.type] || '#8fa0bb';
        const focus = n.id === this.focusId;
        const rect = el('rect', {
          width: n._w, height: n._h, rx: isField ? 7 : 9, ry: isField ? 7 : 9,
          fill: focus ? '#eef3ff' : '#ffffff',
          stroke: focus ? '#2f6bff' : '#d7e0ee',
          'stroke-width': focus ? 1.8 : 1
        });
        if (focus) rect.setAttribute('filter', 'drop-shadow(0 3px 8px rgba(47,107,255,.18))');
        g.appendChild(rect);
        const stripe = el('rect', { width: 4, height: n._h - 12, x: 0, y: 6, rx: 2, fill: color });
        g.appendChild(stripe);

        if (isField) {
          const colComment = n.columnComment || '';
          const colText = n.column || '';
          const colSize = textWidth(colText, 12) > n._w - 28 ? 10.5 : 12;
          const t1 = el('text', { x: 13, y: 19, 'font-size': colSize, 'font-weight': 650, fill: '#1d2b42' });
          t1.textContent = clip(colText, n._w - 28, colSize);
          g.appendChild(t1);
          const tbl = (n.tableName || '').split('.').pop();
          const t2 = el('text', { x: 13, y: 36, 'font-size': 9, fill: color });
          t2.textContent = clip(tbl, n._w - 26, 9);
          g.appendChild(t2);
          const tip = el('title');
          tip.textContent = `${n.tableName}.${n.column}` + (colComment ? '（' + colComment + '）' : '') +
            ' · 左键可选中文本，右键打开操作菜单';
          g.appendChild(tip);
          const badge = el('circle', { cx: n._w - 12, cy: 12, r: 4, fill: color });
          g.appendChild(badge);
        } else {
          const nameText = n.name || '';
          const nameSize = textWidth(nameText, 12.5) > n._w - 24 ? 10.5 : 12.5;
          const t1 = el('text', { x: 13, y: 20, 'font-size': nameSize, 'font-weight': 650, fill: '#17253d' });
          t1.textContent = clip(nameText, n._w - 24, nameSize);
          g.appendChild(t1);
          const meta = n.type + (n.columns ? ' · ' + n.columns + ' 字段' : '');
          const t2 = el('text', { x: 13, y: 36, 'font-size': 9.5, fill: color, 'font-weight': 600 });
          t2.textContent = clip(meta, n._w - 24, 9.5);
          g.appendChild(t2);
          const t3 = el('text', { x: 13, y: 52, 'font-size': 10, fill: '#8492a8' });
          t3.textContent = clip(n.comment || ' ', n._w - 24, 10);
          g.appendChild(t3);
          const tip = el('title');
          tip.textContent = `${n.name}（${n.type}）` + (n.comment ? ' · ' + n.comment : '') +
            ' · 左键可选中文本，右键打开操作菜单';
          g.appendChild(tip);
        }

        if (focus) {
          const bw = 44;
          const badge = el('rect', { x: n._w - bw, y: -18, width: bw, height: 15, rx: 4, fill: '#2f6bff' });
          g.appendChild(badge);
          const bt = el('text', { x: n._w - bw / 2, y: -7, 'font-size': 8.5, fill: '#fff', 'text-anchor': 'middle', 'font-weight': 700 });
          bt.textContent = 'FOCUS';
          g.appendChild(bt);
        }

        g.addEventListener('mouseenter', () => this.highlight(n.id));
        g.addEventListener('mouseleave', () => this.highlight(null));
        g.addEventListener('contextmenu', ev => {
          ev.preventDefault();
          ev.stopPropagation();
          if (this.onNodeContext) this.onNodeContext(n, ev);
        });
        this.nodeLayer.appendChild(g);
      });

      this.contentSize = size;
      this.applyTransform();
    }

    highlight(id) {
      const edges = this.edgeLayer.querySelectorAll('.edge');
      const nodes = this.nodeLayer.querySelectorAll('.node-card');
      if (!id) {
        edges.forEach(e => { e.style.opacity = 0.85; });
        nodes.forEach(n => { n.style.opacity = 1; });
        return;
      }
      edges.forEach(e => {
        const on = e.getAttribute('data-from') === id || e.getAttribute('data-to') === id;
        e.style.opacity = on ? 1 : 0.15;
        if (on) e.setAttribute('stroke-width', 2.2);
      });
      nodes.forEach(n => {
        n.style.opacity = n.getAttribute('data-id') === id ? 1 : 0.55;
      });
    }

    fit() {
      if (!this.contentSize || !this.contentSize.width) return;
      const rect = this.svg.getBoundingClientRect();
      const w = rect.width || 800;
      const h = rect.height || 560;
      const pad = 30;
      const s = Math.max(0.2, Math.min(1.35, Math.min((w - pad * 2) / this.contentSize.width, (h - pad * 2) / this.contentSize.height)));
      this.scale = s;
      this.tx = (w - this.contentSize.width * s) / 2;
      this.ty = (h - this.contentSize.height * s) / 2;
      this.applyTransform();
    }
  }

  window.LineageGraph = LineageGraph;
  window.LINEAGE_COLORS = EDGE_COLORS;
  window.LINEAGE_TYPE_COLORS = TYPE_COLORS;
})();
