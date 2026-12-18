package com.zifang.z.schedule.web.service;

import com.zifang.z.schedule.core.model.ReturnT;

/**
 * 执行器注册/心跳服务接口.
 * <p>
 * 由执行器(z-schedule-executor)周期性回调心跳,调度中心维护心跳表并清理超期节点.
 */
public interface ExecutorRegistryService {

    /**
     * 接收执行器心跳.
     *
     * @param appName 执行器 AppName
     * @param address 执行器实例地址
     * @return 操作结果(msg 字段附带当前活跃实例数)
     */
    ReturnT<String> beat(String appName, String address);

    /**
     * 移除指定节点的注册(主动下线).
     *
     * @param appName 执行器 AppName
     * @param address 执行器实例地址
     * @return 操作结果
     */
    ReturnT<String> remove(String appName, String address);

    /**
     * 当前在线的执行器分组数量(至少一个活跃节点).
     *
     * @return 分组数量
     */
    int onlineGroupCount();

    /**
     * 加载所有分组 + 实时心跳节点（供 Dashboard /executorLoad 使用）.
     */
    java.util.List<java.util.Map<String, Object>> loadAll();

    /**
     * 查询某执行器分组下<b>心跳未过期</b>的活跃地址列表。
     * <p>
     * 默认实现返回空列表，保证旧的测试替身/自定义实现仍可编译；
     * 生产实现（{@link com.zifang.z.schedule.web.service.impl.ExecutorRegistryServiceImpl}）
     * 复用注册表的 90 秒心跳过期口径，过滤掉失联节点。
     *
     * @param appName 执行器 AppName
     * @return 活跃地址列表（去重、保持稳定顺序）
     */
    default java.util.List<String> activeAddresses(String appName) {
        return java.util.Collections.emptyList();
    }
}
