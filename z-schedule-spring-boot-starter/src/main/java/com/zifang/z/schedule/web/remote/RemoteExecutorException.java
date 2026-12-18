package com.zifang.z.schedule.web.remote;

/**
 * 远端执行器 HTTP 派发失败。
 * <p>
 * 区分超时、不可达、HTTP 非 2xx 与远端业务失败，供触发服务映射到不同的
 * {@code TriggerCodeEnum} 并写入调度日志。
 */
public class RemoteExecutorException extends RuntimeException {

    public enum Kind {
        /** 连接/读取超时 */
        TIMEOUT,
        /** 连不上、DNS 失败等 */
        UNREACHABLE,
        /** HTTP 状态码非 2xx */
        HTTP_ERROR,
        /** 远端返回了非成功的业务码 */
        REMOTE_FAIL,
        /** 远端明确表示 handler/执行器不存在（code=404） */
        NOT_FOUND
    }

    private final Kind kind;
    private final String address;
    private final int responseCode;

    public RemoteExecutorException(Kind kind, String address, int responseCode, String message) {
        super(message);
        this.kind = kind;
        this.address = address;
        this.responseCode = responseCode;
    }

    public Kind getKind() {
        return kind;
    }

    public String getAddress() {
        return address;
    }

    public int getResponseCode() {
        return responseCode;
    }

    public boolean isTimeout() {
        return kind == Kind.TIMEOUT;
    }
}
