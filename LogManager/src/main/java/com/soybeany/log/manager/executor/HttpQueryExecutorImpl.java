package com.soybeany.log.manager.executor;

import com.soybeany.exception.BdRtException;
import com.soybeany.log.core.model.QueryResultVO;
import okhttp3.*;

import java.io.IOException;
import java.net.URLEncoder;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * @author Soybeany
 * @date 2021/2/8
 */
public class HttpQueryExecutorImpl implements QueryExecutor {

    private static final String CONTENT_TYPE = "application/x-www-form-urlencoded;charset=utf-8";

    /**
     * 不允许从调用方透传的请求头，避免与实际请求体/连接语义冲突
     */
    private static final Set<String> FORBIDDEN_HEADERS = new HashSet<>(Arrays.asList(
            "host", "content-type", "content-length", "connection", "transfer-encoding"));

    private static final OkHttpClient CLIENT_FOR_READ = new OkHttpClient.Builder().readTimeout(5, TimeUnit.MINUTES).build();

    @Override
    public QueryResultVO request(String url, Map<String, String> headers, Map<String, String[]> param) {
        if (!url.startsWith("http")) {
            url = "http://" + url;
        }
        // 复制请求头而非直接修改调用方的map；headers为null时使用空map
        Headers.Builder headerBuilder = new Headers.Builder();
        Optional.ofNullable(headers).orElseGet(Collections::emptyMap).forEach((name, value) -> {
            if (null != name && null != value && !FORBIDDEN_HEADERS.contains(name.toLowerCase())) {
                headerBuilder.set(name, value);
            }
        });
        headerBuilder.set("content-type", CONTENT_TYPE);
        StringBuilder stringBuilder = new StringBuilder();
        param.forEach((name, values) -> {
            try {
                for (String value : values) {
                    stringBuilder.append(name).append("=").append(URLEncoder.encode(value, "utf-8")).append("&");
                }
            } catch (IOException e) {
                throw new RuntimeException("编码异常", e);
            }
        });
        if (stringBuilder.length() > 0) {
            stringBuilder.deleteCharAt(stringBuilder.length() - 1);
        }
        Request request = new Request.Builder()
                .post(RequestBody.create(MediaType.parse(CONTENT_TYPE), stringBuilder.toString()))
                .url(url)
                .headers(headerBuilder.build())
                .build();
        try (Response response = CLIENT_FOR_READ.newCall(request).execute()) {
            ResponseBody body;
            if (!response.isSuccessful() || null == (body = response.body())) {
                throw new IOException("“" + url + "”请求异常(" + response.code() + ")");
            }
            return GSON.fromJson(body.string(), QueryResultVO.class);
        } catch (IOException e) {
            throw new BdRtException(e.getMessage());
        }
    }

}
