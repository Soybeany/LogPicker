package com.soybeany.log.collector.common.data;

import com.soybeany.log.core.model.LogException;
import com.soybeany.log.core.model.LogPack;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Serializable;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/**
 * @author Soybeany
 * @date 2022/4/22
 */
public class BaseUnit implements Serializable {

    public final Lock lock = new ReentrantLock();

    /**
     * 日志文件
     */
    public final File logFile;

    /**
     * 日志源文件；ZIP日志时为压缩包，普通日志与logFile相同
     */
    public final File sourceFile;

    /**
     * ZIP内Entry名称；普通日志为null
     */
    public final String entryName;

    /**
     * ZIP源文件指纹，用于识别同名压缩包内容变化
     */
    public final String sourceFingerprint;

    /**
     * 已扫描的字节数
     */
    public long scannedBytes;

    /**
     * 使用uid作为key，存放未组装完成的临时记录
     */
    public final Map<String, LogPack> uidTempMap = new HashMap<>();

    // ********************验证是否还能复用********************

    /**
     * 生成索引时的配置项转换成的md5
     */
    public final String configMd5;

    /**
     * 首行文本
     */
    public final String firstLineText;

    // ********************静态方法区********************

    protected static String getConfigMd5(LogCollectConfig config) {
        try {
            return config.getConfigMd5();
        } catch (Exception e) {
            throw new LogException("getConfigMd5：" + e.getMessage());
        }
    }

    public static String readFirstLine(File file, String charset) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), charset))) {
            String line = reader.readLine();
            if (null == line || line.isEmpty()) {
                throw new LogException("不支持对空白文件进行索引");
            }
            return line;
        } catch (Exception e) {
            throw new LogException("readFirstLine:" + e.getMessage());
        }
    }

    // ********************普通方法区********************

    public BaseUnit(LogCollectConfig logCollectConfig, File logFile) {
        this(logCollectConfig, logFile, logFile, null, null, getConfigMd5(logCollectConfig), readFirstLine(logFile, logCollectConfig.logCharset));
    }

    protected BaseUnit(LogCollectConfig logCollectConfig, File logFile, File sourceFile, String entryName) {
        this(logCollectConfig, logFile, sourceFile, entryName, null);
    }

    protected BaseUnit(LogCollectConfig logCollectConfig, File logFile, File sourceFile, String entryName,
                       String sourceFingerprint) {
        this(logCollectConfig, logFile, sourceFile, entryName, sourceFingerprint,
                getConfigMd5(logCollectConfig), readFirstLine(logFile, logCollectConfig.logCharset));
    }

    protected BaseUnit(LogCollectConfig logCollectConfig, File logFile, File sourceFile, String entryName,
                       String sourceFingerprint, String configMd5, String firstLineText) {
        this.logFile = logFile;
        this.sourceFile = sourceFile;
        this.entryName = entryName;
        this.sourceFingerprint = sourceFingerprint;
        this.configMd5 = configMd5;
        this.firstLineText = firstLineText;
    }

    /**
     * 检查索引是否依然有效，因为配置变化、当天日志文件滚动等情况，索引文件将不再有效
     */
    public void check(LogCollectConfig logCollectConfig) {
        String curConfigMd5 = getConfigMd5(logCollectConfig);
        if (!configMd5.equals(curConfigMd5)) {
            throw new LogException("配置发生了变更");
        }
        if (logFile.length() < scannedBytes) {
            throw new LogException("文件变小了");
        }
        String curFirstLineText = readFirstLine(logFile, logCollectConfig.logCharset);
        if (!firstLineText.equals(curFirstLineText)) {
            throw new LogException("文件内容发生了变更");
        }
    }

}
