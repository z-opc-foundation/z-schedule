package com.zifang.z.schedule.web.remote;

import com.fasterxml.jackson.databind.JsonNode;
import com.zifang.util.core.lang.StringUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zifang.z.schedule.core.param.TriggerParam;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;

/**
 * 调度中心 → 远端执行器的出站 HTTP 客户端。
 * <p>
 * 请求：{@code POST {address}{path}}，Content-Type {@code application/json}，
 * 请求体为 {@link TriggerParam} 的 JSON（含 jobId / executorHandler / executorParams /
 * logId / executorTimeout / executorFailRetryCount / broadcastIndex / broadcastTotal 等）。
 * 配置了 accessToken 时带 {@code X-Access-Token} 头，与调度中心自身的 TokenAuthFilter 对齐。
 * <p>
 * 响应：2xx 且（为空，或 JSON 中 {@code code == 200}）视为成功；非 2xx、连接/读取超时、
 * 不可达或远端返回非 200 业务码都抛 {@link RemoteExecutorException}。
 */
public class RemoteExecutorClient {

    private static final int DEFAULT_CONNECT_TIMEOUT_MS = 3000;
    private static final int DEFAULT_READ_TIMEOUT_MS = 10000;
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final String DEFAULT_PATH = "/remote-executor/run";

    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 同步调用远端执行器并等待结果。
     *
     * @param address         执行器地址（{@code host:port} 或带 http(s):// 前缀）
     * @param path            接收端点路径
     * @param param           触发参数
     * @param connectTimeoutMs 连接超时（毫秒）
     * @param readTimeoutMs   读取/执行超时（毫秒）
     * @param accessToken     可选共享 token（为空则不带）
     * @return 远端返回结果（code/msg）
     * @throws RemoteExecutorException 超时、不可达、HTTP 非 2xx 或远端业务失败
     */
    public Result dispatch(String address, String path, TriggerParam param,
                           int connectTimeoutMs, int readTimeoutMs, String accessToken) {
        String base = normalizeBase(address);
        String endpoint = base + normalizePath(path);
        byte[] requestBody;
        try {
            requestBody = objectMapper.writeValueAsBytes(param);
        } catch (Exception e) {
            throw new RemoteExecutorException(RemoteExecutorException.Kind.HTTP_ERROR, endpoint, 0,
                    "序列化 TriggerParam 失败: " + describe(e));
        }

        int connectTimeout = connectTimeoutMs > 0 ? connectTimeoutMs : DEFAULT_CONNECT_TIMEOUT_MS;
        int readTimeout = readTimeoutMs > 0 ? readTimeoutMs : DEFAULT_READ_TIMEOUT_MS;

        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(endpoint).openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(connectTimeout);
            connection.setReadTimeout(readTimeout);
            connection.setInstanceFollowRedirects(false);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json;charset=UTF-8");
            connection.setRequestProperty("Accept", "application/json");
            if (accessToken != null && !accessToken.trim().isEmpty()) {
                connection.setRequestProperty("X-Access-Token", accessToken.trim());
            }
            connection.setFixedLengthStreamingMode(requestBody.length);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(requestBody);
            }

            int status = connection.getResponseCode();
            String responseBody = readAll(status >= 400 ? connection.getErrorStream() : connection.getInputStream());
            if (status < 200 || status >= 300) {
                throw new RemoteExecutorException(RemoteExecutorException.Kind.HTTP_ERROR, endpoint, status,
                        "远端执行器返回 HTTP " + status + awaitBody(responseBody));
            }
            return parseResponse(endpoint, responseBody);
        } catch (RemoteExecutorException e) {
            throw e;
        } catch (SocketTimeoutException e) {
            throw new RemoteExecutorException(RemoteExecutorException.Kind.TIMEOUT, endpoint, 0,
                    "远端执行器超时(" + readTimeout + "ms): " + endpoint + ": " + describe(e));
        } catch (ConnectException e) {
            throw new RemoteExecutorException(RemoteExecutorException.Kind.UNREACHABLE, endpoint, 0,
                    "远端执行器不可达: " + endpoint + ": " + describe(e));
        } catch (UnknownHostException | NoRouteToHostException e) {
            throw new RemoteExecutorException(RemoteExecutorException.Kind.UNREACHABLE, endpoint, 0,
                    "远端执行器不可达: " + endpoint + ": " + describe(e));
        } catch (IOException e) {
            throw new RemoteExecutorException(RemoteExecutorException.Kind.UNREACHABLE, endpoint, 0,
                    "远端执行器调用失败: " + endpoint + ": " + describe(e));
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private Result parseResponse(String endpoint, String body) {
        String trimmed = StringUtil.trimToEmpty(body);
        if (trimmed.isEmpty()) {
            return new Result(200, "ok");
        }
        if (!trimmed.startsWith("{")) {
            // 兼容只回 200 + 文本的执行器实现
            return new Result(200, trimmed);
        }
        try {
            JsonNode node = objectMapper.readTree(trimmed);
            int code = node.has("code") ? node.path("code").asInt(200) : 200;
            String msg = node.has("msg") ? node.path("msg").asText("") : "";
            if (code != 200) {
                RemoteExecutorException.Kind kind = code == 404
                        ? RemoteExecutorException.Kind.NOT_FOUND
                        : RemoteExecutorException.Kind.REMOTE_FAIL;
                throw new RemoteExecutorException(kind, endpoint, code,
                        "远端执行器执行失败(code=" + code + "): " + msg);
            }
            return new Result(code, msg == null || msg.isEmpty() ? "ok" : msg);
        } catch (RemoteExecutorException e) {
            throw e;
        } catch (Exception e) {
            throw new RemoteExecutorException(RemoteExecutorException.Kind.REMOTE_FAIL, endpoint, 0,
                    "远端执行器响应不是合法 JSON: " + describe(e));
        }
    }

    static String normalizeBase(String address) {
        if (address == null || address.trim().isEmpty()) {
            throw new RemoteExecutorException(RemoteExecutorException.Kind.UNREACHABLE, "",
                    0, "执行器地址为空");
        }
        String base = address.trim();
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            base = "http://" + base;
        }
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base;
    }

    static String normalizePath(String path) {
        String p = path == null || path.trim().isEmpty() ? DEFAULT_PATH : path.trim();
        return p.startsWith("/") ? p : "/" + p;
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        try (InputStream stream = in) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int read;
            int total = 0;
            while ((read = stream.read(chunk)) > 0) {
                total += read;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new IOException("response body exceeds " + MAX_RESPONSE_BYTES + " bytes");
                }
                buffer.write(chunk, 0, read);
            }
            return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String awaitBody(String body) {
        if (body == null || body.trim().isEmpty()) {
            return "";
        }
        String compact = body.trim().replaceAll("\\s+", " ");
        return ": " + (compact.length() > 300 ? compact.substring(0, 300) + "..." : compact);
    }

    private static String describe(Throwable e) {
        String message = e.getMessage();
        return message == null || message.isEmpty() ? e.getClass().getSimpleName() : message;
    }

    /** 远端执行结果。 */
    public static final class Result {
        private final int code;
        private final String msg;

        public Result(int code, String msg) {
            this.code = code;
            this.msg = msg;
        }

        public int getCode() {
            return code;
        }

        public String getMsg() {
            return msg;
        }
    }
}
