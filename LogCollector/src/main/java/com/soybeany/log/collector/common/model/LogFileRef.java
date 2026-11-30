package com.soybeany.log.collector.common.model;

import java.io.File;

/**
 * 日志源文件与可随机读取的内容文件的映射
 */
public class LogFileRef {

    public final File sourceFile;
    public final File dataFile;
    public final String entryName;
    public final String fingerprint;

    public LogFileRef(File sourceFile, File dataFile, String entryName, String fingerprint) {
        this.sourceFile = sourceFile;
        this.dataFile = dataFile;
        this.entryName = entryName;
        this.fingerprint = fingerprint;
    }

    public boolean isArchive() {
        return null != entryName;
    }

}
