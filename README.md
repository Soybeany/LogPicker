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
	* `resultRetainSec`：查询结果保留秒数(滑动续期)，决定 `resultId` 有效期与临时文件清理阈值
	* `index-refresh-interval-sec` / `index-refresh-days`：定时刷新间隔与覆盖天数(示例为 30 秒 / 3 天)
* 在 `@PostConstruct` 中初始化并创建 **QueryService 单例**，并立即预热一次索引，否则首个查询会命中空索引：
  ```java
  queryService = LogCollector.query(config).build(fileProvider);
  queryService.refreshIndexes(days);  // 扫描：增量写入磁盘索引
  queryService.sweepFiles(days);      // 清扫：过期结果文件与孤儿索引
  ```
  历史文件首次全量建索引发生在刷新阶段，不会拖慢查询请求。
* 配置定时器(**触发-执行分离**)：定时器线程只按周期打点，`refreshIndexes` 与 `sweepFiles`
  分别提交到两个独立工作线程并行执行，各自用 `AtomicBoolean` CAS 防任务堆积。
  完整装配参考 `BootModule/LogCollectorDemo/src/main/java/com/soybeany/log/demo/controller/QueryController.java`
* 提供「查询日志」「帮助」api，并建议额外提供手动刷新入口 `POST /query/refreshIndexes?days=N`(先 sweepFiles 再 refreshIndexes)；查更早的历史日志时调大 `days`，不传则用配置值
* 查询参数 `syncScan=true`：需要在本次请求内同步补扫增量时使用，默认 false(开启后该次请求会包含补扫耗时)
* 超出 `index-refresh-days` 窗口的历史文件：查询发现无磁盘索引时只登记到后台补建队列，**下一轮定时刷新**自动建索引，请求线程不扫描；也可 `syncScan=true` 立即建索引，或调用 `refreshIndexes?days=N` 手动刷新
* 在 `@PreDestroy` 中依次停止定时器与两个工作线程，并调用 `queryService.close()`(释放 holder、删除查询临时目录)
* 标签模块继承 `TagWriteListener`，可按需重写几个 protected 方法
* 调用「帮助」接口(`/query/help`)查看使用说明，并开始日志查询

### 运行环境要求

* 磁盘索引目录可写、有足够空间且需持久化(容器部署挂持久卷)；日志目录只读时必须显式配置 `indexSnapshotDir`
* `java.io.tmpdir` 可写：查询结果/分页状态落在 `logpicker-query/`，过期或服务关闭时自动清理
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
