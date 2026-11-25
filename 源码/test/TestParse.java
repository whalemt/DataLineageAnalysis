import com.lineage.*;
import java.nio.file.*;
import java.util.*;

public class TestParse {
    public static void main(String[] args) throws Exception {
        String sql = new String(Files.readAllBytes(Paths.get(args[0])), "UTF-8");
        Model.Dataset ds = new Model.Dataset();
        ds.id = "test";
        ds.fileName = "sample.sql";
        long t0 = System.currentTimeMillis();
        new Db2LookParser(sql, ds).parse();
        ds.parseMs = System.currentTimeMillis() - t0;

        System.out.println("statements=" + ds.statementCount + " objects=" + ds.objects.size()
                + " relations=" + ds.relations.size() + " colRels=" + ds.columnRelations.size()
                + " unresolved=" + ds.unresolvedRefs + " ms=" + ds.parseMs);
        System.out.println("warnings=" + ds.warnings);
        for (Model.Table t : ds.objects.values()) {
            System.out.println(t.type + " " + t.display + " cols=" + t.columns.size() + " pk=" + t.pk
                    + " comment=" + t.comment);
        }
        System.out.println("--- relations ---");
        for (Model.Relation r : ds.relations) {
            System.out.println(r.type + " " + r.from + " -> " + r.to + " kind=" + r.sourceKind);
        }
        System.out.println("--- col relations (first 40) ---");
        int i = 0;
        for (Model.ColumnRelation cr : ds.columnRelations) {
            System.out.println(cr.type + " " + cr.fromTable + "." + cr.fromColumn + " -> " + cr.toTable + "." + cr.toColumn + " expr=" + cr.expr);
            if (++i >= 40) break;
        }
        Model.Table v = ds.table("ADM.ADM_LN_LOAN_ACCT_INFO");
        if (v != null) {
            System.out.println("--- view cols ---");
            for (Model.Column c : v.columns.values()) System.out.println(c.name + " : " + c.expr);
        }
        // 上下游
        System.out.println("--- downstream of ODS_LN_LOAN_ACCT ---");
        for (Model.Relation r : ds.relations) if (r.from.equalsIgnoreCase("ODS.ODS_LN_LOAN_ACCT")) System.out.println("-> " + r.to + " (" + r.type + ")");
    }
}
