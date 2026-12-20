package com.zifang.z.schedule.web.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.zifang.z.schedule.core.config.ScheduleProperties;
import com.zifang.z.schedule.core.model.JobInfo;
import com.zifang.z.schedule.core.model.JobLog;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@link ZMsgAlarmService} 的端到端测试：用 JDK 自带 {@link HttpServer} 起一个本地假 z-msg，
 * 验证真实 POST 的路径/鉴权头/请求体，以及成功置 2、失败置 3。
 */
public class ZMsgAlarmServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private final List<Recorded> requests = new ArrayList<Recorded>();
    private volatile int responseStatus = 200;
    private volatile String responseBody = "{\"success\":true,\"code\":200,\"message\":\"success\",\"data\":{\"msgId\":\"m1\"}}";

    @Before
    public void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/msg/send", new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                requests.add(record(exchange));
                write(exchange, responseStatus, responseBody);
            }
        });
        server.start();
    }

    @After
    public void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private ZMsgAlarmService service(String apiKey) {
        ScheduleProperties.ZMsgAlarmProperties props = new ScheduleProperties.ZMsgAlarmProperties();
        props.setEnabled(true);
        props.setBaseUrl(baseUrl());
        props.setApiKey(apiKey);
        return new ZMsgAlarmService(props);
    }

    @Test
    public void 成功时真实POST到zmsg并置告警成功() throws Exception {
        JobLog log = log();
        service("ak-secret-123").sendAlarm(job("ops@example.com"), log);

        assertEquals("应发出一次真实 HTTP 请求", 1, requests.size());
        Recorded req = requests.get(0);
        assertEquals("POST", req.method);
        assertEquals("/api/msg/send", req.path);
        assertEquals("X-Api-Key", "ak-secret-123", req.header("x-api-key"));
        assertTrue("Content-Type 应为 JSON",
                req.header("content-type") != null && req.header("content-type").contains("application/json"));

        JsonNode body = MAPPER.readTree(req.body);
        assertEquals("EMAIL", body.path("channel").asText());
        assertEquals("ops@example.com", body.path("receiver").asText());
        assertTrue(body.path("subject").asText().contains("42"));
        assertTrue(body.path("subject").asText().contains("demoJob"));
        String content = body.path("content").asText();
        assertTrue("正文应包含 jobId", content.contains("jobId: 42"));
        assertTrue("正文应包含 jobName", content.contains("jobName: demoJob"));
        assertTrue("正文应包含 jobLogId", content.contains("jobLogId: 9001"));
        assertTrue("正文应包含告警邮箱", content.contains("ops@example.com"));
        assertTrue("正文应包含失败信息", content.contains("boom"));
        assertEquals("SCHEDULE_ALARM", body.path("biz_type").asText());
        assertEquals("schedule-alarm-log-9001", body.path("idempotency_key").asText());

        assertEquals("成功必须置 2（告警成功）", 2, log.getAlarmStatus());
    }

    @Test
    public void 响应业务失败时置告警失败且不谎报成功() throws Exception {
        responseStatus = 502;
        responseBody = "{\"success\":false,\"code\":502,\"message\":\"发送失败[PROVIDER_ERROR]：boom\"}";

        JobLog log = log();
        service("ak-secret-123").sendAlarm(job("ops@example.com"), log);

        assertEquals(1, requests.size());
        assertEquals("失败必须置 3（告警失败）", 3, log.getAlarmStatus());
    }

    @Test
    public void HTTP200但success为false也置告警失败() throws Exception {
        responseStatus = 200;
        responseBody = "{\"success\":false,\"code\":403,\"message\":\"拒绝\"}";

        JobLog log = log();
        service("ak-secret-123").sendAlarm(job("ops@example.com"), log);

        assertEquals(3, log.getAlarmStatus());
    }

    @Test
    public void HTTP非2xx时置告警失败() throws Exception {
        responseStatus = 401;
        responseBody = "{\"success\":false,\"code\":401,\"message\":\"INVALID_API_KEY\"}";

        JobLog log = log();
        service("ak-secret-123").sendAlarm(job("ops@example.com"), log);

        assertEquals(3, log.getAlarmStatus());
    }

    @Test
    public void 服务不可达时置告警失败且不抛异常() throws Exception {
        String deadBase = baseUrl();
        server.stop(0);
        server = null;

        ScheduleProperties.ZMsgAlarmProperties props = new ScheduleProperties.ZMsgAlarmProperties();
        props.setEnabled(true);
        props.setBaseUrl(deadBase);
        props.setApiKey("ak-secret-123");
        props.setConnectTimeoutMs(300);
        props.setReadTimeoutMs(300);

        JobLog log = log();
        new ZMsgAlarmService(props).sendAlarm(job("ops@example.com"), log);
        assertEquals(3, log.getAlarmStatus());
    }

    @Test
    public void 多个邮箱逐一发送任何失败都置3() throws Exception {
        // 只让第一次成功：用自定义 handler 简单模拟
        final List<String> receivers = new ArrayList<String>();
        server.removeContext("/api/msg/send");
        server.createContext("/api/msg/send", new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                Recorded r = record(exchange);
                receivers.add(MAPPER.readTree(r.body).path("receiver").asText());
                if (receivers.size() == 1) {
                    write(exchange, 200, "{\"success\":true,\"code\":200}");
                } else {
                    write(exchange, 500, "{\"success\":false,\"code\":500}");
                }
            }
        });

        JobLog log = log();
        service("ak-secret-123").sendAlarm(job("a@example.com, b@example.com"), log);

        assertEquals(2, receivers.size());
        assertTrue(receivers.contains("a@example.com"));
        assertTrue(receivers.contains("b@example.com"));
        assertEquals("部分失败不得谎报成功", 3, log.getAlarmStatus());
    }

    @Test
    public void 没配邮箱时不得发请求也不得改告警状态() throws Exception {
        JobLog log = log();
        service("ak-secret-123").sendAlarm(job("   "), log);

        assertEquals("没配邮箱不应发任何请求", 0, requests.size());
        assertEquals(1, log.getAlarmStatus());
    }

    @Test
    public void 入参缺失不得抛异常() {
        service("ak-secret-123").sendAlarm(null, null);
        service("ak-secret-123").sendAlarm(job("a@example.com"), null);
        assertEquals(0, requests.size());
    }

    @Test
    public void 配置解析工具对空值安全() {
        assertEquals("", ZMsgAlarmService.normalizeBase(null));
        assertEquals("", ZMsgAlarmService.normalizeBase("  "));
        assertEquals("http://host:8080", ZMsgAlarmService.normalizeBase("host:8080/"));
        assertEquals("/api/msg/send", ZMsgAlarmService.normalizePath(null));
        assertEquals("/api/msg/open/send", ZMsgAlarmService.normalizePath("api/msg/open/send"));
        assertFalse(ZMsgAlarmService.normalizeBase("https://x").isEmpty());
    }

    private static JobInfo job(String alarmEmail) {
        JobInfo info = new JobInfo();
        info.setId(42);
        info.setJobDesc("demoJob");
        info.setExecutorHandler("demoHandler");
        info.setAlarmEmail(alarmEmail);
        return info;
    }

    private static JobLog log() {
        JobLog log = new JobLog();
        log.setId(9001L);
        log.setJobId(42);
        log.setHandleCode(500);
        log.setHandleMsg("boom");
        log.setAlarmStatus(1);
        return log;
    }

    private Recorded record(HttpExchange exchange) throws IOException {
        Map<String, String> headers = new LinkedHashMap<String, String>();
        for (Map.Entry<String, List<String>> e : exchange.getRequestHeaders().entrySet()) {
            if (!e.getValue().isEmpty()) {
                headers.put(e.getKey().toLowerCase(), e.getValue().get(0));
            }
        }
        String body = readAll(exchange.getRequestBody());
        return new Recorded(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), headers, body);
    }

    private static void write(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json;charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static final class Recorded {
        final String method;
        final String path;
        final Map<String, String> headers;
        final String body;

        Recorded(String method, String path, Map<String, String> headers, String body) {
            this.method = method;
            this.path = path;
            this.headers = headers;
            this.body = body;
        }

        String header(String lowerName) {
            return headers.get(lowerName);
        }
    }
}
