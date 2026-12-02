package com.soybeany.log.core.util;

/**
 * 异常描述工具：用于诊断输出，保证任何异常都能渲染成可读且有界的文本
 */
public class LogDescriptions {

    /**
     * 单条异常描述的最大长度，避免底层IO异常把诊断行撑爆
     */
    public static final int MAX_LENGTH = 200;

    private LogDescriptions() {
    }

    /**
     * getMessage为null/空时退化为异常类名；超长时截断并标注原始长度
     */
    public static String describe(Throwable throwable) {
        if (null == throwable) {
            return "未知异常";
        }
        String message = throwable.getMessage();
        String head = null == message || message.trim().isEmpty() ? throwable.getClass().getName() : message.trim();
        return head.length() <= MAX_LENGTH ? head : head.substring(0, MAX_LENGTH) + "…(共" + head.length() + "字)";
    }
}
