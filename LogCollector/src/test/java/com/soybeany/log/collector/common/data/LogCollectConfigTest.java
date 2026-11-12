package com.soybeany.log.collector.common.data;

import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 日志字符集auto判定的单元测试
 */
class LogCollectConfigTest {

    private static final String LINE_REGEX = "^(?<time>.*) (?<uid>.*) (?<content>.*)";
    private static final String TAG_REGEX = "^TAG-(?<key>.+?)-(?<value>.*)";
    private static final String TIME_FORMAT = "yyyy-MM-dd HH:mm:ss";

    private LogCollectConfig newConfig() {
        return new LogCollectConfig(LINE_REGEX, TAG_REGEX, TIME_FORMAT);
    }

    @Test
    void testDefaultIsResolvedFromEnv() {
        String charset = newConfig().logCharset;
        assertNotEquals(LogCollectConfig.LOG_CHARSET_AUTO, charset, "默认不应保留auto字面值，应解析为具体编码名");
        assertTrue(Charset.isSupported(charset), "解析结果应是合法编码名:" + charset);
        assertEquals(LogCollectConfig.resolveLogCharset(null), charset);
    }

    @Test
    void testAutoVariantsResolveToSameCharset() {
        String expected = LogCollectConfig.resolveLogCharset("auto");
        for (String value : new String[]{null, "", "  ", "auto", "AUTO", " Auto "}) {
            assertEquals(expected, LogCollectConfig.resolveLogCharset(value), "auto变体应解析为同一编码:" + value);
        }
    }

    @Test
    void testExplicitCharsetNormalized() {
        assertEquals("GBK", newConfig().withLogCharset("gbk").logCharset, "别名应规范化为标准名");
        assertEquals("UTF-8", newConfig().withLogCharset("utf-8").logCharset);
        assertEquals("UTF-8", newConfig().withLogCharset("UTF8").logCharset);
    }

    @Test
    void testAutoPrefersNativeEncoding() {
        String expected = expectedEnvCharset();
        assertEquals(expected, LogCollectConfig.resolveLogCharset("auto"), "auto应按当前环境判断编码");
    }

    @Test
    void testConfigMd5StableForSameResolvedCharset() throws Exception {
        LogCollectConfig autoConfig = newConfig().withLogCharset("auto");
        LogCollectConfig explicitConfig = newConfig().withLogCharset(autoConfig.logCharset);
        assertEquals(autoConfig.getConfigMd5(), explicitConfig.getConfigMd5(),
                "auto与对应的显式编码应产出相同configMd5，避免无谓的索引重建");
    }

    // ********************内部工具********************

    private static String expectedEnvCharset() {
        String nativeEncoding = System.getProperty("native.encoding");
        if (null != nativeEncoding && Charset.isSupported(nativeEncoding.trim())) {
            return Charset.forName(nativeEncoding.trim()).name();
        }
        return Charset.defaultCharset().name();
    }

}
