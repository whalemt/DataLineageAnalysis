# DB2LOOK 血缘分析平台

上传 DB2LOOK 导出的 DDL 文件，自动解析表、视图、MQT、外键与存储过程，生成可交互的表级/字段级数据血缘。纯 Java Servlet + 静态前端，单个 WAR 部署到 Tomcat 即可使用，不需要数据库、不需要联网、没有第三方依赖。

![对象概览](源码/docs/screenshots/01-overview.png)

## 功能

- **上传即分析**：拖拽 `.sql` / `.txt` / `.db2look` 文件，自动识别 UTF-8 与 GBK/GB18030 编码；单文件上限 200MB，同时最多 2 个上传解析任务（超限返回 429 请稍后重试）；上传的数据集仅归上传它的浏览器 session，其他人无法枚举或读取（示例数据集所有人可访问）。
- **8 个页签**：对象概览、表级血缘图、字段级血缘图、字段明细、全部使用位置、SQL 证据、影响范围、解析报告。
- **表级血缘**：按上游 → FOCUS → 下游分层布局，支持横/纵切换、缩放平移、按 7 类边型过滤（DATA / DERIVED / VALUE_CONTROL / FILTER / JOIN / LOOKUP / CALL）。节点左键仅可选中文字，单击/双击不触发业务操作，下钻统一走右键菜单。
- **右键操作**：血缘图节点右键打开菜单，可查看对象详情、复制对象全名/短名/注释/直连关系/链接/SQL；字段节点可查看所属对象/字段明细，并复制字段全名、注释、表达式与链接。对象标题和字段明细行也支持右键复制或一键复制。
- **连线详情**：单击或右键任一连线，查看来源 → 目标、关系类型、实际关联字段、字段表达式和目标 SQL；表级连线会自动汇总该对表之间的字段级映射，支持复制摘要、关联字段和 SQL。密集图中按鼠标到连线中心线的距离就近命中；交叉点重复点击可在重叠连线间切换。
- **字段级血缘**：逐字段追踪来源与去向，展示表达式、聚合、CAST、`*` 展开、UNION 分支；JOIN/FILTER 作为控制依赖单独呈现。
- **检索**：表名、字段名、注释、存储过程、视图统一搜索，支持中文名与英文名即时联想。
- **影响分析**：任意对象/字段的 N 层上下游、全部使用位置与原始 SQL 证据。
- **导出**：表级 CSV / Excel、字段级 Excel、Markdown、Mermaid、PDF（浏览器打印）。

> 界面页头显示当前构建版本 `v2026-12-23b · 第三批解析`。服务端已统一返回 `Cache-Control: no-store`，前端资源带 `?v=` 参数；如果页头没有这个标记，说明打开的仍是旧页面，刷新或新开标签页即可。

## 交付物

| 文件 | 用途 |
| --- | --- |
| `db2look-lineage.war` | **Tomcat 8.5 / 9**（`javax.servlet`，JDK 8+），已实测 |
| `db2look-lineage-tomcat10.war` | **Tomcat 10.0 / 10.1 / 11**（`jakarta.servlet`，JDK 11+） |
| `源码/` | 完整源码、构建脚本、示例 DB2LOOK、界面截图 |
| `sample.db2look.sql` | 增强版贷款资产/风险主题示例：32 个对象、5 层链路，最深 6 跳，可直接上传体验 |

## 部署（Tomcat 9）

1. 确认已安装 JDK 8+ 与 Tomcat 8.5/9。
2. 把 `db2look-lineage.war` 复制到 Tomcat 的 `webapps/` 目录：

   ```bash
   cp db2look-lineage.war $CATALINA_HOME/webapps/
   ```

3. 启动 Tomcat：

   ```bash
   $CATALINA_HOME/bin/startup.sh      # Windows: bin\startup.bat
   ```

4. 浏览器打开：`http://localhost:8080/db2look-lineage/`
5. 点击“加载示例”先看效果，或“上传 DB2LOOK”选择自己的 DDL 文件。

> 端口与上下文路径由 Tomcat 决定：WAR 文件名即路径。想改成 `/lineage`，把 WAR 重命名为 `lineage.war` 即可。

### Tomcat 10 / 11

Tomcat 10 起包名从 `javax.servlet` 改为 `jakarta.servlet`，请改用 `db2look-lineage-tomcat10.war`，部署方式相同。该包按 Jakarta Servlet 6.0 编译，要求 JDK 11+，已在 Tomcat 10.1.62 + JDK 17 实测通过。

> 上下文路径等于 WAR 文件名：部署 `db2look-lineage-tomcat10.war` 后访问 `/db2look-lineage-tomcat10/`。想统一成 `/db2look-lineage/`，把该 WAR 改名为 `db2look-lineage.war` 再放入 `webapps`（同一个 Tomcat 不要同时放 javax 与 jakarta 两个同名包）。

### 建议的 JVM 参数

解析结果常驻内存（最多保留 8 个数据集，LRU 淘汰，示例数据集常驻），大文件建议：

```bash
export CATALINA_OPTS="-Xms512m -Xmx2g -Dfile.encoding=UTF-8"
```

Windows 在 `bin\setenv.bat` 中设置 `set CATALINA_OPTS=-Xms512m -Xmx2g -Dfile.encoding=UTF-8`。

## 使用说明

1. **生成 DB2LOOK 文件**（在 DB2 客户端执行）：

   ```bash
   db2look -d YOUR_DB -e -o schema.db2look.sql
   ```

   建议包含 `-e`（导出 DDL），需要外键时不要加 `-x`。视图、MQT、存储过程会一并导出。

2. **上传**：支持拖拽或点击选择；也支持纯文本粘贴（部分版本界面提供）。解析完成后自动进入对象概览。
3. **定位对象**：顶部搜索框输入表名/字段名/中文注释；或从左侧对象列表选择。
4. **看血缘**：表级图默认按层级纵向排列（超过 6 层自动纵向），可点“横/纵”切换；点击节点可切换焦点。
5. **看字段**：字段明细里点“字段血缘”，进入字段级图；节点上方蓝色 FOCUS 标记为当前字段。
6. **查证据**：SQL 证据页展示当前对象定义与关联对象定义；全部使用位置页给出直接引用的原始语句。
7. **导出**：右上角 CSV / Excel / Markdown / Mermaid / PDF。

## 示例链路（sample.db2look.sql）

示例按银行数据仓库常见分层组织，不是零散的单表：

| 分层 | 内容 |
| --- | --- |
| ODS | 6 张源系统表：贷款账户、交易流水、客户、押品、产品、机构 |
| DWD | 7 张明细表：账户、交易、客户、押品、资产台账、产品、机构，含 13 条外键 |
| DWS | 5 个 MQT：资产日汇总、余额日汇总、交易流水日汇总、客户风险日汇总、押品覆盖率 |
| ADM | 6 个视图：账户信息、交易汇总、客户画像、押品视图、产品汇总、机构绩效 |
| ADS | 5 个视图：资产监控、风险看板、风险预警、监管报送、机构排名 |
| 过程 | 3 个存储过程：资产刷新、月末快照、交易流水刷新 |

最深链路：

```text
ODS.ODS_LN_LOAN_ACCT
  → DWD.DWD_LN_LOAN_ACCT_DTL
    → DWS.DWS_LN_ASSET_DAILY
      → ADM.ADM_LN_LOAN_ACCT_INFO
        → ADS.ADS_LN_ASSET_MONITOR
          → ADS.ADS_LN_RISK_DASHBOARD
            → ADS.ADS_LN_REG_REPORT
```

覆盖 `UNION ALL`、`LEFT JOIN`、聚合、`CASE`、`COALESCE`、MQT、外键与过程体内多条 `INSERT`，可用来核对表级和字段级血缘。

## 解析口径

| 类别 | 支持内容 |
| --- | --- |
| 表结构 | `CREATE TABLE` 列、类型、NOT NULL、主键、内联/表级外键、`ORGANIZE BY`、分区/表空间后缀；`CREATE TABLE ... LIKE` 复制源表列并生成 LIKE 表级/逐列边；`ALTER TABLE ... ADD/DROP/RENAME COLUMN` 列变更入模型；两遍解析预登记全部定义，引用后面才定义的对象（前向视图/星号展开/外键/LIKE）也能解析，与语句顺序无关 |
| 约束 | `ALTER TABLE ... ADD CONSTRAINT` 主键/外键、`COMMENT ON TABLE/COLUMN` |
| 视图 | `CREATE VIEW`（含显式列清单、UNION/UNION ALL 分支、嵌套子查询、JOIN）；`CREATE OR REPLACE VIEW/TABLE` 重定义时清理旧列与旧入边；递归 CTE 锚点分支先登记、递归分支自引用展开回锚点列且不产生自引用假边 |
| MQT / CTAS | `CREATE TABLE ... AS SELECT`、显式列名 `CREATE TABLE T (A, B) AS (SELECT ...)`（列清单给输出改名）、`DATA INITIALLY DEFERRED`、`REFRESH` 后缀 |
| 写入 | `INSERT [INTO] ... SELECT`（含省略 INTO）、`UPDATE`（含 FROM/标量子查询）、`DELETE`、`MERGE`（含派生表 USING）、存储过程/函数体与触发器体内的静态 DML；`CREATE ALIAS/SYNONYM` 别名（含链式与前向定义）解析到基表；`NEXT/PREVIOUS VALUE FOR` 序列取值不建假边 |
| 动态 SQL | `EXECUTE IMMEDIATE`、`PREPARE`/`EXECUTE`、动态游标、动态 DDL：字符串字面量/变量跟踪/常量拼接可静态还原并解析内层 SQL（边标记 `DYNAMIC_SQL`）；含变量拼接时从字面量片段部分提取表级边（`DYNAMIC_SQL_PARTIAL`）；无法识别的计入解析报告“未解析动态 SQL”统计。案例见 `sample-dynamic.sql` |
| 字段映射 | SELECT 列表、别名、表达式、聚合、`CAST`、`CASE`、`COALESCE`、`*` 与 `T.*` 展开 |
| 条件 | `WHERE` / `HAVING` 记为 FILTER；`JOIN ON` 与外键记为 JOIN |
| 语句切分 | 识别字符串、双引号标识符、注释；存储过程 `BEGIN...END` 体内的分号不切分 |

**已知边界**：动态 SQL 中表名/列名本身来自变量或参数、或字符串由函数/过程外赋值时无法还原，只做部分提取或计入“未解析动态 SQL”统计；递归 CTE 中锚点为常量的列（如层级 `LVL` 锚点为 1）无来源字段边，不编造；歧义的无限定列（多个来源表同名列）不生成字段边以免假血缘；索引/授权等暂不支持的语句会在解析报告中按类型统计“跳过语句”数量；未在 DB2LOOK 中定义的外部对象会以 EXTERNAL 节点呈现并在解析报告中计数。查询接口使用解析后构建的索引（邻接/字段 in-out/统计），大库点选不再每次全量扫描；对象列表/字段明细/影响列表等截断均带 total/shown/truncated 标记并在界面明示。

## 界面

| 表级血缘 | 字段级血缘 |
| --- | --- |
| ![](源码/docs/screenshots/02-table-graph.png) | ![](源码/docs/screenshots/03-field-graph.png) |

| 字段明细 | 全部使用位置 |
| --- | --- |
| ![](源码/docs/screenshots/04-columns.png) | ![](源码/docs/screenshots/05-usage.png) |

| SQL 证据 | 影响范围 |
| --- | --- |
| ![](源码/docs/screenshots/06-sql.png) | ![](源码/docs/screenshots/07-impact.png) |

| 解析报告 | 节点右键操作菜单 |
| --- | --- |
| ![](源码/docs/screenshots/08-report.png) | ![](源码/docs/screenshots/09-node-menu.png) |

## HTTP API

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/upload` | 上传 DDL。raw body + `X-File-Name` 头，或 multipart `file` 字段 |
| GET | `/api/demo` | 加载内置示例，返回 `id` |
| GET | `/api/list` | 当前 session 的数据集列表（不枚举他人数据集） |
| GET | `/api/dataset?ds=` | 数据集元信息、统计、对象与字段清单 |
| GET | `/api/object?ds=&name=&depth=&dir=&field=` | 单个对象的血缘图、字段、使用位置、影响范围 |
| GET | `/api/search?ds=&q=&type=` | 搜索表/字段/视图/过程/中文注释 |
| GET | `/api/sql?ds=&name=` | 对象定义 SQL |
| GET | `/api/export?ds=&name=&depth=&dir=&kind=` | 导出：`table-csv`、`table-xls`、`field-xls`、`table-md`、`table-mermaid` |

## 从源码构建

源码结构：

```text
src/main/java/com/lineage/   # Servlet、解析器、模型、JSON、内存仓库
src/main/webapp/             # index.html、css、js、web.xml、demo
lib/                         # servlet-api（仅编译期使用，不打进 WAR）
```

### Linux / macOS

```bash
# Tomcat 8.5/9
javac --release 8 -encoding UTF-8 -cp lib/javax.servlet-api-3.1.0.jar \
  -d out/classes $(find src/main/java -name '*.java')

rm -rf build/webapp && mkdir -p build/webapp/WEB-INF/classes
cp -r src/main/webapp/* build/webapp/
cp -r out/classes/* build/webapp/WEB-INF/classes/
(cd build/webapp && jar cf ../../dist/db2look-lineage.war .)
```

或直接执行 `./build.sh`（同时产出 javax 与 jakarta 两个包，含构建后自检）。回归测试：`bash test/run-tests.sh`（零依赖断言式测试，含示例黄金值）；GitHub Actions 会在 push / PR 时自动跑测试与双线构建。

### Windows

安装 JDK 11+ 后执行 `build.bat`（同时产出 javax 与 jakarta 两个包），或在 Git Bash 中执行 `build.sh`。Maven（`pom.xml`）仅覆盖 javax 线。

## 已验证环境

- Tomcat 9.0（JDK 17 运行）实测：增强版示例解析 79 条语句、32 个对象（13 表 / 11 视图 / 5 MQT / 3 存储过程）、218 个字段、56 条表级边、137 条字段级边，字段覆盖率 52.29%，解析耗时约 100–120ms，无警告、无未解析对象。
- 400 表 + 150 视图（约 136KB）压测：550 个对象、102ms。
- UTF-8 与 GB18030 两种编码上传均通过。
- 导出 CSV/Excel/Markdown/Mermaid 均返回正常。

