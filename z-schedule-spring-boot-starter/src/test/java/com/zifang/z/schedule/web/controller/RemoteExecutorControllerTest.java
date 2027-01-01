package com.zifang.z.schedule.web.controller;

import com.zifang.z.schedule.core.handler.IJobHandler;
import com.zifang.z.schedule.core.model.ReturnT;
import com.zifang.z.schedule.core.param.TriggerParam;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import org.springframework.context.support.StaticApplicationContext;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 执行器侧接收端点 {@link RemoteExecutorController} 的行为测试：
 * 同步调用本地 handler 并直接把结果/错误码回给调度中心。
 */
public class RemoteExecutorControllerTest {

    @Test
    public void 成功执行_String形态handler() {
        StaticApplicationContext ctx = new StaticApplicationContext();
        StringHandler handler = new StringHandler();
        ctx.getBeanFactory().registerSingleton("stringHandler", handler);
        RemoteExecutorController controller = new RemoteExecutorController(ctx);

        ReturnT<Map<String, Object>> ret = controller.run(json(param(101, "stringHandler", "payload", 777L)));

        assertEquals(ReturnT.SUCCESS_CODE, ret.getCode());
        assertEquals(1, handler.calls.get());
        assertEquals("payload", handler.lastParam);
        assertNotNull(ret.getContent());
        assertEquals(ReturnT.SUCCESS_CODE, ret.getContent().get("handleCode"));
        assertTrue(String.valueOf(ret.getContent().get("handleMsg")).contains("ms"));
    }

    @Test
    public void 成功执行_TriggerParam形态handler并完整透传参数() {
        StaticApplicationContext ctx = new StaticApplicationContext();
        InterfaceHandler handler = new InterfaceHandler();
        ctx.getBeanFactory().registerSingleton("interfaceHandler", handler);
        RemoteExecutorController controller = new RemoteExecutorController(ctx);

        TriggerParam param = param(102, "interfaceHandler", "payload-2", 888L);
        param.setBroadcastIndex(1);
        param.setBroadcastTotal(3);
        param.setExecutorTimeout(9);
        ReturnT<Map<String, Object>> ret = controller.run(json(param));

        assertEquals(ReturnT.SUCCESS_CODE, ret.getCode());
        assertEquals(1, handler.calls.get());
        assertNotNull(handler.lastParam);
        assertEquals(102, handler.lastParam.getJobId());
        assertEquals(888L, handler.lastParam.getLogId());
        assertEquals(1, handler.lastParam.getBroadcastIndex());
        assertEquals(3, handler.lastParam.getBroadcastTotal());
        assertEquals(9, handler.lastParam.getExecutorTimeout());
        assertEquals("payload-2", handler.lastParam.getExecutorParams());
    }

    @Test
    public void handler返回非成功码映射为失败() {
        StaticApplicationContext ctx = new StaticApplicationContext();
        ctx.getBeanFactory().registerSingleton("failHandler", new IJobHandler() {
            public ReturnT<String> execute(TriggerParam triggerParam) {
                return ReturnT.fail(409, "业务冲突");
            }
        });
        RemoteExecutorController controller = new RemoteExecutorController(ctx);

        ReturnT<Map<String, Object>> ret = controller.run(json(param(103, "failHandler", null, 1L)));

        assertEquals(409, ret.getCode());
        assertTrue(ret.getMsg().contains("业务冲突"));
    }

    @Test
    public void handler抛异常映射为500() {
        StaticApplicationContext ctx = new StaticApplicationContext();
        ctx.getBeanFactory().registerSingleton("boomHandler", new StringHandler() {
            @Override
            public void execute(String param) {
                throw new IllegalStateException("boom-remote");
            }
        });
        RemoteExecutorController controller = new RemoteExecutorController(ctx);

        ReturnT<Map<String, Object>> ret = controller.run(json(param(104, "boomHandler", null, 1L)));

        assertEquals(500, ret.getCode());
        assertTrue(ret.getMsg().contains("boom-remote"));
    }

    @Test
    public void handler不存在返回404() {
        StaticApplicationContext ctx = new StaticApplicationContext();
        RemoteExecutorController controller = new RemoteExecutorController(ctx);

        ReturnT<Map<String, Object>> ret = controller.run(json(param(105, "missingHandler", null, 1L)));

        assertEquals(404, ret.getCode());
        assertTrue(ret.getMsg().contains("missingHandler"));
    }

    @Test
    public void 非法参数返回400() {
        StaticApplicationContext ctx = new StaticApplicationContext();
        RemoteExecutorController controller = new RemoteExecutorController(ctx);

        assertEquals(400, controller.run(null).getCode());
        assertEquals(400, controller.run(json(param(0, "any", null, 1L))).getCode());
        assertEquals(400, controller.run(json(param(106, "  ", null, 1L))).getCode());
    }

    @Test
    public void 没有可调用execute方法返回404并说明契约() {
        StaticApplicationContext ctx = new StaticApplicationContext();
        ctx.getBeanFactory().registerSingleton("noExec", new Object());
        RemoteExecutorController controller = new RemoteExecutorController(ctx);

        ReturnT<Map<String, Object>> ret = controller.run(json(param(107, "noExec", null, 1L)));

        assertEquals(404, ret.getCode());
        assertTrue(ret.getMsg().contains("execute(String)"));
        assertTrue(ret.getMsg().contains("TriggerParam"));
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private static String json(TriggerParam param) {
        try {
            return JSON.writeValueAsString(param);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static TriggerParam param(int jobId, String handler, String params, long logId) {
        TriggerParam param = new TriggerParam();
        param.setJobId(jobId);
        param.setExecutorHandler(handler);
        param.setExecutorParams(params);
        param.setLogId(logId);
        return param;
    }

    public static class StringHandler {
        final AtomicInteger calls = new AtomicInteger();
        volatile String lastParam;

        public void execute(String param) {
            calls.incrementAndGet();
            lastParam = param;
        }
    }

    public static class InterfaceHandler implements IJobHandler {
        final AtomicInteger calls = new AtomicInteger();
        volatile TriggerParam lastParam;

        @Override
        public ReturnT<String> execute(TriggerParam triggerParam) {
            calls.incrementAndGet();
            lastParam = triggerParam;
            return ReturnT.success();
        }
    }
}
