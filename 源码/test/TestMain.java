import com.lineage.*;

import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * 零依赖断言式回归测试（CI 与本地共用）。
 * 用法：java -cp out/classes:out/test-classes TestMain <sample.db2look.sql 路径>
 * 全部通过退出码 0，任一断言失败退出码 1。
 */
public class TestMain {

    private static int passed = 0;
    private static int failed = 0;

    private static void check(String name, boolean cond) {
        if (cond) {
            passed++;
            System.out.println("PASS " + name);
        } else {
            failed++;
            System.out.println("FAIL " + name);
        }
    }

    private static void checkEq(String name, long expected, long actual) {
        check(name + " (expected=" + expected + ", actual=" + actual + ")", expected == actual);
    }

    public static void main(String[] args) throws Exception {
        testSampleGolden(args[0]);
        testSkippedStatements();
        testDynamicSql();
        testDmlAndCte();
        testBatch2();
        testBatch3();
        testExportEscaping();
        testEncodingDetect();
        testDatasetStoreLru();
        System.out.println("----");
        System.out.println("passed=" + passed + " failed=" + failed);
        if (failed > 0) System.exit(1);
    }

    /** sample 黄金值：与 README 宣称一致，防解析口径回归。 */
    private static void testSampleGolden(String samplePath) throws Exception {
        String sql = new String(Files.readAllBytes(Paths.get(samplePath)), "UTF-8");
        Model.Dataset ds = new Model.Dataset();
        ds.id = "test";
        ds.fileName = "sample.db2look.sql";
        new Db2LookParser(sql, ds).parse();
        LineageService.Stats s = LineageService.stats(ds);
        checkEq("sample statements", 79, ds.statementCount);
        checkEq("sample skipped", 0, ds.skippedStatements);
        checkEq("sample objects", 32, s.objects);
        checkEq("sample tables", 13, s.tables);
        checkEq("sample views", 11, s.views);
        checkEq("sample mqts", 5, s.mqts);
        checkEq("sample procedures", 3, s.procedures);
        checkEq("sample columns", 218, s.columns);
        checkEq("sample tableEdges", 56, s.tableEdges);
        checkEq("sample fieldEdges", 137, s.fieldEdges);
        checkEq("sample unresolved", 0, ds.unresolvedRefs);
        check("sample warnings empty", ds.warnings.isEmpty());
        check("sample coverage 52.29 (actual=" + s.coverage + ")",
                Math.abs(s.coverage - 52.29) < 0.01);
    }

    /** 仍不支持的语句（索引/授权）必须计入跳过统计；别名已映射，MERGE/UPDATE/DELETE/触发器已解析血缘。 */
    private static void testSkippedStatements() {
        String sql =
                "CREATE TABLE S.A (ID INTEGER, AMT DECIMAL(10,2));\n"
                + "CREATE TABLE S.B (ID INTEGER, AMT DECIMAL(10,2));\n"
                + "MERGE INTO S.B AS T USING S.A AS X ON T.ID = X.ID "
                + "WHEN MATCHED THEN UPDATE SET T.AMT = X.AMT "
                + "WHEN NOT MATCHED THEN INSERT (ID, AMT) VALUES (X.ID, X.AMT);\n"
                + "UPDATE S.B SET AMT = (SELECT MAX(AMT) FROM S.A);\n"
                + "DELETE FROM S.B WHERE EXISTS (SELECT 1 FROM S.A WHERE S.A.ID = S.B.ID);\n"
                + "CREATE TRIGGER S.TRG AFTER INSERT ON S.A REFERENCING NEW AS N "
                + "FOR EACH ROW INSERT INTO S.B VALUES (N.ID, 0);\n"
                + "CREATE INDEX S.IDX_A ON S.A (ID);\n"
                + "CREATE ALIAS S.A_ALIAS FOR S.A;\n"
                + "GRANT SELECT ON S.A TO PUBLIC;\n";
        Model.Dataset ds = new Model.Dataset();
        ds.id = "skipped";
        new Db2LookParser(sql, ds).parse();
        checkEq("skipped total", 2, ds.skippedStatements);
        checkEq("skipped CREATE INDEX", 1, count(ds, "CREATE INDEX"));
        checkEq("alias not skipped", 0, count(ds, "CREATE ALIAS"));
        checkEq("skipped GRANT", 1, count(ds, "GRANT"));
        check("merge lineage parsed", hasRel(ds, "S.A", "S.B", "MERGE"));
        check("update scalar subquery lineage", hasCol(ds, "S.A", "AMT", "S.B", "AMT"));
        check("trigger lineage parsed", hasRel(ds, "S.A", "S.TRG", "TRIGGER")
                && hasCol(ds, "S.A", "ID", "S.B", "ID"));
        String json = LineageService.datasetJson(ds, false);
        check("datasetJson exposes skipped", json.contains("\"skippedStatements\":2")
                && json.contains("\"GRANT\":1"));
    }

    private static boolean hasRel(Model.Dataset ds, String from, String to, String kind) {
        for (Model.Relation r : ds.relations) {
            if (r.from.equalsIgnoreCase(from) && r.to.equalsIgnoreCase(to)
                    && (kind == null || kind.equals(r.sourceKind))) return true;
        }
        return false;
    }

    private static boolean hasCol(Model.Dataset ds, String ft, String fc, String tt, String tc) {
        for (Model.ColumnRelation r : ds.columnRelations) {
            if (r.fromTable.equalsIgnoreCase(ft) && r.fromColumn.equalsIgnoreCase(fc)
                    && r.toTable.equalsIgnoreCase(tt) && r.toColumn.equalsIgnoreCase(tc)) return true;
        }
        return false;
    }

    /** 动态 SQL：字面量还原、变量跟踪、常量拼接、变量拼接部分提取、未知表名未解析、游标、动态 DDL。 */
    private static void testDynamicSql() throws Exception {
        String sql = new String(Files.readAllBytes(Paths.get("../sample-dynamic.sql")), "UTF-8");
        Model.Dataset ds = new Model.Dataset();
        ds.id = "dynamic";
        new Db2LookParser(sql, ds).parse();
        checkEq("dynamic statements", 7, ds.dynamicSqlStatements);
        checkEq("dynamic resolved", 5, ds.dynamicSqlResolved);
        checkEq("dynamic partial", 1, ds.dynamicSqlPartial);
        checkEq("dynamic unresolved", 1, ds.dynamicSqlUnresolved);
        check("dynamic insert lineage", hasRel(ds, "DYN.SRC_ORDER", "DYN.DST_ORDER", "DYNAMIC_SQL")
                && hasCol(ds, "DYN.SRC_ORDER", "AMT", "DYN.DST_ORDER", "AMT"));
        check("dynamic partial lineage", hasRel(ds, "DYN.SRC_ORDER", "DYN.DST_SUMMARY", "DYNAMIC_SQL_PARTIAL"));
        check("dynamic cursor reads", hasRel(ds, "DYN.SRC_ORDER", "DYN.SP_DYN_CURSOR", "DYNAMIC_SQL"));
        check("dynamic ddl lineage", hasRel(ds, "DYN.SRC_ORDER", "DYN.DST_SNAPSHOT", "DYNAMIC_SQL")
                && hasCol(ds, "DYN.SRC_ORDER", "AMT", "DYN.DST_SNAPSHOT", "AMT"));
        check("procedure static dml", hasCol(ds, "DYN.SRC_ORDER", "STATUS", "DYN.DST_ORDER", "STATUS"));
        check("trigger values lineage", hasRel(ds, "DYN.SRC_ORDER", "DYN.AUDIT_LOG", "TRIGGER")
                && hasCol(ds, "DYN.SRC_ORDER", "ORDER_ID", "DYN.AUDIT_LOG", "ORDER_ID"));
        String json = LineageService.datasetJson(ds, false);
        check("datasetJson exposes dynamic", json.contains("\"dynamicSqlStatements\":7")
                && json.contains("\"dynamicSqlUnresolved\":1"));
    }

    /** CTE/派生表列展开、歧义列不造假边、标量子查询真实引用。 */
    private static void testDmlAndCte() {
        String sql =
                "CREATE TABLE S.A (ID INTEGER, AMT DECIMAL(10,2));\n"
                + "CREATE TABLE S.B (ID INTEGER, AMT DECIMAL(10,2));\n"
                + "CREATE VIEW S.V_CTE AS WITH agg AS (SELECT ID, SUM(AMT) AS total FROM S.A GROUP BY ID) "
                + "SELECT ID, total AS TOTAL FROM agg;\n"
                + "CREATE VIEW S.V_DER AS SELECT d.ID, d.total AS TOTAL FROM "
                + "(SELECT ID, SUM(AMT) AS total FROM S.A GROUP BY ID) d;\n"
                + "CREATE VIEW S.V_AMB AS SELECT AMT FROM S.A JOIN S.B ON S.A.ID = S.B.ID;\n"
                + "CREATE VIEW S.V_SCALAR AS SELECT A.ID, (SELECT MAX(B.AMT) FROM S.B B WHERE B.ID = A.ID) AS MAX_AMT FROM S.A A;\n";
        Model.Dataset ds = new Model.Dataset();
        ds.id = "cte";
        new Db2LookParser(sql, ds).parse();
        check("cte column expanded", hasCol(ds, "S.A", "AMT", "S.V_CTE", "TOTAL"));
        check("derived column expanded", hasCol(ds, "S.A", "AMT", "S.V_DER", "TOTAL"));
        check("ambiguous column no false edge", !hasCol(ds, "S.A", "AMT", "S.V_AMB", "AMT")
                && !hasCol(ds, "S.B", "AMT", "S.V_AMB", "AMT"));
        check("scalar subquery real ref", hasCol(ds, "S.B", "AMT", "S.V_SCALAR", "MAX_AMT"));
    }

    /** 第二批：显式列名 CTAS、CREATE TABLE LIKE、ALTER ADD COLUMN（探针 probe.sql 前五条 + 多 ADD）。 */
    private static void testBatch2() {
        String sql =
                "CREATE TABLE SRC.EMP (ID INTEGER NOT NULL, NAME VARCHAR(50), MGR_ID INTEGER, SAL DECIMAL(10,2));\n"
                + "CREATE TABLE TGT.EMP_LIKE LIKE SRC.EMP;\n"
                + "CREATE TABLE TGT.EMP_CTAS (EMP_ID, EMP_NAME) AS (SELECT ID, NAME FROM SRC.EMP) WITH DATA;\n"
                + "ALTER TABLE SRC.EMP ADD COLUMN EMAIL VARCHAR(100);\n"
                + "CREATE VIEW TGT.V_EMP AS SELECT ID, EMAIL FROM SRC.EMP;\n"
                + "ALTER TABLE SRC.EMP ADD COLUMN PHONE VARCHAR(20) NOT NULL, ADD ADDR VARCHAR(200);\n";
        Model.Dataset ds = new Model.Dataset();
        ds.id = "batch2";
        new Db2LookParser(sql, ds).parse();

        Model.Table like = ds.table("TGT.EMP_LIKE");
        check("like table exists", like != null);
        checkEq("like copies 4 columns", 4, like == null ? -1 : like.columns.size());
        check("like column types copied", like != null && like.col("NAME") != null
                && like.col("NAME").type.contains("VARCHAR"));
        check("like table edge", hasRel(ds, "SRC.EMP", "TGT.EMP_LIKE", "LIKE"));
        check("like column edges", hasCol(ds, "SRC.EMP", "ID", "TGT.EMP_LIKE", "ID")
                && hasCol(ds, "SRC.EMP", "SAL", "TGT.EMP_LIKE", "SAL"));

        Model.Table ctas = ds.table("TGT.EMP_CTAS");
        checkEq("explicit ctas 2 columns", 2, ctas == null ? -1 : ctas.columns.size());
        check("explicit ctas renamed columns", ctas != null && ctas.col("EMP_ID") != null
                && ctas.col("EMP_NAME") != null);
        check("explicit ctas field edges", hasCol(ds, "SRC.EMP", "ID", "TGT.EMP_CTAS", "EMP_ID")
                && hasCol(ds, "SRC.EMP", "NAME", "TGT.EMP_CTAS", "EMP_NAME"));
        check("explicit ctas table edge", hasRel(ds, "SRC.EMP", "TGT.EMP_CTAS", null));

        Model.Table emp = ds.table("SRC.EMP");
        check("alter add column exists", emp != null && emp.col("EMAIL") != null
                && emp.col("EMAIL").type.contains("VARCHAR"));
        check("view sees added column", hasCol(ds, "SRC.EMP", "EMAIL", "TGT.V_EMP", "EMAIL")
                && hasCol(ds, "SRC.EMP", "ID", "TGT.V_EMP", "ID"));
        check("alter multiple add", emp != null && emp.col("PHONE") != null && emp.col("ADDR") != null
                && !emp.col("PHONE").nullable);

        // LIKE 源表未定义：登记目标表与边、标未解析，不编造列
        Model.Dataset ds2 = new Model.Dataset();
        ds2.id = "batch2-like-unresolved";
        new Db2LookParser("CREATE TABLE TGT.ORPHAN LIKE NOPE.MISSING;", ds2).parse();
        Model.Table orphan = ds2.table("TGT.ORPHAN");
        check("like unresolved source placeholder", orphan != null && orphan.columns.isEmpty()
                && hasRel(ds2, "NOPE.MISSING", "TGT.ORPHAN", "LIKE") && ds2.unresolvedRefs >= 1);
    }


    /** 第三批：两遍回填、递归 CTE、别名/序列、ALTER DROP/RENAME、INSERT 无 INTO、OR REPLACE、截断显式化。 */
    private static void testBatch3() {
        // 1. 两遍回填：星号视图/普通视图/前向 FK/LIKE 源表都在基表定义之前
        String fwd =
                "CREATE VIEW S.V_STAR AS SELECT * FROM S.LATE;\n"
                + "CREATE VIEW S.V_FWD AS SELECT ID, NAME FROM S.LATE;\n"
                + "CREATE TABLE S.CHILD (ID INTEGER, LATE_ID INTEGER, "
                + "CONSTRAINT FK1 FOREIGN KEY (LATE_ID) REFERENCES S.LATE (ID));\n"
                + "CREATE TABLE S.LIKE_LATE LIKE S.LATE;\n"
                + "CREATE TABLE S.LATE (ID INTEGER, NAME VARCHAR(50));\n";
        Model.Dataset ds = new Model.Dataset();
        ds.id = "batch3-fwd";
        new Db2LookParser(fwd, ds).parse();
        Model.Table vStar = ds.table("S.V_STAR");
        checkEq("fwd star view columns", 2, vStar == null ? -1 : vStar.columns.size());
        check("fwd star field edges", hasCol(ds, "S.LATE", "ID", "S.V_STAR", "ID")
                && hasCol(ds, "S.LATE", "NAME", "S.V_STAR", "NAME"));
        check("fwd view field edges", hasCol(ds, "S.LATE", "ID", "S.V_FWD", "ID")
                && hasCol(ds, "S.LATE", "NAME", "S.V_FWD", "NAME"));
        check("fwd fk edge", hasRel(ds, "S.LATE", "S.CHILD", "FK")
                && hasCol(ds, "S.LATE", "ID", "S.CHILD", "LATE_ID"));
        Model.Table likeLate = ds.table("S.LIKE_LATE");
        checkEq("fwd like columns", 2, likeLate == null ? -1 : likeLate.columns.size());
        check("fwd like edges", hasRel(ds, "S.LATE", "S.LIKE_LATE", "LIKE")
                && hasCol(ds, "S.LATE", "NAME", "S.LIKE_LATE", "NAME"));
        checkEq("fwd unresolved zero", 0, ds.unresolvedRefs);

        // 2. 递归 CTE：锚点登记后解析递归分支，自引用不产生假边
        String rec =
                "CREATE TABLE SRC.EMP (ID INTEGER, NAME VARCHAR(50), MGR_ID INTEGER);\n"
                + "CREATE VIEW TGT.V_ORG AS WITH RECURSIVE ORG (ID, NAME, LVL) AS "
                + "(SELECT ID, NAME, 1 FROM SRC.EMP WHERE MGR_ID IS NULL "
                + "UNION ALL SELECT E.ID, E.NAME, O.LVL + 1 FROM SRC.EMP E JOIN ORG O ON E.MGR_ID = O.ID) "
                + "SELECT ID, NAME, LVL FROM ORG;\n";
        Model.Dataset ds2 = new Model.Dataset();
        ds2.id = "batch3-rec";
        new Db2LookParser(rec, ds2).parse();
        Model.Table vOrg = ds2.table("TGT.V_ORG");
        checkEq("recursive cte columns", 3, vOrg == null ? -1 : vOrg.columns.size());
        check("recursive cte id/name edges", hasCol(ds2, "SRC.EMP", "ID", "TGT.V_ORG", "ID")
                && hasCol(ds2, "SRC.EMP", "NAME", "TGT.V_ORG", "NAME"));
        check("recursive cte table edge", hasRel(ds2, "SRC.EMP", "TGT.V_ORG", null));
        boolean selfEdge = false;
        for (Model.Relation r : ds2.relations) if (r.from.equalsIgnoreCase("ORG")) selfEdge = true;
        for (Model.ColumnRelation cr : ds2.columnRelations) if (cr.fromTable.equalsIgnoreCase("ORG")) selfEdge = true;
        check("recursive cte no self edge", !selfEdge);

        // 3. 别名映射（链式 + 前向定义）与序列假边
        String alias =
                "CREATE TABLE S.A (ID INTEGER, AMT DECIMAL(10,2));\n"
                + "CREATE ALIAS S.A_ALIAS FOR S.A;\n"
                + "CREATE VIEW S.V_AL AS SELECT ID, AMT FROM S.A_ALIAS;\n"
                + "CREATE VIEW S.V_AL2 AS SELECT ID FROM S.A_ALIAS2;\n"
                + "CREATE ALIAS S.A_ALIAS2 FOR S.A_ALIAS;\n"
                + "CREATE SEQUENCE S.SEQ1;\n"
                + "CREATE TABLE S.B (ID INTEGER, AMT DECIMAL(10,2));\n"
                + "INSERT INTO S.B SELECT NEXT VALUE FOR S.SEQ1, AMT FROM S.A;\n";
        Model.Dataset ds3 = new Model.Dataset();
        ds3.id = "batch3-alias";
        new Db2LookParser(alias, ds3).parse();
        check("alias resolves to base", hasCol(ds3, "S.A", "ID", "S.V_AL", "ID")
                && hasCol(ds3, "S.A", "AMT", "S.V_AL", "AMT"));
        check("alias chain forward resolves", hasCol(ds3, "S.A", "ID", "S.V_AL2", "ID"));
        boolean aliasNode = false;
        for (Model.Relation r : ds3.relations) {
            if (r.from.toUpperCase().contains("ALIAS") || r.from.equalsIgnoreCase("S.SEQ1")
                    || r.from.equalsIgnoreCase("S")) aliasNode = true;
        }
        for (Model.ColumnRelation cr : ds3.columnRelations) {
            if (cr.fromTable.toUpperCase().contains("ALIAS") || cr.fromColumn.equalsIgnoreCase("SEQ1")) aliasNode = true;
        }
        check("no alias/sequence false node", !aliasNode);
        check("sequence insert real edge kept", hasCol(ds3, "S.A", "AMT", "S.B", "AMT"));
        checkEq("alias/sequence not skipped", 0, ds3.skippedStatements);

        // 4. ALTER DROP/RENAME、INSERT 省略 INTO、OR REPLACE 清理旧列
        String misc =
                "CREATE TABLE S.T (ID INTEGER, OLD_COL VARCHAR(10), EXTRA INTEGER);\n"
                + "ALTER TABLE S.T RENAME COLUMN OLD_COL TO NEW_COL;\n"
                + "ALTER TABLE S.T DROP COLUMN EXTRA;\n"
                + "CREATE VIEW S.V_T AS SELECT ID, NEW_COL FROM S.T;\n"
                + "CREATE TABLE S.DST (ID INTEGER, NEW_COL VARCHAR(10));\n"
                + "INSERT S.DST SELECT ID, NEW_COL FROM S.T;\n"
                + "CREATE VIEW S.V_R AS SELECT ID, NEW_COL FROM S.T;\n"
                + "CREATE OR REPLACE VIEW S.V_R AS SELECT ID FROM S.T;\n";
        Model.Dataset ds4 = new Model.Dataset();
        ds4.id = "batch3-misc";
        new Db2LookParser(misc, ds4).parse();
        Model.Table t = ds4.table("S.T");
        check("alter rename/drop columns", t != null && t.col("NEW_COL") != null
                && t.col("OLD_COL") == null && t.col("EXTRA") == null && t.columns.size() == 2);
        check("view sees renamed column", hasCol(ds4, "S.T", "NEW_COL", "S.V_T", "NEW_COL"));
        check("insert without into", hasCol(ds4, "S.T", "ID", "S.DST", "ID")
                && hasCol(ds4, "S.T", "NEW_COL", "S.DST", "NEW_COL"));
        Model.Table vR = ds4.table("S.V_R");
        check("or replace clears old columns", vR != null && vR.columns.size() == 1
                && vR.col("NEW_COL") == null);
        check("or replace clears old edges", !hasCol(ds4, "S.T", "NEW_COL", "S.V_R", "NEW_COL")
                && hasCol(ds4, "S.T", "ID", "S.V_R", "ID"));

        // 5. 截断显式化：对象列表 5000、字段明细 400、影响列表 300
        Model.Dataset big = new Model.Dataset();
        big.id = "batch3-big";
        Model.Table focus = new Model.Table("S.FOCUS");
        for (int i = 0; i < 450; i++) focus.addCol("C" + i);
        big.register(focus);
        for (int i = 0; i < 6000; i++) {
            Model.Table o = new Model.Table("S.O" + i);
            o.addCol("ID");
            big.register(o);
        }
        for (int i = 0; i < 350; i++) {
            Model.Relation r = new Model.Relation();
            r.from = "S.FOCUS"; r.to = "S.O" + i; r.type = "DATA"; r.sourceKind = "VIEW";
            big.addRelation(r);
        }
        String dj = LineageService.datasetJson(big, true);
        check("objects truncation explicit", dj.contains("\"objectsTruncated\":true")
                && dj.contains("\"objectsTotal\":6001") && dj.contains("\"objectsShown\":5000"));
        String oj = LineageService.objectJson(big, "S.FOCUS", 3, "both", null);
        check("columns truncation explicit", oj.contains("\"columnsTruncated\":true")
                && oj.contains("\"columnsTotal\":450") && oj.contains("\"columnsShown\":400"));
        check("impact truncation explicit", oj.contains("\"downstreamTruncated\":true")
                && oj.contains("\"downstreamTotal\":350"));
    }

    private static int count(Model.Dataset ds, String type) {
        Integer n = ds.skippedByType.get(type);
        return n == null ? 0 : n;
    }

    /** CSV 公式注入与 Mermaid 标签转义。 */
    private static void testExportEscaping() {
        Model.Dataset ds = new Model.Dataset();
        ds.id = "export";
        Model.Table a = new Model.Table("S.A\"B");
        Model.Table b = new Model.Table("S.B");
        ds.register(a);
        ds.register(b);
        Model.Relation r = new Model.Relation();
        r.from = "=EVIL";
        r.to = "S.B";
        r.type = "DATA";
        r.sourceKind = "VIEW";
        r.statement = "=cmd|' /C calc'!A0";
        ds.addRelation(r);
        Model.Relation r2 = new Model.Relation();
        r2.from = "S.A\"B";
        r2.to = "S.B";
        r2.type = "DATA";
        r2.sourceKind = "VIEW";
        ds.addRelation(r2);

        String csv = LineageService.exportTable(ds, "S.B", 10, "both", "csv");
        check("csv formula injection prefixed", csv.contains("'=EVIL") && csv.contains("'=cmd"));
        String mermaid = LineageService.exportTable(ds, "S.B", 10, "both", "mermaid");
        check("mermaid sequential ids", mermaid.contains("N1[") && mermaid.contains("N2["));
        check("mermaid label quote escaped", mermaid.contains("#quot;") && !mermaid.contains("A\"B\""));
    }

    private static void testEncodingDetect() {
        check("encoding utf8", "UTF-8".equals(ApiServlet.detectEncoding(
                "CREATE TABLE S.A (ID INTEGER); -- 中文注释".getBytes(Charset.forName("UTF-8")))));
        check("encoding gb18030", "GB18030".equals(ApiServlet.detectEncoding(
                "CREATE TABLE S.A (ID INTEGER); -- 中文注释".getBytes(Charset.forName("GB18030")))));
        // 超过 64KB 采样窗口的 UTF-8 文件，边界截断不应误判
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 40000; i++) sb.append("中文");
        check("encoding utf8 large sample", "UTF-8".equals(ApiServlet.detectEncoding(
                sb.toString().getBytes(Charset.forName("UTF-8")))));
    }

    /** LRU：demo 常驻时也必须淘汰到上限 8（体检 P1 回归）。 */
    private static void testDatasetStoreLru() {
        Model.Dataset demo = new Model.Dataset();
        demo.id = "demo";
        DatasetStore.put(demo);
        for (int i = 0; i < 20; i++) {
            Model.Dataset d = new Model.Dataset();
            d.id = "u" + i;
            d.createdAt = System.currentTimeMillis() + i;
            DatasetStore.put(d);
        }
        checkEq("lru size capped at 8", 8, DatasetStore.size());
        check("lru demo retained", DatasetStore.get("demo") != null);
        check("lru oldest evicted", DatasetStore.get("u0") == null && DatasetStore.get("u12") == null);
        check("lru newest retained", DatasetStore.get("u19") != null);
    }
}
