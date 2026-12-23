package com.lineage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 血缘查询、图数据构建与导出。 */
public final class LineageService {

    private LineageService() {
    }

    // ---------------------------------------------------------------- 统计

    public static final class Stats {
        public int objects;
        public int tables;
        public int views;
        public int mqts;
        public int procedures;
        public int triggers;
        public int columns;
        public int mappedColumns;
        public double coverage;
        public int edges;
        public int tableEdges;
        public int fieldEdges;
        public int statements;
    }

    /**
     * 查询索引：解析后一次性构建（邻接、字段 in/out、统计、推荐焦点、搜索条目），
     * 查询只读索引，不再每次全量扫描 relations/columnRelations 重建。
     * 数据变更（register/addRelation/addColumnRelation/addPredicate）会置 dirty 触发重建。
     */
    private static final class Index {
        Stats stats;
        String suggest;
        Map<String, List<String>> adjDown = new HashMap<>();
        Map<String, List<String>> adjUp = new HashMap<>();
        Map<String, List<Model.Relation>> relFrom = new HashMap<>();
        Map<String, List<Model.Relation>> relTo = new HashMap<>();
        Map<String, List<Model.ColumnRelation>> colIn = new HashMap<>();
        Map<String, List<Model.ColumnRelation>> colOut = new HashMap<>();
        Map<String, Integer> focusEdges = new HashMap<>();
        Map<Model.Relation, Integer> relOrder = new java.util.IdentityHashMap<>();
        Map<Model.ColumnRelation, Integer> crOrder = new java.util.IdentityHashMap<>();
        List<Model.Table> tables = new ArrayList<>();
    }

    private static Index index(Model.Dataset ds) {
        if (ds.queryIndex != null && !ds.queryIndexDirty) return (Index) ds.queryIndex;
        Index idx = new Index();
        idx.stats = buildStats(ds);
        idx.tables.addAll(ds.objects.values());
        Map<String, Set<String>> downSets = new HashMap<>();
        Map<String, Set<String>> upSets = new HashMap<>();
        Map<String, Integer> deg = new HashMap<>();
        int order = 0;
        for (Model.Relation r : ds.relations) {
            idx.relOrder.put(r, order++);
            String f = Sql.normalizeKey(r.from);
            String t = Sql.normalizeKey(r.to);
            idx.relFrom.computeIfAbsent(f, k -> new ArrayList<>()).add(r);
            idx.relTo.computeIfAbsent(t, k -> new ArrayList<>()).add(r);
            downSets.computeIfAbsent(f, k -> new LinkedHashSet<>()).add(t);
            upSets.computeIfAbsent(t, k -> new LinkedHashSet<>()).add(f);
            deg.merge(f, 1, Integer::sum);
            deg.merge(t, 1, Integer::sum);
            idx.focusEdges.merge(f, 1, Integer::sum);
            if (!t.equals(f)) idx.focusEdges.merge(t, 1, Integer::sum);
        }
        for (Map.Entry<String, Set<String>> e : downSets.entrySet()) idx.adjDown.put(e.getKey(), new ArrayList<>(e.getValue()));
        for (Map.Entry<String, Set<String>> e : upSets.entrySet()) idx.adjUp.put(e.getKey(), new ArrayList<>(e.getValue()));
        order = 0;
        for (Model.ColumnRelation cr : ds.columnRelations) {
            idx.crOrder.put(cr, order++);
            String f = cr.fromTable.toUpperCase() + "#" + cr.fromColumn.toUpperCase();
            String t = cr.toTable.toUpperCase() + "#" + cr.toColumn.toUpperCase();
            idx.colOut.computeIfAbsent(f, k -> new ArrayList<>()).add(cr);
            idx.colIn.computeIfAbsent(t, k -> new ArrayList<>()).add(cr);
        }
        if (!ds.objects.isEmpty()) {
            int best = -1;
            for (Model.Table t : idx.tables) {
                if ("PROCEDURE".equals(t.type)) continue;
                int score = deg.getOrDefault(t.key, 0) * 10 + (("VIEW".equals(t.type) || "MQT".equals(t.type)) ? 12 : 0)
                        + Math.min(t.columns.size(), 10);
                if (score > best) { best = score; idx.suggest = t.display; }
            }
            if (idx.suggest == null) idx.suggest = ds.objects.values().iterator().next().display;
        }
        ds.queryIndex = idx;
        ds.queryIndexDirty = false;
        return idx;
    }

    public static Stats stats(Model.Dataset ds) {
        return index(ds).stats;
    }

    private static Stats buildStats(Model.Dataset ds) {
        Stats s = new Stats();
        Set<String> mapped = new HashSet<>();
        for (Model.Table t : ds.objects.values()) {
            s.objects++;
            if ("PROCEDURE".equals(t.type)) { s.procedures++; continue; }
            if ("TRIGGER".equals(t.type)) { s.triggers++; continue; }
            s.columns += t.columns.size();
            if ("VIEW".equals(t.type)) s.views++;
            else if ("MQT".equals(t.type)) s.mqts++;
            else s.tables++;
        }
        for (Model.ColumnRelation cr : ds.columnRelations) {
            if ("DATA".equals(cr.type)) mapped.add(cr.toTable.toUpperCase() + "#" + cr.toColumn.toUpperCase());
        }
        for (String k : mapped) if (ds.objects.containsKey(k.split("#")[0])) s.mappedColumns++;
        s.coverage = s.columns == 0 ? 0 : (s.mappedColumns * 100.0 / s.columns);
        s.tableEdges = ds.relations.size();
        s.fieldEdges = ds.columnRelations.size();
        s.edges = s.tableEdges + s.fieldEdges;
        s.statements = ds.statementCount;
        return s;
    }

    public static String datasetJson(Model.Dataset ds, boolean withObjects) {
        Json j = new Json().startObj();
        j.kv("ok", true);
        j.kv("id", ds.id);
        j.kv("fileName", ds.fileName);
        j.kv("size", ds.size);
        j.kv("encoding", ds.encoding);
        j.kv("createdAt", ds.createdAt);
        j.kv("parseMs", ds.parseMs);
        j.kv("statementCount", ds.statementCount);
        j.kv("skippedStatements", ds.skippedStatements);
        j.key("skippedByType").startObj();
        for (Map.Entry<String, Integer> e : ds.skippedByType.entrySet()) j.kv(e.getKey(), e.getValue());
        j.endObj();
        j.kv("dynamicSqlStatements", ds.dynamicSqlStatements);
        j.kv("dynamicSqlResolved", ds.dynamicSqlResolved);
        j.kv("dynamicSqlPartial", ds.dynamicSqlPartial);
        j.kv("dynamicSqlUnresolved", ds.dynamicSqlUnresolved);
        j.kv("unresolved", ds.unresolvedRefs);
        Stats s = stats(ds);
        j.key("stats").startObj();
        j.kv("objects", s.objects);
        j.kv("tables", s.tables);
        j.kv("views", s.views);
        j.kv("mqts", s.mqts);
        j.kv("procedures", s.procedures);
        j.kv("triggers", s.triggers);
        j.kv("columns", s.columns);
        j.kv("mappedColumns", s.mappedColumns);
        j.kv("coverage", Math.round(s.coverage * 100) / 100.0);
        j.kv("edges", s.edges);
        j.kv("tableEdges", s.tableEdges);
        j.kv("fieldEdges", s.fieldEdges);
        j.kv("statements", s.statements);
        j.endObj();
        j.key("warnings").startArr();
        for (String w : ds.warnings) j.value(w);
        j.endArr();

        j.kv("suggest", index(ds).suggest);

        if (withObjects) {
            j.key("objects").startArr();
            int n = 0;
            for (Model.Table t : index(ds).tables) {
                if (n >= 5000) break;
                j.startObj();
                j.kv("name", t.display);
                j.kv("type", t.type);
                j.kv("comment", t.comment);
                j.kv("columns", t.columns.size());
                j.kv("schema", t.schema);
                j.endObj();
                n++;
            }
            j.endArr();
            j.kv("objectsTotal", ds.objects.size());
            j.kv("objectsShown", n);
            j.kv("objectsTruncated", ds.objects.size() > n);
        }
        j.endObj();
        return j.toString();
    }

    // ---------------------------------------------------------------- 对象

    public static String objectJson(Model.Dataset ds, String name, int depth, String dir, String field) {
        depth = Math.max(1, Math.min(20, depth));
        String d = dir == null ? "both" : dir.toLowerCase();
        Model.Table focus = ds.table(name);
        Json j = new Json().startObj();
        j.kv("ok", focus != null);
        if (focus == null) {
            j.kv("error", "未找到对象：" + name);
            j.endObj();
            return j.toString();
        }
        j.kv("name", focus.display);
        j.kv("display", focus.display);
        j.kv("schema", focus.schema);
        j.kv("type", focus.type);
        j.kv("comment", focus.comment);
        j.kv("columnCount", focus.columns.size());
        j.kv("sql", focus.sql);
        j.kv("depth", depth);
        j.kv("direction", d);

        Stats s = stats(ds);
        Map<String, Integer> upLevels = new HashMap<>();
        Map<String, Integer> downLevels = new HashMap<>();
        walk(ds, focus.key, depth, false, upLevels);
        walk(ds, focus.key, depth, true, downLevels);

        j.key("stats").startObj();
        j.kv("objects", s.objects);
        j.kv("tables", s.tables);
        j.kv("views", s.views);
        j.kv("mqts", s.mqts);
        j.kv("procedures", s.procedures);
        j.kv("columns", s.columns);
        j.kv("mappedColumns", s.mappedColumns);
        j.kv("coverage", Math.round(s.coverage * 100) / 100.0);
        j.kv("edges", s.edges);
        j.kv("tableEdges", s.tableEdges);
        j.kv("fieldEdges", s.fieldEdges);
        j.kv("statements", s.statements);
        j.kv("upstream", upLevels.size());
        j.kv("downstream", downLevels.size());
        j.kv("impact", downLevels.size() + upLevels.size());
        j.kv("focusEdges", index(ds).focusEdges.getOrDefault(focus.key, 0));
        j.endObj();

        // 表级图
        Map<String, Integer> include = new LinkedHashMap<>();
        include.put(focus.key, 0);
        if (!d.equals("down")) mergeLevels(include, upLevels, -1);
        if (!d.equals("up")) mergeLevels(include, downLevels, 1);
        Map<String, Integer> levelMap = new HashMap<>();
        levelMap.put(focus.key, 0);
        for (Map.Entry<String, Integer> e : upLevels.entrySet()) levelMap.put(e.getKey(), -e.getValue());
        for (Map.Entry<String, Integer> e : downLevels.entrySet()) levelMap.put(e.getKey(), e.getValue());

        List<String> nodeKeys = new ArrayList<>(include.keySet());
        nodeKeys.remove(focus.key);
        Collections.sort(nodeKeys, (a, b) -> {
            int la = levelMap.getOrDefault(a, 0);
            int lb = levelMap.getOrDefault(b, 0);
            if (la != lb) return Integer.compare(la, lb);
            return a.compareTo(b);
        });
        nodeKeys.add(0, focus.key);
        Set<String> shown = new LinkedHashSet<>();
        for (String k : nodeKeys) {
            shown.add(k);
            if (shown.size() >= 80) break;
        }

        j.key("tableGraph").startObj();
        j.kv("focus", focus.key);
        j.kv("truncated", nodeKeys.size() > shown.size());
        j.kv("totalNodes", nodeKeys.size());
        j.kv("shownNodes", shown.size());
        j.kv("totalUpstream", upLevels.size());
        j.kv("totalDownstream", downLevels.size());
        j.key("nodes").startArr();
        for (String k : shown) {
            Model.Table t = ds.objects.get(k);
            j.startObj();
            j.kv("id", t == null ? k : t.key);
            j.kv("name", t == null ? k : t.display);
            j.kv("label", t == null ? Sql.shortName(k) : t.name);
            j.kv("type", t == null ? "EXTERNAL" : t.type);
            j.kv("comment", t == null ? "" : t.comment);
            j.kv("columns", t == null ? 0 : t.columns.size());
            j.kv("level", levelMap.getOrDefault(k, 0));
            j.kv("dir", k.equals(focus.key) ? "focus" : (levelMap.getOrDefault(k, 0) < 0 ? "up" : "down"));
            j.endObj();
        }
        j.endArr();
        j.key("edges").startArr();
        for (Model.Relation r : relsFromKeys(ds, shown)) {
            String fk = Sql.normalizeKey(r.from);
            String tk = Sql.normalizeKey(r.to);
            if (!shown.contains(tk)) continue;
            j.startObj();
            j.kv("from", fk);
            j.kv("to", tk);
            j.kv("type", r.type);
            j.kv("label", r.label);
            j.kv("kind", r.sourceKind);
            j.endObj();
        }
        j.endArr();
        j.endObj();

        // 字段图
        String focusField = field == null ? null : field.trim();
        String focusNode = null;
        if (focusField != null && !focusField.isEmpty()) {
            String colKey = focusField.contains(".")
                    ? focusField.substring(focusField.lastIndexOf('.') + 1)
                    : focusField;
            if (focus.col(colKey) != null) focusNode = focus.key + "#" + colKey.toUpperCase();
        }
        j.key("focusField").value(focusNode);

        Map<String, List<Model.ColumnRelation>> outMap = index(ds).colOut;
        Map<String, List<Model.ColumnRelation>> inMap = index(ds).colIn;
        Set<String> fieldStart = new LinkedHashSet<>();
        if (focusNode != null) {
            fieldStart.add(focusNode);
        } else {
            for (Model.Column c : focus.columns.values()) fieldStart.add(focus.key + "#" + c.key);
        }
        Map<String, Integer> fieldLevels = new HashMap<>();
        Map<String, String> fieldDir = new HashMap<>();
        for (String f : fieldStart) { fieldLevels.put(f, 0); fieldDir.put(f, "focus"); }
        if (!d.equals("down")) fieldBfs(fieldStart, inMap, depth, -1, fieldLevels, fieldDir);
        if (!d.equals("up")) fieldBfs(fieldStart, outMap, depth, 1, fieldLevels, fieldDir);
        // 关联字段（外键）也纳入邻接
        if (!d.equals("down")) fieldBfs(fieldStart, inMap, Math.min(depth + 1, 20), -1, fieldLevels, fieldDir);
        if (!d.equals("up")) fieldBfs(fieldStart, outMap, Math.min(depth + 1, 20), 1, fieldLevels, fieldDir);

        List<String> fieldNodes = new ArrayList<>(fieldLevels.keySet());
        Collections.sort(fieldNodes, (a, b) -> {
            int la = fieldLevels.getOrDefault(a, 0);
            int lb = fieldLevels.getOrDefault(b, 0);
            if (la != lb) return Integer.compare(la, lb);
            return a.compareTo(b);
        });
        j.key("fieldGraph").startObj();
        j.kv("focus", focusNode == null ? "" : focusNode);
        j.kv("truncated", fieldNodes.size() > 110);
        j.kv("totalNodes", fieldNodes.size());
        j.kv("shownNodes", Math.min(fieldNodes.size(), 110));
        j.key("nodes").startArr();
        int fn = 0;
        Set<String> shownFields = new HashSet<>();
        for (String fk : fieldNodes) {
            String tblKey = fk.substring(0, fk.indexOf('#'));
            String colKey = fk.substring(fk.indexOf('#') + 1);
            Model.Table tb = ds.objects.get(tblKey);
            Model.Column col = tb == null ? null : tb.columns.get(colKey);
            j.startObj();
            j.kv("id", fk);
            j.kv("table", tblKey);
            j.kv("tableName", tb == null ? tblKey : tb.display);
            j.kv("column", col == null ? colKey : col.name);
            j.kv("type", tb == null ? "EXTERNAL" : tb.type);
            j.kv("tableComment", tb == null ? "" : tb.comment);
            j.kv("columnComment", col == null ? "" : col.comment);
            j.kv("level", fieldLevels.getOrDefault(fk, 0));
            j.kv("dir", fieldDir.getOrDefault(fk, "down"));
            j.endObj();
            shownFields.add(fk);
            if (++fn >= 110) break;
        }
        j.endArr();
        j.key("edges").startArr();
        for (Model.ColumnRelation cr : colRelsFromKeys(ds, shownFields)) {
            String f = cr.fromTable.toUpperCase() + "#" + cr.fromColumn.toUpperCase();
            String t = cr.toTable.toUpperCase() + "#" + cr.toColumn.toUpperCase();
            if (!shownFields.contains(t)) continue;
            j.startObj();
            j.kv("from", f);
            j.kv("to", t);
            j.kv("type", cr.type);
            j.kv("expr", cr.expr);
            j.endObj();
        }
        j.endArr();
        j.endObj();

        // 字段明细
        j.key("columns").startArr();
        int cn = 0;
        for (Model.Column c : focus.columns.values()) {
            String node = focus.key + "#" + c.key;
            j.startObj();
            j.kv("name", c.name);
            j.kv("type", c.type);
            j.kv("pk", c.pk);
            j.kv("nullable", c.nullable);
            j.kv("comment", c.comment);
            j.kv("expr", c.expr);
            j.kv("dataType", c.virtual ? "VIRTUAL" : "COLUMN");
            j.key("up").startArr();
            int un = 0;
            for (Model.ColumnRelation cr : inMap.getOrDefault(node, Collections.emptyList())) {
                if (cr.type.equals("JOIN")) continue;
                j.startObj();
                j.kv("table", cr.fromTable);
                j.kv("column", cr.fromColumn);
                j.kv("type", cr.type);
                j.kv("expr", cr.expr);
                j.endObj();
                if (++un >= 12) break;
            }
            j.endArr();
            j.key("down").startArr();
            int dn = 0;
            for (Model.ColumnRelation cr : outMap.getOrDefault(node, Collections.emptyList())) {
                if (cr.type.equals("JOIN")) continue;
                j.startObj();
                j.kv("table", cr.toTable);
                j.kv("column", cr.toColumn);
                j.kv("type", cr.type);
                j.kv("expr", cr.expr);
                j.endObj();
                if (++dn >= 12) break;
            }
            j.endArr();
            j.key("preds").startArr();
            List<Model.Predicate> preds = ds.predicateIndex.get(focus.key);
            if (preds != null) {
                int pn = 0;
                for (Model.Predicate p : preds) {
                    if (!p.column.equalsIgnoreCase(c.name)) continue;
                    j.startObj();
                    j.kv("role", p.role);
                    j.kv("expr", p.expr);
                    j.kv("target", p.target);
                    j.endObj();
                    if (++pn >= 6) break;
                }
            }
            j.endArr();
            j.kv("upCount", inMap.getOrDefault(node, Collections.emptyList()).size());
            j.kv("downCount", outMap.getOrDefault(node, Collections.emptyList()).size());
            j.kv("upShown", un);
            j.kv("downShown", dn);
            j.kv("upTruncated", nonJoinCount(inMap.getOrDefault(node, Collections.emptyList())) > un);
            j.kv("downTruncated", nonJoinCount(outMap.getOrDefault(node, Collections.emptyList())) > dn);
            j.endObj();
            if (++cn >= 400) break;
        }
        j.endArr();
        j.kv("columnsTotal", focus.columns.size());
        j.kv("columnsShown", cn);
        j.kv("columnsTruncated", focus.columns.size() > cn);

        // 全部使用位置
        j.key("usage").startArr();
        Map<String, List<Model.Relation>> usageGroups = new LinkedHashMap<>();
        for (Model.Relation r : relsTouching(ds, focus.key)) {
            String fk = Sql.normalizeKey(r.from);
            String tk = Sql.normalizeKey(r.to);
            String other = fk.equals(focus.key) ? tk : fk;
            String udir = fk.equals(focus.key) ? "down" : "up";
            usageGroups.computeIfAbsent(other + "|" + udir, k -> new ArrayList<>()).add(r);
        }
        int usageTotal = usageGroups.size();
        int usageShown = 0;
        for (Map.Entry<String, List<Model.Relation>> en : usageGroups.entrySet()) {
            if (usageShown >= 60) break;
            usageShown++;
            List<Model.Relation> rs = en.getValue();
            Model.Relation first = rs.get(0);
            String other = en.getKey().substring(0, en.getKey().lastIndexOf('|'));
            Model.Table ot = ds.objects.get(other);
            Set<String> types = new LinkedHashSet<>();
            Set<String> labels = new LinkedHashSet<>();
            for (Model.Relation r : rs) {
                types.add(r.type);
                if (r.label != null && !r.label.isEmpty()) labels.add(r.label);
            }
            j.startObj();
            j.kv("name", ot == null ? other : ot.display);
            j.kv("type", ot == null ? "EXTERNAL" : ot.type);
            j.kv("direction", Sql.normalizeKey(first.from).equals(focus.key) ? "down" : "up");
            j.kv("edgeType", String.join(" / ", types));
            j.kv("label", String.join(" / ", labels));
            j.kv("statement", snippet(first.statement, 260));
            j.endObj();
        }
        j.endArr();
        j.kv("usageTotal", usageTotal);
        j.kv("usageShown", usageShown);
        j.kv("usageTruncated", usageTotal > usageShown);

        // SQL 证据
        j.key("sql").startArr();
        Set<String> seen = new HashSet<>();
        j.startObj();
        j.kv("name", focus.display);
        j.kv("type", focus.type);
        j.kv("role", "focus");
        j.kv("statement", focus.sql);
        j.endObj();
        seen.add(focus.display.toUpperCase());
        int qn = 1;
        int sqlTotal = 1;
        for (Model.Relation r : relsTouching(ds, focus.key)) {
            String fk = Sql.normalizeKey(r.from);
            String tk = Sql.normalizeKey(r.to);
            String other = fk.equals(focus.key) ? tk : fk;
            if (!seen.add(other)) continue;
            Model.Table ot = ds.objects.get(other);
            if (ot == null || ot.sql == null || ot.sql.isEmpty()) continue;
            sqlTotal++;
            if (qn >= 16) continue;
            j.startObj();
            j.kv("name", ot.display);
            j.kv("type", ot.type);
            j.kv("role", "related");
            j.kv("statement", ot.sql);
            j.endObj();
            qn++;
        }
        j.endArr();
        j.kv("sqlTotal", sqlTotal);
        j.kv("sqlShown", qn);
        j.kv("sqlTruncated", sqlTotal > qn);

        // 影响范围
        j.key("impact").startObj();
        j.key("downstream").startArr();
        int di = 0;
        List<String> downKeys = new ArrayList<>(downLevels.keySet());
        Collections.sort(downKeys, (a, b) -> Integer.compare(downLevels.getOrDefault(a, 0), downLevels.getOrDefault(b, 0)));
        for (String k : downKeys) {
            Model.Table t = ds.objects.get(k);
            j.startObj();
            j.kv("name", t == null ? k : t.display);
            j.kv("type", t == null ? "EXTERNAL" : t.type);
            j.kv("depth", downLevels.get(k));
            j.kv("comment", t == null ? "" : t.comment);
            j.endObj();
            if (++di >= 300) break;
        }
        j.endArr();
        j.key("upstream").startArr();
        int ui = 0;
        List<String> upKeys = new ArrayList<>(upLevels.keySet());
        Collections.sort(upKeys, (a, b) -> Integer.compare(upLevels.getOrDefault(a, 0), upLevels.getOrDefault(b, 0)));
        for (String k : upKeys) {
            Model.Table t = ds.objects.get(k);
            j.startObj();
            j.kv("name", t == null ? k : t.display);
            j.kv("type", t == null ? "EXTERNAL" : t.type);
            j.kv("depth", upLevels.get(k));
            j.kv("comment", t == null ? "" : t.comment);
            j.endObj();
            if (++ui >= 300) break;
        }
        j.endArr();
        j.kv("downstreamTotal", downLevels.size());
        j.kv("upstreamTotal", upLevels.size());
        j.kv("downstreamShown", di);
        j.kv("upstreamShown", ui);
        j.kv("downstreamTruncated", downLevels.size() > di);
        j.kv("upstreamTruncated", upLevels.size() > ui);
        j.endObj();

        j.endObj();
        return j.toString();
    }

    private static void mergeLevels(Map<String, Integer> into, Map<String, Integer> levels, int sign) {
        for (String k : levels.keySet()) if (!into.containsKey(k)) into.put(k, 0);
    }

    private static int nonJoinCount(List<Model.ColumnRelation> list) {
        int n = 0;
        for (Model.ColumnRelation cr : list) if (!"JOIN".equals(cr.type)) n++;
        return n;
    }

    /** 从给定节点集合出发的表级边（按原始顺序）。 */
    private static List<Model.Relation> relsFromKeys(Model.Dataset ds, Set<String> keys) {
        Index idx = index(ds);
        List<Model.Relation> out = new ArrayList<>();
        for (String k : keys) out.addAll(idx.relFrom.getOrDefault(k, Collections.emptyList()));
        Collections.sort(out, (a, b) -> Integer.compare(idx.relOrder.getOrDefault(a, 0), idx.relOrder.getOrDefault(b, 0)));
        return out;
    }

    /** 与焦点相连的全部表级边（入+出，去重，按原始顺序）。 */
    private static List<Model.Relation> relsTouching(Model.Dataset ds, String key) {
        Index idx = index(ds);
        Set<Model.Relation> set = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        List<Model.Relation> out = new ArrayList<>();
        for (Model.Relation r : idx.relFrom.getOrDefault(key, Collections.emptyList())) if (set.add(r)) out.add(r);
        for (Model.Relation r : idx.relTo.getOrDefault(key, Collections.emptyList())) if (set.add(r)) out.add(r);
        Collections.sort(out, (a, b) -> Integer.compare(idx.relOrder.getOrDefault(a, 0), idx.relOrder.getOrDefault(b, 0)));
        return out;
    }

    private static List<Model.ColumnRelation> colRelsFromKeys(Model.Dataset ds, Set<String> keys) {
        Index idx = index(ds);
        List<Model.ColumnRelation> out = new ArrayList<>();
        for (String k : keys) out.addAll(idx.colOut.getOrDefault(k, Collections.emptyList()));
        Collections.sort(out, (a, b) -> Integer.compare(idx.crOrder.getOrDefault(a, 0), idx.crOrder.getOrDefault(b, 0)));
        return out;
    }

    /** 表级 BFS；down=true 沿 from->to 走。邻接来自查询索引。 */
    private static void walk(Model.Dataset ds, String focusKey, int depth, boolean down, Map<String, Integer> levels) {
        Map<String, List<String>> adj = down ? index(ds).adjDown : index(ds).adjUp;
        Map<String, Integer> dist = new HashMap<>();
        dist.put(focusKey, 0);
        List<String> frontier = new ArrayList<>();
        frontier.add(focusKey);
        for (int d = 1; d <= depth; d++) {
            List<String> next = new ArrayList<>();
            for (String cur : frontier) {
                for (String nb : adj.getOrDefault(cur, Collections.emptyList())) {
                    if (dist.containsKey(nb)) continue;
                    dist.put(nb, d);
                    if (!nb.equals(focusKey)) levels.put(nb, d);
                    next.add(nb);
                    if (levels.size() >= 4000) return;
                }
            }
            frontier = next;
            if (frontier.isEmpty()) break;
        }
    }

    private static void fieldBfs(Set<String> starts, Map<String, List<Model.ColumnRelation>> adj,
                                 int depth, int sign, Map<String, Integer> levels, Map<String, String> dirs) {
        Set<String> frontier = new HashSet<>(starts);
        for (int d = 1; d <= depth; d++) {
            Set<String> next = new HashSet<>();
            for (String cur : frontier) {
                List<Model.ColumnRelation> list = adj.get(cur);
                if (list == null) continue;
                for (Model.ColumnRelation cr : list) {
                    String nb = sign < 0
                            ? cr.fromTable.toUpperCase() + "#" + cr.fromColumn.toUpperCase()
                            : cr.toTable.toUpperCase() + "#" + cr.toColumn.toUpperCase();
                    if (levels.containsKey(nb)) continue;
                    levels.put(nb, sign * d);
                    dirs.put(nb, sign < 0 ? "up" : "down");
                    next.add(nb);
                    if (levels.size() >= 160) return;
                }
            }
            frontier = next;
            if (frontier.isEmpty()) break;
        }
    }

    private static String snippet(String s, int max) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + " …";
    }

    // ---------------------------------------------------------------- 搜索

    public static String search(Model.Dataset ds, String q, String type) {
        String kw = q == null ? "" : q.trim().toUpperCase();
        String tp = type == null ? "all" : type.toLowerCase();
        Json j = new Json().startObj();
        j.kv("ok", true);
        j.key("items").startArr();
        if (kw.isEmpty()) { j.endArr(); j.endObj(); return j.toString(); }

        int limit = "field".equals(tp) ? 24 : 20;
        int n = 0;
        // 对象
        if (!"field".equals(tp)) {
            List<Model.Table> candidates = new ArrayList<>();
            for (Model.Table t : index(ds).tables) {
                if ("table".equals(tp) && !(t.type.equals("TABLE") || t.type.equals("MQT"))) continue;
                if ("view".equals(tp) && !t.type.equals("VIEW")) continue;
                if ("procedure".equals(tp) && !t.type.equals("PROCEDURE")) continue;
                String up = t.display.toUpperCase();
                String shortUp = t.name.toUpperCase();
                if (up.contains(kw) || shortUp.contains(kw) || t.comment.toUpperCase().contains(kw)) candidates.add(t);
            }
            Collections.sort(candidates, (a, b) -> score(b, kw) - score(a, kw));
            for (Model.Table t : candidates) {
                j.startObj();
                j.kv("type", "PROCEDURE".equals(t.type) ? "PROCEDURE" : t.type);
                j.kv("name", t.display);
                j.kv("label", t.name);
                j.kv("comment", t.comment);
                j.kv("columnCount", t.columns.size());
                j.endObj();
                if (++n >= limit) break;
            }
        }
        // 字段
        if (("field".equals(tp) || "all".equals(tp)) && n < limit) {
            List<Object[]> hits = new ArrayList<>();
            for (Model.Table t : index(ds).tables) {
                if ("PROCEDURE".equals(t.type)) continue;
                for (Model.Column c : t.columns.values()) {
                    String up = c.name.toUpperCase();
                    if (up.contains(kw) || c.comment.toUpperCase().contains(kw)) {
                        int sc = up.equals(kw) ? 100 : up.startsWith(kw) ? 60 : 30;
                        sc += t.display.toUpperCase().contains(kw) ? 15 : 0;
                        hits.add(new Object[]{sc, t, c});
                    }
                }
            }
            Collections.sort(hits, (a, b) -> ((Integer) b[0]) - ((Integer) a[0]));
            for (Object[] h : hits) {
                Model.Table t = (Model.Table) h[1];
                Model.Column c = (Model.Column) h[2];
                j.startObj();
                j.kv("type", "FIELD");
                j.kv("name", t.display + "." + c.name);
                j.kv("table", t.display);
                j.kv("column", c.name);
                j.kv("label", c.name);
                j.kv("comment", c.comment);
                j.kv("tableComment", t.comment);
                j.endObj();
                if (++n >= limit) break;
            }
        }
        j.endArr();
        j.endObj();
        return j.toString();
    }

    private static int score(Model.Table t, String kw) {
        String up = t.display.toUpperCase();
        if (up.equals(kw) || t.name.toUpperCase().equals(kw)) return 100;
        if (t.name.toUpperCase().startsWith(kw)) return 60;
        return 20;
    }

    // ---------------------------------------------------------------- 导出

    public static String exportTable(Model.Dataset ds, String name, int depth, String dir, String format) {
        Model.Table focus = ds.table(name);
        if (focus == null) return "";
        Map<String, Integer> down = new HashMap<>();
        walk(ds, focus.key, Math.max(1, Math.min(20, depth)), true, down);
        Map<String, Integer> up = new HashMap<>();
        walk(ds, focus.key, Math.max(1, Math.min(20, depth)), false, up);

        Set<String> scope = new HashSet<>();
        scope.add(focus.key);
        if (!dir.equals("up")) scope.addAll(down.keySet());
        if (!dir.equals("down")) scope.addAll(up.keySet());
        Index idx = index(ds);
        Set<Model.Relation> seenRows = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        List<Model.Relation> rows = new ArrayList<>();
        for (String k : scope) {
            for (Model.Relation r : idx.relFrom.getOrDefault(k, Collections.emptyList())) if (seenRows.add(r)) rows.add(r);
            for (Model.Relation r : idx.relTo.getOrDefault(k, Collections.emptyList())) if (seenRows.add(r)) rows.add(r);
        }
        Collections.sort(rows, (a, b) -> Integer.compare(idx.relOrder.getOrDefault(a, 0), idx.relOrder.getOrDefault(b, 0)));
        if ("csv".equals(format)) {
            StringBuilder sb = new StringBuilder("\uFEFF层级,上游对象,下游对象,关系类型,来源,证据\n");
            for (Model.Relation r : rows) {
                String f = Sql.normalizeKey(r.from);
                String t = Sql.normalizeKey(r.to);
                int lv = down.getOrDefault(t, 0);
                if (lv == 0 && up.containsKey(f)) lv = -up.get(f);
                sb.append(lv).append(',')
                        .append(csv(r.from)).append(',')
                        .append(csv(r.to)).append(',')
                        .append(csv(r.type)).append(',')
                        .append(csv(r.sourceKind)).append(',')
                        .append(csv(r.statement)).append('\n');
            }
            return sb.toString();
        }
        if ("xls".equals(format)) {
            return tableXls(focus, rows);
        }
        if ("mermaid".equals(format) || "md".equals(format)) {
            StringBuilder sb = new StringBuilder();
            sb.append("## ").append(focus.display).append(" 血缘\n\n");
            sb.append("- 类型：").append(focus.type).append("\n");
            if (!focus.comment.isEmpty()) sb.append("- 说明：").append(focus.comment).append("\n");
            sb.append("- 上游对象：").append(up.size()).append("，下游对象：").append(down.size()).append("\n\n");
            sb.append("| 上游 | 下游 | 类型 | 来源 |\n|---|---|---|---|\n");
            for (Model.Relation r : rows) sb.append("| ").append(mdCell(r.from)).append(" | ").append(mdCell(r.to)).append(" | ").append(mdCell(r.type)).append(" | ").append(mdCell(r.sourceKind)).append(" |\n");
            if ("mermaid".equals(format)) {
                sb.append("\n```mermaid\nflowchart LR\n");
                Map<String, String> ids = new LinkedHashMap<>();
                for (Model.Relation r : rows) {
                    String a = mermaidId(ids, "N", Sql.normalizeKey(r.from));
                    String b = mermaidId(ids, "N", Sql.normalizeKey(r.to));
                    sb.append("  ").append(a).append("[\"").append(mermaidLabel(Sql.shortName(r.from))).append("\"] -->|").append(mermaidLabel(r.type)).append("| ").append(b).append("[\"").append(mermaidLabel(Sql.shortName(r.to))).append("\"]\n");
                }
                sb.append("```\n");
            }
            return sb.toString();
        }
        return "";
    }

    public static String exportField(Model.Dataset ds, String name, String format) {
        Model.Table focus = ds.table(name);
        if (focus == null) return "";
        Set<String> keys = new HashSet<>();
        for (Model.Column c : focus.columns.values()) keys.add(focus.key + "#" + c.key);
        Index idx = index(ds);
        Set<Model.ColumnRelation> seenRows = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        List<Model.ColumnRelation> rows = new ArrayList<>();
        for (String k : keys) {
            for (Model.ColumnRelation cr : idx.colOut.getOrDefault(k, Collections.emptyList())) if (seenRows.add(cr)) rows.add(cr);
            for (Model.ColumnRelation cr : idx.colIn.getOrDefault(k, Collections.emptyList())) if (seenRows.add(cr)) rows.add(cr);
        }
        Collections.sort(rows, (a, b) -> Integer.compare(idx.crOrder.getOrDefault(a, 0), idx.crOrder.getOrDefault(b, 0)));
        if ("csv".equals(format)) {
            StringBuilder sb = new StringBuilder("\uFEFF上游表,上游字段,下游表,下游字段,关系,表达式\n");
            for (Model.ColumnRelation cr : rows) {
                sb.append(csv(cr.fromTable)).append(',').append(csv(cr.fromColumn)).append(',')
                        .append(csv(cr.toTable)).append(',').append(csv(cr.toColumn)).append(',')
                        .append(csv(cr.type)).append(',').append(csv(cr.expr)).append('\n');
            }
            return sb.toString();
        }
        if ("xls".equals(format)) return fieldXls(focus, rows);
        if ("mermaid".equals(format)) {
            StringBuilder sb = new StringBuilder("```mermaid\nflowchart LR\n");
            Map<String, String> ids = new LinkedHashMap<>();
            for (Model.ColumnRelation cr : rows) {
                String a = mermaidId(ids, "F", cr.fromTable.toUpperCase() + "#" + cr.fromColumn.toUpperCase());
                String b = mermaidId(ids, "F", cr.toTable.toUpperCase() + "#" + cr.toColumn.toUpperCase());
                sb.append("  ").append(a).append("[\"").append(mermaidLabel(Sql.shortName(cr.fromTable) + "." + cr.fromColumn)).append("\"]")
                        .append(" --> ").append(b).append("[\"").append(mermaidLabel(Sql.shortName(cr.toTable) + "." + cr.toColumn)).append("\"]\n");
            }
            sb.append("```\n");
            return sb.toString();
        }
        return "";
    }

    private static String csv(String s) {
        if (s == null) return "";
        String v = s.replace("\r", " ").replace("\n", " ");
        // 防 CSV 公式注入：以 = + - @（可带前导空白）开头的单元格加单引号前缀，Excel 不再当公式执行
        String trimmed = v.replaceFirst("^\\s+", "");
        if (!trimmed.isEmpty() && "=+-@".indexOf(trimmed.charAt(0)) >= 0) v = "'" + v;
        if (v.contains(",") || v.contains("\"")) return "\"" + v.replace("\"", "\"\"") + "\"";
        return v;
    }

    /** Mermaid 节点 id 用顺序编号，避免 hashCode 碰撞与负数边角。 */
    private static String mermaidId(Map<String, String> ids, String prefix, String key) {
        String id = ids.get(key);
        if (id == null) {
            id = prefix + (ids.size() + 1);
            ids.put(key, id);
        }
        return id;
    }

    /** Mermaid 标签转义：引号、竖线、换行会破坏语法。 */
    private static String mermaidLabel(String s) {
        if (s == null) return "";
        return s.replace("\"", "#quot;").replace("|", "#124;")
                .replace("\r", " ").replace("\n", " ");
    }

    private static String mdCell(String s) {
        if (s == null) return "";
        return s.replace("|", "\\|").replace("\r", " ").replace("\n", " ");
    }

    private static String tableXls(Model.Table focus, List<Model.Relation> rows) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<?mso-application progid=\"Excel.Sheet\"?>\n");
        sb.append("<Workbook xmlns=\"urn:schemas-microsoft-com:office:spreadsheet\" xmlns:ss=\"urn:schemas-microsoft-com:office:spreadsheet\">");
        sb.append("<Worksheet ss:Name=\"表级血缘\"><Table>");
        sb.append("<Row><Cell><Data ss:Type=\"String\">上游对象</Data></Cell><Cell><Data ss:Type=\"String\">下游对象</Data></Cell>")
                .append("<Cell><Data ss:Type=\"String\">关系类型</Data></Cell><Cell><Data ss:Type=\"String\">来源</Data></Cell>")
                .append("<Cell><Data ss:Type=\"String\">证据</Data></Cell></Row>");
        for (Model.Relation r : rows) {
            sb.append("<Row>");
            cell(sb, r.from);
            cell(sb, r.to);
            cell(sb, r.type);
            cell(sb, r.sourceKind);
            cell(sb, snippet(r.statement, 800));
            sb.append("</Row>");
        }
        sb.append("</Table></Worksheet></Workbook>");
        return sb.toString();
    }

    private static String fieldXls(Model.Table focus, List<Model.ColumnRelation> rows) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<?mso-application progid=\"Excel.Sheet\"?>\n");
        sb.append("<Workbook xmlns=\"urn:schemas-microsoft-com:office:spreadsheet\" xmlns:ss=\"urn:schemas-microsoft-com:office:spreadsheet\">");
        sb.append("<Worksheet ss:Name=\"字段级血缘\"><Table>");
        sb.append("<Row><Cell><Data ss:Type=\"String\">上游表</Data></Cell><Cell><Data ss:Type=\"String\">上游字段</Data></Cell>")
                .append("<Cell><Data ss:Type=\"String\">下游表</Data></Cell><Cell><Data ss:Type=\"String\">下游字段</Data></Cell>")
                .append("<Cell><Data ss:Type=\"String\">关系</Data></Cell><Cell><Data ss:Type=\"String\">表达式</Data></Cell></Row>");
        for (Model.ColumnRelation cr : rows) {
            sb.append("<Row>");
            cell(sb, cr.fromTable);
            cell(sb, cr.fromColumn);
            cell(sb, cr.toTable);
            cell(sb, cr.toColumn);
            cell(sb, cr.type);
            cell(sb, cr.expr);
            sb.append("</Row>");
        }
        sb.append("</Table></Worksheet></Workbook>");
        return sb.toString();
    }

    private static void cell(StringBuilder sb, String v) {
        sb.append("<Cell><Data ss:Type=\"String\">").append(xml(v)).append("</Data></Cell>");
    }

    private static String xml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
