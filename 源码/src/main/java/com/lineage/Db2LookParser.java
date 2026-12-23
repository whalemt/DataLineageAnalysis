package com.lineage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * DB2LOOK 解析器：建表语句、主键/外键、注释、视图 / MQT / CTAS、INSERT ... SELECT、存储过程。
 * 产出表级血缘 + 字段级血缘（列映射、筛选条件、关联条件）。
 */
public final class Db2LookParser {

    private static final Set<String> JOIN_WORDS = new java.util.HashSet<>(java.util.Arrays.asList(
            "JOIN", "INNER", "LEFT", "RIGHT", "FULL", "OUTER", "CROSS", "NATURAL"));

    private static final Set<String> SELECT_END_WORDS = new java.util.HashSet<>(java.util.Arrays.asList(
            "WHERE", "GROUP", "HAVING", "ORDER", "FETCH", "QUALIFY", "WITH", "UNION", "EXCEPT", "INTERSECT", "LIMIT"));

    private final String sql;
    private final Model.Dataset ds;

    public Db2LookParser(String sql, Model.Dataset ds) {
        this.sql = sql;
        this.ds = ds;
    }

    /** 预登记阶段标志：只登记对象/列/别名，不建边、不计数，避免前向引用丢边。 */
    private boolean prePass;
    /** 主解析已处理过定义语句的对象键：首次定义时清掉预登记的最终态列，恢复语句时序。 */
    private final java.util.Set<String> mainDefined = new java.util.HashSet<>();

    public void parse() {
        List<int[]> spans = Sql.splitStatements(sql);
        List<List<Sql.Token>> stmts = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        List<Integer> offsets = new ArrayList<>();
        for (int[] span : spans) {
            String text = Sql.trimSql(sql, span[0], span[1]);
            if (text.isEmpty()) continue;
            List<Sql.Token> tokens = Sql.lex(sql, span[0], span[1]);
            if (tokens.isEmpty()) continue;
            stmts.add(tokens);
            texts.add(text);
            offsets.add(span[0]);
        }
        // 第一遍：预登记全部对象定义（表列、视图/CTAS 输出列、别名、序列、ALTER 列变更），
        // 这样引用后面才定义的对象时字段展开/星号/FK/LIKE 都能解析，不再依赖语句顺序。
        mainDefined.clear();
        preRegister(stmts);
        // 第二遍：正式解析建边（定义语句重放，列定义幂等合并，OR REPLACE 时重置）
        for (int i = 0; i < stmts.size(); i++) {
            ds.statementCount = i + 1;
            try {
                parseStatement(stmts.get(i), texts.get(i), offsets.get(i));
            } catch (RuntimeException ex) {
                ds.addSkipped("解析异常");
                ds.warnings.add("语句解析异常（已跳过）：" + ex.getMessage());
            }
        }
        ds.statementCount = stmts.size();
        ds.markIndexDirty();
        // 不保留整份 SQL 原文，避免大文件常驻内存（对象级 SQL 已存于各 Table.sql）
    }

    /** CREATE 语句头解析：返回 {kindIdx, materialized?1:0, replace?1:0}，非 CREATE 返回 null。 */
    private int[] createHead(List<Sql.Token> t) {
        if (t.isEmpty() || !t.get(0).isWord("CREATE")) return null;
        int k = 1;
        boolean materialized = false;
        boolean replace = false;
        while (k < t.size() && k < 10) {
            Sql.Token tk = t.get(k);
            if (tk.isWord("MATERIALIZED")) { materialized = true; k++; continue; }
            if (tk.isWord("TABLE") || tk.isWord("VIEW") || tk.isWord("PROCEDURE") || tk.isWord("FUNCTION")) break;
            if (tk.isWord("UNIQUE") || tk.isWord("GLOBAL") || tk.isWord("TEMPORARY") || tk.isWord("VOLATILE")
                    || tk.isWord("OR")) { k++; continue; }
            if (tk.isWord("REPLACE")) { replace = true; k++; continue; }
            break;
        }
        if (k >= t.size()) return null;
        return new int[]{k, materialized ? 1 : 0, replace ? 1 : 0};
    }

    private void preRegister(List<List<Sql.Token>> stmts) {
        prePass = true;
        try {
            // A 阶段：别名/序列、表列定义、ALTER 列变更、过程/触发器名
            for (List<Sql.Token> t : stmts) {
                try {
                    int[] head = createHead(t);
                    if (head != null) {
                        Sql.Token kind = t.get(head[0]);
                        if (kind.isWord("ALIAS") || kind.isWord("SYNONYM")) { parseAlias(t, head[0]); continue; }
                        if (kind.isWord("SEQUENCE")) { parseSequence(t, head[0]); continue; }
                        if (kind.isWord("TABLE")) { preCreateTable(t, head); continue; }
                        if (kind.isWord("PROCEDURE") || kind.isWord("FUNCTION") || kind.isWord("TRIGGER")) {
                            Object[] n = Sql.readName(t, head[0] + 1);
                            if (n != null) {
                                Model.Table tab = ds.table((String) n[0]);
                                if (tab == null) {
                                    tab = new Model.Table((String) n[0]);
                                    ds.register(tab);
                                }
                                tab.type = kind.isWord("TRIGGER") ? "TRIGGER" : "PROCEDURE";
                            }
                            continue;
                        }
                    }
                    if (t.get(0).isWord("ALTER") && t.size() > 2 && t.get(1).isWord("TABLE")) {
                        parseAlterTable(t, 2, "");
                    }
                } catch (RuntimeException ignored) {
                    // 预登记失败不影响主解析，主解析会再报
                }
            }
            // B 阶段：视图/CTAS/MQT/LIKE 输出列；星号或 LIKE 源未就绪时下一轮重试
            java.util.Set<Integer> applied = new java.util.HashSet<>();
            for (int round = 0; round < 3; round++) {
                boolean progress = false;
                for (int i = 0; i < stmts.size(); i++) {
                    if (applied.contains(i)) continue;
                    List<Sql.Token> t = stmts.get(i);
                    int[] head = createHead(t);
                    if (head == null) { applied.add(i); continue; }
                    Sql.Token kind = t.get(head[0]);
                    try {
                        if (kind.isWord("VIEW")) {
                            if (preCreateView(t, head)) { applied.add(i); progress = true; }
                        } else if (kind.isWord("TABLE")) {
                            if (preCreateTableQuery(t, head)) { applied.add(i); progress = true; }
                        } else {
                            applied.add(i);
                        }
                    } catch (RuntimeException ignored) {
                        applied.add(i);
                    }
                }
                if (!progress) break;
            }
        } finally {
            prePass = false;
        }
    }

    /** 预登记 CREATE TABLE：登记对象与列定义分支；查询分支（CTAS/LIKE）留 B 阶段算输出列。 */
    private void preCreateTable(List<Sql.Token> t, int[] head) {
        Object[] nameObj = Sql.readName(t, head[0] + 1);
        if (nameObj == null) return;
        String display = (String) nameObj[0];
        int next = (Integer) nameObj[1];
        Model.Table tab = ds.table(display);
        boolean existed = tab != null;
        if (tab == null) {
            tab = new Model.Table(display);
            ds.register(tab);
        }
        if (head[1] == 1) tab.type = "MQT";
        if (head[2] == 1 && existed) resetForReplace(tab);
        for (int i = next; i < t.size(); i++) {
            Sql.Token tk = t.get(i);
            if (tk.isWord("LIKE") || tk.isWord("AS")) return; // 查询分支 B 阶段处理
            if (tk.isPunct("(")) {
                int close = Sql.findMatch(t, i);
                boolean hasAs = false;
                for (int j = close + 1; j < t.size(); j++) if (t.get(j).isWord("AS")) { hasAs = true; break; }
                if (!hasAs) parseColumnDefs(tab, t, i + 1, close);
                return;
            }
        }
    }

    /** 预登记视图输出列。返回 false 表示星号来源未就绪，需下一轮重试。 */
    private boolean preCreateView(List<Sql.Token> t, int[] head) {
        Object[] nameObj = Sql.readName(t, head[0] + 1);
        if (nameObj == null) return true;
        String display = (String) nameObj[0];
        int next = (Integer) nameObj[1];
        Model.Table view = ds.table(display);
        boolean existed = view != null;
        if (view == null) {
            view = new Model.Table(display);
            ds.register(view);
        }
        view.type = "VIEW";
        if (head[2] == 1 && existed) resetForReplace(view);
        List<String> explicitCols = new ArrayList<>();
        if (next < t.size() && t.get(next).isPunct("(")) {
            int close = Sql.findMatch(t, next);
            for (int i = next + 1; i < close; i++) {
                if (t.get(i).isIdent()) explicitCols.add(t.get(i).type == Sql.Type.QIDENT ? t.get(i).up : t.get(i).raw);
            }
            next = close + 1;
        }
        int selIdx = -1;
        for (int i = next; i < t.size(); i++) {
            if (t.get(i).isWord("SELECT") || t.get(i).isWord("WITH")) { selIdx = i; break; }
        }
        if (selIdx < 0) return true;
        Sel sel = parseSelect(t, selIdx, t.size());
        return addOutputColumns(view, sel, explicitCols);
    }

    /** 预登记 CTAS/MQT/LIKE 输出列。返回 false 表示来源未就绪需重试。 */
    private boolean preCreateTableQuery(List<Sql.Token> t, int[] head) {
        Object[] nameObj = Sql.readName(t, head[0] + 1);
        if (nameObj == null) return true;
        String display = (String) nameObj[0];
        int next = (Integer) nameObj[1];
        Model.Table tab = ds.table(display);
        if (tab == null) {
            tab = new Model.Table(display);
            ds.register(tab);
        }
        int open = -1;
        for (int i = next; i < t.size(); i++) {
            Sql.Token tk = t.get(i);
            if (tk.isPunct("(")) { open = i; break; }
            if (tk.isWord("LIKE")) {
                Object[] srcObj = Sql.readName(t, i + 1);
                if (srcObj == null) return true;
                Model.Table src = ds.table((String) srcObj[0]);
                if (src == null) return false;
                for (Model.Column sc : src.columns.values()) {
                    Model.Column c = tab.addCol(sc.name);
                    c.type = sc.type;
                    c.nullable = sc.nullable;
                    c.pk = sc.pk;
                    c.comment = sc.comment;
                    if (sc.pk && !tab.pk.contains(sc.name)) tab.pk.add(sc.name);
                }
                return true;
            }
            if (tk.isWord("AS")) break;
        }
        if (open >= 0) {
            int close = Sql.findMatch(t, open);
            int asIdx = -1;
            for (int i = close + 1; i < t.size(); i++) if (t.get(i).isWord("AS")) { asIdx = i; break; }
            if (asIdx < 0) return true; // 列定义分支 A 阶段已处理
            int selIdx = -1;
            for (int i = open + 1; i < close; i++) {
                if (t.get(i).isWord("SELECT") || t.get(i).isWord("WITH")) { selIdx = i; break; }
            }
            if (selIdx >= 0) {
                if (containsRefresh(t, close + 1, t.size())) tab.type = "MQT";
                return addOutputColumns(tab, parseSelect(t, selIdx, close), null);
            }
            List<String> explicitCols = readParenNames(t, open);
            int qIdx = -1;
            int qEnd = t.size();
            for (int i = asIdx + 1; i < t.size(); i++) {
                if (t.get(i).isPunct("(")) { qIdx = i + 1; qEnd = Sql.findMatch(t, i); break; }
                if (t.get(i).isWord("SELECT") || t.get(i).isWord("WITH")) { qIdx = i; break; }
            }
            if (qIdx >= 0 && qIdx < qEnd) {
                if (containsRefresh(t, close + 1, t.size())) tab.type = "MQT";
                return addOutputColumns(tab, parseSelect(t, qIdx, qEnd), explicitCols);
            }
            return true;
        }
        int asIdx = -1;
        int depth = 0;
        for (int i = next; i < t.size(); i++) {
            Sql.Token tk = t.get(i);
            if (tk.isPunct("(")) depth++;
            else if (tk.isPunct(")")) depth--;
            else if (depth == 0 && tk.isWord("AS") && i > 0 && !t.get(i - 1).isWord("COMMENT")) { asIdx = i; break; }
        }
        if (asIdx >= 0) {
            int selIdx = -1;
            int selEnd = t.size();
            for (int i = asIdx + 1; i < t.size(); i++) {
                if (t.get(i).isPunct("(")) { selIdx = i + 1; selEnd = Sql.findMatch(t, i); break; }
                if (t.get(i).isWord("SELECT") || t.get(i).isWord("WITH")) { selIdx = i; break; }
            }
            if (selIdx >= 0 && selIdx < selEnd) {
                tab.type = "MQT";
                return addOutputColumns(tab, parseSelect(t, selIdx, selEnd), null);
            }
        }
        return true;
    }

    /** 只登记查询输出列（不建边）。星号来源未定义/无列时返回 false 待重试。 */
    private boolean addOutputColumns(Model.Table target, Sel sel, List<String> explicitCols) {
        boolean complete = true;
        if (explicitCols != null && !explicitCols.isEmpty()) {
            for (int i = 0; i < explicitCols.size(); i++) {
                Model.Column c = target.addCol(explicitCols.get(i));
                if (i < sel.items.size()) c.expr = sel.items.get(i).expr;
            }
            return true;
        }
        for (Item it : sel.items) {
            if (!it.star) {
                Model.Column c = target.addCol(it.out);
                if (c.expr.isEmpty()) c.expr = it.expr;
                continue;
            }
            List<String> tables = starTables(sel, it);
            for (String tn : tables) {
                List<Item> derivedItems = derivedItemsOf(sel, tn);
                if (derivedItems != null) {
                    for (Item di : derivedItems) target.addCol(di.out);
                    continue;
                }
                Model.Table tab = ds.table(tn);
                if (tab == null || tab.columns.isEmpty()) { complete = false; continue; }
                for (Model.Column c : tab.columns.values()) {
                    Model.Column nc = target.addCol(c.name);
                    nc.expr = c.name;
                    nc.virtual = true;
                }
            }
        }
        return complete;
    }

    private List<String> starTables(Sel sel, Item it) {
        List<String> tables = new ArrayList<>();
        if (it.starTable != null) {
            List<String> al = sel.aliases.get(it.starTable.toUpperCase());
            if (al != null) tables.addAll(al);
            else tables.add(it.starTable);
        } else {
            tables.addAll(sel.sources);
            tables.addAll(sel.derivedFrom);
        }
        return tables;
    }

    private List<Item> derivedItemsOf(Sel sel, String name) {
        List<Item> items = sel.derived.get(name.toUpperCase());
        if (items == null) items = sel.derived.get(Sql.shortName(name).toUpperCase());
        return items;
    }

    /** OR REPLACE 重定义：清旧列与旧定义产生的入边，避免残留。 */
    private void resetForReplace(Model.Table tab) {
        tab.columns.clear();
        tab.pk.clear();
        ds.columnRelations.removeIf(cr -> cr.toTable.equalsIgnoreCase(tab.display));
        ds.columnRelationIndex.clear();
        for (Model.ColumnRelation cr : ds.columnRelations) ds.columnRelationIndex.put(cr.key(), cr);
        ds.relations.removeIf(r -> r.to.equalsIgnoreCase(tab.display)
                && ("VIEW".equals(r.sourceKind) || "MQT".equals(r.sourceKind)
                || "LIKE".equals(r.sourceKind) || "FK".equals(r.sourceKind)));
        ds.relationIndex.clear();
        for (Model.Relation r : ds.relations) ds.relationIndex.put(r.key(), r);
        ds.predicates.removeIf(p -> tab.display.equalsIgnoreCase(p.target));
        ds.rebuildPredicateIndex();
        ds.markIndexDirty();
    }

    private void parseAlias(List<Sql.Token> t, int kw) {
        Object[] nameObj = Sql.readName(t, kw + 1);
        if (nameObj == null) return;
        String alias = (String) nameObj[0];
        int i = (Integer) nameObj[1];
        if (i < t.size() && t.get(i).isWord("FOR")) i++;
        Object[] targetObj = Sql.readName(t, i);
        if (targetObj == null) return;
        ds.aliases.put(Sql.normalizeKey(alias), (String) targetObj[0]);
        // 若此前已把别名登记成占位对象，移除以免成 EXTERNAL 假节点
        Model.Table placeholder = ds.objects.get(Sql.normalizeKey(alias));
        if (placeholder != null && placeholder.sql.isEmpty()) {
            ds.objects.remove(placeholder.key);
            List<Model.Table> same = ds.byShortName.get(placeholder.name.toUpperCase());
            if (same != null) same.remove(placeholder);
        }
        ds.markIndexDirty();
    }

    private void parseSequence(List<Sql.Token> t, int kw) {
        Object[] nameObj = Sql.readName(t, kw + 1);
        if (nameObj == null) return;
        ds.sequences.add(Sql.normalizeKey((String) nameObj[0]));
    }

    private void parseStatement(List<Sql.Token> t, String text, int offset) {
        Sql.Token first = t.get(0);
        if (first.isWord("CREATE")) {
            int[] head = createHead(t);
            if (head == null) {
                ds.addSkipped("CREATE");
                return;
            }
            int k = head[0];
            Sql.Token kind = t.get(k);
            if (kind.isWord("TABLE")) {
                parseCreateTable(t, k, text, head[1] == 1, head[2] == 1);
            } else if (kind.isWord("VIEW")) {
                parseCreateView(t, k, text, head[2] == 1);
            } else if (kind.isWord("PROCEDURE") || kind.isWord("FUNCTION")) {
                parseRoutine(t, k, text, kind.up);
            } else if (kind.isWord("TRIGGER")) {
                parseTrigger(t, k, text);
            } else if (kind.isWord("ALIAS") || kind.isWord("SYNONYM")) {
                parseAlias(t, k);
            } else if (kind.isWord("SEQUENCE")) {
                parseSequence(t, k);
            } else {
                // INDEX / SCHEMA 等暂不解析血缘，计入跳过统计让盲区可见
                ds.addSkipped("CREATE " + kind.up);
            }
            return;
        }
        if (first.isWord("ALTER") && t.size() > 2 && t.get(1).isWord("TABLE")) {
            parseAlterTable(t, 2, text);
            return;
        }
        if (first.isWord("COMMENT") && t.size() > 2 && t.get(1).isWord("ON")) {
            parseComment(t, 2);
            return;
        }
        if (first.isWord("INSERT") && t.size() > 1) {
            parseInsert(t, t.get(1).isWord("INTO") ? 2 : 1, text);
            return;
        }
        if (first.isWord("UPDATE")) {
            parseUpdate(t, 0, t.size(), text, "UPDATE", null);
            return;
        }
        if (first.isWord("DELETE")) {
            parseDelete(t, 0, t.size(), text, "DELETE", null);
            return;
        }
        if (first.isWord("MERGE")) {
            parseMerge(t, 0, t.size(), text, "MERGE", null);
            return;
        }
        if (first.isWord("EXECUTE") || first.isWord("PREPARE")) {
            // 顶层脚本中的动态 SQL（无变量上下文，字面量可还原）
            scanBody(t, 0, t.size(), text, null, "DYNAMIC_SQL");
            return;
        }
        // GRANT / SET 等暂不解析，计入跳过统计
        ds.addSkipped(first.up);
    }

    // ---------------------------------------------------------------- CREATE TABLE

    private void parseCreateTable(List<Sql.Token> t, int kw, String text, boolean materialized, boolean replace) {
        Object[] nameObj = Sql.readName(t, kw + 1);
        if (nameObj == null) return;
        String display = (String) nameObj[0];
        int next = (Integer) nameObj[1];

        Model.Table tab = ds.table(display);
        int idx = ds.statementCount - 1;
        if (tab == null) {
            tab = new Model.Table(display);
            ds.register(tab);
        }
        if (replace) resetForReplace(tab);
        else if (mainDefined.add(tab.key)) { tab.columns.clear(); tab.pk.clear(); }
        tab.sql = text;
        tab.statementIndex = idx;
        if (materialized) tab.type = "MQT";

        int open = -1;
        for (int i = next; i < t.size(); i++) {
            Sql.Token tk = t.get(i);
            if (tk.isPunct("(")) { open = i; break; }
            if (tk.isWord("LIKE")) {
                // CREATE TABLE T LIKE S [INCLUDING ...]
                parseLike(tab, t, i, text);
                return;
            }
            if (tk.isWord("AS")) break;
        }
        if (open >= 0) {
            int close = Sql.findMatch(t, open);
            int asIdx = -1;
            for (int i = close + 1; i < t.size(); i++) {
                if (t.get(i).isWord("AS")) { asIdx = i; break; }
            }
            if (asIdx < 0) {
                parseColumnDefs(tab, t, open + 1, close);
                return;
            }
            // 括号里是查询：CREATE TABLE T AS (SELECT ...) 写在表名后括号内
            int selIdx = -1;
            for (int i = open + 1; i < close; i++) {
                if (t.get(i).isWord("SELECT") || t.get(i).isWord("WITH")) { selIdx = i; break; }
            }
            if (selIdx >= 0) {
                Sel sel = parseSelect(t, selIdx, close);
                if (containsRefresh(t, close + 1, t.size())) tab.type = "MQT";
                applySelect(tab, sel, text, "MQT");
                return;
            }
            // 显式列名 CTAS：CREATE TABLE T (A, B) AS (SELECT ...) / AS SELECT ...
            // 第一个括号是列名清单，用它给 SELECT 输出项改名（同 CTE 列清单做法）
            List<String> explicitCols = readParenNames(t, open);
            int qIdx = -1;
            int qEnd = t.size();
            for (int i = asIdx + 1; i < t.size(); i++) {
                if (t.get(i).isPunct("(")) {
                    qIdx = i + 1;
                    qEnd = Sql.findMatch(t, i);
                    break;
                }
                if (t.get(i).isWord("SELECT") || t.get(i).isWord("WITH")) { qIdx = i; break; }
            }
            if (qIdx >= 0 && qIdx < qEnd) {
                Sel sel = parseSelect(t, qIdx, qEnd);
                if (containsRefresh(t, close + 1, t.size())) tab.type = "MQT";
                applySelect(tab, sel, text, "MQT", explicitCols);
            }
            return;
        }

        // CREATE TABLE X AS SELECT ...（无括号）
        int asIdx = -1;
        int depth = 0;
        for (int i = next; i < t.size(); i++) {
            Sql.Token tk = t.get(i);
            if (tk.isPunct("(")) depth++;
            else if (tk.isPunct(")")) depth--;
            else if (depth == 0 && tk.isWord("AS") && i > 0 && !t.get(i - 1).isWord("COMMENT")) { asIdx = i; break; }
        }
        if (asIdx >= 0) {
            int selIdx = -1;
            int selEnd = t.size();
            for (int i = asIdx + 1; i < t.size(); i++) {
                if (t.get(i).isPunct("(")) { selIdx = i + 1; selEnd = Sql.findMatch(t, i); break; }
                if (t.get(i).isWord("SELECT") || t.get(i).isWord("WITH")) { selIdx = i; break; }
            }
            if (selIdx >= 0 && selIdx < selEnd) {
                Sel sel = parseSelect(t, selIdx, selEnd);
                tab.type = "MQT";
                applySelect(tab, sel, text, "MQT");
            }
        }
    }

    /** CREATE TABLE T LIKE S：复制源表列定义，建 LIKE 表级边 + 逐列边。源表未定义时只登记边并标未解析，不编造列。 */
    private void parseLike(Model.Table tab, List<Sql.Token> t, int likeIdx, String text) {
        Object[] srcObj = Sql.readName(t, likeIdx + 1);
        if (srcObj == null) return;
        String srcName = ds.canonical((String) srcObj[0]);
        Model.Table src = ds.table(srcName);

        Model.Relation rel = new Model.Relation();
        rel.from = src == null ? srcName : src.display;
        rel.to = tab.display;
        rel.type = "DATA";
        rel.label = "LIKE";
        rel.sourceKind = "LIKE";
        rel.statement = text;
        if (src == null) {
            rel.unresolvedFrom = true;
            ds.unresolvedRefs++;
        }
        ds.addRelation(rel);
        if (src == null) return;

        for (Model.Column sc : src.columns.values()) {
            Model.Column c = tab.addCol(sc.name);
            c.type = sc.type;
            c.nullable = sc.nullable;
            c.pk = sc.pk;
            c.comment = sc.comment;
            c.expr = sc.expr;
            if (sc.pk && !tab.pk.contains(sc.name)) tab.pk.add(sc.name);
            addColEdge(src.display, sc.name, tab.display, sc.name, "DATA",
                    "LIKE " + src.display + "." + sc.name, "LIKE");
        }
    }

    private boolean containsRefresh(List<Sql.Token> t, int from, int to) {
        for (int i = from; i < to; i++) {
            if (t.get(i).isWord("REFRESH") || t.get(i).isWord("MATERIALIZED")) return true;
        }
        return false;
    }

    private void parseColumnDefs(Model.Table tab, List<Sql.Token> t, int from, int to) {
        int depth = 0;
        int start = from;
        for (int i = from; i <= to; i++) {
            boolean atEnd = i == to;
            if (!atEnd) {
                Sql.Token tk = t.get(i);
                if (tk.isPunct("(")) depth++;
                else if (tk.isPunct(")")) depth--;
            }
            if (atEnd || (depth == 0 && t.get(i).isPunct(","))) {
                if (i > start) parseColumnItem(tab, t, start, i);
                start = i + 1;
            }
        }
    }

    private void parseColumnItem(Model.Table tab, List<Sql.Token> t, int from, int to) {
        Sql.Token f = t.get(from);
        if (f.isWord("CONSTRAINT") || f.isWord("PRIMARY") || f.isWord("FOREIGN") || f.isWord("UNIQUE")
                || f.isWord("CHECK") || f.isWord("PERIOD") || f.isWord("EXCLUDE")) {
            parseTableConstraint(tab, t, from, to);
            return;
        }
        if (!f.isIdent()) return;
        String colName = f.type == Sql.Type.QIDENT ? f.up : f.raw;
        Model.Column col = tab.addCol(colName);

        int j = from + 1;
        int depth = 0;
        StringBuilder type = new StringBuilder();
        boolean prevOperand = false;
        while (j < to) {
            Sql.Token tk = t.get(j);
            if (tk.isPunct("(")) depth++;
            else if (tk.isPunct(")")) depth--;
            if (depth == 0 && tk.type == Sql.Type.WORD && Sql.isConstraintStart(tk.up)) break;
            boolean operand = tk.isIdent() || tk.type == Sql.Type.NUMBER;
            if (type.length() > 0 && prevOperand && operand) type.append(' ');
            type.append(tk.type == Sql.Type.QIDENT ? tk.up : tk.raw);
            prevOperand = operand || tk.isPunct(")");
            j++;
        }
        col.type = type.toString().trim();
        parseColumnConstraint(tab, col, t, j, to);
    }

    private void parseColumnConstraint(Model.Table tab, Model.Column col, List<Sql.Token> t, int from, int to) {
        for (int i = from; i < to; i++) {
            Sql.Token tk = t.get(i);
            if (tk.isWord("NOT") && i + 1 < to && t.get(i + 1).isWord("NULL")) col.nullable = false;
            if (tk.isWord("PRIMARY") && i + 1 < to && t.get(i + 1).isWord("KEY")) {
                col.pk = true;
                if (!tab.pk.contains(col.name)) tab.pk.add(col.name);
            }
            if (tk.isWord("REFERENCES")) {
                Object[] ref = Sql.readName(t, i + 1);
                if (ref != null) {
                    String parent = (String) ref[0];
                    int j = (Integer) ref[1];
                    List<String> refCols = readParenNames(t, j);
                    for (String rc : refCols) {
                        addFk(tab, java.util.Collections.singletonList(col.name), parent,
                                java.util.Collections.singletonList(rc), "");
                    }
                }
            }
        }
    }

    private void parseTableConstraint(Model.Table tab, List<Sql.Token> t, int from, int to) {
        for (int i = from; i < to; i++) {
            Sql.Token tk = t.get(i);
            if (tk.isWord("PRIMARY") && i + 1 < to && t.get(i + 1).isWord("KEY")) {
                List<String> cols = readParenNames(t, i + 2);
                for (String c : cols) {
                    if (!tab.pk.contains(c)) tab.pk.add(c);
                    Model.Column col = tab.col(c);
                    if (col != null) col.pk = true;
                }
            }
            if (tk.isWord("FOREIGN") && i + 1 < to && t.get(i + 1).isWord("KEY")) {
                List<String> childCols = readParenNames(t, i + 2);
                int refIdx = -1;
                for (int j = i + 2; j < to; j++) if (t.get(j).isWord("REFERENCES")) { refIdx = j; break; }
                if (refIdx > 0) {
                    Object[] ref = Sql.readName(t, refIdx + 1);
                    if (ref != null) {
                        String parent = (String) ref[0];
                        List<String> parentCols = readParenNames(t, (Integer) ref[1]);
                        addFk(tab, childCols, parent, parentCols, "");
                    }
                }
            }
        }
    }

    private void addFk(Model.Table child, List<String> childCols, String parentName,
                       List<String> parentCols, String text) {
        if (prePass) return;
        Model.Table parent = ds.table(parentName);
        if (parent == null) {
            ds.unresolvedRefs++;
            return;
        }
        Model.Relation rel = new Model.Relation();
        rel.from = parent.display;
        rel.to = child.display;
        rel.type = "JOIN";
        rel.label = "外键关联";
        rel.sourceKind = "FK";
        rel.statement = text == null ? "" : text;
        ds.addRelation(rel);

        int n = Math.min(childCols.size(), parentCols.size());
        for (int k = 0; k < n; k++) {
            Model.ColumnRelation cr = new Model.ColumnRelation();
            cr.fromTable = parent.display;
            cr.fromColumn = parentCols.get(k);
            cr.toTable = child.display;
            cr.toColumn = childCols.get(k);
            cr.type = "JOIN";
            cr.expr = "REFERENCES " + parent.display + "(" + parentCols.get(k) + ")";
            cr.sourceKind = "FK";
            ds.addColumnRelation(cr);
        }
        Model.Predicate p = new Model.Predicate();
        p.table = parent.display;
        p.column = parentCols.isEmpty() ? "" : parentCols.get(0);
        p.role = "JOIN";
        p.target = child.display;
        p.expr = "FOREIGN KEY REFERENCES " + parent.display;
        ds.addPredicate(p);
    }

    private List<String> readParenNames(List<Sql.Token> t, int idx) {
        List<String> out = new ArrayList<>();
        if (idx >= t.size() || !t.get(idx).isPunct("(")) {
            // 允许省略列清单
            if (idx < t.size() && t.get(idx).isIdent()) out.add(t.get(idx).type == Sql.Type.QIDENT ? t.get(idx).up : t.get(idx).raw);
            return out;
        }
        int close = Sql.findMatch(t, idx);
        for (int i = idx + 1; i < close; i++) {
            if (t.get(i).isIdent() && (i == idx + 1 || t.get(i - 1).isPunct(","))) {
                out.add(t.get(i).type == Sql.Type.QIDENT ? t.get(i).up : t.get(i).raw);
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- ALTER TABLE

    private void parseAlterTable(List<Sql.Token> t, int nameIdx, String text) {
        Object[] nameObj = Sql.readName(t, nameIdx);
        if (nameObj == null) return;
        String childName = ds.canonical((String) nameObj[0]);
        Model.Table child = ds.table(childName);
        if (child == null) {
            child = new Model.Table(childName);
            ds.register(child);
            child.type = "TABLE";
        }
        int i = (Integer) nameObj[1];
        while (i < t.size()) {
            Sql.Token tk = t.get(i);
            if (tk.isWord("ADD")) {
                int j = i + 1;
                if (j < t.size() && t.get(j).isWord("COLUMN")) j++;
                if (j < t.size() && t.get(j).isPunct("(")) {
                    // ADD COLUMN (A INT, B VARCHAR(10)) 多列定义
                    int close = Sql.findMatch(t, j);
                    parseColumnDefs(child, t, j + 1, close);
                    i = close + 1;
                    continue;
                }
                if (j < t.size() && t.get(j).isIdent()
                        && !t.get(j).isWord("CONSTRAINT") && !t.get(j).isWord("PRIMARY")
                        && !t.get(j).isWord("FOREIGN") && !t.get(j).isWord("UNIQUE")
                        && !t.get(j).isWord("CHECK")) {
                    // ADD [COLUMN] name type ...，子句到顶层逗号或下一个 ADD 为止
                    int end = clauseEnd(t, j);
                    parseColumnItem(child, t, j, end);
                    i = end;
                    continue;
                }
                i = j; // ADD CONSTRAINT / ADD PRIMARY KEY 等交给下面的约束处理
                continue;
            }
            if (tk.isWord("DROP")) {
                int j = i + 1;
                if (j < t.size() && t.get(j).isWord("COLUMN")) j++;
                if (j < t.size() && t.get(j).isIdent()
                        && !t.get(j).isWord("CONSTRAINT") && !t.get(j).isWord("PRIMARY")
                        && !t.get(j).isWord("FOREIGN") && !t.get(j).isWord("UNIQUE")
                        && !t.get(j).isWord("CHECK") && !t.get(j).isWord("INDEX")) {
                    dropColumn(child, t.get(j).type == Sql.Type.QIDENT ? t.get(j).up : t.get(j).raw);
                    i = j + 1;
                    continue;
                }
                i = j;
                continue;
            }
            if (tk.isWord("RENAME")) {
                int j = i + 1;
                if (j < t.size() && t.get(j).isWord("COLUMN")) j++;
                if (j + 2 < t.size() && t.get(j).isIdent() && t.get(j + 1).isWord("TO")
                        && t.get(j + 2).isIdent()) {
                    renameColumn(child,
                            t.get(j).type == Sql.Type.QIDENT ? t.get(j).up : t.get(j).raw,
                            t.get(j + 2).type == Sql.Type.QIDENT ? t.get(j + 2).up : t.get(j + 2).raw);
                    i = j + 3;
                    continue;
                }
                i = j;
                continue;
            }
            if (tk.isWord("CONSTRAINT")) {
                i++;
                if (i < t.size() && t.get(i).isIdent()) i++;
                continue;
            }
            if (tk.isWord("PRIMARY")) {
                List<String> cols = readParenNames(t, i + 2);
                for (String c : cols) {
                    if (!child.pk.contains(c)) child.pk.add(c);
                    Model.Column col = child.col(c);
                    if (col != null) col.pk = true;
                }
                i += 2;
                continue;
            }
            if (tk.isWord("FOREIGN")) {
                int end = clauseEnd(t, i);
                List<String> childCols = readParenNames(t, i + 2);
                int refIdx = -1;
                for (int j = i + 2; j < end; j++) if (t.get(j).isWord("REFERENCES")) { refIdx = j; break; }
                if (refIdx > 0) {
                    Object[] ref = Sql.readName(t, refIdx + 1);
                    if (ref != null) {
                        List<String> parentCols = readParenNames(t, (Integer) ref[1]);
                        addFk(child, childCols, (String) ref[0], parentCols, text);
                    }
                }
                i = end;
                continue;
            }
            i++;
        }
    }


    /** ALTER DROP COLUMN：删列并清理涉及该列的字段边/谓词，避免悬空节点。 */
    private void dropColumn(Model.Table tab, String colName) {
        String key = colName.toUpperCase();
        if (tab.columns.remove(key) == null) return;
        tab.pk.removeIf(c -> c.equalsIgnoreCase(colName));
        ds.columnRelations.removeIf(cr ->
                (cr.fromTable.equalsIgnoreCase(tab.display) && cr.fromColumn.equalsIgnoreCase(colName))
                || (cr.toTable.equalsIgnoreCase(tab.display) && cr.toColumn.equalsIgnoreCase(colName)));
        ds.columnRelationIndex.clear();
        for (Model.ColumnRelation cr : ds.columnRelations) ds.columnRelationIndex.put(cr.key(), cr);
        ds.predicates.removeIf(p -> tab.display.equalsIgnoreCase(p.table)
                && p.column != null && p.column.equalsIgnoreCase(colName));
        ds.rebuildPredicateIndex();
        ds.markIndexDirty();
    }

    /** ALTER RENAME COLUMN：保序改名，同步 pk、字段边与谓词中的列名。 */
    private void renameColumn(Model.Table tab, String oldName, String newName) {
        if (oldName.equalsIgnoreCase(newName)) return;
        String oldKey = oldName.toUpperCase();
        String newKey = newName.toUpperCase();
        if (!tab.columns.containsKey(oldKey)) return;
        Map<String, Model.Column> rebuilt = new LinkedHashMap<>();
        for (Map.Entry<String, Model.Column> e : tab.columns.entrySet()) {
            if (e.getKey().equals(oldKey)) {
                if (tab.columns.containsKey(newKey)) continue; // 预登记重放时新列已在，丢旧名
                Model.Column c = e.getValue();
                c.name = newName;
                c.key = newKey;
                rebuilt.put(newKey, c);
            } else {
                rebuilt.put(e.getKey(), e.getValue());
            }
        }
        tab.columns = rebuilt;
        for (int i = 0; i < tab.pk.size(); i++) {
            if (tab.pk.get(i).equalsIgnoreCase(oldName)) tab.pk.set(i, newName);
        }
        for (Model.ColumnRelation cr : ds.columnRelations) {
            if (cr.fromTable.equalsIgnoreCase(tab.display) && cr.fromColumn.equalsIgnoreCase(oldName)) cr.fromColumn = newName;
            if (cr.toTable.equalsIgnoreCase(tab.display) && cr.toColumn.equalsIgnoreCase(oldName)) cr.toColumn = newName;
        }
        ds.columnRelationIndex.clear();
        for (Model.ColumnRelation cr : ds.columnRelations) ds.columnRelationIndex.put(cr.key(), cr);
        for (Model.Predicate p : ds.predicates) {
            if (tab.display.equalsIgnoreCase(p.table) && p.column != null
                    && p.column.equalsIgnoreCase(oldName)) p.column = newName;
        }
        ds.rebuildPredicateIndex();
        ds.markIndexDirty();
    }

    /** ALTER 子句范围终点：顶层逗号或下一个顶层 ADD 之前（括号内逗号不算）。 */
    private int clauseEnd(List<Sql.Token> t, int from) {
        int depth = 0;
        for (int i = from; i < t.size(); i++) {
            Sql.Token tk = t.get(i);
            if (tk.isPunct("(")) depth++;
            else if (tk.isPunct(")")) depth--;
            else if (depth == 0 && i > from && (tk.isPunct(",") || tk.isWord("ADD")
                    || tk.isWord("DROP") || tk.isWord("RENAME"))) return i;
        }
        return t.size();
    }

    // ---------------------------------------------------------------- COMMENT

    private void parseComment(List<Sql.Token> t, int idx) {
        if (idx >= t.size()) return;
        if (t.get(idx).isWord("TABLE")) {
            Object[] n = Sql.readName(t, idx + 1);
            Model.Table tab = n == null ? null : ds.table((String) n[0]);
            if (tab == null) return;
            tab.comment = readStringAfterIs(t, (Integer) n[1]);
            return;
        }
        if (t.get(idx).isWord("COLUMN")) {
            List<String> parts = new ArrayList<>();
            int i = idx + 1;
            while (i < t.size() && t.get(i).isIdent()) {
                parts.add(t.get(i).type == Sql.Type.QIDENT ? t.get(i).up : t.get(i).raw);
                if (i + 1 < t.size() && t.get(i + 1).isPunct(".")) { i += 2; continue; }
                break;
            }
            if (parts.size() < 2) return;
            String tableName = parts.size() >= 3 ? parts.get(0) + "." + parts.get(1) : parts.get(0);
            String colName = parts.get(parts.size() - 1);
            Model.Table tab = ds.table(tableName);
            if (tab == null) return;
            Model.Column col = tab.col(colName);
            if (col != null) col.comment = readStringAfterIs(t, i);
        }
    }

    private String readStringAfterIs(List<Sql.Token> t, int idx) {
        for (int i = idx; i < t.size(); i++) {
            if (t.get(i).isWord("IS")) {
                for (int j = i + 1; j < t.size(); j++) {
                    if (t.get(j).type == Sql.Type.STRING) {
                        String s = t.get(j).raw;
                        if (s.length() >= 2 && s.startsWith("'")) s = s.substring(1, s.length() - 1);
                        return s.replace("''", "'");
                    }
                }
            }
        }
        return "";
    }

    // ---------------------------------------------------------------- CREATE VIEW

    private void parseCreateView(List<Sql.Token> t, int kw, String text, boolean replace) {
        Object[] nameObj = Sql.readName(t, kw + 1);
        if (nameObj == null) return;
        String display = (String) nameObj[0];
        int next = (Integer) nameObj[1];
        Model.Table view = ds.table(display);
        if (view == null) {
            view = new Model.Table(display);
            ds.register(view);
        }
        if (replace) resetForReplace(view);
        else if (mainDefined.add(view.key)) { view.columns.clear(); view.pk.clear(); }
        view.sql = text;
        view.type = "VIEW";
        view.statementIndex = ds.statementCount - 1;

        List<String> explicitCols = new ArrayList<>();
        if (next < t.size() && t.get(next).isPunct("(")) {
            int close = Sql.findMatch(t, next);
            for (int i = next + 1; i < close; i++) {
                if (t.get(i).isIdent()) explicitCols.add(t.get(i).type == Sql.Type.QIDENT ? t.get(i).up : t.get(i).raw);
            }
            next = close + 1;
        }
        int asIdx = -1;
        for (int i = next; i < t.size(); i++) {
            if (t.get(i).isWord("AS")) { asIdx = i; break; }
        }
        if (asIdx < 0) return;
        int selIdx = -1;
        for (int i = asIdx + 1; i < t.size(); i++) {
            if (t.get(i).isWord("SELECT") || t.get(i).isWord("WITH")) { selIdx = i; break; }
        }
        if (selIdx < 0) return;

        Sel sel = parseSelect(t, selIdx, t.size());
        if (!explicitCols.isEmpty()) {
            for (int i = 0; i < explicitCols.size(); i++) {
                Model.Column c = view.addCol(explicitCols.get(i));
                if (i < sel.items.size()) c.expr = sel.items.get(i).expr;
            }
        }
        ds.viewStatements++;
        applySelect(view, sel, text, "VIEW");
    }

    // ---------------------------------------------------------------- INSERT ... SELECT

    private void parseInsert(List<Sql.Token> t, int nameIdx, String text) {
        parseInsert(t, nameIdx, t.size(), text, "INSERT", null);
    }

    /**
     * INSERT INTO ... SELECT / VALUES 血缘。
     * refAliases：触发器 REFERENCING 别名 -> 触发表，用于 VALUES (N.col) 形式的字段边。
     */
    private void parseInsert(List<Sql.Token> t, int nameIdx, int limit, String text,
                             String sourceKind, Map<String, String> refAliases) {
        Object[] nameObj = Sql.readName(t, nameIdx);
        if (nameObj == null) return;
        String display = ds.canonical((String) nameObj[0]);
        int next = (Integer) nameObj[1];
        List<String> targetCols = new ArrayList<>();
        if (next < limit && t.get(next).isPunct("(")) {
            int close = Sql.findMatch(t, next);
            targetCols = readParenNames(t, next);
            next = close + 1;
        }
        int end = limit;
        int depth = 0;
        for (int i = next; i < limit; i++) {
            if (t.get(i).isPunct("(")) depth++;
            else if (t.get(i).isPunct(")")) depth = Math.max(0, depth - 1);
            else if (depth == 0 && t.get(i).isPunct(";")) { end = i; break; }
        }
        int selIdx = -1;
        int valuesIdx = -1;
        for (int i = next; i < end; i++) {
            if (t.get(i).isWord("SELECT") || t.get(i).isWord("WITH")) { selIdx = i; break; }
            if (t.get(i).isWord("VALUES")) { valuesIdx = i; break; }
        }
        Model.Table target = ds.table(display);
        if (target == null) {
            target = new Model.Table(display);
            target.type = "TABLE";
            ds.register(target);
        }
        if (selIdx >= 0) {
            Sel sel = parseSelect(t, selIdx, end);
            applySelect(target, sel, text, sourceKind, targetCols);
            return;
        }
        if (valuesIdx >= 0 && refAliases != null && !refAliases.isEmpty()) {
            // 触发器 VALUES (N.col, ...) / VALUES ((SELECT ...))：只提取可确认的引用
            List<int[]> rows = splitCommas(t, valuesIdx + 1, end);
            for (int[] row : rows) {
                int from = row[0], to = row[1];
                if (from < to && t.get(from).isPunct("(") && Sql.findMatch(t, from) == to - 1) { from++; to--; }
                List<int[]> cells = splitCommas(t, from, to);
                for (int ci = 0; ci < cells.size(); ci++) {
                    String outCol = ci < targetCols.size() ? targetCols.get(ci) : null;
                    if (outCol == null) continue;
                    Sel dummy = new Sel();
                    dummy.aliases.putAll(refAliasesAsLists(refAliases));
                    List<Ref> refs = new ArrayList<>();
                    collectRefsInto(dummy, refs, t, cells.get(ci)[0], cells.get(ci)[1], "DATA");
                    for (Ref r : refs) {
                        if (r.table == null) continue;
                        addTableEdge(r.table, target.display, "DATA", sourceKind, text);
                        addColEdge(r.table, r.column, target.display, outCol, "DATA",
                                Sql.raw(t, cells.get(ci)[0], cells.get(ci)[1]), sourceKind);
                    }
                }
            }
        }
    }

    private Map<String, List<String>> refAliasesAsLists(Map<String, String> refAliases) {
        Map<String, List<String>> m = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : refAliases.entrySet()) {
            List<String> l = new ArrayList<>();
            l.add(e.getValue());
            m.put(e.getKey(), l);
        }
        return m;
    }

    private void addTableEdge(String from, String to, String type, String sourceKind, String text) {
        from = ds.canonical(from);
        to = ds.canonical(to);
        if (from == null || to == null || from.equalsIgnoreCase(to)) return;
        Model.Relation rel = new Model.Relation();
        rel.from = from;
        rel.to = to;
        rel.type = type;
        rel.label = sourceKind;
        rel.sourceKind = sourceKind;
        rel.statement = text;
        if (ds.table(from) == null) { rel.unresolvedFrom = true; ds.unresolvedRefs++; }
        ds.addRelation(rel);
    }

    // ---------------------------------------------------------------- ROUTINE

    private void parseRoutine(List<Sql.Token> t, int kw, String text, String kind) {
        Object[] nameObj = Sql.readName(t, kw + 1);
        if (nameObj == null) return;
        Model.Table proc = ds.table((String) nameObj[0]);
        if (proc == null) {
            proc = new Model.Table((String) nameObj[0]);
            ds.register(proc);
        }
        proc.type = "PROCEDURE";
        proc.sql = text;
        proc.statementIndex = ds.statementCount - 1;

        // 扫过程体：静态 DML、动态 SQL（变量跟踪 + 字符串还原）、游标、CALL
        int bodyFrom = 0;
        for (int i = 0; i < t.size(); i++) if (t.get(i).isWord("BEGIN")) { bodyFrom = i; break; }
        scanBody(t, bodyFrom, t.size(), text, proc, "PROCEDURE");
    }

    // ---------------------------------------------------------------- TRIGGER

    private void parseTrigger(List<Sql.Token> t, int kw, String text) {
        Object[] nameObj = Sql.readName(t, kw + 1);
        if (nameObj == null) return;
        Model.Table trg = ds.table((String) nameObj[0]);
        if (trg == null) {
            trg = new Model.Table((String) nameObj[0]);
            ds.register(trg);
        }
        trg.type = "TRIGGER";
        trg.sql = text;
        trg.statementIndex = ds.statementCount - 1;

        // ON <表> 与 REFERENCING NEW AS n OLD AS o
        String onTable = null;
        Map<String, String> refAliases = new LinkedHashMap<>();
        for (int i = (Integer) nameObj[1]; i < t.size(); i++) {
            if (t.get(i).isWord("ON") && onTable == null) {
                Object[] on = Sql.readName(t, i + 1);
                if (on != null) onTable = ds.canonical((String) on[0]);
            }
            if ((t.get(i).isWord("NEW") || t.get(i).isWord("OLD"))
                    && i + 2 < t.size() && t.get(i + 1).isWord("AS") && t.get(i + 2).isIdent()) {
                if (onTable != null) refAliases.put(t.get(i + 2).up, onTable);
            }
            if (t.get(i).isWord("BEGIN")) break;
        }
        if (onTable != null) addTableEdge(onTable, trg.display, "DATA", "TRIGGER", text);
        int bodyFrom = t.size();
        int searchFrom = 0;
        for (int i = 0; i + 2 < t.size(); i++) {
            if (t.get(i).isWord("FOR") && t.get(i + 1).isWord("EACH")) { searchFrom = i + 3; break; }
        }
        for (int i = searchFrom; i < t.size(); i++) {
            if (t.get(i).isWord("BEGIN") || t.get(i).isWord("INSERT") || t.get(i).isWord("UPDATE")
                    || t.get(i).isWord("DELETE") || t.get(i).isWord("MERGE")
                    || t.get(i).isWord("EXECUTE") || t.get(i).isWord("SIGNAL")) { bodyFrom = i; break; }
        }
        scanBody(t, bodyFrom, t.size(), text, trg, "TRIGGER", refAliases);
    }

    // ---------------------------------------------------------------- 过程体扫描（静态 DML + 动态 SQL）

    /** 动态 SQL 字符串值：known 时 literal 为完整 SQL；否则 fragments 为字面量片段（null 表示未知拼接段）。 */
    private static final class DynValue {
        boolean known;
        String literal = "";
        List<String> fragments = new ArrayList<>();
    }

    private void scanBody(List<Sql.Token> t, int from, int to, String text,
                          Model.Table owner, String ownerKind) {
        scanBody(t, from, to, text, owner, ownerKind, null);
    }

    private void scanBody(List<Sql.Token> t, int from, int to, String text,
                          Model.Table owner, String ownerKind, Map<String, String> refAliases) {
        Map<String, DynValue> vars = new LinkedHashMap<>();
        Map<String, DynValue> prepared = new LinkedHashMap<>();
        // 按分号切分过程体内的简单语句（字符串字面量已被词法合并，不受影响）
        int start = from;
        for (int i = from; i <= to; i++) {
            if (i == to || t.get(i).isPunct(";")) {
                if (i > start) scanChunk(t, start, i, text, owner, ownerKind, refAliases, vars, prepared);
                start = i + 1;
            }
        }
    }

    private void scanChunk(List<Sql.Token> t, int from, int to, String text, Model.Table owner,
                           String ownerKind, Map<String, String> refAliases,
                           Map<String, DynValue> vars, Map<String, DynValue> prepared) {
        int s = bodyStmtStart(t, from, to);
        if (s >= to) return;
        Sql.Token f = t.get(s);
        try {
            if (f.isWord("DECLARE")) {
                handleDeclare(t, s, to, text, owner, vars, prepared);
            } else if (f.isWord("SET")) {
                handleSet(t, s, to, vars);
            } else if (f.isWord("EXECUTE") && s + 1 < to && t.get(s + 1).isWord("IMMEDIATE")) {
                DynValue v = evalStringExpr(t, s + 2, to, vars);
                handleDynamic(v, text, owner);
            } else if (f.isWord("PREPARE")) {
                handlePrepare(t, s, to, text, owner, vars, prepared);
            } else if (f.isWord("EXECUTE")) {
                if (s + 1 < to && t.get(s + 1).isIdent()) {
                    String stmt = t.get(s + 1).up;
                    if (!prepared.containsKey(stmt)) {
                        // PREPARE 不在本文本内（如跨过程），血缘不可见但要计数
                        ds.dynamicSqlStatements++;
                        ds.dynamicSqlUnresolved++;
                    }
                }
            } else if (f.isWord("INSERT") && s + 1 < to) {
                parseInsert(t, t.get(s + 1).isWord("INTO") ? s + 2 : s + 1, to, text,
                        "TRIGGER".equals(ownerKind) ? "TRIGGER" : "INSERT", refAliases);
            } else if (f.isWord("UPDATE")) {
                parseUpdate(t, s, to, text, ownerKind, refAliases);
            } else if (f.isWord("DELETE")) {
                parseDelete(t, s, to, text, ownerKind, refAliases);
            } else if (f.isWord("MERGE")) {
                parseMerge(t, s, to, text, ownerKind, refAliases);
            } else if (f.isWord("SELECT") || f.isWord("WITH")) {
                handleSelectInto(t, s, to, text, owner, ownerKind, refAliases);
            } else if (f.isWord("CALL") && owner != null) {
                Object[] callee = Sql.readName(t, s + 1);
                if (callee != null) {
                    Model.Table c = ds.table((String) callee[0]);
                    addTableEdge(owner.display, c != null ? c.display : (String) callee[0],
                            "CALL", ownerKind, text);
                }
            } else if (f.isWord("CREATE") && s + 1 < to
                    && (t.get(s + 1).isWord("TABLE") || t.get(s + 1).isWord("VIEW")
                    || t.get(s + 1).isWord("GLOBAL") || t.get(s + 1).isWord("OR"))) {
                // 体内静态 DDL；CREATE PROCEDURE/TRIGGER 头本身不进这里，避免递归
                parseStatement(new ArrayList<>(t.subList(s, to)), Sql.raw(t, s, to), 0);
            }
        } catch (RuntimeException ex) {
            ds.warnings.add("过程体语句解析异常（已跳过）：" + ex.getMessage());
        }
    }

    /** 跳过 BEGIN / IF..THEN / ELSE / LOOP 等控制流前缀，定位真正的语句起始。 */
    private int bodyStmtStart(List<Sql.Token> t, int from, int to) {
        int s = from;
        while (s < to) {
            Sql.Token tk = t.get(s);
            if (tk.isWord("BEGIN") || tk.isWord("ELSE") || tk.isWord("LOOP") || tk.isWord("REPEAT")
                    || tk.isWord("ATOMIC")) { s++; continue; }
            if (tk.isWord("IF") || tk.isWord("ELSEIF") || tk.isWord("WHILE") || tk.isWord("UNTIL")) {
                int depth = 0;
                int j = s + 1;
                for (; j < to; j++) {
                    if (t.get(j).isPunct("(")) depth++;
                    else if (t.get(j).isPunct(")")) depth--;
                    else if (depth == 0 && (t.get(j).isWord("THEN") || t.get(j).isWord("DO"))) { j++; break; }
                }
                if (j >= to) return to;
                s = j;
                continue;
            }
            break;
        }
        return s;
    }

    private void handleDeclare(List<Sql.Token> t, int s, int to, String text, Model.Table owner,
                               Map<String, DynValue> vars, Map<String, DynValue> prepared) {
        // DECLARE <cursor> CURSOR FOR <stmt|SELECT...>
        for (int i = s + 1; i + 1 < to; i++) {
            if (t.get(i).isWord("CURSOR") && t.get(i + 1).isWord("FOR")) {
                int q = i + 2;
                if (q < to && (t.get(q).isWord("SELECT") || t.get(q).isWord("WITH"))) {
                    handleSelectInto(t, q, to, text, owner, "PROCEDURE", null);
                } else if (q < to && t.get(q).isIdent()) {
                    String stmt = t.get(q).up;
                    if (!prepared.containsKey(stmt) && !vars.containsKey(stmt)) {
                        ds.dynamicSqlStatements++;
                        ds.dynamicSqlUnresolved++;
                    }
                    // 已 PREPARE 的语句在 PREPARE 时已计数解析，游标不重复计数
                }
                return;
            }
        }
        // DECLARE var[, var] type [DEFAULT expr]
        int defIdx = -1;
        for (int i = s + 1; i < to; i++) if (t.get(i).isWord("DEFAULT")) { defIdx = i; break; }
        if (defIdx > s + 1) {
            DynValue v = evalStringExpr(t, defIdx + 1, to, vars);
            if (v != null) {
                for (int i = s + 1; i < defIdx; i++) {
                    if (t.get(i).isIdent() && (i == s + 1 || t.get(i - 1).isPunct(","))) {
                        vars.put(t.get(i).up, v);
                    }
                }
            }
        }
    }

    private void handleSet(List<Sql.Token> t, int s, int to, Map<String, DynValue> vars) {
        // SET var = expr（仅当 expr 是字符串表达式时跟踪；SET SCHEMA 等忽略）
        if (s + 2 >= to || !t.get(s + 1).isIdent()) return;
        if (!t.get(s + 2).isPunct("=")) return;
        DynValue v = evalStringExpr(t, s + 3, to, vars);
        if (v != null) vars.put(t.get(s + 1).up, v);
        else vars.remove(t.get(s + 1).up);
    }

    private void handlePrepare(List<Sql.Token> t, int s, int to, String text, Model.Table owner,
                               Map<String, DynValue> vars, Map<String, DynValue> prepared) {
        if (s + 1 >= to || !t.get(s + 1).isIdent()) return;
        String stmt = t.get(s + 1).up;
        int fromIdx = -1;
        for (int i = s + 2; i < to; i++) if (t.get(i).isWord("FROM")) { fromIdx = i; break; }
        if (fromIdx < 0) return;
        DynValue v = evalStringExpr(t, fromIdx + 1, to, vars);
        prepared.put(stmt, v);
        handleDynamic(v, text, owner);
    }

    /**
     * 求值字符串表达式：字面量、变量引用、|| 拼接、CONCAT(...)、括号。
     * 全部可知 -> known；含未知变量/函数 -> fragments（未知段为 null）。
     * 不是字符串表达式（无字面量且无已知字符串变量）-> 返回 null。
     */
    private DynValue evalStringExpr(List<Sql.Token> t, int from, int to, Map<String, DynValue> vars) {
        DynValue out = new DynValue();
        out.known = true;
        boolean sawString = false;
        int i = from;
        while (i < to) {
            Sql.Token tk = t.get(i);
            if (tk.type == Sql.Type.STRING) {
                sawString = true;
                appendFragment(out, unquote(tk.raw));
                i++;
            } else if (tk.isPunct("|")) {
                i++; // || 被词法拆成两个 |
            } else if (tk.isPunct("(") || tk.isPunct(")")) {
                i++;
            } else if (tk.isWord("CONCAT") && i + 1 < to && t.get(i + 1).isPunct("(")) {
                i += 2;
            } else if (tk.isPunct(",")) {
                i++;
            } else if (tk.isIdent()) {
                DynValue v = vars.get(tk.up);
                if (v != null) {
                    sawString = true;
                    if (v.known) appendFragment(out, v.literal);
                    else {
                        out.known = false;
                        out.fragments.addAll(v.fragments);
                    }
                } else {
                    // 未知变量/参数：拼接中的未知段
                    out.known = false;
                    out.fragments.add(null);
                }
                i++;
                // 跳过函数调用参数括号内容之外的部分由主循环处理；函数名本身按未知段计
                if (i < to && t.get(i).isPunct("(")) {
                    int close = Sql.findMatch(t, i);
                    i = Math.min(close + 1, to);
                }
            } else if (tk.type == Sql.Type.NUMBER) {
                appendFragment(out, tk.raw);
                i++;
            } else {
                i++;
            }
        }
        if (!sawString && out.fragments.stream().allMatch(f -> f == null)) return null;
        if (out.known) out.literal = String.join("", out.fragments);
        return out;
    }

    private void appendFragment(DynValue out, String s) {
        int n = out.fragments.size();
        if (n > 0 && out.fragments.get(n - 1) != null) out.fragments.set(n - 1, out.fragments.get(n - 1) + s);
        else out.fragments.add(s);
    }

    private String unquote(String raw) {
        if (raw.length() >= 2 && raw.startsWith("'") && raw.endsWith("'")) {
            return raw.substring(1, raw.length() - 1).replace("''", "'");
        }
        return raw;
    }

    /** 处理一条动态 SQL：完整还原解析内层；部分拼接提取表级边；无法识别计入未解析统计。 */
    private void handleDynamic(DynValue v, String text, Model.Table owner) {
        ds.dynamicSqlStatements++;
        if (v == null) {
            ds.dynamicSqlUnresolved++;
            return;
        }
        if (v.known) {
            List<Sql.Token> inner = Sql.lex(v.literal, 0, v.literal.length());
            if (inner.isEmpty()) { ds.dynamicSqlUnresolved++; return; }
            ds.dynamicSqlResolved++;
            dispatchInner(inner, v.literal, owner);
            return;
        }
        // 部分提取：未知段替换为占位标识符后扫表名
        StringBuilder sb = new StringBuilder();
        for (String frag : v.fragments) sb.append(frag == null ? " __UNKNOWN__ " : frag);
        String joined = sb.toString();
        List<Sql.Token> inner = Sql.lex(joined, 0, joined.length());
        String target = null;
        List<String> sources = new ArrayList<>();
        for (int i = 0; i < inner.size(); i++) {
            Sql.Token tk = inner.get(i);
            if (tk.isWord("INSERT") && i + 1 < inner.size()) {
                target = readDynName(inner, inner.get(i + 1).isWord("INTO") ? i + 2 : i + 1);
            } else if (tk.isWord("UPDATE") && target == null) {
                target = readDynName(inner, i + 1);
            } else if (tk.isWord("DELETE") && i + 1 < inner.size() && inner.get(i + 1).isWord("FROM")) {
                target = readDynName(inner, i + 2);
                i += 2;
            } else if (tk.isWord("MERGE") && i + 1 < inner.size() && inner.get(i + 1).isWord("INTO")) {
                target = readDynName(inner, i + 2);
            } else if (tk.isWord("CREATE") && i + 1 < inner.size()
                    && (inner.get(i + 1).isWord("TABLE") || inner.get(i + 1).isWord("VIEW"))) {
                target = readDynName(inner, i + 2);
            } else if (tk.isWord("FROM") || tk.isWord("JOIN") || tk.isWord("USING")) {
                String src = readDynName(inner, i + 1);
                if (src != null && !sources.contains(src)) sources.add(src);
            }
        }
        if (target == null && sources.isEmpty()) {
            ds.dynamicSqlUnresolved++;
            return;
        }
        ds.dynamicSqlPartial++;
        String dest = target != null ? target : (owner != null ? owner.display : null);
        if (dest != null) {
            for (String src : sources) {
                if (!src.equalsIgnoreCase(dest)) {
                    addTableEdge(src, dest, "DATA", "DYNAMIC_SQL_PARTIAL", text);
                }
            }
            if (sources.isEmpty() && owner != null && target != null) {
                addTableEdge(owner.display, target, "DATA", "DYNAMIC_SQL_PARTIAL", text);
            }
        }
    }

    private String readDynName(List<Sql.Token> t, int idx) {
        if (idx < t.size() && t.get(idx).isPunct("(")) return null;
        Object[] n = Sql.readName(t, idx);
        if (n == null) return null;
        String name = (String) n[0];
        if (name.contains("__UNKNOWN__") || Sql.KEYWORDS.contains(name.toUpperCase())) return null;
        return name;
    }

    /** 解析已还原的内层 SQL（动态 SQL 的实际语句）。 */
    private void dispatchInner(List<Sql.Token> t, String innerText, Model.Table owner) {
        int s = 0;
        if (s >= t.size()) return;
        Sql.Token f = t.get(s);
        if (f.isWord("INSERT") && t.size() > 1) {
            parseInsert(t, t.get(1).isWord("INTO") ? 2 : 1, t.size(), innerText, "DYNAMIC_SQL", null);
        } else if (f.isWord("UPDATE")) {
            parseUpdate(t, 0, t.size(), innerText, "DYNAMIC_SQL", null);
        } else if (f.isWord("DELETE")) {
            parseDelete(t, 0, t.size(), innerText, "DYNAMIC_SQL", null);
        } else if (f.isWord("MERGE")) {
            parseMerge(t, 0, t.size(), innerText, "DYNAMIC_SQL", null);
        } else if (f.isWord("SELECT") || f.isWord("WITH")) {
            handleSelectInto(t, 0, t.size(), innerText, owner, "DYNAMIC_SQL", null);
        } else if (f.isWord("CREATE")) {
            // 动态 DDL：CREATE TABLE AS SELECT / CREATE VIEW 等，复用顶层分发并改记来源
            int before = ds.relations.size();
            int beforeCol = ds.columnRelations.size();
            parseStatement(t, innerText, 0);
            for (int i = before; i < ds.relations.size(); i++) {
                ds.relations.get(i).sourceKind = "DYNAMIC_SQL";
                ds.relations.get(i).label = "DYNAMIC_SQL";
            }
            for (int i = beforeCol; i < ds.columnRelations.size(); i++) {
                ds.columnRelations.get(i).sourceKind = "DYNAMIC_SQL";
            }
        } else {
            // GRANT / DROP / CALL 等无表级血缘语义的内层语句：已还原但不产生边
            ds.warnings.add("动态 SQL 已还原但未提取血缘：" + f.up);
        }
    }

    /** SELECT ... INTO / 游标 SELECT：来源表 -> 过程（读取边）+ 条件谓词。 */
    private void handleSelectInto(List<Sql.Token> t, int from, int to, String text,
                                  Model.Table owner, String sourceKind, Map<String, String> refAliases) {
        if (owner == null) return;
        Sel sel = parseSelect(t, from, to);
        for (String src : sel.sources) {
            addTableEdge(src, owner.display, "DATA", sourceKind, text);
        }
        for (Ref p : sel.predicates) {
            if (p.table == null) continue;
            Model.Predicate pred = new Model.Predicate();
            pred.table = p.table;
            pred.column = p.column;
            pred.role = p.role;
            pred.target = owner.display;
            pred.expr = p.expr;
            pred.statement = text;
            ds.addPredicate(pred);
        }
    }

    // ---------------------------------------------------------------- UPDATE / DELETE / MERGE

    private Model.Table ensureTable(String display) {
        display = ds.canonical(display);
        Model.Table tab = ds.table(display);
        if (tab == null) {
            tab = new Model.Table(display);
            tab.type = "TABLE";
            ds.register(tab);
        }
        return tab;
    }

    /** 收集 token 范围内子查询与表引用，生成来源 -> 目标边与谓词。返回来源表清单。 */
    private List<String> collectSubquerySources(List<Sql.Token> t, int from, int to,
                                                String targetDisplay, String sourceKind, String text) {
        List<String> sources = new ArrayList<>();
        for (int i = from; i < to; i++) {
            if (t.get(i).isPunct("(") && i + 1 < to
                    && (t.get(i + 1).isWord("SELECT") || t.get(i + 1).isWord("WITH"))) {
                int close = Sql.findMatch(t, i);
                Sel sub = parseSelect(t, i + 1, Math.min(close, to));
                for (String src : sub.sources) {
                    if (!sources.contains(src)) sources.add(src);
                    addTableEdge(src, targetDisplay, "DATA", sourceKind, text);
                }
                for (Ref p : sub.predicates) {
                    if (p.table == null) continue;
                    Model.Predicate pred = new Model.Predicate();
                    pred.table = p.table;
                    pred.column = p.column;
                    pred.role = p.role;
                    pred.target = targetDisplay;
                    pred.expr = p.expr;
                    pred.statement = text;
                    ds.addPredicate(pred);
                }
                i = close;
            }
        }
        return sources;
    }

    private void parseUpdate(List<Sql.Token> t, int s, int to, String text,
                             String sourceKind, Map<String, String> refAliases) {
        int i = s + 1;
        if (i < to && t.get(i).isWord("ONLY")) i++;
        Object[] nameObj = Sql.readName(t, i);
        if (nameObj == null) return;
        String display = ds.canonical((String) nameObj[0]);
        i = (Integer) nameObj[1];
        Model.Table target = ensureTable(display);
        String alias = readAlias(t, i, to);
        if (alias != null) i = skipAlias(t, i);

        Sel ctx = new Sel();
        ctx.sources.add(display);
        if (alias != null) ctx.aliases.computeIfAbsent(alias.toUpperCase(), k -> new ArrayList<>()).add(display);
        if (refAliases != null) ctx.aliases.putAll(refAliasesAsLists(refAliases));

        int setIdx = -1, fromIdx = -1, whereIdx = -1;
        int depth = 0;
        for (int j = i; j < to; j++) {
            Sql.Token tk = t.get(j);
            if (tk.isPunct("(")) depth++;
            else if (tk.isPunct(")")) depth--;
            else if (depth == 0 && tk.isWord("SET") && setIdx < 0) setIdx = j;
            else if (depth == 0 && tk.isWord("FROM") && fromIdx < 0) fromIdx = j;
            else if (depth == 0 && tk.isWord("WHERE") && whereIdx < 0) whereIdx = j;
        }
        // UPDATE ... FROM 来源
        if (fromIdx >= 0) {
            int fromEnd = whereIdx > fromIdx ? whereIdx : to;
            Sel fromSel = new Sel();
            parseFrom(fromSel, t, fromIdx + 1, fromEnd);
            for (String src : fromSel.sources) {
                if (!ctx.sources.contains(src)) ctx.sources.add(src);
                addTableEdge(src, display, "DATA", sourceKind, text);
            }
            ctx.aliases.putAll(fromSel.aliases);
        }
        // SET col = expr 字段边
        if (setIdx >= 0) {
            int setEnd = to;
            if (fromIdx > setIdx) setEnd = fromIdx;
            if (whereIdx > setIdx && whereIdx < setEnd) setEnd = whereIdx;
            for (int[] assign : splitCommas(t, setIdx + 1, setEnd)) {
                int eq = -1;
                int d = 0;
                for (int j = assign[0]; j < assign[1]; j++) {
                    if (t.get(j).isPunct("(")) d++;
                    else if (t.get(j).isPunct(")")) d--;
                    else if (d == 0 && t.get(j).isPunct("=")) { eq = j; break; }
                }
                if (eq < 0) continue;
                String outCol = null;
                for (int j = eq - 1; j >= assign[0]; j--) {
                    if (t.get(j).isIdent()) {
                        outCol = t.get(j).type == Sql.Type.QIDENT ? t.get(j).up : t.get(j).raw;
                        break;
                    }
                }
                if (outCol == null) continue;
                collectSubquerySources(t, eq + 1, assign[1], display, sourceKind, text);
                List<Ref> refs = new ArrayList<>();
                collectRefsInto(ctx, refs, t, eq + 1, assign[1], "DATA");
                for (Ref r : refs) {
                    if (r.table == null || r.table.equalsIgnoreCase(display)) continue;
                    for (Ref er : expandDerived(ctx, r, 0)) {
                        addTableEdge(er.table, display, "DATA", sourceKind, text);
                        addColEdge(er.table, er.column, display, outCol, "DATA",
                                Sql.raw(t, assign[0], assign[1]), sourceKind);
                    }
                }
            }
        }
        if (whereIdx >= 0) {
            collectSubquerySources(t, whereIdx + 1, to, display, sourceKind, text);
            List<Ref> refs = new ArrayList<>();
            collectRefsInto(ctx, refs, t, whereIdx + 1, to, "FILTER");
            for (Ref r : refs) {
                if (r.table == null) continue;
                Model.Predicate pred = new Model.Predicate();
                pred.table = r.table;
                pred.column = r.column;
                pred.role = "FILTER";
                pred.target = display;
                pred.expr = Sql.raw(t, whereIdx + 1, to);
                pred.statement = text;
                ds.addPredicate(pred);
            }
        }
    }

    private void parseDelete(List<Sql.Token> t, int s, int to, String text,
                             String sourceKind, Map<String, String> refAliases) {
        int i = s + 1;
        if (i < to && t.get(i).isWord("FROM")) i++;
        if (i < to && t.get(i).isWord("ONLY")) i++;
        Object[] nameObj = Sql.readName(t, i);
        if (nameObj == null) return;
        String display = ds.canonical((String) nameObj[0]);
        i = (Integer) nameObj[1];
        ensureTable(display);
        String alias = readAlias(t, i, to);
        if (alias != null) i = skipAlias(t, i);

        Sel ctx = new Sel();
        ctx.sources.add(display);
        if (alias != null) ctx.aliases.computeIfAbsent(alias.toUpperCase(), k -> new ArrayList<>()).add(display);
        if (refAliases != null) ctx.aliases.putAll(refAliasesAsLists(refAliases));

        int whereIdx = -1;
        int depth = 0;
        for (int j = i; j < to; j++) {
            Sql.Token tk = t.get(j);
            if (tk.isPunct("(")) depth++;
            else if (tk.isPunct(")")) depth--;
            else if (depth == 0 && tk.isWord("WHERE")) { whereIdx = j; break; }
        }
        if (whereIdx >= 0) {
            // WHERE 子查询来源对删除目标是条件依赖
            for (String src : collectSubquerySources(t, whereIdx + 1, to, display, sourceKind, text)) {
                addTableEdge(src, display, "FILTER", sourceKind, text);
            }
            List<Ref> refs = new ArrayList<>();
            collectRefsInto(ctx, refs, t, whereIdx + 1, to, "FILTER");
            for (Ref r : refs) {
                if (r.table == null) continue;
                Model.Predicate pred = new Model.Predicate();
                pred.table = r.table;
                pred.column = r.column;
                pred.role = "FILTER";
                pred.target = display;
                pred.expr = Sql.raw(t, whereIdx + 1, to);
                pred.statement = text;
                ds.addPredicate(pred);
            }
        }
    }

    private void parseMerge(List<Sql.Token> t, int s, int to, String text,
                            String sourceKind, Map<String, String> refAliases) {
        int i = s + 1;
        if (i < to && t.get(i).isWord("INTO")) i++;
        Object[] nameObj = Sql.readName(t, i);
        if (nameObj == null) return;
        String display = ds.canonical((String) nameObj[0]);
        i = (Integer) nameObj[1];
        ensureTable(display);
        String targetAlias = readAlias(t, i, to);
        if (targetAlias != null) i = skipAlias(t, i);

        Sel ctx = new Sel();
        ctx.sources.add(display);
        if (targetAlias != null) ctx.aliases.computeIfAbsent(targetAlias.toUpperCase(), k -> new ArrayList<>()).add(display);
        if (refAliases != null) ctx.aliases.putAll(refAliasesAsLists(refAliases));

        int usingIdx = -1, onIdx = -1;
        int depth = 0;
        for (int j = i; j < to; j++) {
            Sql.Token tk = t.get(j);
            if (tk.isPunct("(")) depth++;
            else if (tk.isPunct(")")) depth--;
            else if (depth == 0 && tk.isWord("USING") && usingIdx < 0) usingIdx = j;
            else if (depth == 0 && tk.isWord("ON") && usingIdx >= 0 && onIdx < 0) onIdx = j;
        }
        if (usingIdx >= 0) {
            int usingEnd = onIdx > usingIdx ? onIdx : to;
            int u = usingIdx + 1;
            if (u < usingEnd && t.get(u).isPunct("(")) {
                int close = Sql.findMatch(t, u);
                Sel sub = parseSelect(t, u + 1, Math.min(close, usingEnd), ctx.derived);
                for (String src : sub.sources) {
                    if (!ctx.sources.contains(src)) ctx.sources.add(src);
                    addTableEdge(src, display, "DATA", sourceKind, text);
                }
                String subAlias = readAlias(t, close + 1, usingEnd);
                if (subAlias != null) {
                    ctx.aliases.computeIfAbsent(subAlias.toUpperCase(), k -> new ArrayList<>()).addAll(sub.sources);
                    ctx.derived.put(subAlias.toUpperCase(), sub.items);
                }
            } else {
                Sel fromSel = new Sel();
                parseFrom(fromSel, t, u, usingEnd);
                for (String src : fromSel.sources) {
                    if (!ctx.sources.contains(src)) ctx.sources.add(src);
                    addTableEdge(src, display, "DATA", sourceKind, text);
                }
                ctx.aliases.putAll(fromSel.aliases);
            }
        }
        if (onIdx >= 0) {
            int onEnd = to;
            int d = 0;
            for (int j = onIdx + 1; j < to; j++) {
                if (t.get(j).isPunct("(")) d++;
                else if (t.get(j).isPunct(")")) d--;
                else if (d == 0 && t.get(j).isWord("WHEN")) { onEnd = j; break; }
            }
            List<Ref> refs = new ArrayList<>();
            collectRefsInto(ctx, refs, t, onIdx + 1, onEnd, "JOIN");
            for (Ref r : refs) {
                if (r.table == null) continue;
                Model.Predicate pred = new Model.Predicate();
                pred.table = r.table;
                pred.column = r.column;
                pred.role = "JOIN";
                pred.target = display;
                pred.expr = Sql.raw(t, onIdx + 1, onEnd);
                pred.statement = text;
                ds.addPredicate(pred);
            }
        }
        // WHEN MATCHED ... UPDATE SET / WHEN NOT MATCHED ... INSERT (cols) VALUES (exprs)
        for (int j = i; j < to; j++) {
            if (t.get(j).isWord("UPDATE") && j + 1 < to && t.get(j + 1).isWord("SET")) {
                int end = to;
                int d = 0;
                for (int k = j + 2; k < to; k++) {
                    if (t.get(k).isPunct("(")) d++;
                    else if (t.get(k).isPunct(")")) d--;
                    else if (d == 0 && t.get(k).isWord("WHEN")) { end = k; break; }
                }
                for (int[] assign : splitCommas(t, j + 2, end)) {
                    int eq = -1;
                    int dd = 0;
                    for (int k = assign[0]; k < assign[1]; k++) {
                        if (t.get(k).isPunct("(")) dd++;
                        else if (t.get(k).isPunct(")")) dd--;
                        else if (dd == 0 && t.get(k).isPunct("=")) { eq = k; break; }
                    }
                    if (eq < 0) continue;
                    String outCol = null;
                    for (int k = eq - 1; k >= assign[0]; k--) {
                        if (t.get(k).isIdent()) {
                            outCol = t.get(k).type == Sql.Type.QIDENT ? t.get(k).up : t.get(k).raw;
                            break;
                        }
                    }
                    if (outCol == null) continue;
                    List<Ref> refs = new ArrayList<>();
                    collectRefsInto(ctx, refs, t, eq + 1, assign[1], "DATA");
                    for (Ref r : refs) {
                        if (r.table == null || r.table.equalsIgnoreCase(display)) continue;
                        for (Ref er : expandDerived(ctx, r, 0)) {
                            addColEdge(er.table, er.column, display, outCol, "DATA",
                                    Sql.raw(t, assign[0], assign[1]), sourceKind);
                        }
                    }
                }
            }
            if (t.get(j).isWord("INSERT")) {
                int k = j + 1;
                List<String> cols = new ArrayList<>();
                if (k < to && t.get(k).isPunct("(")) {
                    cols = readParenNames(t, k);
                    k = Sql.findMatch(t, k) + 1;
                }
                if (k < to && t.get(k).isWord("VALUES") && k + 1 < to && t.get(k + 1).isPunct("(")) {
                    int close = Sql.findMatch(t, k + 1);
                    List<int[]> cells = splitCommas(t, k + 2, close);
                    for (int ci = 0; ci < cells.size() && ci < cols.size(); ci++) {
                        List<Ref> refs = new ArrayList<>();
                        collectRefsInto(ctx, refs, t, cells.get(ci)[0], cells.get(ci)[1], "DATA");
                        for (Ref r : refs) {
                            if (r.table == null || r.table.equalsIgnoreCase(display)) continue;
                            for (Ref er : expandDerived(ctx, r, 0)) {
                                addColEdge(er.table, er.column, display, cols.get(ci), "DATA",
                                        Sql.raw(t, cells.get(ci)[0], cells.get(ci)[1]), sourceKind);
                            }
                        }
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- SELECT 解析

    static final class Ref {
        String table;
        String column;
        String role;
        String expr;
    }

    static final class Item {
        String out;
        String expr;
        boolean star;
        String starTable;
        List<Ref> refs = new ArrayList<>();
    }

    static final class Sel {
        List<String> sources = new ArrayList<>();
        Map<String, List<String>> aliases = new LinkedHashMap<>();
        List<Item> items = new ArrayList<>();
        List<Ref> predicates = new ArrayList<>();
        /** CTE 名 / 派生表别名（大写）-> 其输出项，用于把 alias.col 展开到真实来源列。 */
        Map<String, List<Item>> derived = new LinkedHashMap<>();
        /** FROM 中出现的 CTE/派生表名（星号展开用，不计入 sources）。 */
        List<String> derivedFrom = new ArrayList<>();
    }


    private int topUnionIndex(List<Sql.Token> t, int from, int to) {
        int depth = 0;
        for (int i = from; i < to; i++) {
            Sql.Token tk = t.get(i);
            if (tk.isPunct("(")) depth++;
            else if (tk.isPunct(")")) depth--;
            else if (depth == 0 && (tk.isWord("UNION") || tk.isWord("EXCEPT") || tk.isWord("INTERSECT"))) return i;
        }
        return -1;
    }

    /** UNION 两分支合并：输出项取首分支，字段引用按位合并。 */
    private Sel mergeBranches(Sel first, Sel rest) {
        Sel merged = new Sel();
        merged.items.addAll(first.items);
        for (int k = 0; k < merged.items.size() && k < rest.items.size(); k++) {
            merged.items.get(k).refs.addAll(rest.items.get(k).refs);
        }
        for (String src : first.sources) if (!merged.sources.contains(src)) merged.sources.add(src);
        for (String src : rest.sources) if (!merged.sources.contains(src)) merged.sources.add(src);
        for (Sel part : new Sel[]{first, rest}) {
            for (Map.Entry<String, List<String>> e : part.aliases.entrySet()) {
                List<String> list = merged.aliases.computeIfAbsent(e.getKey(), k -> new ArrayList<>());
                for (String v : e.getValue()) if (!list.contains(v)) list.add(v);
            }
            merged.predicates.addAll(part.predicates);
            merged.derived.putAll(part.derived);
            for (String df : part.derivedFrom) if (!merged.derivedFrom.contains(df)) merged.derivedFrom.add(df);
        }
        return merged;
    }

    private Sel parseSelect(List<Sql.Token> t, int from, int to) {
        return parseSelect(t, from, to, null);
    }

    /** context：外层 CTE/派生表输出项（大写名 -> items），供自引用与嵌套引用展开。 */
    private Sel parseSelect(List<Sql.Token> t, int from, int to, Map<String, List<Item>> context) {
        while (from < to && t.get(from).isPunct("(")) {
            int close = Sql.findMatch(t, from);
            if (close >= to - 1) { from++; to--; } else break;
        }
        Sel sel = new Sel();
        if (context != null) sel.derived.putAll(context);
        if (from >= to) return sel;

        // WITH cte AS (SELECT ...), ... SELECT ...：先解析 CTE 定义，再解析外层查询
        if (t.get(from).isWord("WITH")) {
            int p = from + 1;
            boolean recursive = false;
            if (p < to && t.get(p).isWord("RECURSIVE")) { recursive = true; p++; }
            Map<String, List<Item>> ctes = new LinkedHashMap<>();
            if (context != null) ctes.putAll(context);
            List<String> cteSources = new ArrayList<>();
            List<Ref> ctePredicates = new ArrayList<>();
            boolean ok = true;
            while (p < to) {
                if (!t.get(p).isIdent()) { ok = false; break; }
                String cteName = t.get(p).type == Sql.Type.QIDENT ? t.get(p).up : t.get(p).raw;
                p++;
                List<String> cteCols = new ArrayList<>();
                if (p < to && t.get(p).isPunct("(")) {
                    int close = Sql.findMatch(t, p);
                    cteCols = readParenNames(t, p);
                    p = close + 1;
                }
                if (p < to && t.get(p).isWord("AS")) p++;
                if (p >= to || !t.get(p).isPunct("(")) { ok = false; break; }
                int close = Sql.findMatch(t, p);
                int bodyFrom = p + 1;
                int bodyTo = Math.min(close, to);
                Sel sub;
                int unionIdx = recursive ? topUnionIndex(t, bodyFrom, bodyTo) : -1;
                if (unionIdx > bodyFrom) {
                    // 递归 CTE：先解析锚点分支并登记为 derived，再解析递归分支，
                    // 自引用 O.col 展开回锚点列，自引用本身不计入 sources、不产生假边
                    Sel anchor = parseSelect(t, bodyFrom, unionIdx, ctes);
                    if (!cteCols.isEmpty()) {
                        for (int ci = 0; ci < cteCols.size() && ci < anchor.items.size(); ci++) {
                            anchor.items.get(ci).out = cteCols.get(ci);
                        }
                    }
                    Map<String, List<Item>> selfCtx = new LinkedHashMap<>(ctes);
                    selfCtx.put(cteName.toUpperCase(), anchor.items);
                    int restFrom = unionIdx + 1;
                    if (restFrom < bodyTo && t.get(restFrom).isWord("ALL")) restFrom++;
                    Sel rest = parseSelect(t, restFrom, bodyTo, selfCtx);
                    sub = mergeBranches(anchor, rest);
                    sub.sources.removeIf(src -> src.equalsIgnoreCase(cteName)
                            || Sql.shortName(src).equalsIgnoreCase(cteName));
                } else {
                    sub = parseSelect(t, bodyFrom, bodyTo, ctes);
                }
                if (!cteCols.isEmpty()) {
                    for (int ci = 0; ci < cteCols.size() && ci < sub.items.size(); ci++) {
                        sub.items.get(ci).out = cteCols.get(ci);
                    }
                }
                ctes.put(cteName.toUpperCase(), sub.items);
                for (String src : sub.sources) if (!cteSources.contains(src)) cteSources.add(src);
                ctePredicates.addAll(sub.predicates);
                p = close + 1;
                if (p < to && t.get(p).isPunct(",")) { p++; continue; }
                break;
            }
            if (ok && p < to) {
                Sel outer = parseSelect(t, p, to, ctes);
                outer.derived.putAll(ctes);
                for (String src : cteSources) if (!outer.sources.contains(src)) outer.sources.add(src);
                // 外层 FROM 中的 CTE 名不是真实来源表
                outer.sources.removeIf(src -> ctes.containsKey(src.toUpperCase())
                        || ctes.containsKey(Sql.shortName(src).toUpperCase()));
                outer.predicates.addAll(ctePredicates);
                return outer;
            }
        }

        int depth = 0;
        List<Integer> unions = new ArrayList<>();
        for (int i = from; i < to; i++) {
            Sql.Token tk = t.get(i);
            if (tk.isPunct("(")) depth++;
            else if (tk.isPunct(")")) depth--;
            else if (depth == 0 && (tk.isWord("UNION") || tk.isWord("EXCEPT") || tk.isWord("INTERSECT"))) unions.add(i);
        }
        if (!unions.isEmpty()) {
            List<int[]> branches = new ArrayList<>();
            int s = from;
            for (int u : unions) {
                branches.add(new int[]{s, u});
                s = u + 1;
                if (s < to && t.get(s).isWord("ALL")) s++;
            }
            branches.add(new int[]{s, to});
            Sel merged = new Sel();
            Sel first = null;
            for (int bi = 0; bi < branches.size(); bi++) {
                int[] br = branches.get(bi);
                if (br[1] <= br[0]) continue;
                Sel part = parseSelect(t, br[0], br[1], context);
                if (first == null) { first = part; merged.items.addAll(part.items); }
                else {
                    for (int k = 0; k < merged.items.size() && k < part.items.size(); k++) {
                        merged.items.get(k).refs.addAll(part.items.get(k).refs);
                    }
                }
                for (String src : part.sources) if (!merged.sources.contains(src)) merged.sources.add(src);
                for (Map.Entry<String, List<String>> e : part.aliases.entrySet()) {
                    List<String> list = merged.aliases.computeIfAbsent(e.getKey(), k -> new ArrayList<>());
                    for (String v : e.getValue()) if (!list.contains(v)) list.add(v);
                }
                merged.predicates.addAll(part.predicates);
                merged.derived.putAll(part.derived);
                for (String df : part.derivedFrom) if (!merged.derivedFrom.contains(df)) merged.derivedFrom.add(df);
            }
            if (merged.items.isEmpty()) merged.items.addAll(sel.items);
            return merged;
        }

        int selectIdx = -1;
        for (int i = from; i < to; i++) {
            if (t.get(i).isWord("SELECT")) { selectIdx = i; break; }
        }
        if (selectIdx < 0) return sel;
        int p = selectIdx + 1;
        if (p < to && (t.get(p).isWord("DISTINCT") || t.get(p).isWord("ALL")) || (p + 1 < to && t.get(p).isWord("ALL") && t.get(p + 1).isWord("DISTINCT"))) p++;
        if (p < to && t.get(p).isWord("ALL") && p + 1 < to && t.get(p + 1).isWord("DISTINCT")) p += 2;

        int listEnd = to;
        int fromIdx = -1;
        depth = 0;
        for (int i = p; i < to; i++) {
            Sql.Token tk = t.get(i);
            if (tk.isPunct("(")) depth++;
            else if (tk.isPunct(")")) depth--;
            else if (depth == 0 && tk.isWord("FROM")) { listEnd = i; fromIdx = i; break; }
        }

        // FROM 子句范围
        int fromEnd = to;
        if (fromIdx >= 0) {
            depth = 0;
            for (int i = fromIdx + 1; i < to; i++) {
                Sql.Token tk = t.get(i);
                if (tk.isPunct("(")) depth++;
                else if (tk.isPunct(")")) depth--;
                else if (depth == 0 && tk.type == Sql.Type.WORD && SELECT_END_WORDS.contains(tk.up)) { fromEnd = i; break; }
            }
            parseFrom(sel, t, fromIdx + 1, fromEnd);
        }

        // 选择列表
        List<int[]> items = splitCommas(t, p, listEnd);
        int autoIdx = 0;
        for (int[] item : items) {
            Item it = parseItem(sel, t, item[0], item[1], autoIdx);
            if (it != null) {
                sel.items.add(it);
                autoIdx++;
            }
        }

        // WHERE / HAVING
        for (int i = fromEnd; i < to; i++) {
            if ((t.get(i).isWord("WHERE") || t.get(i).isWord("HAVING")) && depthAt(t, i, from, to) == 0) {
                int end = to;
                for (int j = i + 1; j < to; j++) {
                    if (depthAt(t, j, from, to) == 0 && t.get(j).type == Sql.Type.WORD) {
                        String w = t.get(j).up;
                        if (w.equals("GROUP") || w.equals("ORDER") || w.equals("FETCH") || w.equals("QUALIFY")
                                || w.equals("UNION") || w.equals("EXCEPT") || w.equals("INTERSECT")) { end = j; break; }
                    }
                }
                collectPredicates(sel, t, i + 1, end, "FILTER");
            }
            if (t.get(i).isWord("ON") && depthAt(t, i, from, to) == 0) {
                int end = to;
                for (int j = i + 1; j < to; j++) {
                    if (depthAt(t, j, from, to) == 0 && (t.get(j).isWord("JOIN") || t.get(j).isWord("INNER")
                            || t.get(j).isWord("LEFT") || t.get(j).isWord("RIGHT") || t.get(j).isWord("FULL")
                            || t.get(j).isWord("CROSS") || t.get(j).isPunct(","))) { end = j; break; }
                }
                collectPredicates(sel, t, i + 1, end, "JOIN");
            }
        }
        return sel;
    }

    private int depthAt(List<Sql.Token> t, int idx, int from, int to) {
        int depth = 0;
        for (int i = from; i < idx; i++) {
            if (t.get(i).isPunct("(")) depth++;
            else if (t.get(i).isPunct(")")) depth = Math.max(0, depth - 1);
        }
        return depth;
    }

    private List<int[]> splitCommas(List<Sql.Token> t, int from, int to) {
        List<int[]> out = new ArrayList<>();
        int depth = 0;
        int start = from;
        for (int i = from; i <= to; i++) {
            boolean end = i == to;
            if (!end) {
                Sql.Token tk = t.get(i);
                if (tk.isPunct("(")) depth++;
                else if (tk.isPunct(")")) depth--;
            }
            if (end || (depth == 0 && t.get(i).isPunct(","))) {
                if (i > start) out.add(new int[]{start, i});
                start = i + 1;
            }
        }
        return out;
    }

    private void parseFrom(Sel sel, List<Sql.Token> t, int from, int to) {
        int i = from;
        while (i < to) {
            Sql.Token tk = t.get(i);
            if (tk.isPunct(",") || tk.isPunct("(")) {
                if (tk.isPunct("(") && i + 1 < to && (t.get(i + 1).isWord("SELECT") || t.get(i + 1).isWord("WITH"))) {
                    int close = Sql.findMatch(t, i);
                    Sel sub = parseSelect(t, i + 1, Math.min(close, to), sel.derived);
                    for (String s : sub.sources) if (!sel.sources.contains(s)) sel.sources.add(s);
                    for (Map.Entry<String, List<String>> e : sub.aliases.entrySet())
                        sel.aliases.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).addAll(e.getValue());
                    i = close + 1;
                    String alias = readAlias(t, i, to);
                    if (alias != null) {
                        sel.aliases.put(alias.toUpperCase(), new ArrayList<>(sub.sources));
                        sel.derived.put(alias.toUpperCase(), sub.items);
                        i = skipAlias(t, i);
                    }
                    continue;
                }
                i++;
                continue;
            }
            if (tk.type == Sql.Type.WORD && (JOIN_WORDS.contains(tk.up) || tk.up.equals("LATERAL"))) { i++; continue; }
            if (tk.isWord("ON") || tk.isWord("USING")) {
                i = skipCondition(t, i, to);
                continue;
            }
            if (tk.isIdent()) {
                Object[] nameObj = Sql.readName(t, i);
                if (nameObj == null) { i++; continue; }
                String rawDisplay = (String) nameObj[0];
                i = (Integer) nameObj[1];
                if (isKeywordName(rawDisplay)) continue;
                String alias = readAlias(t, i, to);
                if (alias != null) i = skipAlias(t, i);
                if (sel.derived.containsKey(rawDisplay.toUpperCase())
                        || sel.derived.containsKey(Sql.shortName(rawDisplay).toUpperCase())) {
                    // CTE 自引用/引用：登记别名映射到 CTE 名，展开时回锚点列，不计入真实来源
                    String key = sel.derived.containsKey(rawDisplay.toUpperCase())
                            ? rawDisplay.toUpperCase() : Sql.shortName(rawDisplay).toUpperCase();
                    if (!sel.derivedFrom.contains(key)) sel.derivedFrom.add(key);
                    if (alias != null) {
                        sel.aliases.computeIfAbsent(alias.toUpperCase(), k -> new ArrayList<>()).add(key);
                    }
                    continue;
                }
                String display = ds.canonical(rawDisplay);
                if (!sel.sources.contains(display)) sel.sources.add(display);
                if (alias != null) {
                    sel.aliases.computeIfAbsent(alias.toUpperCase(), k -> new ArrayList<>()).add(display);
                }
                continue;
            }
            i++;
        }
    }

    private boolean isKeywordName(String name) {
        if (name == null) return false;
        String up = name.toUpperCase();
        return Sql.KEYWORDS.contains(up) || up.equals("TABLE") || up.equals("ONLY");
    }

    private int skipCondition(List<Sql.Token> t, int idx, int to) {
        int i = idx + 1;
        int depth = 0;
        while (i < to) {
            Sql.Token tk = t.get(i);
            if (tk.isPunct("(")) depth++;
            else if (tk.isPunct(")")) depth--;
            else if (depth == 0 && (tk.isWord("JOIN") || tk.isWord("INNER") || tk.isWord("LEFT") || tk.isWord("RIGHT")
                    || tk.isWord("FULL") || tk.isWord("CROSS") || tk.isPunct(","))) break;
            i++;
        }
        return i;
    }

    private String readAlias(List<Sql.Token> t, int idx, int to) {
        if (idx >= to) return null;
        if (t.get(idx).isWord("AS") && idx + 1 < to && t.get(idx + 1).isIdent()) {
            return t.get(idx + 1).type == Sql.Type.QIDENT ? t.get(idx + 1).up : t.get(idx + 1).raw;
        }
        if (t.get(idx).isIdent()) {
            String up = t.get(idx).up.toUpperCase();
            if (!Sql.KEYWORDS.contains(up) && !JOIN_WORDS.contains(up) && !up.equals("ON") && !up.equals("USING")) {
                return t.get(idx).type == Sql.Type.QIDENT ? t.get(idx).up : t.get(idx).raw;
            }
        }
        return null;
    }

    private int skipAlias(List<Sql.Token> t, int idx) {
        if (idx < t.size() && t.get(idx).isWord("AS")) return idx + 2;
        return idx + 1;
    }

    private Item parseItem(Sel sel, List<Sql.Token> t, int from, int to, int autoIdx) {
        if (to <= from) return null;
        Item it = new Item();
        int exprEnd = to;
        String alias = null;

        // 尾部别名
        if (to - 1 > from && t.get(to - 1).isIdent()) {
            Sql.Token last = t.get(to - 1);
            boolean lastKeyword = last.type == Sql.Type.WORD && Sql.KEYWORDS.contains(last.up);
            if (!lastKeyword) {
                int prev = to - 2;
                if (t.get(prev).isWord("AS")) {
                    alias = last.type == Sql.Type.QIDENT ? last.up : last.raw;
                    exprEnd = prev;
                } else if (!t.get(prev).isPunct(".") && !t.get(prev).isPunct("+") && !t.get(prev).isPunct("-")
                        && !t.get(prev).isPunct("*") && !t.get(prev).isPunct("/") && !t.get(prev).isPunct("||")
                        && (t.get(prev).isPunct(")") || t.get(prev).type == Sql.Type.NUMBER
                        || t.get(prev).type == Sql.Type.STRING || t.get(prev).isIdent())) {
                    alias = last.type == Sql.Type.QIDENT ? last.up : last.raw;
                    exprEnd = to - 1;
                }
            }
        }

        // 星号
        if (exprEnd - from == 1 && t.get(from).isPunct("*")) {
            it.star = true;
            it.out = null;
        } else if (exprEnd - from == 3 && t.get(from).isIdent() && t.get(from + 1).isPunct(".") && t.get(from + 2).isPunct("*")) {
            it.star = true;
            it.starTable = t.get(from).type == Sql.Type.QIDENT ? t.get(from).up : t.get(from).raw;
            it.out = null;
        }

        String expr = Sql.raw(t, from, exprEnd);
        it.expr = expr;
        it.out = alias;

        if (!it.star) {
            if (exprEnd - from >= 1) {
                int lastTok = exprEnd - 1;
                boolean simple = false;
                if (t.get(from).isIdent() && exprEnd - from == 1
                        && (!Sql.KEYWORDS.contains(t.get(from).up) || isKnownColumn(sel, t.get(from).raw))) {
                    simple = true;
                } else if (exprEnd - from == 3 && t.get(from).isIdent() && t.get(from + 1).isPunct(".") && t.get(from + 2).isIdent()) {
                    simple = true;
                }
                if (simple) {
                    String col = t.get(lastTok).type == Sql.Type.QIDENT ? t.get(lastTok).up : t.get(lastTok).raw;
                    String qual = exprEnd - from == 3 ? (t.get(from).type == Sql.Type.QIDENT ? t.get(from).up : t.get(from).raw) : null;
                    if (it.out == null) it.out = col;
                    resolveRef(sel, it.refs, qual, col, "DATA", expr);
                    if (it.refs.isEmpty()) {
                        Ref r = new Ref();
                        r.table = qual;
                        r.column = col;
                        r.role = "DATA";
                        r.expr = expr;
                        it.refs.add(r);
                    }
                } else {
                    collectRefsInto(sel, it.refs, t, from, exprEnd, "DATA");
                    if (it.out == null) {
                        if (exprEnd - from == 3 && t.get(from + 1).isPunct(".")) it.out = null;
                        else it.out = null;
                    }
                }
            }
        } else {
            it.out = null;
        }
        if (it.out == null) it.out = "COL_" + (autoIdx + 1);
        return it;
    }


    private boolean isKnownColumn(Sel sel, String column) {
        for (String src : sel.sources) {
            Model.Table tab = ds.table(src);
            if (tab != null && tab.col(column) != null) return true;
        }
        for (String df : sel.derivedFrom) {
            List<Item> items = sel.derived.get(df);
            if (items == null) continue;
            for (Item it : items) if (it.out != null && it.out.equalsIgnoreCase(column)) return true;
        }
        return false;
    }

    private void collectPredicates(Sel sel, List<Sql.Token> t, int from, int to, String role) {
        List<Ref> refs = new ArrayList<>();
        collectRefsInto(sel, refs, t, from, to, role);
        for (Ref r : refs) sel.predicates.add(r);
    }

    private void collectRefsInto(Sel sel, List<Ref> out, List<Sql.Token> t, int from, int to, String role) {
        for (int i = from; i < to; i++) {
            Sql.Token tk = t.get(i);
            // 标量/EXISTS 子查询：提取子查询真实引用，避免把内层表名误当列引用产生假边
            if (tk.isPunct("(") && i + 1 < to && (t.get(i + 1).isWord("SELECT") || t.get(i + 1).isWord("WITH"))) {
                int close = Sql.findMatch(t, i);
                Sel sub = parseSelect(t, i + 1, Math.min(close, to), sel.derived);
                for (String src : sub.sources) if (!sel.sources.contains(src)) sel.sources.add(src);
                for (Item it : sub.items) {
                    for (Ref r : it.refs) {
                        Ref nr = new Ref();
                        nr.table = r.table;
                        nr.column = r.column;
                        nr.role = role;
                        nr.expr = Sql.raw(t, i, Math.min(close + 1, to));
                        out.add(nr);
                    }
                }
                sel.predicates.addAll(sub.predicates);
                i = close;
                continue;
            }
            if ((tk.isWord("NEXT") || tk.isWord("PREVIOUS")) && i + 3 < to
                    && t.get(i + 1).isWord("VALUE") && t.get(i + 2).isWord("FOR")) {
                // 序列取值不是表血缘：跳过序列名，避免把序列当来源表建假边
                Object[] seq = Sql.readName(t, i + 3);
                i = seq == null ? i + 3 : (Integer) seq[1] - 1;
                continue;
            }
            if (!tk.isIdent()) continue;
            boolean qualified = i >= 2 && t.get(i - 1).isPunct(".") && t.get(i - 2).isIdent();
            if (tk.type == Sql.Type.WORD && Sql.KEYWORDS.contains(tk.up) && !qualified) {
                // NAME / TYPE / DATE 等既是关键字又是常见列名：源表确有此列时按列引用处理
                boolean knownColumn = false;
                for (String s : sel.sources) {
                    Model.Table tab = ds.table(s);
                    if (tab != null && tab.col(tk.raw) != null) { knownColumn = true; break; }
                }
                if (!knownColumn) continue;
            }
            boolean functionCall = i + 1 < to && t.get(i + 1).isPunct("(") && !qualified;
            if (functionCall) continue;
            // 表别名 / 表名前缀本身不是列引用
            if (i + 1 < to && t.get(i + 1).isPunct(".")) continue;
            if (qualified) {
                String q = t.get(i - 2).type == Sql.Type.QIDENT ? t.get(i - 2).up : t.get(i - 2).raw;
                String col = tk.type == Sql.Type.QIDENT ? tk.up : tk.raw;
                resolveRef(sel, out, q, col, role, Sql.raw(t, from, to));
            } else {
                String col = tk.type == Sql.Type.QIDENT ? tk.up : tk.raw;
                resolveRef(sel, out, null, col, role, Sql.raw(t, from, to));
            }
        }
    }

    private void resolveRef(Sel sel, List<Ref> out, String qualifier, String column, String role, String expr) {
        List<String> candidates = new ArrayList<>();
        if (qualifier != null && sel.derived.containsKey(qualifier.toUpperCase())) {
            // CTE / 派生表：保留限定名，applySelect 时按输出项展开到真实来源列
            candidates.add(qualifier);
        } else if (qualifier != null && sel.aliases.containsKey(qualifier.toUpperCase())
                && sel.aliases.get(qualifier.toUpperCase()).stream()
                        .anyMatch(v -> sel.derived.containsKey(v.toUpperCase()))) {
            for (String v : sel.aliases.get(qualifier.toUpperCase())) {
                if (sel.derived.containsKey(v.toUpperCase())) candidates.add(v);
            }
        } else if (qualifier != null) {
            List<String> al = sel.aliases.get(qualifier.toUpperCase());
            if (al != null && !al.isEmpty()) candidates.addAll(al);
            else {
                for (String s : sel.sources) {
                    if (s.equalsIgnoreCase(qualifier) || Sql.shortName(s).equalsIgnoreCase(qualifier)) {
                        if (!candidates.contains(s)) candidates.add(s);
                    }
                }
            }
        } else {
            // 无限定列先查 FROM 中的 CTE/派生表输出项（唯一命中才展开）
            List<String> derivedHits = new ArrayList<>();
            for (String df : sel.derivedFrom) {
                List<Item> items = sel.derived.get(df);
                if (items == null) continue;
                for (Item it : items) {
                    if (it.out != null && it.out.equalsIgnoreCase(column)) { derivedHits.add(df); break; }
                }
            }
            if (derivedHits.size() == 1) {
                Ref r = new Ref();
                r.table = derivedHits.get(0);
                r.column = column;
                r.role = role;
                r.expr = expr;
                out.add(r);
                return;
            }
            List<String> known = new ArrayList<>();
            List<String> unknown = new ArrayList<>();
            for (String s : sel.sources) {
                Model.Table tab = ds.table(s);
                if (tab != null && tab.col(column) != null) known.add(s);
                else if (tab == null) unknown.add(s);
            }
            if (known.size() == 1) {
                candidates.add(known.get(0));
            } else if (known.isEmpty() && unknown.size() == 1 && sel.sources.size() == 1) {
                candidates.add(unknown.get(0));
            }
            // 多个候选表都含该列（歧义）或无从判断时不生成边，避免假血缘
        }

        if (candidates.isEmpty() && qualifier != null) {
            // 未知表，仍记录
            Ref r = new Ref();
            r.table = qualifier;
            r.column = column;
            r.role = role;
            r.expr = expr;
            out.add(r);
            return;
        }
        if (candidates.isEmpty()) {
            if (qualifier == null && sel.sources.size() == 1) candidates.add(sel.sources.get(0));
        }
        for (String c : candidates) {
            Ref r = new Ref();
            r.table = c;
            r.column = column;
            r.role = role;
            r.expr = expr;
            out.add(r);
        }
    }

    // ---------------------------------------------------------------- 应用查询结果

    private void applySelect(Model.Table target, Sel sel, String text, String sourceKind) {
        applySelect(target, sel, text, sourceKind, null);
    }

    private void applySelect(Model.Table target, Sel sel, String text, String sourceKind, List<String> targetCols) {
        // 目标字段
        if (targetCols != null && !targetCols.isEmpty()) {
            for (int i = 0; i < targetCols.size(); i++) {
                Model.Column c = target.addCol(targetCols.get(i));
                if (i < sel.items.size() && c.expr.isEmpty()) c.expr = sel.items.get(i).expr;
            }
        } else if (target.columns.isEmpty()) {
            for (Item it : sel.items) {
                if (it.star) continue;
                target.addCol(it.out);
                Model.Column c = target.columns.get(it.out.toUpperCase());
                if (c != null) c.expr = it.expr;
            }
        }

        // 表级关系
        for (String src : sel.sources) {
            Model.Relation rel = new Model.Relation();
            rel.from = src;
            rel.to = target.display;
            rel.type = "DATA";
            rel.label = sourceKind;
            rel.sourceKind = sourceKind;
            rel.statement = text;
            if (ds.table(src) == null) { rel.unresolvedFrom = true; ds.unresolvedRefs++; }
            ds.addRelation(rel);
        }
        for (Ref p : sel.predicates) {
            if (p.table == null) continue;
            p.table = ds.canonical(p.table);
            Model.Relation rel = new Model.Relation();
            rel.from = p.table;
            rel.to = target.display;
            rel.type = p.role;
            rel.label = p.role.equals("JOIN") ? "关联条件" : "筛选条件";
            rel.sourceKind = sourceKind;
            rel.statement = text;
            if (ds.table(p.table) == null) rel.unresolvedFrom = true;
            ds.addRelation(rel);

            Model.Predicate pred = new Model.Predicate();
            pred.table = p.table;
            pred.column = p.column;
            pred.role = p.role;
            pred.target = target.display;
            pred.expr = p.expr;
            pred.statement = text;
            ds.addPredicate(pred);
        }

        // 字段级关系
        for (int i = 0; i < sel.items.size(); i++) {
            Item it = sel.items.get(i);
            List<String> outCols = new ArrayList<>();
            if (it.star) {
                for (String tn : starTables(sel, it)) {
                    List<Item> derivedItems = derivedItemsOf(sel, tn);
                    if (derivedItems != null) {
                        for (Item di : derivedItems) {
                            if (target.col(di.out) == null) {
                                Model.Column nc = target.addCol(di.out);
                                nc.expr = di.expr;
                                nc.virtual = true;
                            }
                            for (Ref r : di.refs) {
                                for (Ref er : expandDerived(sel, r, 0)) {
                                    addColEdge(er.table, er.column, target.display, di.out,
                                            "DATA", di.expr, sourceKind);
                                }
                            }
                        }
                        continue;
                    }
                    Model.Table tab = ds.table(tn);
                    if (tab == null) continue;
                    for (Model.Column c : tab.columns.values()) {
                        addColEdge(tab.display, c.name, target.display, c.name, "DATA", c.name, sourceKind);
                        if (target.col(c.name) == null) {
                            Model.Column nc = target.addCol(c.name);
                            nc.expr = c.name;
                            nc.virtual = true;
                        }
                    }
                }
                continue;
            }
            String outCol = null;
            if (targetCols != null && i < targetCols.size()) outCol = targetCols.get(i);
            else if (!target.columns.isEmpty() && target.columns.size() > i) {
                outCol = new ArrayList<>(target.columns.values()).get(i).name;
            } else outCol = it.out;

            for (Ref r : it.refs) {
                if (r.table == null || !r.role.equals("DATA")) continue;
                List<Ref> expanded = expandDerived(sel, r, 0);
                for (Ref er : expanded) {
                    addColEdge(er.table, er.column, target.display, outCol, "DATA", it.expr, sourceKind);
                }
            }
        }
    }

    /** 把 CTE / 派生表引用 alias.col 展开为其输出项的真实来源引用（递归防环）。 */
    private List<Ref> expandDerived(Sel sel, Ref r, int depth) {
        return expandDerived(sel, r, depth, new java.util.HashSet<>());
    }

    private List<Ref> expandDerived(Sel sel, Ref r, int depth, java.util.Set<String> visited) {
        List<Ref> out = new ArrayList<>();
        if (r.table == null) { out.add(r); return out; }
        List<Item> items = sel.derived.get(r.table.toUpperCase());
        if (items == null) items = sel.derived.get(Sql.shortName(r.table).toUpperCase());
        if (items == null) { out.add(r); return out; }
        // 递归 CTE 自引用环：锚点引用已在上一层纳入，自引用本身不再产生边
        if (depth > 8 || !visited.add(r.table.toUpperCase() + "#" + r.column.toUpperCase())) return out;
        for (Item it : items) {
            if (it.out != null && it.out.equalsIgnoreCase(r.column)) {
                for (Ref sub : it.refs) out.addAll(expandDerived(sel, sub, depth + 1, visited));
                return out;
            }
        }
        // 输出项中找不到该列：不编造边
        return out;
    }

    private void addColEdge(String fromTable, String fromCol, String toTable, String toCol,
                            String type, String expr, String sourceKind) {
        fromTable = ds.canonical(fromTable);
        toTable = ds.canonical(toTable);
        if (fromCol == null || fromCol.isEmpty() || toCol == null || toCol.isEmpty()) return;
        Model.ColumnRelation cr = new Model.ColumnRelation();
        cr.fromTable = fromTable;
        cr.fromColumn = fromCol;
        cr.toTable = toTable;
        cr.toColumn = toCol;
        cr.type = type;
        cr.expr = expr;
        cr.sourceKind = sourceKind;
        ds.addColumnRelation(cr);
    }
}
