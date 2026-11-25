package com.lineage;

import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.Part;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** 上传解析 + 查询 + 导出 API。 */
public class ApiServlet extends HttpServlet {

    private static final long MAX_BYTES = 200L * 1024 * 1024;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        String dsId = req.getParameter("ds");
        try {
            if ("/demo".equals(path)) {
                handleDemo(req, resp);
                return;
            }
            if ("/list".equals(path)) {
                Json j = new Json().startObj().kv("ok", true);
                j.key("datasets").startArr();
                for (Model.Dataset d : DatasetStore.list()) {
                    LineageService.Stats s = LineageService.stats(d);
                    j.startObj();
                    j.kv("id", d.id);
                    j.kv("fileName", d.fileName);
                    j.kv("size", d.size);
                    j.kv("createdAt", d.createdAt);
                    j.kv("objects", s.objects);
                    j.kv("edges", s.edges);
                    j.endObj();
                }
                j.endArr().endObj();
                writeJson(resp, j.toString());
                return;
            }

            Model.Dataset ds = DatasetStore.get(dsId);
            if (ds == null) {
                writeJson(resp, new Json().startObj().kv("ok", false)
                        .kv("error", "数据集不存在或已失效，请重新上传 DB2LOOK 文件").endObj().toString());
                return;
            }
            if ("/dataset".equals(path)) {
                writeJson(resp, LineageService.datasetJson(ds, true));
                return;
            }
            if ("/object".equals(path)) {
                String name = req.getParameter("name");
                int depth = parseInt(req.getParameter("depth"), 10);
                String dir = req.getParameter("dir");
                String field = req.getParameter("field");
                writeJson(resp, LineageService.objectJson(ds, name, depth, dir, field));
                return;
            }
            if ("/search".equals(path)) {
                writeJson(resp, LineageService.search(ds, req.getParameter("q"), req.getParameter("type")));
                return;
            }
            if ("/sql".equals(path)) {
                Model.Table t = ds.table(req.getParameter("name"));
                resp.setContentType("text/plain;charset=UTF-8");
                resp.getWriter().write(t == null ? "" : t.sql);
                return;
            }
            if ("/export".equals(path)) {
                handleExport(req, resp, ds);
                return;
            }
            writeJson(resp, new Json().startObj().kv("ok", false).kv("error", "未知接口：" + path).endObj().toString());
        } catch (Exception ex) {
            writeJson(resp, new Json().startObj().kv("ok", false).kv("error", "服务异常：" + ex.getMessage()).endObj().toString());
        }
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        if (!"/upload".equals(path)) {
            writeJson(resp, new Json().startObj().kv("ok", false).kv("error", "未知接口").endObj().toString());
            return;
        }
        req.setCharacterEncoding("UTF-8");
        byte[] bytes;
        String fileName = "uploaded.db2look.sql";
        String contentType = req.getContentType() == null ? "" : req.getContentType().toLowerCase();
        try {
            if (contentType.contains("multipart/")) {
                Part part = req.getPart("file");
                if (part == null) throw new IllegalArgumentException("缺少文件域 file");
                bytes = readAll(part.getInputStream(), MAX_BYTES);
                String submitted = part.getSubmittedFileName();
                if (submitted != null && !submitted.isEmpty()) fileName = submitted;
            } else {
                bytes = readAll(req.getInputStream(), MAX_BYTES);
                String headerName = req.getHeader("X-File-Name");
                if (headerName != null && !headerName.isEmpty()) {
                    fileName = URLDecoder.decode(headerName, "UTF-8");
                }
            }
            if (bytes.length == 0) throw new IllegalArgumentException("文件为空");
            String encoding = detectEncoding(bytes);
            String text = new String(bytes, Charset.forName(encoding));
            if (text.startsWith("\uFEFF")) text = text.substring(1);

            long t0 = System.currentTimeMillis();
            Model.Dataset ds = new Model.Dataset();
            ds.id = Long.toHexString(System.currentTimeMillis()) + UUID.randomUUID().toString().substring(0, 6);
            ds.fileName = fileName;
            ds.size = bytes.length;
            ds.encoding = encoding;
            ds.parseMs = 0;
            try {
                new Db2LookParser(text, ds).parse();
            } catch (Throwable err) {
                throw new IllegalStateException("解析失败：" + err.getMessage(), err);
            }
            ds.parseMs = System.currentTimeMillis() - t0;
            DatasetStore.put(ds);
            req.getSession(true).setAttribute("ds", ds.id);

            Json j = new Json().startObj().kv("ok", true);
            j.kv("id", ds.id);
            j.kv("fileName", ds.fileName);
            j.kv("size", ds.size);
            j.kv("encoding", ds.encoding);
            j.kv("parseMs", ds.parseMs);
            j.kv("objects", ds.objects.size());
            j.kv("statements", ds.statementCount);
            j.kv("warnings", ds.warnings.size());
            j.endObj();
            writeJson(resp, j.toString());
        } catch (IllegalArgumentException ex) {
            writeJson(resp, new Json().startObj().kv("ok", false).kv("error", ex.getMessage()).endObj().toString());
        } catch (Throwable ex) {
            writeJson(resp, new Json().startObj().kv("ok", false).kv("error", "解析失败：" + ex.getMessage()).endObj().toString());
        }
    }

    private void handleDemo(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        Model.Dataset demo = DatasetStore.get("demo");
        if (demo == null) {
            try (InputStream in = getServletContext().getResourceAsStream("/demo/sample.db2look.sql")) {
                if (in == null) {
                    writeJson(resp, new Json().startObj().kv("ok", false).kv("error", "示例文件缺失").endObj().toString());
                    return;
                }
                byte[] bytes = readAll(in, 10 * 1024 * 1024);
                String text = new String(bytes, StandardCharsets.UTF_8);
                demo = new Model.Dataset();
                demo.id = "demo";
                demo.fileName = "示例-贷款资产主题.db2look.sql";
                demo.size = bytes.length;
                demo.encoding = "UTF-8";
                long t0 = System.currentTimeMillis();
                new Db2LookParser(text, demo).parse();
                demo.parseMs = System.currentTimeMillis() - t0;
                DatasetStore.put(demo);
            }
        }
        req.getSession(true).setAttribute("ds", demo.id);
        Json j = new Json().startObj().kv("ok", true);
        j.kv("id", demo.id);
        j.kv("fileName", demo.fileName);
        j.kv("size", demo.size);
        j.kv("parseMs", demo.parseMs);
        j.endObj();
        writeJson(resp, j.toString());
    }

    private void handleExport(HttpServletRequest req, HttpServletResponse resp, Model.Dataset ds) throws IOException {
        String name = req.getParameter("name");
        String dirRaw = req.getParameter("dir");
        String dir = dirRaw == null ? "both" : dirRaw.toLowerCase();
        int depth = parseInt(req.getParameter("depth"), 10);
        String kind = req.getParameter("kind");
        kind = kind == null ? "table-csv" : kind;
        String content;
        String file;
        String ext;
        String type;
        if (kind.startsWith("field")) {
            content = LineageService.exportField(ds, name, kind.endsWith("xls") ? "xls" : kind.endsWith("csv") ? "csv" : "mermaid");
            file = "字段血缘_" + shortName(name);
            ext = kind.endsWith("xls") ? ".xls" : kind.endsWith("csv") ? ".csv" : ".md";
            type = kind.endsWith("xls") ? "application/vnd.ms-excel;charset=UTF-8"
                    : kind.endsWith("csv") ? "text/csv;charset=UTF-8" : "text/plain;charset=UTF-8";
        } else {
            String fmt = kind.endsWith("xls") ? "xls" : kind.endsWith("csv") ? "csv"
                    : kind.endsWith("mermaid") ? "mermaid" : "md";
            content = LineageService.exportTable(ds, name, depth, dir, fmt);
            file = "表血缘_" + shortName(name);
            ext = fmt.equals("xls") ? ".xls" : fmt.equals("csv") ? ".csv" : fmt.equals("mermaid") ? ".md" : ".md";
            type = fmt.equals("xls") ? "application/vnd.ms-excel;charset=UTF-8"
                    : fmt.equals("csv") ? "text/csv;charset=UTF-8" : "text/plain;charset=UTF-8";
        }
        resp.setCharacterEncoding("UTF-8");
        resp.setContentType(type);
        String cd = "attachment; filename=\"" + java.net.URLEncoder.encode(file, "UTF-8").replace("+", "%20") + ext + "\"";
        cd += "; filename*=UTF-8''" + java.net.URLEncoder.encode(file + ext, "UTF-8").replace("+", "%20");
        resp.setHeader("Content-Disposition", cd);
        PrintWriter out = resp.getWriter();
        out.write(content);
        out.flush();
    }

    private static String shortName(String name) {
        if (name == null) return "object";
        String s = Sql.shortName(name);
        return s.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return def;
        }
    }

    private static void writeJson(HttpServletResponse resp, String json) throws IOException {
        resp.setCharacterEncoding("UTF-8");
        resp.setContentType("application/json;charset=UTF-8");
        resp.setHeader("Cache-Control", "no-store");
        resp.getWriter().write(json);
    }

    private static byte[] readAll(InputStream in, long limit) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        long total = 0;
        while ((n = in.read(buf)) >= 0) {
            total += n;
            if (total > limit) throw new IllegalArgumentException("文件超过 200MB 限制");
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    /** 优先 UTF-8，非法字节则按 GB18030（兼容 GBK/GB2312）解码。 */
    public static String detectEncoding(byte[] b) {
        if (b.length >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF) return "UTF-8";
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(b));
            return "UTF-8";
        } catch (CharacterCodingException ex) {
            try {
                Charset.forName("GB18030").newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(b));
                return "GB18030";
            } catch (CharacterCodingException e2) {
                return "UTF-8";
            }
        }
    }
}
