package com.zifang.z.schedule.core.handler;

import com.zifang.z.schedule.core.model.ReturnT;
import com.zifang.z.schedule.core.param.TriggerParam;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 对账模板的骨架契约钉子.
 * <p>
 * 钉五组边界：差异三态计数、dryRun 不动手、单条坏账不拖死整轮、
 * 空转成功、apply 放开补偿。判据全是可数的值。
 */
public class ReconcileJobHandlerTest {

    /** 可编程的测试对账任务. */
    private static class TestReconcileHandler extends ReconcileJobHandler {
        Map<String, String> source = new LinkedHashMap<>();
        Map<String, String> target = new LinkedHashMap<>();
        boolean throwOnResolve;
        int resolveCalls;
        Map<String, Boolean> resolutions = new LinkedHashMap<>();

        @Override
        protected Map<String, String> loadSource() {
            return source;
        }

        @Override
        protected Map<String, String> loadTarget() {
            return target;
        }

        @Override
        protected boolean resolve(String key, Difference difference, boolean dryRun) {
            resolveCalls++;
            if (throwOnResolve) {
                throw new IllegalStateException("boom-" + key);
            }
            // dryRun 下只记录不动数据；apply 下模拟补偿成功
            if (!dryRun) {
                resolutions.put(key, Boolean.TRUE);
            }
            return !dryRun;
        }
    }

    private static TriggerParam param(String executorParams) {
        TriggerParam p = new TriggerParam();
        p.setExecutorParams(executorParams);
        return p;
    }

    @Test
    @DisplayName("差异三态计数：漏/多/错各归各位")
    public void countsAllThreeKinds() throws Exception {
        TestReconcileHandler h = new TestReconcileHandler();
        h.source.put("A", "v1");
        h.source.put("B", "v-old");
        h.target.put("B", "v-new");   // 错
        h.target.put("C", "v3");      // 多
        // A: 源有目标无 —— 漏

        ReturnT<String> ret = h.execute(param(null));
        assertFalse(ret.isSuccess(), "有未处置差异时应返回 fail（dryRun 下全部未处置）");
        String content = ret.getMsg();
        assertTrue(content.contains("missing=1"), content);
        assertTrue(content.contains("orphan=1"), content);
        assertTrue(content.contains("mismatch=1"), content);
        assertTrue(content.contains("dryRun=true"), content);
    }

    @Test
    @DisplayName("dryRun 只读：resolve 被叫但未动手，全部计入未处置")
    public void dryRunDoesNotApply() throws Exception {
        TestReconcileHandler h = new TestReconcileHandler();
        h.source.put("A", "v1");

        ReturnT<String> ret = h.execute(param(null));
        assertFalse(ret.isSuccess());
        assertEquals(1, h.resolveCalls, "dryRun 下 resolve 也要被叫到（读差异）");
        assertTrue(h.resolutions.isEmpty(), "dryRun 下不许动手");
        assertTrue(ret.getMsg().contains("resolved=0"), ret.getMsg());
    }

    @Test
    @DisplayName("apply 放开补偿：处置成功则整轮 success")
    public void applyModeResolves() throws Exception {
        TestReconcileHandler h = new TestReconcileHandler();
        h.source.put("A", "v1");
        h.target.put("C", "v3");

        ReturnT<String> ret = h.execute(param("reconcile.apply"));
        assertTrue(ret.isSuccess(), ret.getMsg());
        assertEquals(2, h.resolutions.size(), "apply 下两条差异都被处置");
        assertTrue(ret.getMsg().contains("resolved=2"), ret.getMsg());
        assertTrue(ret.getMsg().contains("dryRun=false"), ret.getMsg());
    }

    @Test
    @DisplayName("单条坏账不拖死整轮：异常记入未处置，其余继续")
    public void oneBadKeyDoesNotKillRun() throws Exception {
        TestReconcileHandler h = new TestReconcileHandler() {
            @Override
            protected boolean resolve(String key, Difference difference, boolean dryRun) {
                if ("BAD".equals(key)) {
                    throw new IllegalStateException("boom");
                }
                if (!dryRun) {
                    resolutions.put(key, Boolean.TRUE);
                }
                return !dryRun;
            }
        };
        h.source.put("BAD", "v1");
        h.source.put("GOOD", "v2");

        ReturnT<String> ret = h.execute(param("reconcile.apply"));
        assertFalse(ret.isSuccess());
        assertTrue(ret.getMsg().contains("boom"), ret.getMsg());
        assertTrue(h.resolutions.containsKey("GOOD"), "坏账之后的好账仍被处置");
    }

    @Test
    @DisplayName("双侧空数据：空转成功")
    public void emptyBothSidesIsSuccess() throws Exception {
        TestReconcileHandler h = new TestReconcileHandler();
        ReturnT<String> ret = h.execute(param(null));
        assertTrue(ret.isSuccess(), ret.getMsg());
        assertTrue(ret.getMsg().contains("missing=0"), ret.getMsg());
    }

    @Test
    @DisplayName("contentEquals 归一化：业务方覆写后不再产生假 MISMATCH")
    public void contentNormalization() throws Exception {
        TestReconcileHandler h = new TestReconcileHandler() {
            @Override
            protected boolean contentEquals(String sourceDesc, String targetDesc) {
                // 业务时间戳漂移归一化
                return stripTs(sourceDesc).equals(stripTs(targetDesc));
            }

            private String stripTs(String s) {
                return s.replaceAll(",ts=\\d+", "");
            }
        };
        h.source.put("A", "v1,ts=111");
        h.target.put("A", "v1,ts=222");

        ReturnT<String> ret = h.execute(param("reconcile.apply"));
        assertTrue(ret.getMsg().contains("mismatch=0"), ret.getMsg());
    }
}
