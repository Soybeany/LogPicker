# LogPicker(日志提取工具)

### 版本说明

当前 `master` 为「磁盘索引 + 临时文件自动清理」版本：索引由后台定时刷新预先构建并持久化到磁盘，
查询接口默认只读磁盘索引，**不再在请求中实时建索引**；查询结果与分页状态落临时文件，定期自动清扫。

最新发布 tag 为 `5.0.1`（历史版本为 `4.4.x`，`5.0.0` 为磁盘索引化首个版本）。按 tag 依赖的项目使用 `5.0.1`；
本地源码接入执行 `mvn install` 即可。

`5.0.1` 相对 `5.0.0` 的改动：

* 日志读取改用 NIO `FileChannel`，Windows 下不再阻碍 logback 等框架滚动重命名文件；扫描期间文件被替换时丢弃本次结果
* 定时刷新对单个文件做异常隔离，跨天瞬间新建的空文件不再中断整轮刷新
* 查询发现无磁盘索引的文件登记到后台补建队列，下一轮定时刷新自动建索引；手动刷新支持 `days` 参数覆盖更长历史范围
* 跨天把日志 a 重命名为 b 后，按内容特征把原索引组迁移到新文件名，历史文件无需全量重建索引

### 索引自动创建与清理说明（当前源码）

#### 1. 自动发现范围

定时任务只预热当天自然日，即从今天零点至当前时间；手动刷新接口可传入具体日期数组，查询仍通过 `fromTime`/`toTime` 指定时间范围。`DayBasedRollingFileProvider`
按以下规则发现文件：

* 先匹配当天固定文件名，再匹配历史文件名模板。
* 历史精确匹配不到时，尝试在文件名后追加 `.zip`；普通文件与 ZIP 同时存在时只选普通文件。
* 普通跨日文件根据首条、末条可解析日志的实际时间补选；ZIP 不通过解压探测跨日范围，仅按归档文件名日期发现。
* 用户查询一次最多处理 10 个文件，由 `DayBasedRollingFileProvider.maxFilesToQuery` 调整；定时/手动刷新与清扫不受该查询上限阻断。
* 多天查询缺少某个日期时不会报错，`DayBasedRollingFileProvider` 会返回其余命中文件；查询诊断新增“未匹配文件”，按日期列出缺失的普通日志和 ZIP 候选名。
* 损坏 ZIP 会在该文件的刷新或查询诊断中报错，不中断其他文件。

#### 2. 普通日志与 ZIP 的索引创建、更新

* **定时刷新**：`index-refresh-interval-sec` 配置有效时，示例每 30 秒触发一次，只扫描当天日志及查询登记的待补建文件。首次遇到文件时全量建索引，之后仅从上次扫描位置增量扫描，完成后写入磁盘并释放加载器。
* **按需预热**：调用 `queryService.refreshIndexes(FileParam)` 可立即建立指定日期范围的索引；框架只负责提供能力，不会在 `QueryService` 构造时自动启动定时任务。
* **手动刷新**：`POST /query/refreshIndexes?dates=yyyy-MM-dd` 接受重复参数或逗号/分号分隔的具体日期；接口按每个日期分别刷新，再按首末日期跨度清扫。不传 `dates` 时只刷新当天。
* **查询默认不扫描**：查询只读加载磁盘索引，因此刚启动或刚追加日志后，默认查询可能存在索引滞后。
* **无索引时后台补建**：查询发现文件尚无有效索引时，登记到 `pendingIndexFiles`，下一轮 `refreshIndexes` 无论窗口大小都会合并扫描该文件；队列最多 100 个。默认情况下当前这次查询拿不到待补建的数据。
* **同步补扫**：查询参数 `syncScan=true` 时，在请求线程内从磁盘恢复索引并增量补扫，本次查询可读到新增数据，但请求耗时会包含扫描耗时。
* **单文件隔离**：定时/手动刷新中单个文件失败只记录日志并跳过，不影响本轮其余文件。
* **同文件扫描互斥**：定时刷新与 `syncScan=true` 查询按日志源文件路径共享扫描锁；同一文件一次只执行一个扫描，不同文件仍可并行。
* **增量索引写入**：每次 flush 只追加一个新的不可变索引段，不重写历史索引；同一文件累积到 8 段后，在下一次 flush 前将旧段归并并清理，避免查询长期扫描过多碎片。

#### 3. ZIP 自动解压与缓存

ZIP 不直接作为随机读取源。刷新或查询遇到 ZIP 时，`ZipLogFileCache` 自动完成懒解压：

1. 选择与 ZIP 同名的日志 entry；没有同名 entry 时，仅接受包内唯一有效日志文件，否则报“无法确定查询目标”。
2. 解压到固定目录 `java.io.tmpdir/logpicker-zip-cache/`；配置 `logTempDir` 后改为 `<logTempDir>/logpicker-zip-cache/`。输出文件名为“源 ZIP 绝对路径 + entry 名称”的 MD5，不使用 entry 路径，避免 Zip Slip。本框架按同一临时目录同一时刻仅有一个服务实例使用来设计。
3. 解压使用 CRC32 校验、临时文件原子替换，并按源 ZIP 路径分条加锁去重。
4. 后续刷新、查询优先复用缓存。指纹由“源 ZIP 长度 + entry 大小 + entry CRC”组成，命中时同时校验 marker 与解压文件大小；仅 touch ZIP 不会导致索引失效。
5. 缓存数据与 marker 每次命中都会刷新修改时间，连续使用可一直保留；超过 `zipCacheRetainSec`（默认 86400 秒，即 24 小时）未使用，在下一次缓存清扫时删除，清扫频率最多每小时一次。`sweepFiles` 不负责 ZIP 解压缓存清理。
6. `QueryService.close()` 或 JVM 正常退出时删除整个 ZIP 解压缓存目录；服务异常退出而未删除时，重启后的同一实例继续使用固定目录，并在下一次缓存清扫时删除超过 `zipCacheRetainSec` 未使用的文件。

#### 4. 索引存放位置与身份

* **目录**：配置 `indexSnapshotDir` 时，所有日志共用该目录；否则普通日志使用日志文件同级 `logpicker-index/`，ZIP 使用源 ZIP 同级 `logpicker-index/`。不放入解压缓存目录。
* **普通日志身份**：源日志绝对路径的 MD5。跨天重命名时，若旧索引与新文件的首行、扫描进度、配置一致，会迁移索引组，避免全量重建。
* **ZIP 身份**：源 ZIP 绝对路径 + entry 名称的 MD5，临时解压路径不参与身份，因此重启或重新解压后仍可复用磁盘索引。
* **ZIP 有效性**：除配置、内容文件校验外，还校验源路径、entry 与 ZIP 指纹；源 ZIP 内容变化后不能继续沿用旧索引，分页续查会要求重新查询。
* **配置变更**：日志字符集、行/标签正则、时间格式、无 UID 占位符、索引标签等影响解析的配置变化后，按 `configMd5` 判定旧索引失效并重建；单纯修改日志目录或索引目录不会改变已有索引的配置指纹。索引日期前缀取内容日志中首条可解析记录的日期，不是扫描当天。

#### 5. 索引清理规则

清扫由 `sweepFiles(recentDays)` 独立触发。定时器每轮按当天范围将刷新和清扫提交到两个独立工作线程，互不阻塞；上一轮同类型任务未结束时跳过本轮触发，避免任务堆积。清扫目录包括配置的快照目录、日志同级 `logpicker-index/`、已发现过的索引目录以及待补建文件所在目录。文件发现失败时仍会清理已知目录，并在日志中告警。

**普通日志与 ZIP 索引使用完全相同的保留和清理标准：默认只保留当前刷新窗口，窗口外索引自动过期并在后续清扫中删除；正在使用或最近仍用于翻页的索引会获得临时宽限。**

| 场景 | 清理时机 |
| --- | --- |
| 源文件在当前刷新窗口内 | 保留有效索引 |
| 源文件仍存在，但已超出刷新窗口 | 下一次 `sweepFiles` 删除整组索引 |
| 窗口外文件正在执行查询，或距最近一次查询不足宽限期 | 暂缓删除，避免短窗口清扫打断长窗口查询/续页 |
| 源文件已不存在 | 下一次 `sweepFiles` 删除整组索引 |
| 文件已登记后台补建且源文件仍存在 | 暂时保留至下一轮补建完成；补建后仍按窗口和最近使用规则清理 |
| 没有有效 `.meta` 的索引残留 | 同组全部文件最后修改时间均超过 1 小时后删除 |
| 高于当前代际的残留、`.meta` 临时文件 | 最后修改时间超过 1 小时后删除 |
| 当天普通日志跨天重命名 | 优先迁移索引到新文件名；若新文件不在当前窗口内且没有查询宽限，后续清扫仍会清理 |

索引删除与并发写入使用同一索引路径锁，删除前重新读取 `.meta`，避免误删已切换到新身份的文件组。最近查询宽限取 `min(resultRetainSec + 60秒, 1小时)`，在途查询通过引用租约保护，因此即使查询超过宽限期也不会中途删除其正在使用的索引。

**查询结果临时文件与磁盘索引是两套独立机制**：查询结果固定位于 `<logTempDir>/logpicker-query/`，不按实例 UUID 分区；`resultRetainSec` 只控制页面结果和续页状态的有效期，实际文件清扫阈值为 `resultRetainSec + 60 秒`；访问续期会更新修改时间。服务异常退出后，重启实例继续使用同一目录并清扫过期结果；正常关闭服务时删除整个固定目录。索引目录不会因 `resultRetainSec` 到期而删除。

#### 6. 配置项

| 配置项 | 示例值 / 默认值 | 作用 |
| --- | --- | --- |
| `config.index-refresh-interval-sec` | 示例 30 秒；未配置/null/小于等于 0 关闭 | 定时器触发间隔；启用时只刷新当天文件和待补建文件；关闭后只能手动刷新或使用 `syncScan=true` |
| `config.log-temp-dir` | 未配置时使用 `java.io.tmpdir` | 查询结果与 ZIP 解压缓存的统一临时根目录 |
| `config.zip-cache-retain-sec` | 86400 秒（24 小时），必须大于 0 | ZIP 解压缓存停止使用后的保留时间，命中时滑动续期 |
| `config.index-snapshot-dir` | 未配置 | 全局索引目录；不配置时使用各源日志同级的 `logpicker-index/` |
| `config.result-retain-sec` | 示例 120 秒；`LogCollectConfig` 默认 300 秒 | 仅控制查询结果和分页状态有效期，不控制磁盘索引或 ZIP 解压缓存 |
| `config.dir-to-scan` | 无默认值 | 日志目录 |
| `config.log-today-file-name` | 无默认值 | 当天日志固定文件名 |
| `config.log-history-file-name` | 无默认值 | 历史文件名模板，使用 `<?yyyy-MM-dd?>` 等时间占位 |
| `config.log-charset` | `auto` | 日志字符集；变更会使旧索引失效并重建 |
| `config.line-parse-regex`、`config.tag-parse-regex`、`config.line-time-format` | 无默认值 | 行、标签解析和时间格式；变更会使旧索引失效并重建 |
| `config.tags-to-index` | 空列表 | 需要建立索引的标签；变更会使旧索引失效并重建 |
| `syncScan`（查询参数） | `false` | 是否在请求线程内同步补扫增量并首次建索引 |
| `dates`（手动刷新参数） | 不传时刷新当天 | 指定要预热的具体日期数组，支持重复参数及逗号/分号分隔；仅这些日期会逐个刷新 |

以下阈值是代码常量，当前不提供配置项：用户查询最多文件数 10、后台待补建队列 100、普通/ZIP 索引孤儿与最近查询宽限上限 1 小时、
ZIP 缓存清扫间隔 1 小时、查询结果文件额外清扫宽限 60 秒。

`indexRetainSec` 已移除，没有索引保留作用；不要用它控制磁盘索引生命周期。

#### 7. 只预热当天时的 ZIP 生命周期示例

以 12 月 1 日启动、12 月 2 日 12 月 1 日日志压缩为 `app-2026-12-01.log.zip` 为例：

1. 12 月 1 日的定时任务只维护当天 `app.log`，不会主动解压和索引 11 月 29、11 月 30 日的历史 ZIP。
2. 12 月 2 日的定时任务只维护新的当天 `app.log`，不会自动把旧 `app.log` 索引转换成 12 月 1 日的 ZIP 索引。
3. 用户首次查询 12 月 1 日时，文件发现会选中该 ZIP；若没有磁盘索引，可使用 `syncScan=true` 立即建索引，或登记到 `pendingIndexFiles` 由下一轮刷新补建。
4. 补建完成后，该历史 ZIP 不在“当天刷新窗口”内；若没有在途查询或最近使用宽限，后续 `sweepFiles(1)` 会删除其磁盘索引。再次查询时仍需按需重建。
5. ZIP 解压文件与索引删除无直接绑定：解压缓存按 `zipCacheRetainSec` 未使用期清理，磁盘索引按本次刷新窗口和查询宽限清理，两者独立。

### 接入指引

* 在 pom 中引入依赖(版本号只作参考，当前版本为 `5.0.1`)
	* 自定义仓库(必选)
	`<repository>
    <id>jitpack.io</id>
    <url>https://www.jitpack.io</url>
</repository>`

	* 核心模块（必选）
	`<dependency>
<groupId>com.github.Soybeany.LogPicker</groupId>
<artifactId>LogCollector</artifactId>
<version>${logpicker.version}</version>
</dependency>`

	* 标签模块（可选）
	`<dependency>
   <groupId>com.github.Soybeany.LogPicker</groupId>
   <artifactId>LogTagWriter</artifactId>
   <version>${logpicker.version}</version>
</dependency>`

* 定义配置(下载源码后，每个属性有说明)，需重点关注：
	* `log-charset`：日志字符集，默认 `auto`（按当前运行环境自动判断：优先取操作系统本地编码，中文 Windows 通常为 GBK、Linux 通常为 UTF-8）；也可显式指定如 `gbk`、`UTF-8`
	* `indexSnapshotDir`：磁盘索引目录；不配置时落在日志文件同级的 `logpicker-index/`，需可写且持久化
	* `logTempDir` / `zipCacheRetainSec`：查询结果与 ZIP 解压缓存的临时根目录、ZIP 缓存保留秒数(默认 24 小时)
	* `resultRetainSec`：查询结果保留秒数(滑动续期)，决定 `resultId` 有效期与临时文件清理阈值
	* `index-refresh-interval-sec`：当天日志的定时刷新间隔；未配置、null 或小于等于 0 时不启用，示例为 30 秒
* 在 `@PostConstruct` 中初始化并创建 **QueryService 单例**，并立即预热一次索引，否则首个查询会命中空索引：
  ```java
  queryService = LogCollector.query(config).build(fileProvider);
  queryService.refreshIndexes(1);  // 扫描：增量写入当天磁盘索引
  queryService.sweepFiles(1);      // 清扫：过期结果文件与窗口外索引
  ```
  历史日期可再调用 `refreshIndexes(FileParam)` 指定具体日期范围，或按需使用 `syncScan=true`。
* 配置定时器(**触发-执行分离**)：定时器线程只按周期打点，`refreshIndexes` 与 `sweepFiles`
  分别提交到两个独立工作线程并行执行，各自用 `AtomicBoolean` CAS 防任务堆积。
  完整装配参考 `BootModule/LogCollectorDemo/src/main/java/com/soybeany/log/demo/controller/QueryController.java`
* 提供「查询日志」「帮助」api，并建议额外提供手动刷新入口 `POST /query/refreshIndexes?dates=yyyy-MM-dd`；需要预热多个历史日期时重复传入 `dates`，不传则只处理当天
* 查询参数 `syncScan=true`：需要在本次请求内同步补扫增量时使用，默认 false(开启后该次请求会包含补扫耗时)
* 超出当天定时刷新窗口的历史文件：查询发现无磁盘索引时只登记到后台补建队列，**下一轮定时刷新仍会处理待补建文件**；也可 `syncScan=true` 立即建索引，或调用 `refreshIndexes?dates=yyyy-MM-dd` 手动刷新
* 在 `@PreDestroy` 中依次停止定时器与两个工作线程，并调用 `queryService.close()`(释放 holder、删除查询临时目录)
* 标签模块继承 `TagWriteListener`，可按需重写几个 protected 方法
* 调用「帮助」接口(`/query/help`)查看使用说明，并开始日志查询

### 运行环境要求

* 磁盘索引目录可写、有足够空间且需持久化(容器部署挂持久卷)；日志目录只读时必须显式配置 `indexSnapshotDir`
* `java.io.tmpdir` 可写，或显式配置 `logTempDir`：查询结果/分页状态落在 `logpicker-query/`，ZIP 解压缓存落在 `logpicker-zip-cache/`，过期或服务关闭时自动清理
* 查询结果临时文件支持两种读取方式：导出主链路顺序流式读取；列表 `get(index)` 通过文件尾部偏移索引直接定位单条记录，避免每次从文件头反序列化
* 修改 `logCharset`、行/标签正则、`tagsToIndex` 会使磁盘索引按 configMd5 校验失效并全量重建
* 日志读取使用 NIO `FileChannel`（Windows 下带 `FILE_SHARE_DELETE`），扫描/查询期间不会阻碍 logback 等日志框架重命名滚动文件；若扫描期间文件被滚动替换，本次扫描结果会自动丢弃，下次刷新重建索引
* **跨天滚动索引迁移**：索引组仍按日志绝对路径标识；当天日志 a 被重命名为历史文件 b 后，若旧索引与 b 的首行、扫描进度、配置一致，索引组会自动迁移到 b 对应的文件名，无需全量重建。建议显式配置 `indexSnapshotDir`，避免滚动到不同目录时找不到索引组

### 从旧版本升级的注意点

* `LogIndexes` 移除 `uidRanges` / `timeIndexMap` / `tagUidMap` 三个公开字段，
  改用 `store.getUidRanges()` / `timeXxx()` / `forEachTag()` / `hasUid()`
* `QueryResult.logPacks` 现为不可变的 `FileStoredLogPacks`(流式读取)，自定义 `LogExporter` 中不要对其 add/sort
* `QueryService.refreshIndexes()` 现在是纯扫描，需另调 `sweepFiles()` 完成临时文件清理；单个文件刷新失败不会中断本轮其余文件
* 查询入口 `simpleQuery` / `simpleQueryWithMultiValueParam`、`FileProvider` 接口、`LogTagWriter` 标签模块无需改动

### 说明文档

`/query/help` 已同步到本版本：包含 `syncScan` 参数、索引时效信息(索引时间范围与滞后字节数)、
定时刷新与临时文件清理说明。
