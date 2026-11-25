package com.lineage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** SQL 词法、语句切分与关键字集合。只做 DB2 DDL/查询所需的轻量解析。 */
public final class Sql {

    public enum Type { WORD, QIDENT, STRING, NUMBER, PUNCT }

    public static final class Token {
        public final String raw;
        public final String up;
        public final Type type;
        public final int start;
        public final int end;

        Token(String raw, String up, Type type, int start, int end) {
            this.raw = raw;
            this.up = up;
            this.type = type;
            this.start = start;
            this.end = end;
        }

        public boolean isIdent() { return type == Type.WORD || type == Type.QIDENT; }

        public boolean isWord(String w) { return type == Type.WORD && up.equals(w); }

        public boolean isPunct(String p) { return (type == Type.PUNCT) && raw.equals(p); }

        public String display() { return type == Type.QIDENT ? "\"" + up + "\"" : raw; }
    }

    public static final Set<String> KEYWORDS = new HashSet<>(Arrays.asList(
            "SELECT", "FROM", "WHERE", "JOIN", "INNER", "LEFT", "RIGHT", "FULL", "OUTER", "CROSS", "ON", "USING",
            "GROUP", "BY", "ORDER", "HAVING", "UNION", "EXCEPT", "INTERSECT", "ALL", "ANY", "AS", "AND", "OR", "NOT",
            "NULL", "IS", "IN", "EXISTS", "BETWEEN", "LIKE", "CASE", "WHEN", "THEN", "ELSE", "END", "CAST", "DISTINCT",
            "FETCH", "FIRST", "NEXT", "ROWS", "ROW", "ONLY", "OFFSET", "LIMIT", "OVER", "PARTITION", "VALUES", "INSERT",
            "INTO", "CREATE", "TABLE", "VIEW", "ALTER", "ADD", "CONSTRAINT", "PRIMARY", "KEY", "FOREIGN", "REFERENCES",
            "UNIQUE", "CHECK", "DEFAULT", "COMMENT", "INDEX", "FOR", "CURRENT", "DATE", "TIMESTAMP", "DECIMAL", "VARCHAR",
            "CHAR", "INTEGER", "BIGINT", "SMALLINT", "DOUBLE", "REAL", "BLOB", "CLOB", "XML", "GRAPHIC", "VARGRAPHIC",
            "ROWID", "GENERATED", "ALWAYS", "IDENTITY", "ORGANIZE", "DATA", "INITIALLY", "DEFERRED", "REFRESH",
            "MATERIALIZED", "QUERY", "TEMPORARY", "GLOBAL", "LOCAL", "REPLACE", "SQL", "SECURITY", "DEFINER", "INVOKER",
            "RETURN", "BEGIN", "ATOMIC", "LANGUAGE", "SPECIFIC", "EXTERNAL", "NAME", "PARAMETER", "STYLE",
            "DETERMINISTIC", "CALLED", "DYNAMIC", "RESULT", "SETS", "CASCADED", "CHECK", "OPTION", "WITH", "RECURSIVE",
            "IF", "THEN", "LOOP", "WHILE", "DO", "DECLARE", "CURSOR", "HANDLER", "CONTINUE", "EXIT", "UNDO", "SIGNAL",
            "RESIGNAL", "SQLEXCEPTION", "SQLWARNING", "NOT", "FOUND", "START", "ATOMIC", "COMMIT", "ROLLBACK", "FETCH",
            "CLOSE", "OPEN", "RETURN", "RETURNS", "WITHOUT", "FENCED", "MODIFIES", "READS", "CONTAINS", "RESULT",
            "TRUNCATE", "LOCK", "MODE", "EXCLUSIVE", "SHARE", "OF", "NOT", "NULLS", "LAST", "DESC", "ASC", "QUALIFY",
            "MERGE", "MATCHED", "UPDATE", "DELETE", "SET", "USING", "GRANT", "REVOKE", "TO", "PUBLIC", "AUDIT", "NOAUDIT",
            "ORGANIZATION", "BUFFERPOOL", "PAGESIZE", "EXTENTSIZE", "COMPRESS", "VOLATILE", "CARDINALITY", "STATISTICS",
            "REORG", "RUNSTATS", "LOAD", "IMPORT", "EXPORT", "CONNECT", "RESET", "RELEASE", "PREP", "BIND", "REBIND",
            "FREE", "TYPE", "STRUCTURE", "ARRAY", "ROW", "LONG", "VARG", "SYSIBM", "SYSFUN", "SYSPROC", "NULLIF",
            "COALESCE", "SUBSTR", "TRIM", "ROUND", "CURRENT_DATE", "CURRENT_TIMESTAMP", "CURRENT_TIME", "DAYS",
            "MONTHS", "YEARS", "HOURS", "MINUTES", "SECONDS", "MICROSECOND", "CHARACTER_LENGTH", "LENGTH", "POSSTR",
            "LOCATE", "UPPER", "LOWER", "CONCAT", "RTRIM", "LTRIM", "ABS", "MOD", "FLOOR", "CEIL", "MIN", "MAX", "SUM",
            "AVG", "COUNT", "ROW_NUMBER", "RANK", "DENSE_RANK", "NTILE", "LAG", "LEAD", "FIRST_VALUE", "LAST_VALUE",
            "STDDEV", "VARIANCE", "DECODE", "IFNULL", "NVL", "GREATEST", "LEAST", "VALUE", "TIMESTAMPDIFF", "YEAR",
            "MONTH", "DAY", "HOUR", "MINUTE", "SECOND", "VARCHAR_FORMAT", "TO_CHAR", "TO_DATE", "TRUNC", "SIGN",
            "ASCII", "CHR", "REPLACE", "TRANSLATE", "LPAD", "RPAD", "OVERLAY", "SPACE", "REPEAT", "HEX", "BITAND",
            "BITOR", "BITXOR", "BITNOT", "BIGINT", "BINARY", "VARBINARY", "BOOLEAN", "ENUM", "INTERVAL", "NULLS"
    ));

    /** 判断某个词是否是"列名后可能出现的约束起始符"。 */
    public static boolean isConstraintStart(String up) {
        switch (up) {
            case "NOT": case "NULL": case "PRIMARY": case "UNIQUE": case "DEFAULT": case "GENERATED":
            case "REFERENCES": case "CHECK": case "CONSTRAINT": case "WITH": case "COMPRESS": case "INLINE":
            case "HIDDEN": case "IMPLICITLY": case "ORGANIZE": case "IN": case "LONG":
                return true;
            default:
                return false;
        }
    }

    public static List<Token> lex(String sql, int from, int to) {
        List<Token> out = new ArrayList<>();
        int i = from;
        while (i < to) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) { i++; continue; }
            if (c == '-' && i + 1 < to && sql.charAt(i + 1) == '-') {
                while (i < to && sql.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '/' && i + 1 < to && sql.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < to && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) i++;
                i = Math.min(to, i + 2);
                continue;
            }
            if (c == '\'') {
                int s = i;
                i++;
                StringBuilder sb = new StringBuilder("'");
                while (i < to) {
                    char d = sql.charAt(i);
                    if (d == '\'') {
                        if (i + 1 < to && sql.charAt(i + 1) == '\'') { sb.append("''"); i += 2; continue; }
                        i++;
                        break;
                    }
                    sb.append(d);
                    i++;
                }
                sb.append('\'');
                out.add(new Token(sb.toString(), sb.toString().toUpperCase(), Type.STRING, s, i));
                continue;
            }
            if (c == '"') {
                int s = i;
                i++;
                StringBuilder sb = new StringBuilder();
                while (i < to) {
                    char d = sql.charAt(i);
                    if (d == '"') {
                        if (i + 1 < to && sql.charAt(i + 1) == '"') { sb.append('"'); i += 2; continue; }
                        i++;
                        break;
                    }
                    sb.append(d);
                    i++;
                }
                out.add(new Token("\"" + sb + "\"", sb.toString(), Type.QIDENT, s, i));
                continue;
            }
            if (Character.isDigit(c)) {
                int s = i;
                while (i < to && (Character.isDigit(sql.charAt(i)) || sql.charAt(i) == '.')) i++;
                out.add(new Token(sql.substring(s, i), sql.substring(s, i), Type.NUMBER, s, i));
                continue;
            }
            if (Character.isLetter(c) || c == '_' || c == '#' || c == '@' || c == '$') {
                int s = i;
                while (i < to) {
                    char d = sql.charAt(i);
                    if (Character.isLetterOrDigit(d) || d == '_' || d == '#' || d == '@' || d == '$') i++;
                    else break;
                }
                String raw = sql.substring(s, i);
                out.add(new Token(raw, raw.toUpperCase(), Type.WORD, s, i));
                continue;
            }
            int s = i;
            i++;
            out.add(new Token(sql.substring(s, i), sql.substring(s, i), Type.PUNCT, s, i));
        }
        return out;
    }

    /** 按分号切分语句，忽略字符串/标识符/注释里的分号；存储过程 BEGIN...END 体内的分号不切分。 */
    public static List<int[]> splitStatements(String sql) {
        List<int[]> out = new ArrayList<>();
        int len = sql.length();
        int start = 0;
        boolean content = false;
        boolean proc = false;
        int block = 0;
        int headerWords = 0;
        for (int i = 0; i < len; i++) {
            char c = sql.charAt(i);
            if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                while (i < len && sql.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < len && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) i++;
                i = Math.min(len - 1, i + 1);
                continue;
            }
            if (c == '\'') {
                content = true;
                i++;
                while (i < len) {
                    if (sql.charAt(i) == '\'') {
                        if (i + 1 < len && sql.charAt(i + 1) == '\'') { i += 2; continue; }
                        break;
                    }
                    i++;
                }
                continue;
            }
            if (c == '"') {
                content = true;
                i++;
                while (i < len) {
                    if (sql.charAt(i) == '"') {
                        if (i + 1 < len && sql.charAt(i + 1) == '"') { i += 2; continue; }
                        break;
                    }
                    i++;
                }
                continue;
            }
            if (Character.isLetter(c)) {
                int s0 = i;
                while (i < len) {
                    char d = sql.charAt(i);
                    if (Character.isLetterOrDigit(d) || d == '_' || d == '#' || d == '@' || d == '$') i++;
                    else break;
                }
                String w = sql.substring(s0, i).toUpperCase();
                if (!content) { content = true; headerWords = 1; }
                else if (headerWords < 12) headerWords++;
                if (headerWords <= 12 && (w.equals("PROCEDURE") || w.equals("FUNCTION")
                        || w.equals("PROCEDURES") || w.equals("FUNCTIONS"))) {
                    proc = true;
                }
                if (proc) {
                    if (w.equals("BEGIN") || w.equals("CASE")) block++;
                    else if (w.equals("END")) block = Math.max(0, block - 1);
                }
                i--;
                continue;
            }
            if (!Character.isWhitespace(c)) content = true;
            if (c == ';' && content && (block == 0 || !proc)) {
                out.add(new int[]{start, i});
                start = i + 1;
                content = false;
                proc = false;
                block = 0;
                headerWords = 0;
            }
        }
        if (content && start < len) out.add(new int[]{start, len});
        return out;
    }

    public static String trimSql(String s, int from, int to) {
        while (from < to && Character.isWhitespace(s.charAt(from))) from++;
        while (to > from && Character.isWhitespace(s.charAt(to - 1))) to--;
        return s.substring(from, to);
    }

    /** 读取一个可能带 schema 前缀的对象名，返回 [displayName, nextIndex]，未识别返回 null。 */
    public static Object[] readName(List<Token> t, int i) {
        if (i >= t.size() || !t.get(i).isIdent()) return null;
        StringBuilder sb = new StringBuilder();
        if (t.get(i).type == Type.QIDENT) sb.append(t.get(i).up); else sb.append(t.get(i).raw);
        int j = i + 1;
        if (j + 1 < t.size() && t.get(j).isPunct(".") && t.get(j + 1).isIdent()) {
            sb.append('.');
            if (t.get(j + 1).type == Type.QIDENT) sb.append(t.get(j + 1).up); else sb.append(t.get(j + 1).raw);
            j += 2;
        }
        return new Object[]{sb.toString(), j};
    }

    public static String normalizeKey(String fullName) {
        return fullName == null ? "" : fullName.trim().toUpperCase();
    }

    public static String shortName(String fullName) {
        int p = fullName.lastIndexOf('.');
        return p >= 0 ? fullName.substring(p + 1) : fullName;
    }

    public static String schemaName(String fullName) {
        int p = fullName.lastIndexOf('.');
        return p > 0 ? fullName.substring(0, p) : "";
    }

    /** 在 tokens 上计算每个 token 的括号深度（该 token 之前所处的深度）。 */
    public static int[] depths(List<Token> t) {
        int[] d = new int[t.size()];
        int depth = 0;
        for (int i = 0; i < t.size(); i++) {
            Token tk = t.get(i);
            if (tk.isPunct(")")) depth = Math.max(0, depth - 1);
            d[i] = depth;
            if (tk.isPunct("(")) depth++;
        }
        return d;
    }

    public static int findMatch(List<Token> t, int openIdx) {
        int depth = 0;
        for (int i = openIdx; i < t.size(); i++) {
            if (t.get(i).isPunct("(")) depth++;
            else if (t.get(i).isPunct(")")) {
                depth--;
                if (depth == 0) return i;
            }
        }
        return t.size() - 1;
    }

    public static String raw(List<Token> t, int from, int to) {
        if (from >= to) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < to; i++) {
            Token tk = t.get(i);
            String v = tk.raw;
            if (sb.length() > 0 && needSpace(sb.charAt(sb.length() - 1), v.charAt(0))) sb.append(' ');
            sb.append(v);
        }
        return sb.toString();
    }

    private static boolean needSpace(char a, char b) {
        if (a == '(' || a == '.' || a == ')' || b == ')' || b == ',' || b == '.') return false;
        return !(a == ',' );
    }
}
