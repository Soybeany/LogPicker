package com.soybeany.log.collector.query.data;

import com.soybeany.log.core.model.FileRange;
import com.soybeany.log.core.model.LogPack;

import java.io.Serializable;
import java.io.File;
import java.time.LocalDateTime;
import java.util.*;

public class QueryResultState implements Serializable {

    private static final long serialVersionUID = 1L;

    public String id;
    public String lastId;
    public String nextId;
    public String endReason = "已完成搜索";
    public long createTime;
    public long finishTime;

    public Map<String, String[]> requestParams = new LinkedHashMap<>();
    public LocalDateTime fromTime;
    public LocalDateTime toTime;
    public Integer countLimit;
    public QueryDiagnostics diagnostics = new QueryDiagnostics();
    public Set<String> unfilteredUidSet = new LinkedHashSet<>();
    public Map<File, List<FileRange>> queryRanges = new LinkedHashMap<>();
    public Map<String, String> archiveFingerprints = new LinkedHashMap<>();
    public List<LogPack> unusedFilteredResults = new LinkedList<>();
    public Set<String> returnedUidSet = new HashSet<>();
    public Map<String, LogPack> uidTempMap = new HashMap<>();
    public List<String> queryMessages = new LinkedList<>();

    public List<String> pageMessages = new LinkedList<>();
    public Integer pageSize;

}
