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

    /** MERGE/UPDATE/DELETE/触发器等暂不支持的语句必须计入跳过统计，让盲区可见。 */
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
        checkEq("skipped total", 7, ds.skippedStatements);
        checkEq("skipped MERGE", 1, count(ds, "MERGE"));
        checkEq("skipped UPDATE", 1, count(ds, "UPDATE"));
        checkEq("skipped DELETE", 1, count(ds, "DELETE"));
        checkEq("skipped CREATE TRIGGER", 1, count(ds, "CREATE TRIGGER"));
        checkEq("skipped CREATE INDEX", 1, count(ds, "CREATE INDEX"));
        checkEq("skipped CREATE ALIAS", 1, count(ds, "CREATE ALIAS"));
        checkEq("skipped GRANT", 1, count(ds, "GRANT"));
        String json = LineageService.datasetJson(ds, false);
        check("datasetJson exposes skipped", json.contains("\"skippedStatements\":7")
                && json.contains("\"MERGE\":1"));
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
