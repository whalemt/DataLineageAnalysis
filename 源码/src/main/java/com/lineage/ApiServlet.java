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
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;

/** 上传解析 + 查询 + 导出 API。 */
public class ApiServlet extends HttpServlet {

    private static final long MAX_BYTES = 200L * 1024 * 1024;
    /** 同时进行的上传解析上限，避免并发大文件把内存打爆；超限返回 429 请稍后重试。 */
    private static final Semaphore UPLOAD_PERMITS = new Semaphore(2);
    private static final Object DEMO_LOCK = new Object();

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
                    if (!owns(req, d.id)) continue;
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

            Model.Dataset ds = owns(req, dsId) ? DatasetStore.get(dsId) : null;
            if (ds == null) {
                // 不区分“不存在”与“无权访问”，避免被枚举探测
                writeJson(resp, 404, new Json().startObj().kv("ok", false)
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
                resp.setHeader("X-Content-Type-Options", "nosniff");
                resp.getWriter().write(t == null ? "" : t.sql);
                return;
            }
            if ("/export".equals(path)) {
                handleExport(req, resp, ds);
                return;
            }
            writeJson(resp, 404, new Json().startObj().kv("ok", false).kv("error", "未知接口：" + path).endObj().toString());
        } catch (Exception ex) {
            log("API 处理异常", ex);
            writeJson(resp, 500, new Json().startObj().kv("ok", false).kv("error", "服务异常，请查看服务端日志").endObj().toString());
        }
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        if (!"/upload".equals(path)) {
            writeJson(resp, 404, new Json().startObj().kv("ok", false).kv("error", "未知接口").endObj().toString());
            return;
        }
        if (!UPLOAD_PERMITS.tryAcquire()) {
            writeJson(resp, 429, new Json().startObj().kv("ok", false)
                    .kv("error", "当前上传解析任务较多，请稍后重试").endObj().toString());
            return;
        }
        try {
            handleUpload(req, resp);
        } finally {
            UPLOAD_PERMITS.release();
        }
    }

    private void handleUpload(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        req.setCharacterEncoding("UTF-8");
        byte[] bytes;
        String fileName = "uploaded.db2look.sql";
        String contentType = req.getContentType() == null ? "" : req.getContentType().toLowerCase();
        try {
            if (contentType.contains("multipart/")) {
                Part part;
                try {
                    part = req.getPart("file");
                } catch (Exception ex) {
                    // 容器层 multipart 上限（web.xml）触发时 getPart 抛异常
                    writeJson(resp, 413, new Json().startObj().kv("ok", false)
                            .kv("error", "文件超过 200MB 限制").endObj().toString());
                    return;
                }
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
            long byteSize = bytes.length;
            bytes = null; // 尽早释放原始字节数组，降低解析期峰值内存
            if (text.startsWith("\uFEFF")) text = text.substring(1);

            long t0 = System.currentTimeMillis();
            Model.Dataset ds = new Model.Dataset();
            ds.id = UUID.randomUUID().toString();
            ds.fileName = fileName;
            ds.size = byteSize;
            ds.encoding = encoding;
            ds.parseMs = 0;
            try {
                new Db2LookParser(text, ds).parse();
            } catch (Throwable err) {
                log("解析失败：" + fileName, err);
                writeJson(resp, 422, new Json().startObj().kv("ok", false)
                        .kv("error", "解析失败，请确认文件是 db2look 导出的 DDL").endObj().toString());
                return;
            }
            ds.parseMs = System.currentTimeMillis() - t0;
            DatasetStore.put(ds);
            markOwned(req, ds.id);

            Json j = new Json().startObj().kv("ok", true);
            j.kv("id", ds.id);
            j.kv("fileName", ds.fileName);
            j.kv("size", ds.size);
            j.kv("encoding", ds.encoding);
            j.kv("parseMs", ds.parseMs);
            j.kv("objects", ds.objects.size());
            j.kv("statements", ds.statementCount);
            j.kv("skippedStatements", ds.skippedStatements);
            j.kv("warnings", ds.warnings.size());
            j.endObj();
            writeJson(resp, j.toString());
        } catch (IllegalArgumentException ex) {
            int status = ex.getMessage() != null && ex.getMessage().contains("超过") ? 413 : 400;
            writeJson(resp, status, new Json().startObj().kv("ok", false).kv("error", ex.getMessage()).endObj().toString());
        } catch (Throwable ex) {
            log("上传处理异常", ex);
            writeJson(resp, 500, new Json().startObj().kv("ok", false).kv("error", "服务异常，请查看服务端日志").endObj().toString());
        }
    }

    /** 数据集归属：demo 所有人可访问；上传的数据集仅归上传它的 session。 */
    @SuppressWarnings("unchecked")
    private static boolean owns(HttpServletRequest req, String dsId) {
        if (dsId == null) return false;
        if ("demo".equals(dsId)) return true;
        javax.servlet.http.HttpSession session = req.getSession(false);
        if (session == null) return false;
        Object v = session.getAttribute("dsIds");
        return v instanceof Set && ((Set<String>) v).contains(dsId);
    }

    @SuppressWarnings("unchecked")
    private static void markOwned(HttpServletRequest req, String dsId) {
        javax.servlet.http.HttpSession session = req.getSession(true);
        synchronized (session) {
            Object v = session.getAttribute("dsIds");
            Set<String> ids = v instanceof Set ? (Set<String>) v : new HashSet<String>();
            ids.add(dsId);
            session.setAttribute("dsIds", ids);
            session.setAttribute("ds", dsId);
        }
    }

    private void handleDemo(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        Model.Dataset demo = DatasetStore.get("demo");
        if (demo == null) {
          synchronized (DEMO_LOCK) {
            demo = DatasetStore.get("demo");
            if (demo == null) {
            try (InputStream in = getServletContext().getResourceAsStream("/demo/sample.db2look.sql")) {
                if (in == null) {
                    writeJson(resp, 500, new Json().startObj().kv("ok", false).kv("error", "示例文件缺失").endObj().toString());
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
          }
        }
        markOwned(req, demo.id);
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
        writeJson(resp, 200, json);
    }

    private static void writeJson(HttpServletResponse resp, int status, String json) throws IOException {
        resp.setStatus(status);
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
            if (total > limit) throw new IllegalArgumentException("文件超过 " + (limit / 1024 / 1024) + "MB 限制");
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    /** 优先 UTF-8，非法字节则按 GB18030（兼容 GBK/GB2312）解码。只采样前 64KB，避免大文件全量校验。 */
    public static String detectEncoding(byte[] b) {
        if (b.length >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF) return "UTF-8";
        int sampleLen = Math.min(b.length, 64 * 1024);
        // 采样边界可能截断多字节字符，失败时逐字节回退重试
        for (int trim = 0; trim <= 3 && sampleLen - trim > 0; trim++) {
            if (decodesStrictly(b, sampleLen - trim, StandardCharsets.UTF_8)) return "UTF-8";
        }
        for (int trim = 0; trim <= 3 && sampleLen - trim > 0; trim++) {
            if (decodesStrictly(b, sampleLen - trim, Charset.forName("GB18030"))) return "GB18030";
        }
        return "UTF-8";
    }

    private static boolean decodesStrictly(byte[] b, int len, Charset charset) {
        try {
            charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(b, 0, len));
            return true;
        } catch (CharacterCodingException ex) {
            return false;
        }
    }
}
