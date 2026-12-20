package com.zifang.z.schedule.web.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zifang.z.schedule.core.config.ScheduleProperties;
import com.zifang.z.schedule.core.model.JobInfo;
import com.zifang.z.schedule.core.model.JobLog;
import com.zifang.z.schedule.web.service.AlarmService;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 真正通过 z-msg 出站 HTTP 端点（默认 {@code POST /api/msg/send}）发送告警邮件的
 * {@link AlarmService} 实现。
 *
 * <p><b>什么时候才会被装出来</b>：由 {@code ZScheduleAutoConfiguration.AlarmServiceConfiguration}
 * 按 {@code z.schedule.alarm.zmsg.enabled=true} 且 {@code base-url} / {@code api-key} 均非空时注册
 * （bean 名仍叫 {@code alarmService}）；没配或只配了一半时一切照旧，退回
 * {@link DefaultAlarmService} 的兜底行为。和兜底实现一样，本类<b>刻意不带 {@code @Component}</b>，
 * 避免被 {@code @ComponentScan} 抢先注册。
 *
 * <p><b>请求格式严格对齐 z-msg {@code MsgSendRequest} / {@code POST /api/msg/send}</b>：
 * <ul>
 *   <li>请求头：{@code Content-Type: application/json;charset=UTF-8}、{@code Accept: application/json}、
 *       {@code X-Api-Key: <api-key>}（客户端 AK，z-msg 按 sha-256 摘要校验）；</li>
 *   <li>请求体（snake_case 键，与 z-msg 服务端 DTO 一致）：{@code channel}（默认 {@code EMAIL}）、
 *       {@code receiver}（收件邮箱）、{@code subject}、{@code content}、{@code biz_type}、
 *       {@code idempotency_key}；</li>
 *   <li>成功判定：HTTP 2xx <b>且</b>响应 JSON {@code success=true}（业务 {@code code} 若存在则须为 200，
 *       z-msg 失败时是 HTTP 4xx/5xx + {@code success=false}）。只有两者都满足才置
 *       {@code alarm_status=2}，其余一切情况（非 2xx、业务失败、超时、不可达、非 JSON）一律置 3，
 *       绝不谎报成功。</li>
 * </ul>
 *
 * <p><b>凭据不落日志</b>：{@code api-key} 只写进请求头，日志里只出现端点、jobId、logId、收件人、
 * HTTP 状态码与截断后的响应摘要。
 */
public class ZMsgAlarmService implements AlarmService {

    private static final Logger log = LogManager.getLogger(ZMsgAlarmService.class);

    private static final int DEFAULT_CONNECT_TIMEOUT_MS = 3000;
    private static final int DEFAULT_READ_TIMEOUT_MS = 10000;
    private static final String DEFAULT_PATH = "/api/msg/send";
    private static final String DEFAULT_CHANNEL = "EMAIL";
    private static final String DEFAULT_BIZ_TYPE = "SCHEDULE_ALARM";
    private static final int MAX_RESPONSE_BYTES = 256 * 1024;
    private static final int MAX_LOG_BODY_CHARS = 200;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private final String baseUrl;
    private final String apiKey;
    private final String path;
    private final String channel;
    private final String bizType;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;

    public ZMsgAlarmService(ScheduleProperties.ZMsgAlarmProperties props) {
        ScheduleProperties.ZMsgAlarmProperties p = props == null ? new ScheduleProperties.ZMsgAlarmProperties() : props;
        this.baseUrl = normalizeBase(p.getBaseUrl());
        this.apiKey = trimToEmpty(p.getApiKey());
        this.path = normalizePath(p.getPath());
        this.channel = trimToEmpty(p.getChannel()).isEmpty() ? DEFAULT_CHANNEL : p.getChannel().trim();
        this.bizType = trimToEmpty(p.getBizType()).isEmpty() ? DEFAULT_BIZ_TYPE : p.getBizType().trim();
        this.connectTimeoutMs = p.getConnectTimeoutMs() > 0 ? p.getConnectTimeoutMs() : DEFAULT_CONNECT_TIMEOUT_MS;
        this.readTimeoutMs = p.getReadTimeoutMs() > 0 ? p.getReadTimeoutMs() : DEFAULT_READ_TIMEOUT_MS;
    }

    @Override
    public void sendAlarm(JobInfo job, JobLog alarmLog) {
        if (job == null || alarmLog == null) {
            return;
        }

        String alarmEmail = job.getAlarmEmail();
        int jobId = job.getId();

        List<String> emails = parseEmails(alarmEmail);
        if (emails.isEmpty()) {
            log.warn("[z-schedule] No alarm email configured for job={}", jobId);
            return;
        }

        if (baseUrl.isEmpty() || apiKey.isEmpty()) {
            // 配置不完整属于装配/运维错误：不抛异常、不改状态语义，但明说告警没发出去。
            alarmLog.setAlarmStatus(3);
            log.warn("[z-schedule] z-msg 告警通道配置不完整（base-url 或 api-key 为空），"
                    + "job={} 告警未发出（alarm_status=3）", jobId);
            return;
        }

        String endpoint = baseUrl + path;
        String subject = buildSubject(job, alarmLog);
        String idempotencyKey = buildIdempotencyKey(alarmLog);

        boolean allSuccess = true;
        for (String email : emails) {
            String content = buildContent(job, alarmLog, email);
            boolean ok = sendOne(endpoint, email, subject, content, idempotencyKey, jobId, alarmLog.getId());
            if (!ok) {
                allSuccess = false;
            }
        }

        alarmLog.setAlarmStatus(allSuccess ? 2 : 3);
        if (allSuccess) {
            log.info("[z-schedule] 告警已通过 z-msg 发出 job={} logId={} emails={}（alarm_status=2）",
                    jobId, alarmLog.getId(), join(emails));
        } else {
            log.warn("[z-schedule] 告警通过 z-msg 发送失败 job={} logId={} emails={}（alarm_status=3）",
                    jobId, alarmLog.getId(), join(emails));
        }
    }

    private boolean sendOne(String endpoint, String receiver, String subject, String content,
                            String idempotencyKey, int jobId, long logId) {
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("channel", channel);
        body.put("receiver", receiver);
        body.put("subject", subject);
        body.put("content", content);
        body.put("biz_type", bizType);
        if (idempotencyKey != null) {
            body.put("idempotency_key", idempotencyKey);
        }

        byte[] payload;
        try {
            payload = objectMapper.writeValueAsBytes(body);
        } catch (Exception e) {
            log.warn("[z-schedule] 构造 z-msg 告警请求体失败 job={} logId={}: {}", jobId, logId, describe(e));
            return false;
        }

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(endpoint).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setInstanceFollowRedirects(false);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8");
            conn.setRequestProperty("Accept", "application/json");
            // 凭据只进请求头，不进任何日志
            conn.setRequestProperty("X-Api-Key", apiKey);
            // 注意：不要用 setFixedLengthStreamingMode —— JDK 在 401 时会尝试认证重发，
            // streaming 模式下会抛 HttpRetryException 把 401 正文吞掉。默认缓冲模式即可。
            try (OutputStream out = conn.getOutputStream()) {
                out.write(payload);
            }

            int status = conn.getResponseCode();
            String responseBody = readAll(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
            boolean ok = judgeSuccess(status, responseBody);
            if (!ok) {
                log.warn("[z-schedule] z-msg 告警发送失败 job={} logId={} endpoint={} httpStatus={} body={}",
                        jobId, logId, endpoint, status, abbreviate(responseBody));
            }
            return ok;
        } catch (IOException e) {
            log.warn("[z-schedule] z-msg 告警调用异常 job={} logId={} endpoint={}: {}",
                    jobId, logId, endpoint, describe(e));
            return false;
        } catch (RuntimeException e) {
            log.warn("[z-schedule] z-msg 告警调用异常 job={} logId={} endpoint={}: {}",
                    jobId, logId, endpoint, describe(e));
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * 只有 HTTP 2xx 且响应 JSON 的 {@code success=true}（业务 {@code code} 缺省或为 200）才算成功。
     */
    private boolean judgeSuccess(int status, String responseBody) {
        if (status < 200 || status >= 300) {
            return false;
        }
        String trimmed = responseBody == null ? "" : responseBody.trim();
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) {
            return false;
        }
        try {
            JsonNode node = objectMapper.readTree(trimmed);
            if (node == null || !node.path("success").asBoolean(false)) {
                return false;
            }
            if (node.has("code") && node.path("code").asInt(200) != 200) {
                return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static String buildSubject(JobInfo job, JobLog alarmLog) {
        String name = job.getJobDesc() == null ? "" : job.getJobDesc().trim();
        StringBuilder sb = new StringBuilder("[z-schedule] 任务执行失败 jobId=").append(job.getId());
        if (!name.isEmpty()) {
            sb.append(" (").append(name).append(')');
        }
        sb.append(" logId=").append(alarmLog.getId());
        return sb.toString();
    }

    static String buildContent(JobInfo job, JobLog alarmLog, String email) {
        StringBuilder sb = new StringBuilder();
        sb.append("调度任务执行告警\n");
        sb.append("jobId: ").append(job.getId()).append('\n');
        sb.append("jobName: ").append(nullToEmpty(job.getJobDesc())).append('\n');
        sb.append("jobLogId: ").append(alarmLog.getId()).append('\n');
        sb.append("alarmEmail: ").append(email).append('\n');
        sb.append("executorHandler: ").append(nullToEmpty(job.getExecutorHandler())).append('\n');
        sb.append("handleCode: ").append(alarmLog.getHandleCode()).append('\n');
        sb.append("handleMsg: ").append(nullToEmpty(alarmLog.getHandleMsg())).append('\n');
        sb.append("triggerCode: ").append(alarmLog.getTriggerCode()).append('\n');
        sb.append("triggerMsg: ").append(nullToEmpty(alarmLog.getTriggerMsg())).append('\n');
        return sb.toString();
    }

    private static String buildIdempotencyKey(JobLog alarmLog) {
        if (alarmLog.getId() > 0) {
            return "schedule-alarm-log-" + alarmLog.getId();
        }
        return null;
    }

    private static List<String> parseEmails(String raw) {
        List<String> out = new ArrayList<String>();
        if (raw == null) {
            return out;
        }
        for (String part : raw.split(",")) {
            String trimmed = part == null ? "" : part.trim();
            if (!trimmed.isEmpty() && !out.contains(trimmed)) {
                out.add(trimmed);
            }
        }
        return out;
    }

    private static String join(List<String> emails) {
        StringBuilder sb = new StringBuilder();
        for (String e : emails) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(e);
        }
        return sb.toString();
    }

    static String normalizeBase(String raw) {
        String base = raw == null ? "" : raw.trim();
        if (base.isEmpty()) {
            return "";
        }
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            base = "http://" + base;
        }
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base;
    }

    static String normalizePath(String raw) {
        String p = raw == null ? "" : raw.trim();
        if (p.isEmpty()) {
            return DEFAULT_PATH;
        }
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

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        String compact = text.trim().replaceAll("\\s+", " ");
        return compact.length() > MAX_LOG_BODY_CHARS
                ? compact.substring(0, MAX_LOG_BODY_CHARS) + "..."
                : compact;
    }

    private static String describe(Throwable e) {
        String message = e.getMessage();
        return message == null || message.isEmpty() ? e.getClass().getSimpleName() : message;
    }

    private static String trimToEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
