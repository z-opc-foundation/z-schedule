package com.zifang.z.schedule.core.config;

/**
 * 调度系统配置属性
 * <p>
 * 对应 Spring 配置前缀: z.schedule
 */
public class ScheduleProperties {

    // ---- Token 认证 ----

    /**
     * 调度中心与执行器通信的 Token（非空时启用验证）
     */
    private String accessToken = "";

    // ---- 暴露面 ----

    /**
     * 是否暴露<b>根级裸路径</b>的管理面（{@code /jobinfo}、{@code /jobgroup}、{@code /joblog}、
     * {@code /glue}、{@code /user}）。
     *
     * <p><b>默认 false 是安全默认</b>。原因：这些 controller 的类注释写着「鉴权: 由调度管理端统一拦截」，
     * 而这个前提只在<b>独立部署</b>的 z-schedule-admin 里成立——它自己带登录口与前端，
     * 裸路径就是它的正式 API 形状。starter 被嵌进聚合宿主（例如 z-opc 的单 JVM 聚合）时，
     * 那句前提没有任何承接方：宿主的登录闸门按路径前缀匹配（z-opc 侧是斜杠 + 双星号 + api + 双星号那种形态），
     * 根级裸路径一条都不匹配 ⇒ 匿名直达业务层，含写端点。
     *
     * <p>所以嵌入式用法应当：<b>关掉裸路径（保持默认），改走 {@code /api/schedule/**} 别名</b>，
     * 那条路径落在宿主的登录闸门内。独立部署的 z-schedule-admin 需要裸路径，
     * 在自己的 application.yml 里显式置 {@code z.schedule.expose-bare-paths=true}。
     *
     * <p>本开关<b>只影响管理面</b>：{@code /executor/**}（执行器 M2M 回调，没有用户会话）
     * 与 {@code /dashboard*}（根级页面路径）不受它影响——关掉它们会打断执行器注册链路。
     */
    private boolean exposeBarePaths = false;

    // ---- 线程池配置 ----

    /**
     * 快任务线程池最大线程数
     */
    private int triggerPoolFastMax = 200;

    /**
     * 慢任务线程池最大线程数
     */
    private int triggerPoolSlowMax = 200;

    /**
     * 慢任务判定阈值（ms），超过此耗时的任务将被降级到慢线程池
     */
    private long triggerPoolSlowThreshold = 5000L;

    // ---- 日志清理 ----

    /**
     * 调度日志保留天数（最小 7 天）
     */
    private int logRetentionDays = 30;

    // ---- 超时配置 ----

    /**
     * 任务执行默认超时时间（秒），0=不限制
     */
    private int executorTimeout = 0;

    // ---- 远端执行器派发（HTTP 出站） ----

    /**
     * 是否启用远端执行器 HTTP 派发。默认 true，但只有在任务显式配置了 executorAddress，
     * 或者本 JVM 没有可用的本地 handler 且该任务分组存在心跳活跃的远端执行器时才会走远端；
     * 本地 handler 可用的任务保持原有的进程内执行路径，保证向后兼容。
     */
    private boolean remoteDispatchEnabled = true;

    /**
     * 远端执行器接收端点的路径（追加在执行器地址之后）。
     * 刻意不放在管理面的 /executor/** 下，避免与调度中心的 /executor/run、/executor/callback 冲突。
     */
    private String remoteDispatchPath = "/remote-executor/run";

    /**
     * 远端派发连接超时（毫秒）
     */
    private int remoteDispatchConnectTimeoutMs = 3000;

    /**
     * 远端派发默认读取/执行超时（毫秒）。任务配置了 executorTimeout(秒) 时以任务配置为准。
     */
    private int remoteDispatchTimeoutMs = 10000;

    // ---- 国际化 ----

    /**
     * 调度中心语言: zh_CN / en
     */
    private String i18n = "zh_CN";

    // ---- 告警通道（z-msg 出站 HTTP） ----

    /**
     * 告警配置（默认不启用任何外部通道，由 {@code ZScheduleAutoConfiguration} 读取）。
     */
    private AlarmProperties alarm = new AlarmProperties();

    /**
     * 告警配置载体：{@code z.schedule.alarm.*}。
     */
    public static class AlarmProperties {

        private ZMsgAlarmProperties zmsg = new ZMsgAlarmProperties();

        public ZMsgAlarmProperties getZmsg() {
            return zmsg;
        }

        public void setZmsg(ZMsgAlarmProperties zmsg) {
            this.zmsg = zmsg;
        }
    }

    /**
     * z-msg 告警通道配置：{@code z.schedule.alarm.zmsg.*}。
     *
     * <p>默认 {@code enabled=false}：不配置就保持内置兜底（只记账不发消息）。
     * 启用时必须同时配齐 {@code base-url} 与 {@code api-key}（作为 {@code X-Api-Key} 请求头发给
     * z-msg），缺任何一项都退回内置兜底，避免半配置状态下把告警记成已发送。
     *
     * <p>凭据（{@code api-key}）只进请求头，<b>不得出现在任何日志里</b>；建议经环境变量注入。
     */
    public static class ZMsgAlarmProperties {

        /**
         * 是否启用 z-msg HTTP 告警通道（默认 false）。
         */
        private boolean enabled = false;

        /**
         * z-msg 服务 base URL，例如 {@code http://z-msg.z-msg.svc:8888}。没写协议时按 http:// 处理。
         */
        private String baseUrl = "";

        /**
         * 调用 z-msg 的客户端 AK 明文，作为 {@code X-Api-Key} 请求头（z-msg 库里只存摘要）。
         */
        private String apiKey = "";

        /**
         * 直发端点路径，默认 {@code /api/msg/send}。机器对机器且宿主已豁免 SSO 闸门时
         * 可改成 {@code /api/msg/open/send}（该端点只认 AK）。
         */
        private String path = "/api/msg/send";

        /**
         * 投递通道，默认 EMAIL（告警邮箱走 z-msg 的邮件通道）。
         */
        private String channel = "EMAIL";

        /**
         * 归档用的业务类型，默认 SCHEDULE_ALARM。
         */
        private String bizType = "SCHEDULE_ALARM";

        /**
         * 连接超时（毫秒）。
         */
        private int connectTimeoutMs = 3000;

        /**
         * 读取超时（毫秒）。
         */
        private int readTimeoutMs = 10000;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }

        public String getChannel() {
            return channel;
        }

        public void setChannel(String channel) {
            this.channel = channel;
        }

        public String getBizType() {
            return bizType;
        }

        public void setBizType(String bizType) {
            this.bizType = bizType;
        }

        public int getConnectTimeoutMs() {
            return connectTimeoutMs;
        }

        public void setConnectTimeoutMs(int connectTimeoutMs) {
            this.connectTimeoutMs = connectTimeoutMs;
        }

        public int getReadTimeoutMs() {
            return readTimeoutMs;
        }

        public void setReadTimeoutMs(int readTimeoutMs) {
            this.readTimeoutMs = readTimeoutMs;
        }
    }

    public AlarmProperties getAlarm() {
        return alarm;
    }

    public void setAlarm(AlarmProperties alarm) {
        this.alarm = alarm;
    }

    public String getAccessToken() {
        return accessToken;
    }

    public void setAccessToken(String accessToken) {
        this.accessToken = accessToken;
    }

    public boolean isExposeBarePaths() {
        return exposeBarePaths;
    }

    public void setExposeBarePaths(boolean exposeBarePaths) {
        this.exposeBarePaths = exposeBarePaths;
    }

    public int getTriggerPoolFastMax() {
        return triggerPoolFastMax;
    }

    public void setTriggerPoolFastMax(int triggerPoolFastMax) {
        this.triggerPoolFastMax = triggerPoolFastMax;
    }

    public int getTriggerPoolSlowMax() {
        return triggerPoolSlowMax;
    }

    public void setTriggerPoolSlowMax(int triggerPoolSlowMax) {
        this.triggerPoolSlowMax = triggerPoolSlowMax;
    }

    public long getTriggerPoolSlowThreshold() {
        return triggerPoolSlowThreshold;
    }

    public void setTriggerPoolSlowThreshold(long triggerPoolSlowThreshold) {
        this.triggerPoolSlowThreshold = triggerPoolSlowThreshold;
    }

    public int getLogRetentionDays() {
        return logRetentionDays;
    }

    public void setLogRetentionDays(int logRetentionDays) {
        this.logRetentionDays = logRetentionDays;
    }

    public int getExecutorTimeout() {
        return executorTimeout;
    }

    public void setExecutorTimeout(int executorTimeout) {
        this.executorTimeout = executorTimeout;
    }

    public boolean isRemoteDispatchEnabled() {
        return remoteDispatchEnabled;
    }

    public void setRemoteDispatchEnabled(boolean remoteDispatchEnabled) {
        this.remoteDispatchEnabled = remoteDispatchEnabled;
    }

    public String getRemoteDispatchPath() {
        return remoteDispatchPath;
    }

    public void setRemoteDispatchPath(String remoteDispatchPath) {
        this.remoteDispatchPath = remoteDispatchPath;
    }

    public int getRemoteDispatchConnectTimeoutMs() {
        return remoteDispatchConnectTimeoutMs;
    }

    public void setRemoteDispatchConnectTimeoutMs(int remoteDispatchConnectTimeoutMs) {
        this.remoteDispatchConnectTimeoutMs = remoteDispatchConnectTimeoutMs;
    }

    public int getRemoteDispatchTimeoutMs() {
        return remoteDispatchTimeoutMs;
    }

    public void setRemoteDispatchTimeoutMs(int remoteDispatchTimeoutMs) {
        this.remoteDispatchTimeoutMs = remoteDispatchTimeoutMs;
    }

    public String getI18n() {
        return i18n;
    }

    public void setI18n(String i18n) {
        this.i18n = i18n;
    }
}
