package com.zifang.z.schedule.web.cluster;

import com.zifang.z.schedule.core.config.ScheduleProperties;
import com.zifang.z.schedule.core.enums.ExecutorBlockStrategyEnum;
import com.zifang.z.schedule.core.enums.MisfireStrategyEnum;
import com.zifang.z.schedule.core.enums.TriggerTypeEnum;
import com.zifang.z.schedule.core.model.JobInfo;
import com.zifang.z.schedule.core.model.ReturnT;
import com.zifang.z.schedule.web.service.JobInfoService;
import com.zifang.z.schedule.web.service.JobTriggerService;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 调度引擎行为测试：时间轮装载、tick 的 I/O 预算、阻塞策略、超时与快慢池路由。
 * <p>
 * 统一用 {@code start(false)} + {@code tick(模拟时间)} 驱动，因此所有断言都落在"同一个模拟秒"上，
 * 不需要 sleep 等真实时钟（除了等待异步派发的 await）。
 */
public class JobScheduleEngineTest {

    private static final long DAY_MS = 24 * 3600_000L;

    private JobScheduleEngine engine;
    private FakeJobInfoService jobInfoService;
    private RecordingTriggerService triggerService;
    private FakeLeaderElector leaderElector;
    private long base;

    @Before
    public void setUp() {
        base = (System.currentTimeMillis() / 1000L) * 1000L;
        jobInfoService = new FakeJobInfoService();
        triggerService = new RecordingTriggerService();
        leaderElector = new FakeLeaderElector();

        ScheduleProperties properties = new ScheduleProperties();
        properties.setTriggerPoolFastMax(8);
        properties.setTriggerPoolSlowMax(8);
        properties.setTriggerPoolSlowThreshold(200L);

        engine = new JobScheduleEngine();
        engine.setJobInfoService(jobInfoService);
        engine.setJobTriggerService(triggerService);
        engine.setLeaderElector(leaderElector);
        engine.setProperties(properties);
        engine.start(false);
    }

    @After
    public void tearDown() {
        engine.stop();
    }

    // ---- tick 的 I/O 预算 ----

    @Test
    public void tick线程全程不碰DB() {
        engine.scheduleJob(fixRateJob(1, 5000L), base);

        for (int sec = 0; sec <= 10; sec++) {
            engine.tick(base + sec * 1000L);
        }
        assertEquals(2, awaitCount(triggerService.invocations, 2));

        assertEquals("tick 不该回查任务定义", 0, jobInfoService.getByIdCalls.get());
        assertEquals("tick 不该同步写库", 0, jobInfoService.updateTriggerTimesCalls.get());
        assertEquals("不该走全表 reload", 0, jobInfoService.listRunningCalls.get());
        assertEquals("不该全表捞取", 0, jobInfoService.getAllCalls.get());

        engine.flushPersistedTimes();
        assertTrue("下次触发时间应由 flush 线程批量落库", jobInfoService.updateTriggerTimesCalls.get() > 0);
    }

    @Test
    public void 每日cron不会被每分钟重复触发() {
        // 用"今天中午"作模拟时钟，避免真实运行时刻落在 02:00 前后一分钟而误判
        long noon = (System.currentTimeMillis() / DAY_MS) * DAY_MS + 12L * 3600_000L;
        JobInfo job = cronJob(11, "0 0 2 * * ?");
        assertTrue(engine.scheduleJob(job, noon));

        for (int sec = 0; sec < 180; sec++) {
            engine.tick(noon + sec * 1000L);
        }
        triggerService.awaitQuietly();

        assertEquals("每天一次的任务在两分钟内被重复触发", 0, triggerService.invocations.size());
        assertEquals(1, engine.scheduledJobCount());
        assertEquals("距下次触发超过一分钟，应在 overflow 里排队", 1, engine.overflowJobCount());
        assertTrue(engine.nextFireTime(11) > noon + 60_000L);
    }

    @Test
    public void 固定间隔按秒精确重复触发() {
        engine.scheduleJob(fixRateJob(21, 3000L), base);

        for (int sec = 0; sec <= 9; sec++) {
            engine.tick(base + sec * 1000L);
        }
        assertEquals(3, awaitCount(triggerService.invocations, 3));
        List<Long> fireTimes = new ArrayList<Long>(triggerService.fireAt);
        assertEquals(3, fireTimes.size());
    }

    @Test
    public void fixDelay只在执行完成后重挂() {
        JobInfo job = new JobInfo();
        job.setId(31);
        job.setTriggerStatus(1);
        job.setTriggerType(TriggerTypeEnum.FIX_DELAY.getCode());
        job.setFixInterval(2000L);
        job.setExecutorHandler("demoHandler");
        engine.scheduleJob(job, base);

        for (int sec = 0; sec <= 2; sec++) {
            engine.tick(base + sec * 1000L);
        }
        assertEquals(1, awaitCount(triggerService.invocations, 1));

        for (int sec = 3; sec <= 8; sec++) {
            engine.tick(base + sec * 1000L);
        }
        triggerService.awaitQuietly();
        assertEquals("FIX_DELAY 在完成回调之前不得自行重挂", 1, triggerService.invocations.size());

        engine.completeJob(31, base + 8_000L);
        assertEquals("下一轮应挂在完成之后第 2 秒", base + 10_000L, engine.nextFireTime(31));
        for (int sec = 9; sec <= 12; sec++) {
            engine.tick(base + sec * 1000L);
        }
        assertEquals(2, awaitCount(triggerService.invocations, 2));
    }

    @Test
    public void misfire跳过周期与立即补偿两种策略() {
        JobInfo skip = fixRateJob(41, 5000L);
        skip.setTriggerLastTime(base - 35_000L);
        skip.setMisfireStrategy(MisfireStrategyEnum.DO_NOTHING.getCode());
        engine.scheduleJob(skip, base);

        JobInfo compensate = fixRateJob(42, 5000L);
        compensate.setTriggerLastTime(base - 35_000L);
        compensate.setMisfireStrategy(MisfireStrategyEnum.FIRE_ONCE_NOW.getCode());
        engine.scheduleJob(compensate, base);

        long skipNext = engine.nextFireTime(41);
        long compensateNext = engine.nextFireTime(42);
        assertTrue("DO_NOTHING 应对齐到未来周期: " + skipNext, skipNext > base);
        assertTrue("FIRE_ONCE_NOW 应在一秒后补偿: " + compensateNext, compensateNext <= base + 1000L);

        for (int sec = 0; sec <= 3; sec++) {
            engine.tick(base + sec * 1000L);
        }
        assertEquals("只补偿一次", 1, awaitJobCount(42, 1));
        assertEquals("DO_NOTHING 不该立即补触发", 0, countIds(41));
    }

    @Test
    public void 非法cron的任务被跳过且不影响其它任务() {
        JobInfo broken = cronJob(51, "every day at two");
        assertFalse(engine.scheduleJob(broken, base));
        engine.scheduleJob(fixRateJob(52, 3000L), base);

        engine.reloadJobs(base);
        jobInfoService.store.put(51, broken);
        jobInfoService.store.put(52, fixRateJob(52, 3000L));
        engine.reloadJobs(base);

        for (int sec = 0; sec <= 4; sec++) {
            engine.tick(base + sec * 1000L);
        }
        assertEquals(1, awaitCount(triggerService.invocations, 1));
        assertEquals(0, countIds(51));
        assertEquals("合法任务照常调度", 1, countIds(52));
    }

    // ---- 阻塞策略 ----

    @Test
    public void 串行策略下同一任务不并发且后续排队() {
        triggerService.blockOnGate = true;
        engine.scheduleJob(fixRateJob(61, 1000L, ExecutorBlockStrategyEnum.SERIAL_EXECUTION), base);

        for (int sec = 1; sec <= 3; sec++) {
            engine.tick(base + sec * 1000L);
        }
        assertEquals(1, awaitCount(triggerService.invocations, 1));
        triggerService.awaitStarted();

        assertEquals("第一次执行未结束时不得并发第二次", 1, triggerService.invocations.size());
        assertEquals("并发度必须为 1", 1, triggerService.maxConcurrency.get());
        assertEquals("后续触发应排队", 2L, engine.blockStrategyCounters().get("queued"));

        triggerService.releaseGate();
        assertEquals(3, awaitCount(triggerService.invocations, 3));
        assertEquals("排队期间也不能并发", 1, triggerService.maxConcurrency.get());
    }

    @Test
    public void 丢弃策略丢弃仍在运行时的新触发() {
        triggerService.blockOnGate = true;
        engine.scheduleJob(fixRateJob(71, 1000L, ExecutorBlockStrategyEnum.DISCARD_LATER), base);

        for (int sec = 1; sec <= 3; sec++) {
            engine.tick(base + sec * 1000L);
        }
        assertEquals(1, awaitCount(triggerService.invocations, 1));
        triggerService.awaitStarted();

        assertEquals(1, triggerService.invocations.size());
        assertEquals(2L, engine.blockStrategyCounters().get("discarded"));

        triggerService.releaseGate();
        triggerService.awaitQuietly();
        assertEquals("被丢弃的触发不会补跑", 1, triggerService.invocations.size());
    }

    @Test
    public void 覆盖策略打断在跑的执行并用新触发取代() throws Exception {
        triggerService.blockOnGate = true;
        engine.scheduleJob(fixRateJob(81, 1000L, ExecutorBlockStrategyEnum.COVER_EARLY), base);

        engine.tick(base + 1000L);
        triggerService.awaitStarted();
        assertEquals("打断之前只有一次执行在跑", 1, triggerService.invocations.size());

        engine.tick(base + 2000L);
        assertTrue("COVER_EARLY 应中断正在执行的那次",
                triggerService.interrupted.await(5, TimeUnit.SECONDS));
        assertEquals(1L, engine.blockStrategyCounters().get("covered"));

        assertEquals("被打断的这次之外，新的那次要顶上", 2, awaitCount(triggerService.invocations, 2));
        assertEquals("取代不是并发", 1, triggerService.maxConcurrency.get());
        triggerService.releaseGate();

        engine.tick(base + 3000L);
        assertEquals("覆盖之后调度链不能被搁置", 3, awaitCount(triggerService.invocations, 3));
        triggerService.releaseGate();
        triggerService.awaitQuietly();
    }

    @Test
    public void 执行超时被看护打断且任务不被搁置() throws Exception {
        triggerService.blockOnGate = true;
        JobInfo job = fixRateJob(91, 1000L, ExecutorBlockStrategyEnum.SERIAL_EXECUTION);
        job.setExecutorTimeout(1);
        engine.scheduleJob(job, base);

        engine.tick(base + 1000L);
        triggerService.awaitStarted();

        engine.tick(base + 5000L);
        assertTrue("超过 executorTimeout=1s 应被中断",
                triggerService.interrupted.await(5, TimeUnit.SECONDS));
        assertEquals(1L, engine.blockStrategyCounters().get("timedOut"));
        triggerService.releaseGate();
    }

    @Test
    public void 排队上限内的触发不会丢失() {
        triggerService.blockOnGate = true;
        engine.scheduleJob(fixRateJob(101, 1000L, ExecutorBlockStrategyEnum.SERIAL_EXECUTION), base);

        for (int sec = 1; sec <= 6; sec++) {
            engine.tick(base + sec * 1000L);
        }
        assertEquals(1, awaitCount(triggerService.invocations, 1));
        triggerService.awaitStarted();
        triggerService.releaseGate();

        assertEquals("串行队列应把 6 次触发全部跑完", 6, awaitCount(triggerService.invocations, 6));
        assertEquals(0L, engine.blockStrategyCounters().get("dropped"));
    }

    // ---- 快慢池与成本回灌 ----

    @Test
    public void 历史耗时超过阈值的任务被降级到慢池() {
        triggerService.sleepMs = 320L; // > slowThreshold(200ms)
        engine.scheduleJob(fixRateJob(111, 2000L), base);

        for (int sec = 1; sec <= 2; sec++) {
            engine.tick(base + sec * 1000L);
        }
        assertEquals(1, awaitCount(triggerService.invocations, 1));
        assertTrue("首次执行落在快池: " + triggerService.threadNames,
                triggerService.threadNames.get(0).startsWith("z-schedule-fast-"));
        triggerService.awaitFinished(1);
        assertNotNull("耗时统计应回灌给引擎用于池路由", awaitCost(111));
        long avg = awaitCost(111);
        assertTrue("EWMA 应反映实测耗时, 实测 " + avg, avg >= 200L && avg < 5000L);

        for (int sec = 3; sec <= 4; sec++) {
            engine.tick(base + sec * 1000L);
        }
        assertEquals(2, awaitCount(triggerService.invocations, 2));
        assertTrue("平均耗时超阈值后应落到慢池: " + triggerService.threadNames,
                triggerService.threadNames.get(1).startsWith("z-schedule-slow-"));
    }

    @Test
    public void 池大小与阈值取自配置而不是硬编码() {
        ScheduleProperties properties = new ScheduleProperties();
        properties.setTriggerPoolFastMax(3);
        properties.setTriggerPoolSlowMax(4);
        JobScheduleEngine configured = new JobScheduleEngine();
        configured.setJobInfoService(jobInfoService);
        configured.setJobTriggerService(triggerService);
        configured.setLeaderElector(leaderElector);
        configured.setProperties(properties);
        configured.start(false);
        try {
            triggerService.blockOnGate = true;
            for (int jobId = 121; jobId <= 125; jobId++) {
                configured.scheduleJob(fixRateJob(jobId, 1000L), base);
            }
            for (int sec = 1; sec <= 1; sec++) {
                configured.tick(base + sec * 1000L);
            }
            triggerService.awaitInFlight(3);
            assertEquals("快池大小应由 z.schedule.triggerPoolFastMax 决定", 3, configured.fastPoolSize());
            assertTrue("超出池容量的执行应排队, 实测队列 " + configured.fastQueueSize(),
                    configured.fastQueueSize() >= 2);
            triggerService.releaseGate();
            triggerService.awaitQuietly();
        } finally {
            configured.stop();
        }
    }

    // ---- 装载与增量变更 ----

    @Test
    public void 停止单个任务只摘它自己() {
        engine.scheduleJob(fixRateJob(131, 3000L), base);
        engine.scheduleJob(fixRateJob(132, 3000L), base);
        assertEquals(2, engine.scheduledJobCount());

        assertTrue(engine.unscheduleJob(131));
        assertEquals(1, engine.scheduledJobCount());
        assertEquals(0, jobInfoService.listRunningCalls.get());

        for (int sec = 0; sec <= 4; sec++) {
            engine.tick(base + sec * 1000L);
        }
        assertEquals(1, awaitCount(triggerService.invocations, 1));
        assertEquals(0, countIds(131));
        assertEquals(1, countIds(132));
    }

    @Test
    public void reload只查运行中的任务且可重复执行() {
        jobInfoService.store.put(141, fixRateJob(141, 2000L));
        jobInfoService.store.put(142, fixRateJob(142, 2000L));
        jobInfoService.store.put(143, stoppedJob(143));

        engine.reloadJobs(base);
        engine.reloadJobs(base);
        engine.reloadJobs(base);

        assertEquals("只查运行中的任务", 2, engine.scheduledJobCount());
        assertTrue(jobInfoService.listRunningCalls.get() >= 3);
        assertEquals("不该用 getAll 全表捞", 0, jobInfoService.getAllCalls.get());
        assertFalse("已停止的任务不进轮", engine.isScheduled(143));

        for (int sec = 0; sec <= 2; sec++) {
            engine.tick(base + sec * 1000L);
        }
        assertEquals(2, awaitCount(triggerService.invocations, 2));
        triggerService.awaitQuietly();
        assertEquals("重复 reload 不得造成重复触发", 2, countIds(141) + countIds(142));
    }

    @Test
    public void DB里消失的任务在reload后被摘除() {
        JobInfo job = fixRateJob(151, 2000L);
        jobInfoService.store.put(151, job);
        engine.reloadJobs(base);
        assertEquals(1, engine.scheduledJobCount());

        jobInfoService.store.remove(151);
        engine.reloadJobs(base);
        assertEquals(0, engine.scheduledJobCount());

        for (int sec = 0; sec <= 5; sec++) {
            engine.tick(base + sec * 1000L);
        }
        triggerService.awaitQuietly();
        assertEquals(0, triggerService.invocations.size());
    }

    /**
     * 生产里 Leader 每 15 秒 reconcile 一次（{@code JobTriggerServiceImpl.reloadRunningJobs} 的 fixedDelay）。
     * 新建或刚启动的 FIX_RATE 行 {@code trigger_last_time} 是 0，而 {@code start()} 不写这一列，
     * 所以按"当前时间 + 间隔"重算等于每次 reconcile 都把首次触发往后推 15 秒 ——
     * 间隔大于 15 秒的任务因此在 Leader 活着的时候永远跑不到（trigger_status 一直是 1，界面上看着正常）。
     */
    @Test
    public void reconcile不能把FIX_RATE的首次触发往后推() {
        jobInfoService.store.put(161, fixRateJob(161, 60_000L));
        engine.reloadJobs(base);
        long armed = engine.nextFireTime(161);
        assertEquals(base + 60_000L, armed);

        for (int sec = 0; sec < 15; sec++) {
            engine.tick(base + sec * 1000L);
        }
        engine.reloadJobs(base + 15_000L);
        assertEquals("reconcile 把首次触发推后了", armed, engine.nextFireTime(161));

        for (int sec = 15; sec <= 61; sec++) {
            engine.tick(base + sec * 1000L);
        }
        assertEquals("60 秒间隔的任务到点必须触发一次", 1, awaitCount(triggerService.invocations, 1));
    }

    /**
     * FIX_DELAY 的下一轮只能由完成回调挂（见 {@code fixDelay只在执行完成后重挂}）。
     * reconcile 若把它当新装载的任务重算，正在跑的那一次还没结束就又被排了一次，
     * 间隔被踩成"每 15 秒一轮"。
     */
    @Test
    public void reconcile不能在FIX_DELAY执行中途再排一轮() {
        triggerService.blockOnGate = true;
        jobInfoService.store.put(162, fixDelayJob(162, 60_000L, null));
        engine.reloadJobs(base);
        for (int sec = 0; sec <= 2; sec++) {
            engine.tick(base + sec * 1000L);
        }
        triggerService.awaitStarted();
        assertEquals(1, countIds(162));

        for (int sec = 3; sec < 15; sec++) {
            engine.tick(base + sec * 1000L);
        }
        engine.reloadJobs(base + 15_000L);
        for (int sec = 15; sec <= 20; sec++) {
            engine.tick(base + sec * 1000L);
        }
        // 这一次不必等第一次跑完就能看见：多余的那次触发正躺在串行队列里
        assertEquals("reconcile 在执行期间又排了一轮", 0L, engine.blockStrategyCounters().get("queued"));

        triggerService.releaseGate();
        triggerService.awaitQuietly();
        assertEquals("执行期间被 reconcile 追加了触发", 1, countIds(162));
    }

    /** 同上，但阻塞策略是 COVER_EARLY：重排的那一次会真去打断在跑的执行。 */
    @Test
    public void reconcile不能打断COVER_EARLY任务的在跑执行() {
        triggerService.blockOnGate = true;
        jobInfoService.store.put(163, fixDelayJob(163, 60_000L, ExecutorBlockStrategyEnum.COVER_EARLY));
        engine.reloadJobs(base);
        for (int sec = 0; sec <= 2; sec++) {
            engine.tick(base + sec * 1000L);
        }
        triggerService.awaitStarted();

        for (int sec = 3; sec < 15; sec++) {
            engine.tick(base + sec * 1000L);
        }
        engine.reloadJobs(base + 15_000L);
        for (int sec = 15; sec <= 20; sec++) {
            engine.tick(base + sec * 1000L);
        }
        assertEquals("reconcile 触发了覆盖", 0L, engine.blockStrategyCounters().get("covered"));

        triggerService.releaseGate();
        triggerService.awaitQuietly();
        assertFalse("reconcile 引起的一次多余触发把在跑的执行打断了", triggerService.interruptSeen.get());
        assertEquals(1, countIds(163));
    }

    /**
     * 反向上限：上面三条要求 reconcile 别乱动已排期的任务，这条要求它**必须**动改过的。
     * 没有这一例，"保留原计划"可以被偷懒实现成"reconcile 什么都不重算"。
     */
    @Test
    public void reconcile必须采纳改过的间隔() {
        jobInfoService.store.put(164, fixRateJob(164, 60_000L));
        engine.reloadJobs(base);
        assertEquals(base + 60_000L, engine.nextFireTime(164));

        // 另一个节点（或直接改 SQL）把间隔从 60 秒改成 5 秒
        jobInfoService.store.put(164, fixRateJob(164, 5_000L));
        engine.reloadJobs(base + 15_000L);

        long next = engine.nextFireTime(164);
        assertTrue("改了间隔却不按新值重排: next=" + next + ", now=" + (base + 15_000L),
                next > base + 15_000L && next <= base + 20_000L);
    }

    /** 改了 cron 属于调度输入变了，reconcile 必须重算（两个表达式在任何时刻的下一次触发都不相同）。 */
    @Test
    public void reconcile必须采纳改过的cron() {
        jobInfoService.store.put(165, cronJob(165, "0 0 2 * * ?"));
        engine.reloadJobs(base);
        long armed = engine.nextFireTime(165);
        assertTrue(armed > base);

        // 另一个节点或直接改 SQL 换掉了表达式
        jobInfoService.store.put(165, cronJob(165, "0 0 3 * * ?"));
        engine.reloadJobs(base);
        assertTrue("改了 cron 却不重排: " + engine.nextFireTime(165),
                engine.nextFireTime(165) != armed);
    }

    /**
     * "沿用原排期"不能把解析好的 cron 表达式一起丢掉：丢了之后本次触发就算不出下次，
     * 任务从轮上消失，要等到下一次 reconcile 才被捞回来（秒级 cron 因此漏掉中间每一秒）。
     * 所以这里两次 reconcile 之间留出足够的 tick，不给它"下一次 reload 顺手复活"的机会。
     */
    @Test
    public void reconcile之后cron任务必须继续重挂() {
        jobInfoService.store.put(166, cronJob(166, "* * * * * ?"));
        engine.reloadJobs(base);
        engine.reloadJobs(base + 500L);

        for (int sec = 1; sec <= 4; sec++) {
            engine.tick(base + sec * 1000L);
        }
        assertEquals("沿用排期后 cron 任务只触发了部分秒", 4, awaitCount(triggerService.invocations, 4));
    }

    @Test
    public void 五千个同秒任务的tick延迟() {
        int count = 5000;
        for (int jobId = 1; jobId <= count; jobId++) {
            engine.scheduleJob(fixRateJob(jobId, 60_000L), base);
        }
        assertEquals(count, engine.scheduledJobCount());

        long start = System.nanoTime();
        engine.tick(base + 60_000L);
        long tickNanos = System.nanoTime() - start;
        int triggered = awaitCount(triggerService.invocations, count);

        System.out.println("[JobScheduleEngine] " + count + " 个任务同秒到期的 tick(仅轮询+派发) = "
                + (tickNanos / 1_000_000L) + " ms; 执行完成 " + triggered + " 次");
        assertEquals(count, triggered);
        assertTrue("tick 只做内存操作，5000 个到期任务应在 200ms 内派发完，实测 "
                + (tickNanos / 1_000_000L) + " ms", tickNanos < 200_000_000L);
    }

    // ---- Leadership 闸门 ----

    /**
     * 续约失败降级后，引擎若继续持有排期，旧 Leader 会每秒触发本地 handler，与新 Leader 双跑
     * 直到进程重启（reconcile 又被 isLeader 闸门拦住，脏轮永远清不掉）。降级后第一次 tick 必须清空
     * 任期内的排期；重新当选后由 reconcile 从 DB 重建。
     */
    @Test
    public void 降级后tick不再派发且清空任期排期() {
        engine.scheduleJob(fixRateJob(171, 1000L), base);
        assertEquals(1, engine.scheduledJobCount());

        leaderElector.leader = false;
        assertFalse("非 Leader 不得挂新轮", engine.scheduleJob(fixRateJob(172, 1000L), base));
        for (int sec = 1; sec <= 2; sec++) {
            engine.tick(base + sec * 1000L);
        }
        triggerService.awaitQuietly();
        assertEquals("降级节点不得触发", 0, triggerService.invocations.size());
        assertEquals("降级即清空任期内的排期", 0, engine.scheduledJobCount());

        // 重新当选：reconcile 从 DB 重建排期，调度恢复
        leaderElector.leader = true;
        jobInfoService.store.put(171, fixRateJob(171, 1000L));
        engine.reloadJobs(base + 3000L);
        assertEquals(1, engine.scheduledJobCount());
        engine.tick(base + 4000L);
        assertEquals("恢复 Leader 后调度应继续", 1, awaitCount(triggerService.invocations, 1));
    }

    /** FIX_DELAY 的下一轮只能由完成回调挂：降级期间回调不得挂轮，恢复后照常。 */
    @Test
    public void 降级期间FIX_DELAY完成回调不得挂轮() {
        JobInfo job = fixDelayJob(173, 2000L, null);
        engine.scheduleJob(job, base);
        engine.tick(base + 1000L);
        assertEquals(1, awaitCount(triggerService.invocations, 1));
        assertEquals("FIX_DELAY 执行中不挂轮", 0L, engine.nextFireTime(173));

        leaderElector.leader = false;
        engine.completeJob(173, base + 2000L);
        assertEquals("降级期间完成回调不得重挂", 0L, engine.nextFireTime(173));

        leaderElector.leader = true;
        engine.completeJob(173, base + 3000L);
        assertEquals("恢复 Leader 后完成回调照常重挂", base + 5000L, engine.nextFireTime(173));
    }

    /**
     * reload 的"快照-清空-重建"与 tick 的重挂、completeJob 的重挂并发交错时，clear 会吞掉刚挂上的
     * 下一轮：FIX_DELAY 静默停摆，cron 类近秒重复触发。三者必须经同一把锁串行化——
     * 压 60 轮并发 reload，FIX_DELAY 链不得断。
     */
    @Test
    public void 并发reload不得让FIX_DELAY停摆() throws Exception {
        triggerService.sleepMs = 0;
        jobInfoService.store.put(181, fixDelayJob(181, 1000L, null));
        engine.reloadJobs(base);

        final int expected = 15;
        AtomicBoolean reloading = new AtomicBoolean(true);
        Thread reloadThread = new Thread(new Runnable() {
            public void run() {
                long at = base;
                while (reloading.get()) {
                    engine.reloadJobs(at);
                    at += 250L;
                    try {
                        Thread.sleep(2L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }, "z-schedule-test-reload");
        reloadThread.start();
        try {
            for (int sec = 1; sec <= expected + 10; sec++) {
                engine.tick(base + sec * 1000L);
                // 模拟执行结束后的完成回调（真实链路由 JobTriggerServiceImpl 调用）
                engine.completeJob(181, base + sec * 1000L);
            }
        } finally {
            reloading.set(false);
            reloadThread.join(5000L);
        }
        assertTrue("FIX_DELAY 在并发 reload 下停摆了: 触发 " + countIds(181) + " 次",
                awaitJobCount(181, expected) >= expected);
    }

    // ---- 断言辅助 ----

    private JobInfo cronJob(int id, String cron) {
        JobInfo job = new JobInfo();
        job.setId(id);
        job.setJobGroup(1);
        job.setJobCron(cron);
        job.setTriggerStatus(1);
        job.setTriggerType(TriggerTypeEnum.CRON.getCode());
        job.setMisfireStrategy(MisfireStrategyEnum.DO_NOTHING.getCode());
        job.setExecutorHandler("demoHandler");
        return job;
    }

    private JobInfo fixRateJob(int id, long intervalMs) {
        return fixRateJob(id, intervalMs, null);
    }

    private JobInfo fixRateJob(int id, long intervalMs, ExecutorBlockStrategyEnum strategy) {
        JobInfo job = new JobInfo();
        job.setId(id);
        job.setJobGroup(1);
        job.setTriggerStatus(1);
        job.setTriggerType(TriggerTypeEnum.FIX_RATE.getCode());
        job.setFixInterval(intervalMs);
        job.setMisfireStrategy(MisfireStrategyEnum.DO_NOTHING.getCode());
        job.setExecutorHandler("demoHandler");
        if (strategy != null) {
            job.setExecutorBlockStrategy(strategy.getCode());
        }
        return job;
    }

    private JobInfo fixDelayJob(int id, long intervalMs, ExecutorBlockStrategyEnum strategy) {
        JobInfo job = new JobInfo();
        job.setId(id);
        job.setJobGroup(1);
        job.setTriggerStatus(1);
        job.setTriggerType(TriggerTypeEnum.FIX_DELAY.getCode());
        job.setFixInterval(intervalMs);
        job.setMisfireStrategy(MisfireStrategyEnum.DO_NOTHING.getCode());
        job.setExecutorHandler("demoHandler");
        if (strategy != null) {
            job.setExecutorBlockStrategy(strategy.getCode());
        }
        return job;
    }

    private JobInfo stoppedJob(int id) {
        JobInfo job = fixRateJob(id, 1000L);
        job.setTriggerStatus(0);
        return job;
    }

    private List<Integer> idsOf(int jobId) {
        List<Integer> ids = new ArrayList<Integer>();
        List<JobInfo> snapshot;
        synchronized (triggerService.invocations) {
            snapshot = new ArrayList<JobInfo>(triggerService.invocations);
        }
        for (JobInfo info : snapshot) {
            if (info.getId() == jobId) {
                ids.add(jobId);
            }
        }
        return ids;
    }

    private int countIds(int jobId) {
        return idsOf(jobId).size();
    }

    /** 等某个任务的触发次数达到 expected（异步派发，避免把"还没跑到"误判成"没跑到"）。 */
    private int awaitJobCount(int jobId, int expected) {
        long deadline = System.currentTimeMillis() + 8000L;
        while (countIds(jobId) < expected && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(5L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return countIds(jobId);
    }

    /** 等耗时统计回灌到引擎（recordCost 在处理器返回之后才落，别把它当同步）。 */
    private long awaitCost(int jobId) {
        long deadline = System.currentTimeMillis() + 8000L;
        Long avg = engine.averageCost(jobId);
        while (avg == null && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(5L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            avg = engine.averageCost(jobId);
        }
        return avg == null ? -1L : avg;
    }

    /** 等待列表长度达到 expected，返回最终长度（超时则返回实际值让断言失败）。 */
    private static int awaitCount(List<JobInfo> list, int expected) {
        long deadline = System.currentTimeMillis() + 8000L;
        while (System.currentTimeMillis() < deadline) {
            if (list.size() >= expected) {
                return list.size();
            }
            try {
                Thread.sleep(5L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return list.size();
    }

    // ---- 测试替身 ----

    private static class RecordingTriggerService implements JobTriggerService {
        final List<JobInfo> invocations = Collections.synchronizedList(new ArrayList<JobInfo>());
        final List<Long> fireAt = Collections.synchronizedList(new ArrayList<Long>());
        final List<String> threadNames = Collections.synchronizedList(new ArrayList<String>());
        final Map<Integer, JobInfo> lastJob = new ConcurrentHashMap<Integer, JobInfo>();
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger maxConcurrency = new AtomicInteger();
        final AtomicInteger finished = new AtomicInteger();
        final AtomicBoolean interruptSeen = new AtomicBoolean(false);
        final CountDownLatch interrupted = new CountDownLatch(1);
        final CountDownLatch started = new CountDownLatch(1);

        volatile boolean blockOnGate;
        volatile long sleepMs;
        private volatile CountDownLatch gate = new CountDownLatch(1);

        public void triggerJob(JobInfo jobInfo) {
            int now = inFlight.incrementAndGet();
            maxConcurrency.accumulateAndGet(now, Math::max);
            invocations.add(jobInfo);
            fireAt.add(System.currentTimeMillis());
            threadNames.add(Thread.currentThread().getName());
            lastJob.put(jobInfo.getId(), jobInfo);
            started.countDown();
            try {
                if (blockOnGate) {
                    gate.await(8, TimeUnit.SECONDS);
                }
                if (sleepMs > 0) {
                    Thread.sleep(sleepMs);
                }
            } catch (InterruptedException e) {
                sawInterrupt();
            } finally {
                inFlight.decrementAndGet();
                finished.incrementAndGet();
            }
        }

        private void sawInterrupt() {
            interruptSeen.set(true);
            interrupted.countDown();
            Thread.currentThread().interrupt();
        }

        void releaseGate() {
            gate.countDown();
        }

        void awaitStarted() {
            try {
                assertTrue("任务未被派发", started.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        void awaitInFlight(int count) {
            long deadline = System.currentTimeMillis() + 8000L;
            while (inFlight.get() < count && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(5L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            assertTrue("池内并发应达到 " + count + "，实测 " + inFlight.get(), inFlight.get() >= count);
        }

        void awaitFinished(int count) {
            long deadline = System.currentTimeMillis() + 8000L;
            while (finished.get() < count && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(5L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        /** 等一切异步派发停下来，避免"还没来得及触发"被误判成"没有触发"。 */
        void awaitQuietly() {
            awaitFinished(Math.max(invocations.size(), 1));
            Thread.yield();
        }

        public void registerJob(JobInfo jobInfo) {
        }

        public void cancelJob(int jobId) {
        }

        public void completeJob(int jobId) {
        }

        public void killJob(long logId) {
        }
    }

    private static class FakeLeaderElector extends LeaderElector {
        volatile boolean leader = true;

        @Override
        public boolean isLeader() {
            return leader;
        }
    }

    private static class FakeJobInfoService implements JobInfoService {
        final Map<Integer, JobInfo> store = new ConcurrentHashMap<Integer, JobInfo>();
        final AtomicInteger getByIdCalls = new AtomicInteger();
        final AtomicInteger getAllCalls = new AtomicInteger();
        final AtomicInteger listRunningCalls = new AtomicInteger();
        final AtomicInteger updateTriggerTimesCalls = new AtomicInteger();

        public JobInfo getById(int id) {
            getByIdCalls.incrementAndGet();
            return store.get(id);
        }

        public List<JobInfo> getAll() {
            getAllCalls.incrementAndGet();
            return new ArrayList<JobInfo>(store.values());
        }

        public List<JobInfo> getByJobGroup(int jobGroup) {
            return getAll();
        }

        public List<JobInfo> listRunning() {
            listRunningCalls.incrementAndGet();
            List<JobInfo> running = new ArrayList<JobInfo>();
            for (JobInfo job : store.values()) {
                if (job.getTriggerStatus() == 1) {
                    // 真实实现每次读都 DoMapper.toDTO 出一个新实例，引擎因此拿到的是"等值但不同引用"的
                    // 排期定义。直接交出自已存的那个对象，排期比较就会被对象相等性蒙对，
                    // Long == Long 这类引用比较在测试里永远红不了。
                    running.add(copyOf(job));
                }
            }
            return running;
        }

        private static JobInfo copyOf(JobInfo src) {
            JobInfo copy = new JobInfo();
            copy.setId(src.getId());
            copy.setJobGroup(src.getJobGroup());
            copy.setJobCron(src.getJobCron());
            copy.setJobDesc(src.getJobDesc());
            copy.setAuthor(src.getAuthor());
            copy.setAlarmEmail(src.getAlarmEmail());
            copy.setExecutorRouteStrategy(src.getExecutorRouteStrategy());
            copy.setExecutorHandler(src.getExecutorHandler());
            copy.setExecutorParam(src.getExecutorParam());
            copy.setExecutorBlockStrategy(src.getExecutorBlockStrategy());
            // 下面三列必须"塌成值、重新装箱"，和 DoMapper.toDTO 的三元表达式同形：
            // 原样把 src 的 Long/Integer 交出去，副本与原件就共享同一个装箱对象，
            // 于是"比引用"和"比取值"在测试里完全同形——把 intervalOf(a) == intervalOf(b)
            // 退化写成 a.getFixInterval() == b.getFixInterval() 也永远红不了。
            copy.setExecutorTimeout(src.getExecutorTimeout() == null ? 0 : src.getExecutorTimeout().intValue());
            copy.setExecutorFailRetryCount(
                    src.getExecutorFailRetryCount() == null ? 0 : src.getExecutorFailRetryCount().intValue());
            copy.setLogId(src.getLogId());
            copy.setTriggerStatus(src.getTriggerStatus());
            copy.setTriggerLastTime(src.getTriggerLastTime());
            copy.setTriggerNextTime(src.getTriggerNextTime());
            copy.setTriggerType(src.getTriggerType());
            copy.setFixInterval(src.getFixInterval() == null ? 0L : src.getFixInterval().longValue());
            copy.setMisfireStrategy(src.getMisfireStrategy());
            copy.setChildJobId(src.getChildJobId());
            return copy;
        }

        public void updateTriggerTimes(int jobId, long lastTime, long nextTime) {
            updateTriggerTimesCalls.incrementAndGet();
            JobInfo job = store.get(jobId);
            if (job != null) {
                job.setTriggerLastTime(lastTime);
                job.setTriggerNextTime(nextTime);
            }
        }

        public ReturnT<String> add(JobInfo jobInfo) {
            store.put(jobInfo.getId(), jobInfo);
            return ReturnT.success();
        }

        public ReturnT<String> update(JobInfo jobInfo) {
            store.put(jobInfo.getId(), jobInfo);
            return ReturnT.success();
        }

        public ReturnT<String> delete(int id) {
            store.remove(id);
            return ReturnT.success();
        }

        public ReturnT<String> stop(int id) {
            JobInfo job = store.get(id);
            if (job != null) {
                job.setTriggerStatus(0);
            }
            return ReturnT.success();
        }

        public ReturnT<String> start(int id) {
            JobInfo job = store.get(id);
            if (job != null) {
                job.setTriggerStatus(1);
            }
            return ReturnT.success();
        }

        public ReturnT<String> trigger(int id) {
            return ReturnT.success();
        }

        public ReturnT<List<String>> nextTriggerTime(String cron) {
            return ReturnT.success(Collections.<String>emptyList());
        }
    }
}
