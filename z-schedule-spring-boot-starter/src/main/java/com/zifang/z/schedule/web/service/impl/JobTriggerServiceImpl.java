package com.zifang.z.schedule.web.service.impl;

import com.zifang.z.meta.api.annotation.BizMethod;
import com.zifang.z.schedule.core.config.ScheduleProperties;
import com.zifang.z.schedule.core.enums.ExecutorRouteStrategyEnum;
import com.zifang.z.schedule.core.enums.TriggerCodeEnum;
import com.zifang.z.schedule.core.enums.TriggerTypeEnum;
import com.zifang.z.schedule.core.model.JobGroup;
import com.zifang.z.schedule.core.model.JobInfo;
import com.zifang.z.schedule.core.model.JobLog;
import com.zifang.z.schedule.core.model.ReturnT;
import com.zifang.z.schedule.core.param.TriggerParam;
import com.zifang.z.schedule.web.cluster.JobScheduleEngine;
import com.zifang.z.schedule.web.cluster.LeaderElector;
import com.zifang.z.schedule.web.remote.RemoteExecutorClient;
import com.zifang.z.schedule.web.remote.RemoteExecutorException;
import com.zifang.z.schedule.web.service.AlarmService;
import com.zifang.z.schedule.web.service.ExecutorRegistryService;
import com.zifang.z.schedule.web.service.JobGroupService;
import com.zifang.z.schedule.web.service.JobInfoService;
import com.zifang.z.schedule.web.service.JobLogService;
import com.zifang.z.schedule.web.service.JobTriggerService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 定时任务触发器 — 集群感知 + 独立调度引擎
 * <p>
 * <b>架构</b>：
 * <ul>
 *   <li>时间轮与线程池在 {@link JobScheduleEngine}；本类负责一次执行的生命周期：
 *       建日志 → 反射调 handler → 重试 → 回写结果/告警 → FIX_DELAY 重挂</li>
 *   <li>仅 Leader 节点排期（{@link LeaderElector}）；手动触发允许在任意节点执行</li>
 *   <li>启停单个任务走 {@code scheduleJob}/{@code unscheduleJob}，不再全表 reload</li>
 * </ul>
 */
@Service
public class JobTriggerServiceImpl implements JobTriggerService {

    private static final Logger logger = LogManager.getLogger(JobTriggerServiceImpl.class);

    @Resource
    private ApplicationContext applicationContext;
    @Resource
    @org.springframework.context.annotation.Lazy
    private JobLogService jobLogService;
    @Resource
    @org.springframework.context.annotation.Lazy
    private JobInfoService jobInfoService;
    @Resource
    @org.springframework.context.annotation.Lazy
    private AlarmService alarmService;
    @Resource
    private LeaderElector leaderElector;
    @Resource
    private ScheduleProperties scheduleProperties;
    @Resource
    @org.springframework.context.annotation.Lazy
    private JobGroupService jobGroupService;
    @Resource
    @org.springframework.context.annotation.Lazy
    private ExecutorRegistryService executorRegistryService;

    /** 远端执行器出站客户端（无状态，可直接 new；测试也可注入替身）。 */
    private RemoteExecutorClient remoteExecutorClient = new RemoteExecutorClient();

    /**
     * 调度引擎（独立线程池 + 时间轮）
     */
    private JobScheduleEngine engine;

    /**
     * 正在运行的执行：logId → 执行线程。kill 通过中断该线程生效，执行结束后必须移除。
     */
    private final Map<Long, Thread> runningExecutions = new ConcurrentHashMap<Long, Thread>();

    @PostConstruct
    @BizMethod(name = "init", module = "z-schedule", description = "", operation = BizMethod.Operation.CREATE)
    public void init() {
        engine = new JobScheduleEngine();
        engine.setJobInfoService(jobInfoService);
        engine.setJobTriggerService(this);
        engine.setLeaderElector(leaderElector);
        engine.setProperties(scheduleProperties);
        engine.start();
        logger.info("[z-schedule] JobTriggerService initialized, engine started");
    }

    /**
     * 引擎仅在测试/嵌入式场景下外部提供。
     */
    @BizMethod(name = "引擎仅在测试/嵌入式场景下外部提供", module = "z-schedule", description = "引擎仅在测试/嵌入式场景下外部提供。", operation = BizMethod.Operation.UPDATE)
    public void setEngine(JobScheduleEngine engine) {
        this.engine = engine;
    }

    @PreDestroy
    @BizMethod(name = "destroy", module = "z-schedule", description = "", operation = BizMethod.Operation.ACTION)
    public void destroy() {
        if (engine != null) {
            engine.stop();
        }
        runningExecutions.clear();
    }

    /**
     * 周期性 reconcile：兜住绕过本节点直接改 DB 的变更（其它节点 start/stop、SQL 手工改）。
     */
    @Scheduled(fixedDelay = 15_000L)
    @BizMethod(name = "周期性 reconcile：兜住绕过本节点直接改 DB 的变更（其它节点 start/stop、SQL 手工改）", module = "z-schedule", description = "周期性 reconcile：兜住绕过本节点直接改 DB 的变更（其它节点 start/stop、SQL 手工改）。", operation = BizMethod.Operation.ACTION)
    public void reloadRunningJobs() {
        if (!leaderElector.isLeader()) {
            return; // 非 Leader 不排期
        }
        engine.reloadJobs();
    }

    @Override
    @BizMethod(name = "registerJob", module = "z-schedule", description = "", operation = BizMethod.Operation.CREATE)
    public void registerJob(JobInfo jobInfo) {
        if (jobInfo == null) {
            logger.warn("Invalid job info, skip registration");
            return;
        }
        if (!leaderElector.isLeader()) {
            logger.info("[Follower] skip registerJob for jobId={}, leader 将在下次 reconcile 装载", jobInfo.getId());
            return;
        }
        if (engine.scheduleJob(jobInfo)) {
            logger.info("[Leader] jobId={} 已挂入时间轮, nextFire={}", jobInfo.getId(),
                    engine.nextFireTime(jobInfo.getId()));
        } else {
            logger.info("[Leader] jobId={} 未进入调度（cron 非法 / 已无未来触发时间 / 已停止）", jobInfo.getId());
        }
    }

    @Override
    @BizMethod(name = "cancelJob", module = "z-schedule", description = "", operation = BizMethod.Operation.ACTION)
    public void cancelJob(int jobId) {
        if (leaderElector.isLeader() && engine.isRunning()) {
            engine.unscheduleJob(jobId);
        }
        logger.info("cancelJob, jobId={}", jobId);
    }

    @Override
    @BizMethod(name = "completeJob", module = "z-schedule", description = "", operation = BizMethod.Operation.ACTION)
    public void completeJob(int jobId) {
        if (engine != null && engine.isRunning()) {
            engine.completeJob(jobId);
        }
        logger.debug("completeJob, jobId={}", jobId);
    }

    @Override
    @BizMethod(name = "killJob", module = "z-schedule", description = "", operation = BizMethod.Operation.ACTION)
    public void killJob(long logId) {
        Thread worker = runningExecutions.remove(logId);
        if (worker == null) {
            logger.warn("No running task found for logId={}", logId);
            return;
        }
        worker.interrupt();
        logger.info("Job killed, logId={}, thread={}", logId, worker.getName());
        JobLog log = jobLogService.getById(logId);
        if (log != null) {
            log.setHandleCode(TriggerCodeEnum.TIMEOUT.getCode());
            log.setHandleMsg("任务被终止");
            log.setHandleTime(new Date());
            jobLogService.update(log);
        }
    }

    /** 正在执行中的日志数（监控用）。 */
    @BizMethod(name = "正在执行中的日志数（监控用）", module = "z-schedule", description = "正在执行中的日志数（监控用）。", operation = BizMethod.Operation.ACTION)
    public int runningExecutionCount() {
        return runningExecutions.size();
    }

    @Override
    @BizMethod(name = "triggerJob", module = "z-schedule", description = "", operation = BizMethod.Operation.ACTION)
    public void triggerJob(JobInfo jobInfo) {
        executeJob(jobInfo);
    }

    /**
     * 执行一个任务：建日志 → 调 handler → 失败重试（指数退避）→ 回写结果与告警。
     */
    private void executeJob(JobInfo jobInfo) {
        Integer configuredRetries = jobInfo.getExecutorFailRetryCount();
        // null=这个 DTO 没经过持久层（外部直接构造/手工触发），按"不重试"处理
        int retryCount = configuredRetries == null || configuredRetries < 0 ? 0 : configuredRetries;
        int maxAttempts = retryCount + 1;
        long logId = 0L;
        String handler = jobInfo.getExecutorHandler();
        boolean handlerSpecified = handler != null && !handler.trim().isEmpty();
        boolean localHandlerAvailable = handlerSpecified && hasLocalHandler(handler);
        boolean remoteDispatch = handlerSpecified
                && shouldUseRemoteDispatch(jobInfo, localHandlerAvailable);

        try {
            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                boolean isRetry = attempt > 1;
                String logLabel = isRetry ? "重试第" + (attempt - 1) + "次" : "首次执行";

                JobLog log = new JobLog();
                log.setJobId(jobInfo.getId());
                log.setJobGroup(jobInfo.getJobGroup());
                log.setExecutorHandler(jobInfo.getExecutorHandler());
                log.setExecutorParam(jobInfo.getExecutorParam());
                log.setTriggerCode(TriggerCodeEnum.SUCCESS.getCode());
                log.setTriggerMsg(logLabel);
                log.setTriggerTime(new Date());
                log.setAlarmStatus(0);
                log.setHandleCode(0);
                log.setExecutorFailRetryCount(retryCount);
                logId = jobLogService.save(log);

                registerRunning(logId);
                long start = System.currentTimeMillis();
                try {
                    if (!handlerSpecified) {
                        finishFailure(jobInfo, log, "未指定 executorHandler", TriggerCodeEnum.INVALID_PARAM.getCode());
                        return; // 配置错误不重试
                    }
                    if (remoteDispatch) {
                        executeRemoteDispatch(jobInfo, log, logId);
                    } else {
                        executeHandler(handler, jobInfo, logId);
                    }
                    long costMs = System.currentTimeMillis() - start;
                    log.setHandleCode(ReturnT.SUCCESS_CODE);
                    String where = log.getExecutorAddress() == null || log.getExecutorAddress().trim().isEmpty()
                            ? "" : " @ " + log.getExecutorAddress();
                    log.setHandleMsg("执行成功,耗时 " + costMs + "ms" + where
                            + (isRetry ? " (" + logLabel + ")" : ""));
                    log.setHandleTime(new Date());
                    jobLogService.update(log);

                    triggerChildJobs(jobInfo);
                    return;

                } catch (InterruptedException e) {
                    finishFailure(jobInfo, log, "任务被中断/超时: " + describe(e),
                            TriggerCodeEnum.TIMEOUT.getCode());
                    Thread.currentThread().interrupt();
                    return;

                } catch (Throwable e) {
                    logger.error("Job execution failed, jobId={}, attempt={}/{}",
                            jobInfo.getId(), attempt, maxAttempts, e);
                    TriggerCodeEnum code = codeOfFailure(e);
                    finishFailure(jobInfo, log,
                            "执行失败" + (isRetry ? " (" + logLabel + ")" : "") + ": " + describe(e),
                            code.getCode());
                    if (attempt < maxAttempts) {
                        long delay = Math.min(1000L * (1L << (attempt - 1)), 30_000L);
                        Thread.sleep(delay);
                    }
                } finally {
                    unregisterRunning(logId);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            // FIX_DELAY 无论成功失败都要重挂，否则一次异常会让该任务永久停止调度
            if (engine != null && TriggerTypeEnum.FIX_DELAY.getCode().equals(jobInfo.getTriggerType())) {
                engine.completeJob(jobInfo.getId());
            }
        }
    }

    /**
     * 是否走远端 HTTP 派发：
     * <ol>
     *   <li>属性开关关闭 ⇒ 永不远端；</li>
     *   <li>任务显式配置了 executorAddress ⇒ 远端（地址列表即配置值）；</li>
     *   <li>否则仅当本 JVM 没有可用的本地 handler 且 jobGroup 下存在心跳活跃的注册执行器时走远端；</li>
     *   <li>其余情况保持原有本地 handler 派发，向后兼容。</li>
     * </ol>
     */
    private boolean shouldUseRemoteDispatch(JobInfo jobInfo, boolean localHandlerAvailable) {
        if (scheduleProperties != null && !scheduleProperties.isRemoteDispatchEnabled()) {
            return false;
        }
        if (hasText(jobInfo.getExecutorAddress())) {
            return true;
        }
        if (localHandlerAvailable) {
            return false;
        }
        return !resolveRegisteredAddresses(jobInfo).isEmpty();
    }

    private TriggerCodeEnum codeOfFailure(Throwable e) {
        if (e instanceof ExecutorNotFoundException) {
            return TriggerCodeEnum.EXECUTOR_NOT_FOUND;
        }
        if (e instanceof RemoteDispatchNotLeaderException) {
            return TriggerCodeEnum.EXECUTOR_BLOCKED;
        }
        if (e instanceof RemoteExecutorException) {
            RemoteExecutorException.Kind kind = ((RemoteExecutorException) e).getKind();
            if (kind == RemoteExecutorException.Kind.TIMEOUT) {
                return TriggerCodeEnum.TIMEOUT;
            }
            if (kind == RemoteExecutorException.Kind.NOT_FOUND) {
                return TriggerCodeEnum.EXECUTOR_NOT_FOUND;
            }
            return TriggerCodeEnum.FAIL;
        }
        return TriggerCodeEnum.FAIL;
    }

    private boolean hasLocalHandler(String handler) {
        if (applicationContext == null || handler == null) {
            return false;
        }
        try {
            return applicationContext.containsBean(handler);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private List<String> resolveAvailableAddresses(JobInfo jobInfo) {
        if (hasText(jobInfo.getExecutorAddress())) {
            return splitAddresses(jobInfo.getExecutorAddress());
        }
        return resolveRegisteredAddresses(jobInfo);
    }

    /**
     * 复用执行器心跳注册表：按 jobGroup → appName，只取 90 秒内有过心跳的活跃节点
     * （失联剔除口径来自 {@link ExecutorRegistryService#activeAddresses(String)}）。
     */
    private List<String> resolveRegisteredAddresses(JobInfo jobInfo) {
        if (jobGroupService == null || executorRegistryService == null) {
            return Collections.emptyList();
        }
        if (jobInfo.getJobGroup() <= 0) {
            return Collections.emptyList();
        }
        JobGroup group;
        try {
            group = jobGroupService.getById(jobInfo.getJobGroup());
        } catch (RuntimeException e) {
            logger.warn("Resolve executor group failed, jobGroup={}: {}", jobInfo.getJobGroup(), e.toString());
            return Collections.emptyList();
        }
        if (group == null || !hasText(group.getAppName())) {
            return Collections.emptyList();
        }
        List<String> active;
        try {
            active = executorRegistryService.activeAddresses(group.getAppName());
        } catch (RuntimeException e) {
            logger.warn("Query active executors failed, appName={}: {}", group.getAppName(), e.toString());
            return Collections.emptyList();
        }
        if (active == null || active.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<String>();
        for (String address : active) {
            if (hasText(address) && !out.contains(address.trim())) {
                out.add(address.trim());
            }
        }
        return out;
    }

    private void executeRemoteDispatch(JobInfo jobInfo, JobLog log, long logId) {
        if (leaderElector != null && !leaderElector.isLeader()) {
            throw new RemoteDispatchNotLeaderException("非 Leader 节点，不执行远端派发");
        }
        List<String> addresses = resolveAvailableAddresses(jobInfo);
        if (addresses.isEmpty()) {
            throw new ExecutorNotFoundException("未找到可用的远端执行器");
        }
        String strategy = jobInfo.getExecutorRouteStrategy();
        String path = scheduleProperties == null ? null : scheduleProperties.getRemoteDispatchPath();
        int connectTimeoutMs = scheduleProperties == null ? 0 : scheduleProperties.getRemoteDispatchConnectTimeoutMs();
        int readTimeoutMs = resolveRemoteReadTimeoutMs(jobInfo);
        if (connectTimeoutMs <= 0) {
            connectTimeoutMs = 3000;
        }
        if (readTimeoutMs > 0 && connectTimeoutMs > readTimeoutMs) {
            connectTimeoutMs = readTimeoutMs;
        }
        String accessToken = scheduleProperties == null ? null : scheduleProperties.getAccessToken();

        if (ExecutorRouteStrategyEnum.SHARDING_BROADCAST.getCode().equals(strategy)) {
            String routed = JobGroupServiceImpl.route(strategy, addresses, jobInfo.getId());
            List<String> targets = splitAddresses(routed);
            if (targets.isEmpty()) {
                targets = addresses;
            }
            RemoteExecutorException lastFailure = null;
            String lastSuccess = null;
            for (int i = 0; i < targets.size(); i++) {
                String target = targets.get(i);
                TriggerParam param = buildTriggerParam(jobInfo, logId);
                param.setBroadcastIndex(i);
                param.setBroadcastTotal(targets.size());
                try {
                    remoteExecutorClient.dispatch(target, path, param, connectTimeoutMs, readTimeoutMs, accessToken);
                    lastSuccess = target;
                } catch (RemoteExecutorException e) {
                    lastFailure = e;
                }
            }
            if (lastFailure != null) {
                log.setExecutorAddress(lastFailure.getAddress());
                throw lastFailure;
            }
            log.setExecutorAddress(lastSuccess);
            return;
        }

        String routed = JobGroupServiceImpl.route(strategy, addresses, jobInfo.getId());
        if (!hasText(routed)) {
            routed = addresses.get(0);
        }
        List<String> targets = new ArrayList<String>();
        if (ExecutorRouteStrategyEnum.FAILOVER.getCode().equals(strategy)) {
            // 故障转移：从 router 选中的那个开始，失败后再依次尝试其余节点
            targets.add(routed.trim());
            for (String address : addresses) {
                if (!address.equals(routed.trim()) && !targets.contains(address)) {
                    targets.add(address);
                }
            }
        } else {
            targets.add(routed.trim());
        }

        RemoteExecutorException lastFailure = null;
        for (String target : targets) {
            TriggerParam param = buildTriggerParam(jobInfo, logId);
            try {
                remoteExecutorClient.dispatch(target, path, param, connectTimeoutMs, readTimeoutMs, accessToken);
                log.setExecutorAddress(target);
                return;
            } catch (RemoteExecutorException e) {
                lastFailure = e;
                logger.warn("Remote dispatch failed, jobId={}, address={}: {}",
                        jobInfo.getId(), target, e.getMessage());
            }
        }
        if (lastFailure != null) {
            log.setExecutorAddress(lastFailure.getAddress());
            throw lastFailure;
        }
        throw new ExecutorNotFoundException("远端执行器派发失败: 无可用地址");
    }

    /** 任务级 executorTimeout(秒) 优先；未配置时用 z.schedule.remote-dispatch-timeout-ms。 */
    private int resolveRemoteReadTimeoutMs(JobInfo jobInfo) {
        Integer jobTimeoutSec = jobInfo.getExecutorTimeout();
        if (jobTimeoutSec != null && jobTimeoutSec > 0) {
            return jobTimeoutSec * 1000;
        }
        int configured = scheduleProperties == null ? 0 : scheduleProperties.getRemoteDispatchTimeoutMs();
        return configured > 0 ? configured : 10000;
    }

    private static List<String> splitAddresses(String raw) {
        if (!hasText(raw)) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<String>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty() && !out.contains(trimmed)) {
                out.add(trimmed);
            }
        }
        return out;
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private void finishFailure(JobInfo jobInfo, JobLog log, String message, int code) {
        log.setHandleCode(code);
        log.setHandleMsg(message);
        log.setHandleTime(new Date());
        log.setAlarmStatus(1);
        jobLogService.update(log);
        if (alarmService != null) {
            try {
                int statusBeforeAlarm = log.getAlarmStatus();
                alarmService.sendAlarm(jobInfo, log);
                // 只有 sendAlarm 真的改写了 alarmStatus 才值得再发一条 UPDATE：
                // 无条件重写曾让每条失败日志固定产生 2 条 UPDATE（250 真机百任务规模实测
                // 3.02 条语句/次，其中 2 条是 UPDATE），而默认的 DefaultAlarmService
                // 在没配邮箱时直接 return，第二次写的内容和第一次逐字节相同。
                if (log.getAlarmStatus() != statusBeforeAlarm) {
                    jobLogService.update(log); // 持久化 sendAlarm 改写后的 alarmStatus
                }
            } catch (Exception e) {
                logger.warn("[z-schedule] alarm failed, jobId={}: {}", jobInfo.getId(), e.toString());
            }
        }
    }

    private static String describe(Throwable e) {
        return e.getMessage() == null ? e.getClass().getName() : e.getMessage();
    }

    private void registerRunning(long logId) {
        if (logId > 0) {
            runningExecutions.put(logId, Thread.currentThread());
        }
    }

    private void unregisterRunning(long logId) {
        if (logId > 0) {
            runningExecutions.remove(logId);
        }
    }

    /**
     * 触发子任务（父任务执行成功后自动触发）。
     */
    private void triggerChildJobs(JobInfo parentJob) {
        String childJobIds = parentJob.getChildJobId();
        if (childJobIds == null || childJobIds.trim().isEmpty()) {
            return;
        }
        String[] ids = childJobIds.split(",");
        for (String idStr : ids) {
            try {
                int childId = Integer.parseInt(idStr.trim());
                JobInfo childJob = jobInfoService.getById(childId);
                if (childJob != null && childJob.getTriggerStatus() == 1) {
                    logger.info("Triggering child job, parentId={}, childId={}", parentJob.getId(), childId);
                    triggerJob(childJob);
                }
            } catch (NumberFormatException e) {
                logger.warn("Invalid child job id: {}", idStr);
            }
        }
    }

    private void executeHandler(String handler, JobInfo jobInfo, long logId) throws Exception {
        Object bean;
        try {
            bean = applicationContext.getBean(handler);
        } catch (NoSuchBeanDefinitionException e) {
            // 旧实现只打一条 warn 然后按"执行成功"回写日志，任务其实什么都没做
            throw new ExecutorNotFoundException("执行器 bean 未注册: " + handler);
        }
        if (bean == null) {
            throw new ExecutorNotFoundException("执行器 bean 为空: " + handler);
        }
        boolean wantsTriggerParam;
        Method executeMethod;
        try {
            executeMethod = bean.getClass().getMethod("execute", String.class);
            wantsTriggerParam = false;
        } catch (NoSuchMethodException notAStringHandler) {
            // 库里唯一的 handler 契约是 IJobHandler.execute(TriggerParam)：接口随 z-schedule-core
            // 一起发布，但此前这一步只找 execute(String)，所以照接口文档写的业务方会在**派发**这一步
            // 拿到 NoSuchMethodException，日志记成一次普通"执行失败"——接口在库里却没人能实现它。
            try {
                executeMethod = bean.getClass().getMethod("execute", TriggerParam.class);
                wantsTriggerParam = true;
            } catch (NoSuchMethodException neither) {
                throw new ExecutorNotFoundException("执行器 bean 没有可调用的 execute(String) 或 "
                        + "execute(TriggerParam): " + handler + " (" + bean.getClass().getName() + ")");
            }
        }
        try {
            Object result = executeMethod.invoke(bean,
                    wantsTriggerParam ? buildTriggerParam(jobInfo, logId) : (Object) jobInfo.getExecutorParam());
            // 接口版是**有返回**的：handler 自己说失败（ReturnT.fail）就不能回写成成功。
            if (result instanceof ReturnT && ((ReturnT<?>) result).getCode() != ReturnT.SUCCESS_CODE) {
                ReturnT<?> ret = (ReturnT<?>) result;
                throw new RuntimeException("handler 返回非成功码 " + ret.getCode() + ": " + ret.getMsg());
            }
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof InterruptedException) {
                throw (InterruptedException) cause;
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new RuntimeException(cause);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static TriggerParam buildTriggerParam(JobInfo jobInfo, long logId) {
        TriggerParam param = new TriggerParam();
        param.setJobId(jobInfo.getId());
        param.setExecutorHandler(jobInfo.getExecutorHandler());
        param.setExecutorParams(jobInfo.getExecutorParam());
        param.setExecutorBlockStrategy(jobInfo.getExecutorBlockStrategy());
        param.setExecutorTimeout(orZero(jobInfo.getExecutorTimeout()));
        param.setExecutorFailRetryCount(orZero(jobInfo.getExecutorFailRetryCount()));
        param.setLogId(logId);
        param.setLogDateTime(jobInfo.getTriggerLastTime());
        // 派发只在本 JVM 内发生 ⇒ 这次执行就是"唯一那一片"。留 0/0 会让按分片写的
        // handler 一行都不做（它的循环通常是 for (i = index; i < total; i += total)）。
        param.setBroadcastIndex(0);
        param.setBroadcastTotal(1);
        return param;
    }

    /** #11 之后这两个字段是装箱的：库里没值就是 null，直接喂给 int setter 会变成派发期 NPE。 */
    private static int orZero(Integer value) {
        return value == null ? 0 : value;
    }

    /** handler bean 缺失，与"业务执行异常"区分开，便于日志里落到 EXECUTOR_NOT_FOUND。 */
    static class ExecutorNotFoundException extends RuntimeException {
        ExecutorNotFoundException(String message) {
            super(message);
        }
    }

    /** 非 Leader 节点不允许做远端派发（集群内只有 Leader 负责出站分发）。 */
    static class RemoteDispatchNotLeaderException extends RuntimeException {
        RemoteDispatchNotLeaderException(String message) {
            super(message);
        }
    }
}



