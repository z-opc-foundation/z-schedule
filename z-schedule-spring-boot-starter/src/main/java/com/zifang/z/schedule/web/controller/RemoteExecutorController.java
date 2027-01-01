package com.zifang.z.schedule.web.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zifang.z.schedule.core.model.ReturnT;
import com.zifang.z.schedule.core.param.TriggerParam;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.context.ApplicationContext;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 远端执行器接收端点（执行器侧同步返回执行结果）。
 * <p>
 * 调度中心通过 {@code RemoteExecutorClient} 把 {@link TriggerParam} POST 到
 * {@code /remote-executor/run}；本端点在本 JVM 的 {@code ApplicationContext} 里按
 * {@code executorHandler} 找到 handler bean 并同步执行，直接把结果回给调度中心。
 * <p>
 * <b>为什么路径不是 {@code /executor/**}</b>：{@code /executor/run}、{@code /executor/callback}
 * 是调度中心管理面已有的执行器回调 API（{@link ExecutorCallbackController}），
 * 远端执行器接收端点必须与它们区分开，避免同一进程/同一路径上语义打架。
 * <p>
 * 鉴权：沿用全局 {@code TokenAuthFilter}；调度中心配置了 accessToken 时会在请求头
 * {@code X-Access-Token} 里携带。
 */
@RestController
@RequestMapping("/remote-executor")
public class RemoteExecutorController {

    private static final Logger logger = LogManager.getLogger(RemoteExecutorController.class);

    private static final ObjectMapper PARAM_MAPPER = new ObjectMapper();

    private final ApplicationContext applicationContext;

    public RemoteExecutorController(ApplicationContext applicationContext) {
        this.applicationContext = applicationContext;
    }

    /**
     * 自己按 camelCase 反序列化：宿主（z-team JacksonConfig）可能把全局 ObjectMapper 设成 SNAKE_CASE，
     * 而 RemoteExecutorClient 固定发 camelCase 字段（jobId/executorHandler），直接 @RequestBody
     * 在 SNAKE_CASE 宿主下会全丢字段（实测 jobId=0 → 400 jobId 不能为空）。
     */
    @PostMapping("/run")
    public ReturnT<Map<String, Object>> run(@RequestBody(required = false) String body) {
        TriggerParam triggerParam;
        try {
            triggerParam = body == null || body.trim().isEmpty()
                    ? new TriggerParam() : PARAM_MAPPER.readValue(body, TriggerParam.class);
        } catch (Exception e) {
            return ReturnT.fail(400, "请求体解析失败: " + describe(e));
        }
        if (triggerParam == null || triggerParam.getJobId() <= 0) {
            return ReturnT.fail(400, "jobId 不能为空");
        }
        String handler = triggerParam.getExecutorHandler();
        if (handler == null || handler.trim().isEmpty()) {
            return ReturnT.fail(400, "executorHandler 不能为空");
        }
        long start = System.currentTimeMillis();
        Object bean;
        try {
            bean = applicationContext.getBean(handler);
        } catch (NoSuchBeanDefinitionException e) {
            return ReturnT.fail(404, "执行器 bean 未注册: " + handler);
        }
        if (bean == null) {
            return ReturnT.fail(404, "执行器 bean 为空: " + handler);
        }

        boolean wantsTriggerParam;
        Method executeMethod;
        try {
            executeMethod = bean.getClass().getMethod("execute", String.class);
            wantsTriggerParam = false;
        } catch (NoSuchMethodException notAStringHandler) {
            try {
                executeMethod = bean.getClass().getMethod("execute", TriggerParam.class);
                wantsTriggerParam = true;
            } catch (NoSuchMethodException neither) {
                return ReturnT.fail(404, "执行器 bean 没有可调用的 execute(String) 或 "
                        + "execute(TriggerParam): " + handler + " (" + bean.getClass().getName() + ")");
            }
        }

        long costMs;
        try {
            Object result = executeMethod.invoke(bean,
                    wantsTriggerParam ? triggerParam : (Object) triggerParam.getExecutorParams());
            if (result instanceof ReturnT && ((ReturnT<?>) result).getCode() != ReturnT.SUCCESS_CODE) {
                ReturnT<?> ret = (ReturnT<?>) result;
                return ReturnT.fail(ret.getCode() == ReturnT.SUCCESS_CODE ? 500 : ret.getCode(),
                        "handler 返回非成功码 " + ret.getCode() + ": " + ret.getMsg());
            }
            costMs = System.currentTimeMillis() - start;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof InterruptedException) {
                return ReturnT.fail(502, "任务被中断/超时: " + describe(cause));
            }
            logger.warn("Remote executor handler failed, jobId={}, handler={}", triggerParam.getJobId(), handler, cause);
            return ReturnT.fail(500, "执行失败: " + describe(cause));
        } catch (ReflectiveOperationException e) {
            return ReturnT.fail(500, "执行失败: " + describe(e));
        }

        Map<String, Object> content = new LinkedHashMap<String, Object>();
        content.put("handleCode", ReturnT.SUCCESS_CODE);
        content.put("handleMsg", "执行成功,耗时 " + costMs + "ms");
        content.put("costMs", costMs);
        return ReturnT.success("执行成功,耗时 " + costMs + "ms", content);
    }

    private static String describe(Throwable e) {
        return e.getMessage() == null ? e.getClass().getName() : e.getMessage();
    }
}
