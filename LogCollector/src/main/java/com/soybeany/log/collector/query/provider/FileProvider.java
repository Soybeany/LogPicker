package com.soybeany.log.collector.query.provider;

import com.soybeany.log.collector.query.data.FileParam;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * @author Soybeany
 * @date 2021/3/23
 */
public interface FileProvider extends Closeable {

    /**
     * 根据配置、查询参数，得到待查询的文件集合
     */
    Set<File> onGetFiles(FileParam param);

    default Set<File> onGetIndexDirs() {
        return Collections.emptySet();
    }

    /**
     * 返回查询范围内未匹配到的候选日志文件描述，供诊断使用；自定义Provider可选择不提供
     */
    default List<String> onGetMissingFiles(FileParam param, Set<File> selectedFiles) {
        return Collections.emptyList();
    }

    @Override
    default void close() throws IOException {
        // 子类按需实现
    }
}
