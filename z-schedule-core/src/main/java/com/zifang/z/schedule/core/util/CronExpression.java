package com.zifang.z.schedule.core.util;

import java.io.Serializable;
import java.text.ParseException;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Date;

/**
 * Cron 表达式解析器(Quartz 风格 6/7 字段: 秒 分 时 日 月 周 [年]).
 * <p>
 * 解析与下次触发求解已收编到 z-util-core (com.zifang.util.core.time.cron); 本类保留原公开 API 作为薄封装,
 * 并把 z-util 的 {@link IllegalArgumentException} 统一转成调用方约定的 {@link ParseException}.
 */
public class CronExpression implements Serializable {

    private static final long serialVersionUID = 1L;

    private final String cronExpression;
    private final com.zifang.util.core.time.cron.CronExpression delegate;

    public CronExpression(String cronExpression) throws ParseException {
        if (cronExpression == null) {
            throw new ParseException("Invalid cron expression [null]: expression must not be null", 0);
        }
        try {
            this.delegate = com.zifang.util.core.time.cron.CronExpression.parseQuartz(cronExpression);
        } catch (IllegalArgumentException e) {
            throw new ParseException(e.getMessage(), 0);
        }
        this.cronExpression = cronExpression;
    }

    /**
     * 获取下一次有效执行时间(严格晚于 afterTime).
     *
     * @param afterTime 在此时间之后
     * @return 下一个执行时间; 表达式在该时间之后不再触发时返回 {@code null}
     */
    public Date getNextValidTimeAfter(Date afterTime) {
        if (afterTime == null) {
            return null;
        }
        ZonedDateTime after = afterTime.toInstant().atZone(ZoneId.systemDefault());
        return delegate.nextFireAfter(after)
                .map(time -> Date.from(time.toInstant()))
                .orElse(null);
    }

    public String getCronExpression() {
        return cronExpression;
    }
}
