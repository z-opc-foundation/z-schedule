package com.zifang.z.schedule.core.handler;

import com.zifang.z.schedule.core.model.ReturnT;
import com.zifang.z.schedule.core.param.TriggerParam;

/**
 * 对账任务模板（最终一致性配套之三：对账兜底）.
 * <p>
 * 业务方继承本类、实现三个纯读方法，模板把「查两边 → 比差异 → 修/报」的骨架钉死：
 * <ol>
 *   <li>{@link #loadSource()} —— 取源侧清单（如本地消息表里"已投递"的记录）</li>
 *   <li>{@link #loadTarget()} —— 取目标侧清单（如下游实际落库的记录）</li>
 *   <li>{@link #resolve(String, Difference)} —— 对每条差异给处置（幂等补偿或只记录上报）</li>
 * </ol>
 * 差异三态：源有目标无（漏）、目标有源无（多）、两边都有但内容不一致（错）。
 * <p>
 * 纪律（不是建议）：
 * <ul>
 *   <li><b>对账必须幂等</b> —— 同一轮差异跑两遍，结果必须一样；resolve 里做补偿时用幂等键。</li>
 *   <li><b>对账先只读</b> —— 新对账任务先跑 {@code dryRun}（只记差异不动数据），观察一个周期
 *       确认差异量级合理后再放开补偿；误报的补偿比漏账更难收拾。</li>
 *   <li><b>差异只增不改</b> —— 本模板输出的是当轮差异快照；历史趋势归 z-observer 告警，
 *       本模板不做持久化（持久化是业务方 loadXxx 的数据库自己的事）。</li>
 * </ul>
 */
public abstract class ReconcileJobHandler implements IJobHandler {

    /** 单条差异的形态。 */
    public static final class Difference {

        public enum Kind {
            /** 源有目标无 —— 漏 */
            MISSING,
            /** 目标有源无 —— 多 */
            ORPHAN,
            /** 两边都有但内容不一致 —— 错 */
            MISMATCH
        }

        /** 差异键（业务唯一键，如订单号 / 消息业务键）. */
        public final String key;
        /** 差异形态. */
        public final Kind kind;
        /** 源侧描述（可为 null）. */
        public final String sourceDesc;
        /** 目标侧描述（可为 null）. */
        public final String targetDesc;

        public Difference(String key, Kind kind, String sourceDesc, String targetDesc) {
            this.key = key;
            this.kind = kind;
            this.sourceDesc = sourceDesc;
            this.targetDesc = targetDesc;
        }

        @Override
        public String toString() {
            return kind + "{" + key + ", src=" + sourceDesc + ", tgt=" + targetDesc + "}";
        }
    }

    /** 当轮对账读数（进 ReturnT.content 给调度台展示）. */
    public static final class ReconcileReport {
        public final int sourceCount;
        public final int targetCount;
        public final int missingCount;
        public final int orphanCount;
        public final int mismatchCount;
        public final int resolvedCount;
        public final boolean dryRun;

        public ReconcileReport(int sourceCount, int targetCount,
                               int missingCount, int orphanCount, int mismatchCount,
                               int resolvedCount, boolean dryRun) {
            this.sourceCount = sourceCount;
            this.targetCount = targetCount;
            this.missingCount = missingCount;
            this.orphanCount = orphanCount;
            this.mismatchCount = mismatchCount;
            this.resolvedCount = resolvedCount;
            this.dryRun = dryRun;
        }

        @Override
        public String toString() {
            return "ReconcileReport{src=" + sourceCount + ", tgt=" + targetCount
                    + ", missing=" + missingCount + ", orphan=" + orphanCount
                    + ", mismatch=" + mismatchCount + ", resolved=" + resolvedCount
                    + ", dryRun=" + dryRun + "}";
        }
    }

    /**
     * 取源侧清单：key → 内容描述. 返回 null/空 = 源侧无数据（当轮对账空转，返回成功）.
     */
    protected abstract java.util.Map<String, String> loadSource() throws Exception;

    /**
     * 取目标侧清单：key → 内容描述. 返回 null/空 = 目标侧无数据（全量按 MISSING 处置）.
     */
    protected abstract java.util.Map<String, String> loadTarget() throws Exception;

    /**
     * 单条差异处置（幂等补偿或记录上报）.
     * <p>
     * 返回 true = 已处置（计入 resolvedCount）；false = 只记录未动手（留给下一轮或人工）.
     * 抛异常 = 该条处置失败，记入失败计数、继续下一条（一条坏账不许拖死整轮对账）.
     *
     * @param dryRun true = 只读模式，本方法应只记录不动数据
     */
    protected abstract boolean resolve(String key, Difference difference, boolean dryRun) throws Exception;

    /**
     * 差异比对口径：key 相同但内容描述不同算 MISMATCH. 业务方内容含时间戳等天然漂移字段时
     * 覆写本方法做归一化，否则每轮都会产生假 MISMATCH.
     */
    protected boolean contentEquals(String sourceDesc, String targetDesc) {
        return java.util.Objects.equals(sourceDesc, targetDesc);
    }

    /**
     * dryRun 开关（默认 true —— 新任务先只读，观察一轮后覆写放开）.
     * 业务方可用 TriggerParam 参数控制：executorParams 传 "reconcile.apply" 时放开补偿.
     */
    protected boolean isDryRun(TriggerParam param) {
        return param == null || param.getExecutorParams() == null
                || !param.getExecutorParams().contains("reconcile.apply");
    }

    @Override
    public ReturnT<String> execute(TriggerParam triggerParam) throws Exception {
        boolean dryRun = isDryRun(triggerParam);

        java.util.Map<String, String> source = loadSource();
        java.util.Map<String, String> target = loadTarget();
        java.util.Map<String, String> src = source == null ? java.util.Collections.emptyMap() : source;
        java.util.Map<String, String> tgt = target == null ? java.util.Collections.emptyMap() : target;

        int missing = 0;
        int orphan = 0;
        int mismatch = 0;
        int resolved = 0;
        java.util.List<String> unresolved = new java.util.ArrayList<>();

        // 漏 + 错：以源为准逐条比
        for (java.util.Map.Entry<String, String> e : src.entrySet()) {
            String tgtDesc = tgt.get(e.getKey());
            if (tgtDesc == null) {
                missing++;
                if (resolveKey(e.getKey(), new Difference(e.getKey(), Difference.Kind.MISSING,
                        e.getValue(), null), dryRun, unresolved)) {
                    resolved++;
                }
            } else if (!contentEquals(e.getValue(), tgtDesc)) {
                mismatch++;
                if (resolveKey(e.getKey(), new Difference(e.getKey(), Difference.Kind.MISMATCH,
                        e.getValue(), tgtDesc), dryRun, unresolved)) {
                    resolved++;
                }
            }
        }

        // 多：以目标为准反查
        for (java.util.Map.Entry<String, String> e : tgt.entrySet()) {
            if (!src.containsKey(e.getKey())) {
                orphan++;
                if (resolveKey(e.getKey(), new Difference(e.getKey(), Difference.Kind.ORPHAN,
                        null, e.getValue()), dryRun, unresolved)) {
                    resolved++;
                }
            }
        }

        ReconcileReport report = new ReconcileReport(
                src.size(), tgt.size(), missing, orphan, mismatch, resolved, dryRun);

        if (!unresolved.isEmpty()) {
            return ReturnT.fail("reconcile has unresolved differences: " + report
                    + ", keys=" + unresolved.subList(0, Math.min(unresolved.size(), 10)));
        }
        return ReturnT.success(report.toString(), report.toString());
    }

    /** 单条处置的异常兜底：一条坏账不许拖死整轮；未处置（false 或异常）都要留名，不许静默. */
    private boolean resolveKey(String key, Difference diff, boolean dryRun,
                               java.util.List<String> unresolved) {
        try {
            boolean applied = resolve(key, diff, dryRun);
            if (!applied) {
                unresolved.add(key + "(not-applied" + (dryRun ? ",dryRun" : "") + ")");
            }
            return applied;
        } catch (Exception e) {
            unresolved.add(key + "(" + e.getMessage() + ")");
            return false;
        }
    }
}
