package com.zifang.z.schedule.web.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.zifang.z.schedule.core.config.ScheduleProperties;
import com.zifang.z.schedule.core.enums.ExecutorRouteStrategyEnum;
import com.zifang.z.schedule.core.enums.TriggerCodeEnum;
import com.zifang.z.schedule.core.enums.TriggerTypeEnum;
import com.zifang.z.schedule.core.handler.IJobHandler;
import com.zifang.z.schedule.core.model.JobGroup;
import com.zifang.z.schedule.core.model.JobInfo;
import com.zifang.z.schedule.core.model.JobLog;
import com.zifang.z.schedule.core.model.ReturnT;
import com.zifang.z.schedule.core.param.TriggerParam;
import com.zifang.z.schedule.web.cluster.LeaderElector;
import com.zifang.z.schedule.web.controller.RemoteExecutorController;
import com.zifang.z.schedule.web.service.AlarmService;
import com.zifang.z.schedule.web.service.ExecutorRegistryService;
import com.zifang.z.schedule.web.service.JobGroupService;
import com.zifang.z.schedule.web.service.JobInfoService;
import com.zifang.z.schedule.web.service.JobLogService;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.context.support.StaticApplicationContext;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 远端执行器出站派发闭环测试：Router 真正参与选节点、HTTP 成功/失败重试、
 * 超时/不可达、分片广播、Leader 闸门、本地 handler 向后兼容、内置接收端点闭环。
 * <p>
 * 全部使用本机 JDK {@link HttpServer} 起临时桩，不依赖外部网络。
 */
public class RemoteDispatchTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private JobTriggerServiceImpl service;
    private StaticApplicationContext context;
    private FakeJobLogService logService;
    private FakeAlarmService alarmService;
    private FakeJobInfoService infoService;
    private FakeJobGroupService groupService;
    private FakeExecutorRegistryService registryService;
    private ScheduleProperties properties;
    private LeaderFlag leader;
    private final List<TestServer> servers = new ArrayList<TestServer>();

    @Before
    public void setUp() throws Exception {
        service = new JobTriggerServiceImpl();
        context = new StaticApplicationContext();
        logService = new FakeJobLogService();
        alarmService = new FakeAlarmService();
        infoService = new FakeJobInfoService();
        groupService = new FakeJobGroupService();
        registryService = new FakeExecutorRegistryService();
        properties = new ScheduleProperties();
        properties.setRemoteDispatchConnectTimeoutMs(1500);
        properties.setRemoteDispatchTimeoutMs(3000);
        leader = new LeaderFlag(true);

        inject(service, "applicationContext", context);
        inject(service, "jobLogService", logService);
        inject(service, "jobInfoService", infoService);
        inject(service, "alarmService", alarmService);
        inject(service, "leaderElector", leader);
        inject(service, "scheduleProperties", properties);
        inject(service, "jobGroupService", groupService);
        inject(service, "executorRegistryService", registryService);
    }

    @After
    public void tearDown() {
        for (TestServer server : servers) {
            server.close();
        }
        servers.clear();
    }

    // ---- 成功路径与请求协议 ----

    @Test
    public void 远端HTTP派发成功并携带完整TriggerParam() throws Exception {
        final TestServer server = startServer(true, new StubResponder() {
            public void respond(RecordedRequest req, HttpExchange exchange) throws IOException {
                writeJson(exchange, 200, "{\"code\":200,\"msg\":\"ok\"}");
            }
        });
        properties.setAccessToken("secret-token");
        properties.setRemoteDispatchTimeoutMs(3000);

        JobInfo job = job(42, "remoteJob", "hello-param", "demo-app");
        job.setExecutorAddress(server.baseUrl());
        job.setExecutorTimeout(5);
        job.setExecutorFailRetryCount(0);

        service.triggerJob(job);

        assertEquals("应真正发出一次 HTTP 请求", 1, server.requests.size());
        RecordedRequest req = server.requests.get(0);
        assertEquals("POST", req.method);
        assertEquals("/remote-executor/run", req.path);
        assertEquals("TokenAuthFilter 兼容头", "secret-token", req.header("X-Access-Token"));
        JsonNode body = MAPPER.readTree(req.body);
        assertEquals(42, body.path("jobId").asInt());
        assertEquals("remoteJob", body.path("executorHandler").asText());
        assertEquals("hello-param", body.path("executorParams").asText());
        assertEquals(5, body.path("executorTimeout").asInt());
        assertEquals("logId 必须是对应调度日志主键",
                logService.saved.get(0).getId(), body.path("logId").asLong());
        assertEquals(1, body.path("broadcastTotal").asInt());
        assertEquals(0, body.path("broadcastIndex").asInt());

        assertEquals(1, logService.saved.size());
        JobLog log = logService.saved.get(0);
        assertEquals(ReturnT.SUCCESS_CODE, log.getHandleCode());
        assertEquals(0, log.getAlarmStatus());
        assertEquals(0, alarmService.calls.get());
        assertEquals(server.baseUrl(), log.getExecutorAddress());
        assertTrue("成功日志要带耗时与执行器地址: " + log.getHandleMsg(),
                log.getHandleMsg().contains("ms") && log.getHandleMsg().contains(server.baseUrl()));
    }

    @Test
    public void 内置接收端点与出站客户端JSON协议闭环() throws Exception {
        final StaticApplicationContext remoteCtx = new StaticApplicationContext();
        final E2eHandler handler = new E2eHandler();
        remoteCtx.getBeanFactory().registerSingleton("e2eHandler", handler);
        final RemoteExecutorController controller = new RemoteExecutorController(remoteCtx);

        final TestServer server = startServer(true, new StubResponder() {
            public void respond(RecordedRequest req, HttpExchange exchange) throws IOException {
                TriggerParam param = MAPPER.readValue(req.body, TriggerParam.class);
                ReturnT<Map<String, Object>> result = controller.run(MAPPER.writeValueAsString(param));
                writeJson(exchange, 200, MAPPER.writeValueAsString(result));
            }
        });
        // 本 JVM 也注册同名 handler，但显式 executorAddress 必须优先走远端
        LocalCounterHandler.calls.set(0);
        context.getBeanFactory().registerSingleton("e2eHandler", new LocalCounterHandler());

        JobInfo job = job(43, "e2eHandler", "remote-payload", "demo-app");
        job.setExecutorAddress(server.baseUrl());
        job.setExecutorFailRetryCount(0);

        service.triggerJob(job);

        assertEquals(1, server.requests.size());
        assertEquals("本地同名 bean 不应被调用（显式地址优先）", 0, LocalCounterHandler.calls.get());
        assertEquals("远端端点应执行 handler", 1, handler.calls.get());
        assertNotNull(handler.lastParam);
        assertEquals(43, handler.lastParam.getJobId());
        assertEquals("remote-payload", handler.lastParam.getExecutorParams());
        assertEquals(logService.saved.get(0).getId(), handler.lastParam.getLogId());

        JobLog log = logService.saved.get(0);
        assertEquals(ReturnT.SUCCESS_CODE, log.getHandleCode());
        assertEquals(server.baseUrl(), log.getExecutorAddress());
        assertTrue(log.getHandleMsg().contains("ms"));
    }

    // ---- Router 真正参与选择 ----

    @Test
    public void Router真正参与选择_FIRST与LAST分别命中不同执行器() throws Exception {
        final TestServer serverA = startServer(true, okResponder());
        final TestServer serverB = startServer(true, okResponder());
        registryService.active.put("demo-app", Arrays.asList(serverA.baseUrl(), serverB.baseUrl()));
        groupService.groups.put(2, group(2, "demo-app"));

        JobInfo lastJob = job(50, "notLocalHandler", null, "demo-app");
        lastJob.setJobGroup(2);
        lastJob.setExecutorRouteStrategy(ExecutorRouteStrategyEnum.LAST.getCode());
        service.triggerJob(lastJob);

        assertEquals("LAST 应只命中最后一个执行器", 0, serverA.requests.size());
        assertEquals(1, serverB.requests.size());
        assertEquals(serverB.baseUrl(), logService.saved.get(0).getExecutorAddress());
        assertEquals(ReturnT.SUCCESS_CODE, logService.saved.get(0).getHandleCode());

        JobInfo firstJob = job(51, "notLocalHandler", null, "demo-app");
        firstJob.setJobGroup(2);
        firstJob.setExecutorRouteStrategy(ExecutorRouteStrategyEnum.FIRST.getCode());
        service.triggerJob(firstJob);

        assertEquals("FIRST 应命中第一个执行器", 1, serverA.requests.size());
        assertEquals("B 的次数不应变化", 1, serverB.requests.size());
        assertEquals(serverA.baseUrl(), logService.saved.get(1).getExecutorAddress());
    }

    @Test
    public void 故障转移失败后按Router顺序切换下一个节点() throws Exception {
        final TestServer bad = startServer(true, new StubResponder() {
            public void respond(RecordedRequest req, HttpExchange exchange) throws IOException {
                writeJson(exchange, 500, "down");
            }
        });
        final TestServer good = startServer(true, okResponder());
        registryService.active.put("demo-app", Arrays.asList(bad.baseUrl(), good.baseUrl()));
        groupService.groups.put(3, group(3, "demo-app"));

        JobInfo job = job(52, "notLocalHandler", null, "demo-app");
        job.setJobGroup(3);
        job.setExecutorRouteStrategy(ExecutorRouteStrategyEnum.FAILOVER.getCode());
        job.setExecutorFailRetryCount(0);

        service.triggerJob(job);

        assertEquals(1, bad.requests.size());
        assertEquals("第一台失败后应轮到第二台", 1, good.requests.size());
        JobLog log = logService.saved.get(0);
        assertEquals(ReturnT.SUCCESS_CODE, log.getHandleCode());
        assertEquals(good.baseUrl(), log.getExecutorAddress());
    }

    @Test
    public void 分片广播对所有活跃节点派发并带上分片下标() throws Exception {
        final TestServer serverA = startServer(true, okResponder());
        final TestServer serverB = startServer(true, okResponder());
        registryService.active.put("demo-app", Arrays.asList(serverA.baseUrl(), serverB.baseUrl()));
        groupService.groups.put(4, group(4, "demo-app"));

        JobInfo job = job(53, "notLocalHandler", null, "demo-app");
        job.setJobGroup(4);
        job.setExecutorRouteStrategy(ExecutorRouteStrategyEnum.SHARDING_BROADCAST.getCode());
        job.setExecutorFailRetryCount(0);

        service.triggerJob(job);

        assertEquals(1, serverA.requests.size());
        assertEquals(1, serverB.requests.size());
        JsonNode a = MAPPER.readTree(serverA.requests.get(0).body);
        JsonNode b = MAPPER.readTree(serverB.requests.get(0).body);
        assertEquals(2, a.path("broadcastTotal").asInt());
        assertEquals(2, b.path("broadcastTotal").asInt());
        assertEquals(0, a.path("broadcastIndex").asInt());
        assertEquals(1, b.path("broadcastIndex").asInt());
        assertEquals(ReturnT.SUCCESS_CODE, logService.saved.get(0).getHandleCode());
    }

    // ---- 失败重试、超时、不可达 ----

    @Test
    public void 远端失败按重试次数指数退避且后续成功() throws Exception {
        final AtomicInteger hits = new AtomicInteger();
        final TestServer server = startServer(true, new StubResponder() {
            public void respond(RecordedRequest req, HttpExchange exchange) throws IOException {
                if (hits.incrementAndGet() == 1) {
                    writeJson(exchange, 500, "first attempt fails");
                } else {
                    writeJson(exchange, 200, "{\"code\":200,\"msg\":\"retry ok\"}");
                }
            }
        });
        JobInfo job = job(54, "remoteRetry", null, "demo-app");
        job.setExecutorAddress(server.baseUrl());
        job.setExecutorFailRetryCount(1);

        long start = System.currentTimeMillis();
        service.triggerJob(job);
        long costMs = System.currentTimeMillis() - start;

        assertEquals("首次 + 1 次重试", 2, server.requests.size());
        assertEquals(2, logService.saved.size());
        JobLog first = logService.saved.get(0);
        assertEquals(TriggerCodeEnum.FAIL.getCode(), first.getHandleCode());
        assertEquals(1, first.getAlarmStatus());
        JobLog second = logService.saved.get(1);
        assertEquals(ReturnT.SUCCESS_CODE, second.getHandleCode());
        assertEquals(0, second.getAlarmStatus());
        assertTrue(second.getHandleMsg().contains("重试第1次"));
        assertEquals("只有失败那次发告警", 1, alarmService.calls.get());
        assertNotEquals("每次尝试都应是独立日志", first.getId(), second.getId());
        assertEquals(first.getId(), MAPPER.readTree(server.requests.get(0).body).path("logId").asLong());
        assertEquals(second.getId(), MAPPER.readTree(server.requests.get(1).body).path("logId").asLong());
        assertTrue("第一次退避应至少约 1s，实测 " + costMs + "ms", costMs >= 900L);
    }

    @Test
    public void 远端连续失败按配置次数重试并全部记失败() throws Exception {
        final TestServer server = startServer(true, new StubResponder() {
            public void respond(RecordedRequest req, HttpExchange exchange) throws IOException {
                writeJson(exchange, 200, "{\"code\":500,\"msg\":\"business boom\"}");
            }
        });
        JobInfo job = job(55, "remoteAlwaysFail", null, "demo-app");
        job.setExecutorAddress(server.baseUrl());
        job.setExecutorFailRetryCount(1);

        service.triggerJob(job);

        assertEquals(2, server.requests.size());
        assertEquals(2, logService.saved.size());
        for (JobLog log : logService.saved) {
            assertEquals(TriggerCodeEnum.FAIL.getCode(), log.getHandleCode());
            assertEquals(1, log.getAlarmStatus());
            assertTrue(log.getHandleMsg().contains("business boom"));
        }
        assertEquals(2, alarmService.calls.get());
    }

    @Test
    public void 远端读取超时记录TIMEOUT并受属性控制() throws Exception {
        final TestServer server = startServer(true, new StubResponder() {
            public void respond(RecordedRequest req, HttpExchange exchange) throws IOException {
                sleepQuietly(900);
                writeJson(exchange, 200, "{\"code\":200,\"msg\":\"too late\"}");
            }
        });
        properties.setRemoteDispatchTimeoutMs(150);
        JobInfo job = job(56, "remoteTimeout", null, "demo-app");
        job.setExecutorAddress(server.baseUrl());
        job.setExecutorFailRetryCount(0);

        long start = System.currentTimeMillis();
        service.triggerJob(job);
        long costMs = System.currentTimeMillis() - start;

        assertEquals(1, server.requests.size());
        JobLog log = logService.saved.get(0);
        assertEquals(TriggerCodeEnum.TIMEOUT.getCode(), log.getHandleCode());
        assertEquals(1, log.getAlarmStatus());
        assertTrue("失败信息应说明超时: " + log.getHandleMsg(), log.getHandleMsg().contains("超时"));
        assertTrue("读取超时应受 remoteDispatchTimeoutMs 控制，实测 " + costMs + "ms",
                costMs >= 100L && costMs < 850L);
    }

    @Test
    public void 任务级executorTimeout优先级高于全局默认超时() throws Exception {
        final TestServer server = startServer(true, new StubResponder() {
            public void respond(RecordedRequest req, HttpExchange exchange) throws IOException {
                sleepQuietly(1400);
                writeJson(exchange, 200, "{\"code\":200}");
            }
        });
        properties.setRemoteDispatchTimeoutMs(5000);
        JobInfo job = job(57, "remoteJobTimeout", null, "demo-app");
        job.setExecutorAddress(server.baseUrl());
        job.setExecutorTimeout(1);
        job.setExecutorFailRetryCount(0);

        long start = System.currentTimeMillis();
        service.triggerJob(job);
        long costMs = System.currentTimeMillis() - start;

        JobLog log = logService.saved.get(0);
        assertEquals(TriggerCodeEnum.TIMEOUT.getCode(), log.getHandleCode());
        assertTrue("任务级 1s 超时应生效且远小于全局 5s，实测 " + costMs + "ms",
                costMs >= 850L && costMs < 3000L);
    }

    @Test
    public void 远端不可达记录失败且不阻塞() throws Exception {
        int closedPort = closedPort();
        JobInfo job = job(58, "remoteUnreachable", null, "demo-app");
        job.setExecutorAddress("http://127.0.0.1:" + closedPort);
        job.setExecutorFailRetryCount(0);

        long start = System.currentTimeMillis();
        service.triggerJob(job);
        long costMs = System.currentTimeMillis() - start;

        assertEquals(1, logService.saved.size());
        JobLog log = logService.saved.get(0);
        assertEquals(TriggerCodeEnum.FAIL.getCode(), log.getHandleCode());
        assertEquals(1, log.getAlarmStatus());
        assertTrue("失败信息应指出不可达/调用失败: " + log.getHandleMsg(),
                log.getHandleMsg().contains("不可达") || log.getHandleMsg().contains("调用失败"));
        assertTrue("不可达应快速失败而不是长时间卡住，实测 " + costMs + "ms", costMs < 2500L);
    }

    // ---- Leader 闸门与本地 handler 兼容 ----

    @Test
    public void 非Leader节点不发起远端派发() throws Exception {
        final TestServer server = startServer(true, okResponder());
        leader.value = false;
        JobInfo job = job(60, "notLocalHandler", null, "demo-app");
        job.setExecutorAddress(server.baseUrl());
        job.setExecutorFailRetryCount(0);

        service.triggerJob(job);

        assertEquals("Follower 不得发起出站 HTTP", 0, server.requests.size());
        JobLog log = logService.saved.get(0);
        assertEquals(TriggerCodeEnum.EXECUTOR_BLOCKED.getCode(), log.getHandleCode());
        assertTrue(log.getHandleMsg().contains("Leader"));
        assertEquals(1, log.getAlarmStatus());
    }

    @Test
    public void 存在远端执行器但本地handler可用时仍走本地() throws Exception {
        final TestServer server = startServer(true, okResponder());
        registryService.active.put("demo-app", Collections.singletonList(server.baseUrl()));
        groupService.groups.put(6, group(6, "demo-app"));
        final LocalCounterHandler local = new LocalCounterHandler();
        local.reset();
        context.getBeanFactory().registerSingleton("localHandler", local);

        JobInfo job = job(61, "localHandler", "p-local", "demo-app");
        job.setJobGroup(6);
        job.setExecutorFailRetryCount(0);

        service.triggerJob(job);

        assertEquals("本地 handler 应被调用", 1, local.calls.get());
        assertEquals("本地兼容路径不得发远端 HTTP", 0, server.requests.size());
        JobLog log = logService.saved.get(0);
        assertEquals(ReturnT.SUCCESS_CODE, log.getHandleCode());
        assertNull("本地执行不应写执行器地址", log.getExecutorAddress());
    }

    @Test
    public void 显式executorAddress优先于本地handler() throws Exception {
        final TestServer server = startServer(true, okResponder());
        final LocalCounterHandler local = new LocalCounterHandler();
        local.reset();
        context.getBeanFactory().registerSingleton("localHandler", local);

        JobInfo job = job(62, "localHandler", "p-remote", "demo-app");
        job.setExecutorAddress(server.baseUrl());
        job.setExecutorFailRetryCount(0);

        service.triggerJob(job);

        assertEquals("显式配置远端地址时应走远端", 1, server.requests.size());
        assertEquals("本地 handler 不应被调用", 0, local.calls.get());
        JobLog log = logService.saved.get(0);
        assertEquals(ReturnT.SUCCESS_CODE, log.getHandleCode());
        assertEquals(server.baseUrl(), log.getExecutorAddress());
    }

    @Test
    public void 关闭远端派发开关后显式地址也回退本地handler() throws Exception {
        final TestServer server = startServer(true, okResponder());
        final LocalCounterHandler local = new LocalCounterHandler();
        local.reset();
        context.getBeanFactory().registerSingleton("localHandler", local);
        properties.setRemoteDispatchEnabled(false);

        JobInfo job = job(63, "localHandler", "p-local", "demo-app");
        job.setExecutorAddress(server.baseUrl());
        job.setExecutorFailRetryCount(0);

        service.triggerJob(job);

        assertEquals(0, server.requests.size());
        assertEquals(1, local.calls.get());
        JobLog log = logService.saved.get(0);
        assertEquals(ReturnT.SUCCESS_CODE, log.getHandleCode());
    }

    @Test
    public void 无本地handler且无活跃远端执行器回退本地路径记EXECUTOR_NOT_FOUND() {
        JobInfo job = job(64, "notLocalHandler", null, "demo-app");
        job.setJobGroup(1);
        job.setExecutorFailRetryCount(0);

        service.triggerJob(job);

        assertEquals("没有可路由的 jobGroup 时不应查询注册表", 0, registryService.activeAddressesCalls.get());
        JobLog log = logService.saved.get(0);
        assertEquals("无活跃远端执行器 ⇒ 不主动远端尝试，沿用本地路径报 bean 未注册",
                TriggerCodeEnum.EXECUTOR_NOT_FOUND.getCode(), log.getHandleCode());
        assertTrue(log.getHandleMsg().contains("notLocalHandler"));
    }

    // ---- 工具与替身 ----

    private static JobInfo job(int id, String handler, String param, String appName) {
        JobInfo job = new JobInfo();
        job.setId(id);
        job.setJobGroup(1);
        job.setExecutorHandler(handler);
        job.setExecutorParam(param);
        job.setTriggerStatus(1);
        job.setTriggerType(TriggerTypeEnum.CRON.getCode());
        job.setMisfireStrategy("DO_NOTHING");
        job.setExecutorRouteStrategy(ExecutorRouteStrategyEnum.FIRST.getCode());
        return job;
    }

    private static JobGroup group(int id, String appName) {
        JobGroup group = new JobGroup();
        group.setId(id);
        group.setAppName(appName);
        group.setTitle(appName);
        return group;
    }

    private void inject(Object target, String field, Object value) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field declared = type.getDeclaredField(field);
                declared.setAccessible(true);
                declared.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(field);
    }

    private TestServer startServer(boolean record, StubResponder responder) throws IOException {
        TestServer server = new TestServer(responder);
        servers.add(server);
        return server;
    }

    private static StubResponder okResponder() {
        return new StubResponder() {
            public void respond(RecordedRequest req, HttpExchange exchange) throws IOException {
                writeJson(exchange, 200, "{\"code\":200,\"msg\":\"ok\"}");
            }
        };
    }

    private static void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static int closedPort() throws IOException {
        ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        int port = socket.getLocalPort();
        socket.close();
        return port;
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private interface StubResponder {
        void respond(RecordedRequest request, HttpExchange exchange) throws IOException;
    }

    private static final class RecordedRequest {
        String method;
        String path;
        String body;
        Map<String, String> headers = new LinkedHashMap<String, String>();

        String header(String name) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey().equalsIgnoreCase(name)) {
                    return e.getValue();
                }
            }
            return null;
        }
    }

    private static final class TestServer {
        final HttpServer server;
        final ExecutorService pool;
        final List<RecordedRequest> requests = new CopyOnWriteArrayList<RecordedRequest>();

        TestServer(final StubResponder responder) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            pool = Executors.newCachedThreadPool();
            server.setExecutor(pool);
            server.createContext("/remote-executor/run", new HttpHandler() {
                public void handle(HttpExchange exchange) throws IOException {
                    RecordedRequest req = new RecordedRequest();
                    req.method = exchange.getRequestMethod();
                    req.path = exchange.getRequestURI().getPath();
                    for (Map.Entry<String, List<String>> e : exchange.getRequestHeaders().entrySet()) {
                        req.headers.put(e.getKey(), e.getValue().isEmpty() ? "" : e.getValue().get(0));
                    }
                    req.body = readAll(exchange.getRequestBody());
                    requests.add(req);
                    try {
                        responder.respond(req, exchange);
                    } catch (IOException e) {
                        // 客户端超时/断开导致的写回失败不应影响桩线程
                    } finally {
                        exchange.close();
                    }
                }
            });
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void close() {
            server.stop(0);
            pool.shutdownNow();
        }
    }

    private static class LeaderFlag extends LeaderElector {
        volatile boolean value;

        LeaderFlag(boolean value) {
            this.value = value;
        }

        @Override
        public boolean isLeader() {
            return value;
        }
    }

    public static class LocalCounterHandler {
        static final AtomicInteger calls = new AtomicInteger();
        static volatile String lastParam;

        void reset() {
            calls.set(0);
            lastParam = null;
        }

        public void execute(String param) {
            calls.incrementAndGet();
            lastParam = param;
        }
    }

    public static class E2eHandler implements IJobHandler {
        static final AtomicInteger calls = new AtomicInteger();
        static volatile TriggerParam lastParam;

        @Override
        public ReturnT<String> execute(TriggerParam triggerParam) {
            calls.incrementAndGet();
            lastParam = triggerParam;
            return ReturnT.success();
        }
    }

    private static final class FakeAlarmService implements AlarmService {
        final AtomicInteger calls = new AtomicInteger();

        public void sendAlarm(JobInfo job, JobLog log) {
            calls.incrementAndGet();
        }
    }

    private static final class FakeJobLogService implements JobLogService {
        final List<JobLog> saved = new ArrayList<JobLog>();
        final Map<Long, JobLog> byId = new LinkedHashMap<Long, JobLog>();
        private long sequence = 100L;

        public synchronized long save(JobLog jobLog) {
            long id = ++sequence;
            jobLog.setId(id);
            saved.add(jobLog);
            byId.put(id, jobLog);
            return id;
        }

        public synchronized void update(JobLog jobLog) {
            byId.put(jobLog.getId(), jobLog);
        }

        public synchronized JobLog getById(long id) {
            return byId.get(id);
        }

        public List<JobLog> query(int jobGroup, int jobId, int handleCode, int limit) {
            return new ArrayList<JobLog>(saved);
        }

        public Stats statsBetween(Date startInclusive, Date endExclusive) {
            return Stats.empty();
        }

        public Map<String, Stats> dailyStatsSince(Date startInclusive) {
            return new LinkedHashMap<String, Stats>();
        }

        public int clearByJobId(int jobId) {
            return 0;
        }

        public int clearAll() {
            return 0;
        }

        public int clearLogByDays(int days) {
            return 0;
        }
    }

    private static final class FakeJobInfoService implements JobInfoService {
        public JobInfo getById(int id) {
            return null;
        }

        public List<JobInfo> getAll() {
            return Collections.emptyList();
        }

        public List<JobInfo> getByJobGroup(int jobGroup) {
            return Collections.emptyList();
        }

        public ReturnT<String> add(JobInfo jobInfo) {
            return ReturnT.success();
        }

        public ReturnT<String> update(JobInfo jobInfo) {
            return ReturnT.success();
        }

        public ReturnT<String> delete(int id) {
            return ReturnT.success();
        }

        public ReturnT<String> stop(int id) {
            return ReturnT.success();
        }

        public ReturnT<String> start(int id) {
            return ReturnT.success();
        }

        public ReturnT<String> trigger(int id) {
            return ReturnT.success();
        }

        public ReturnT<List<String>> nextTriggerTime(String cron) {
            return ReturnT.success(Collections.<String>emptyList());
        }

        public List<JobInfo> listRunning() {
            return Collections.emptyList();
        }

        public void updateTriggerTimes(int jobId, long lastTime, long nextTime) {
        }
    }

    private static final class FakeJobGroupService implements JobGroupService {
        final Map<Integer, JobGroup> groups = new LinkedHashMap<Integer, JobGroup>();

        public List<JobGroup> getAll() {
            return new ArrayList<JobGroup>(groups.values());
        }

        public JobGroup getById(int id) {
            return groups.get(id);
        }

        public JobGroup getByAppName(String appName) {
            for (JobGroup g : groups.values()) {
                if (appName != null && appName.equals(g.getAppName())) {
                    return g;
                }
            }
            return null;
        }

        public ReturnT<String> add(JobGroup jobGroup) {
            return ReturnT.success();
        }

        public ReturnT<String> update(JobGroup jobGroup) {
            return ReturnT.success();
        }

        public ReturnT<String> delete(int id) {
            return ReturnT.success();
        }

        public ReturnT<String> register(String appName, String address) {
            return ReturnT.success();
        }

        public List<String> getRegistryNodes(String appName) {
            return Collections.emptyList();
        }
    }

    private static final class FakeExecutorRegistryService implements ExecutorRegistryService {
        final Map<String, List<String>> active = new LinkedHashMap<String, List<String>>();
        final AtomicInteger activeAddressesCalls = new AtomicInteger();

        public ReturnT<String> beat(String appName, String address) {
            return ReturnT.success();
        }

        public ReturnT<String> remove(String appName, String address) {
            return ReturnT.success();
        }

        public int onlineGroupCount() {
            return active.size();
        }

        public List<Map<String, Object>> loadAll() {
            return Collections.emptyList();
        }

        @Override
        public List<String> activeAddresses(String appName) {
            activeAddressesCalls.incrementAndGet();
            List<String> addresses = active.get(appName);
            return addresses == null ? Collections.<String>emptyList() : new ArrayList<String>(addresses);
        }
    }
}
