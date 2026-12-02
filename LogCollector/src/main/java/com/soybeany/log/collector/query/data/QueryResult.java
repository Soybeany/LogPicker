package com.soybeany.log.collector.query.data;

import com.soybeany.log.core.model.LogPack;
import com.soybeany.log.core.util.UidUtils;

import java.io.File;
import java.util.List;
import java.util.Map;

/**
 * @author Soybeany
 * @date 2021/2/2
 */
public class QueryResult {

    public final String id;
    public final QueryContext context;
    public final Map<File, QueryIndexes> indexesMap;

    public String lastId;
    public String nextId;

    /**
     * 日志包列表，即结果
     */
    public List<LogPack> logPacks;

    public String endReason = "已完成搜索";

    public long createTime;
    public long finishTime;

    public QueryResult(QueryContext context, Map<File, QueryIndexes> indexesMap) {
        this(context, indexesMap, UidUtils.getNew());
    }

    public QueryResult(QueryContext context, Map<File, QueryIndexes> indexesMap, String id) {
        this.context = context;
        this.indexesMap = indexesMap;
        this.id = id;
    }

    // ********************公开方法********************

    public void lock() {
        context.lock.lock();
    }

    public void unlock() {
        context.lock.unlock();
    }

    public void startTimeRecord() {
        createTime = System.currentTimeMillis();
    }

    public void stopTimeRecord() {
        finishTime = System.currentTimeMillis();
    }

    public List<String> getAllMsg() {
        return context.diagnostics.render();
    }
}
