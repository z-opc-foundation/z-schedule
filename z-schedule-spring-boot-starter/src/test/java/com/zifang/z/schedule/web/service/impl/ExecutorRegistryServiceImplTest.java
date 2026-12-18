package com.zifang.z.schedule.web.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.zifang.z.schedule.web.domain.ShippedSqlScript;
import com.zifang.z.schedule.web.domain.mapper.JobRegistryMapper;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 心跳注册表活跃地址查询：复用 90 秒过期口径过滤失联节点，按 appName 隔离并去重。
 */
public class ExecutorRegistryServiceImplTest {

    private static final String URL = "jdbc:h2:mem:zschedule_registry_active;MODE=MySQL;DB_CLOSE_DELAY=-1";

    private JdbcDataSource ds;
    private SqlSession session;
    private ExecutorRegistryServiceImpl service;

    @Before
    public void setUp() throws Exception {
        ds = new JdbcDataSource();
        ds.setURL(URL);
        ds.setUser("sa");
        try (Connection c = ds.getConnection()) {
            ShippedSqlScript.applyTo(c);
        }
        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setEnvironment(new Environment("h2", new JdbcTransactionFactory(), ds));
        GlobalConfigUtils.setGlobalConfig(cfg, GlobalConfigUtils.defaults());
        cfg.addMapper(JobRegistryMapper.class);
        session = new MybatisSqlSessionFactoryBuilder().build(cfg).openSession(true);

        service = new ExecutorRegistryServiceImpl();
        inject(service, "jobRegistryMapper", session.getMapper(JobRegistryMapper.class));
    }

    @After
    public void tearDown() {
        if (session != null) {
            session.close();
        }
    }

    @Test
    public void activeAddresses只返回未过期的本分组节点并去重() throws Exception {
        long now = System.currentTimeMillis();
        insert("EXECUTOR", "demo-app", "http://127.0.0.1:9001", new Timestamp(now - 5_000L));
        insert("EXECUTOR", "demo-app", "http://127.0.0.1:9002", new Timestamp(now - 30_000L));
        insert("EXECUTOR", "demo-app", "http://127.0.0.1:9001", new Timestamp(now - 10_000L));
        insert("EXECUTOR", "demo-app", "http://127.0.0.1:9003", new Timestamp(now - 95_000L));
        insert("EXECUTOR", "other-app", "http://127.0.0.1:9004", new Timestamp(now - 5_000L));

        List<String> active = service.activeAddresses("demo-app");

        assertEquals("重复心跳的地址要去重", 2, active.size());
        assertTrue(active.contains("http://127.0.0.1:9001"));
        assertTrue(active.contains("http://127.0.0.1:9002"));
        assertTrue("超过 90 秒未心跳的节点必须被剔除", !active.contains("http://127.0.0.1:9003"));
        assertTrue("其它 appName 的节点不得混入", !active.contains("http://127.0.0.1:9004"));
        assertTrue(service.activeAddresses("  ").isEmpty());
        assertTrue(service.activeAddresses("not-registered").isEmpty());
    }

    private void insert(String group, String key, String value, Timestamp updateTime) throws Exception {
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO z_schedule_job_registry (registry_group, registry_key, registry_value, update_time) "
                             + "VALUES (?, ?, ?, ?)")) {
            ps.setString(1, group);
            ps.setString(2, key);
            ps.setString(3, value);
            ps.setTimestamp(4, updateTime);
            ps.executeUpdate();
        }
    }

    private static void inject(Object target, String field, Object value) throws Exception {
        Field declared = target.getClass().getDeclaredField(field);
        declared.setAccessible(true);
        declared.set(target, value);
    }
}
