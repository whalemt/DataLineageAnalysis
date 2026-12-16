package com.lineage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 解析结果模型。 */
public final class Model {

    public static final class Column {
        public String name;
        public String key;
        public String type = "";
        public boolean nullable = true;
        public boolean pk = false;
        public String comment = "";
        public String expr = "";
        public boolean virtual = false;

        public Column(String name) {
            this.name = name;
            this.key = name.toUpperCase();
        }
    }

    public static final class Table {
        public String display;
        public String key;
        public String schema;
        public String name;
        public String type = "TABLE";      // TABLE / VIEW / MQT / PROCEDURE / EXTERNAL
        public String comment = "";
        public String sql = "";
        public int statementIndex = -1;
        public Map<String, Column> columns = new LinkedHashMap<>();
        public List<String> pk = new ArrayList<>();

        public Table(String display) {
            this.display = display;
            this.key = Sql.normalizeKey(display);
            this.schema = Sql.schemaName(display);
            this.name = Sql.shortName(display);
        }

        public Column col(String name) {
            if (name == null) return null;
            return columns.get(name.toUpperCase());
        }

        public Column addCol(String name) {
            String k = name.toUpperCase();
            Column c = columns.get(k);
            if (c == null) {
                c = new Column(name);
                columns.put(k, c);
            }
            return c;
        }
    }

    /** 表级血缘边。 */
    public static final class Relation {
        public String from;
        public String to;
        public String type;      // DATA / JOIN / FILTER / MAPPING / VALUE_CONTROL / LOOKUP / CALL
        public String label = "";
        public String statement = "";
        public String sourceKind = "";   // VIEW / FK / INSERT / MQT
        public boolean unresolvedFrom = false;

        public String key() { return from + "|" + to + "|" + type; }
    }

    /** 字段级血缘边。 */
    public static final class ColumnRelation {
        public String fromTable;
        public String fromColumn;
        public String toTable;
        public String toColumn;
        public String type = "DATA";
        public String expr = "";
        public String statement = "";
        public String sourceKind = "";

        public String key() {
            return fromTable + "#" + fromColumn + "|" + toTable + "#" + toColumn + "|" + type;
        }
    }

    /** 筛选 / 关联条件引用（用于字段明细和证据展示）。 */
    public static final class Predicate {
        public String table;
        public String column;
        public String role;       // FILTER / JOIN
        public String target;
        public String expr = "";
        public String statement = "";
    }

    public static final class Dataset {
        public String id;
        public String fileName;
        public long size;
        public String encoding = "UTF-8";
        public long createdAt = System.currentTimeMillis();
        public long parseMs;
        public int statementCount;
        /** 未解析（跳过）语句数：MERGE/UPDATE/DELETE/触发器等当前不支持的语句，让盲区在报告中可见。 */
        public int skippedStatements;
        /** 跳过语句按类型计数，如 CREATE INDEX、GRANT。 */
        public Map<String, Integer> skippedByType = new LinkedHashMap<>();
        /** 动态 SQL 语句数（EXECUTE IMMEDIATE / PREPARE / 动态游标）。 */
        public int dynamicSqlStatements;
        /** 动态 SQL 中字符串可静态还原并完整解析内层 SQL 的数量。 */
        public int dynamicSqlResolved;
        /** 动态 SQL 中含变量拼接、只能从字面量片段部分提取表级血缘的数量。 */
        public int dynamicSqlPartial;
        /** 动态 SQL 中无法识别任何表、血缘未纳入的数量（可见性统计，不静默丢弃）。 */
        public int dynamicSqlUnresolved;
        public Map<String, Table> objects = new LinkedHashMap<>();
        public Map<String, List<Table>> byShortName = new LinkedHashMap<>();
        public List<Relation> relations = new ArrayList<>();
        public Map<String, Relation> relationIndex = new LinkedHashMap<>();
        public List<ColumnRelation> columnRelations = new ArrayList<>();
        public Map<String, ColumnRelation> columnRelationIndex = new LinkedHashMap<>();
        public List<String> warnings = new ArrayList<>();
        public int indexStatements;
        public int alterStatements;
        public int viewStatements;
        public int unresolvedRefs;
        public List<Predicate> predicates = new ArrayList<>();
        public Map<String, List<Predicate>> predicateIndex = new LinkedHashMap<>();

        public void addSkipped(String type) {
            skippedStatements++;
            Integer n = skippedByType.get(type);
            skippedByType.put(type, n == null ? 1 : n + 1);
        }

        public void addPredicate(Predicate p) {
            for (Predicate e : predicates) {
                if (eq(e.table, p.table) && eq(e.column, p.column) && eq(e.role, p.role)
                        && eq(e.target, p.target) && eq(e.expr, p.expr)) return;
            }
            predicates.add(p);
            List<Predicate> list = predicateIndex.computeIfAbsent(
                    (p.table == null ? "" : p.table.toUpperCase()), k -> new ArrayList<>());
            list.add(p);
        }

        private static boolean eq(String a, String b) {
            return a == null ? b == null : a.equals(b);
        }

        public Table table(String name) {
            if (name == null) return null;
            Table t = objects.get(Sql.normalizeKey(name));
            if (t != null) return t;
            List<Table> cands = byShortName.get(Sql.shortName(name).toUpperCase());
            if (cands != null && cands.size() == 1) return cands.get(0);
            return null;
        }

        public void register(Table t) {
            Table old = objects.get(t.key);
            if (old != null) {
                // 合并：保留已有列与注释
                for (Column c : t.columns.values()) {
                    if (!old.columns.containsKey(c.key)) old.columns.put(c.key, c);
                }
                if (!t.sql.isEmpty()) old.sql = t.sql;
                if (!t.comment.isEmpty()) old.comment = t.comment;
                if (t.type != null && !t.type.isEmpty()) old.type = t.type;
                return;
            }
            objects.put(t.key, t);
            byShortName.computeIfAbsent(t.name.toUpperCase(), k -> new ArrayList<>()).add(t);
        }

        public void addRelation(Relation r) {
            String k = r.key();
            Relation old = relationIndex.get(k);
            if (old != null) {
                if (old.statement.isEmpty()) old.statement = r.statement;
                return;
            }
            relationIndex.put(k, r);
            relations.add(r);
        }

        public void addColumnRelation(ColumnRelation r) {
            if (r.fromTable == null || r.toTable == null || r.fromColumn == null || r.toColumn == null) return;
            String k = r.key();
            ColumnRelation old = columnRelationIndex.get(k);
            if (old != null) {
                if (old.expr.isEmpty()) old.expr = r.expr;
                return;
            }
            columnRelationIndex.put(k, r);
            columnRelations.add(r);
        }
    }
}
