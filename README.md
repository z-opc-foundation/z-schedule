# z-schedule

> 分布式任务调度中枢（对标 XXL-Job）—— Leader 选主 + 时间环排期 + 到点触发，以 **Spring Boot Starter** 的形式嵌进宿主应用

一人公司基座的调度中心：`z-schedule-spring-boot-starter` 把调度引擎（`LeaderElector` 抢 DB 锁选主并续约、
`ScheduleRing` 时间环排期、`JobScheduleEngine` 到点触发并把执行结论落库）连同 9 个 REST Controller 直接装进宿主
的 Spring 上下文，宿主不必再跑一个独立的 admin 进程；`z-schedule-admin` 则是自带 React 外壳的单体演示应用，
`java -jar` 起来就是一个能点的调度中心。

**读之前先钉一句边界**：当前版本同时支持**本 JVM 内 handler 触发**（向后兼容）与
**出站 HTTP 派发到远端执行器**（按 Router 从任务 `executorAddress` 或心跳注册的活跃节点里选地址），
仅 Leader 派发；详见下面「能力边界」与「远端派发」两节。

---

## 📋 基本信息

| 字段 | 值 |
|------|-----|
| **仓库** | `z-schedule` |
| **Maven 坐标** | `io.github.yuku123:z-schedule:${revision}`（聚合）· `-core` · `-spring-boot-starter` |
| **当前版本** | `1.0.7`（根 POM `<revision>`，CI-friendly versions + flatten-maven-plugin `oss` 模式） |
| **父项目** | `io.github.yuku123:z-boot-parent:1.2.4`（`<relativePath/>` 留空，parent 在 repo1 不在磁盘） |
| **Maven Central** | 已发布：`z-schedule` / `z-schedule-core` / `z-schedule-spring-boot-starter` 的 **1.0.4 / 1.0.5 / 1.0.6 / 1.0.7** 从 repo1 取 `.pom` 均回 200；`z-schedule-admin` 三个版本全 404（设计上不发布） |
| **默认端口** | 本地直跑 **8080**、context-path 为空（`application.yml` 从没设过 `server.*`）；容器面才是 `18086` + `/meta` |
| **运行口径** | Java 17（口径由父链下发，根 POM 已删 `maven.compiler.*`）· Spring Boot **3.3.13**（由 `z-boot-parent` 自带地板供，根 POM 已删 `spring-boot.version` 键） |
| **最近更新** | 2026-09-30 |

⚠ 关于"版本单一来源"：根 `<revision>` 只管聚合/core/starter 三件。`z-schedule-admin` 有自己的
`<version>1.0.0</version>`（**不跟 revision 走**），产物是 `z-schedule-admin/target/z-schedule-admin-1.0.0-exec.jar`；
它另用一条 `<z-schedule.version>` 属性（现值 `1.0.7`）来消费本仓 starter —— 抬版时这两处都得对上，
抄死版本号会怎么坏，五种形状实测见 [`_doc/005_testing/e2e/README.md`](_doc/005_testing/e2e/README.md) §14。

---

## 🎯 能力清单

每条都能对应到 `z-schedule-spring-boot-starter/src/main/java/com/zifang/z/schedule/web/` 里的实现：

| 能力 | 入口 | 说明 |
|------|------|------|
| 选主 | `cluster/LeaderElector` | 单行表 `z_schedule_job_leader`（固定 `id=1`）作行锁竞争目标，租约 TTL **30s**，`@Scheduled` 续约，失败即降级 follower；`@PreDestroy` → `stepDown()` 主动让位，接管方不必等满租约 |
| 排期 | `cluster/ScheduleRing` | 时间环：`push(jobId, triggerTimeMs)` / `remove` / `poll`，超窗落 overflow 槽 |
| 触发 | `cluster/JobScheduleEngine` | 时间轮 + 快/慢双线程池 + 每任务串行链；**tick 线程不做任何 I/O**，`trigger_last_time/trigger_next_time` 由独立 flush 线程批量落库 |
| 日志清理 | `cluster/LogCleanupScheduler` | 按 `z.schedule.logRetentionDays` 周期清理 |
| 任务管理 | `controller/JobInfoController` | 增删改查、启停、手动触发、下次触发时间预览 |
| 执行组 | `controller/JobGroupController` | 分组增删改查、注册节点列表 |
| 调度日志 | `controller/JobLogController` | 列表/详情/执行日志/清空，按组收口鉴权 |
| 执行器入站协议 | `controller/ExecutorCallbackController` | `beat` 心跳、`run` 记一行"已下发"并回 `logId`、`callback` 回写 `handle_*` 三列、`kill`、`log`、`activeCount` |
| 执行器出站派发 | `remote/RemoteExecutorClient` + `controller/RemoteExecutorController` | Leader 按 Router 选节点 POST `TriggerParam` 到 `/remote-executor/run`；执行器侧同步调 handler 并返回 `ReturnT`；失败按重试次数退避 |
| GLUE 在线改脚本 | `controller/GlueController` | 保存 / 读取 / 版本列表 |
| 仪表盘 | `controller/ScheduleDashboardController` | 概览、`stats`、`scheduleRecords`、`executorLoad`、`successRateTrend` |
| 用户与登录 | `controller/UserController` + `auth/LoginSessionStore` | 用户 CRUD、login/logout，会话身份与共享密钥双轨 |
| 鉴权 | `filter/TokenAuthFilter` | `urlPattern=/*`，除 `/`、`/index.html`、`/favicon.ico`、`/error`、`/user/login` 与静态前缀 `/assets/`、`/static/`、`/public/` 外全部校验 |
| 路由策略库 | `z-schedule-core` `core/route/impl` | **10 个** `ExecutorRouter` 实现（轮询/随机/一致性哈希/LRU/LFU/首个/末个/忙转移/故障转移/分片广播） |

自动装配类是 `ZScheduleAutoConfiguration`（`META-INF/spring.factories`，Boot 2.7 仍读这一份），
`@ComponentScan("com.zifang.z.schedule.web")` + `@EnableScheduling` + `@MapperScan` 挂到
`sqlSessionFactorySchedule`。它自带 `@EnableScheduling`，所以宿主记得
`spring.task.scheduling.pool.size >= 2`（Leader 续约 30s 与周期 reconcile 会互相排队，admin 的 yml 就是设成 2 的）。

### 能力边界

`z-schedule-core` 里 10 个 router 是**已发布 API，不删**，并且现在已经真正接入远端派发路径。
**远端派发已接通**（对标 XXL-Job 出站链路）：

| 场景 | 派发行为 |
|------|----------|
| 任务配置了 `JobInfo.executorAddress`（逗号分隔） | 走远端 POST，地址列表即候选集；即使本 JVM 有同名 handler 也优先远端 |
| 任务未配置地址，本 JVM 无对应 handler bean，且所属 jobGroup 的 appName 有心跳活跃节点 | 走远端 POST；节点来自 `z_schedule_job_registry`，按 90 秒心跳过期口径过滤（复用 `ExecutorRegistryService.activeAddresses`） |
| 本 JVM 有对应 handler bean 且未配置 `executorAddress` | 保持原有进程内反射调用，向后兼容 |
| `z.schedule.remote-dispatch-enabled=false` | 整体关闭远端派发，回退本地 handler |

- **仅 Leader 派发**：Follower 遇到远端任务记 `EXECUTOR_BLOCKED` 且不发 HTTP（手动触发本地 handler 仍可在任意节点执行）。
- **Router 真正参与选择**：10 个 `ExecutorRouter` 经 `JobGroupServiceImpl.route(strategy, addresses, jobId)` 选择目标；
  `FAILOVER` 从 Router 选中地址起失败后依次尝试其余节点；`SHARDING_BROADCAST` 向全部节点派发并带 `broadcastIndex`/`broadcastTotal`。
- **请求与接收端点**：`RemoteExecutorClient` POST JSON（含 `jobId`/`executorHandler`/`executorParams`/`logId`/`executorTimeout`/
  `executorFailRetryCount`/`broadcastIndex`/`broadcastTotal`）到 `{address}{z.schedule.remote-dispatch-path}`，
  默认路径 `/remote-executor/run`，刻意避开既有管理面 `/executor/**`；配置 `accessToken` 时带 `X-Access-Token`。
  执行器侧 `RemoteExecutorController` 同步调用 handler 并返回 `ReturnT` JSON。
- **失败/重试/超时**：HTTP 非 2xx、远端返回非 200 业务码、超时、不可达均落失败日志并按 `executorFailRetryCount`
  走既有指数退避重试；超时优先取任务 `executorTimeout`（秒），否则用 `z.schedule.remote-dispatch-timeout-ms`（默认 10s）。
  远端超时映射 `TIMEOUT(502)`，远端明确 handler 不存在映射 `EXECUTOR_NOT_FOUND(404)`，其余映射 `FAIL(500)`。

**i18n 子系统整体未接线** —— 配 `z.schedule.i18n=en` 没有任何效果，接口文案恒为中文。四条独立实测：

- `getI18n()` 在 `z-schedule-core` / `z-schedule-spring-boot-starter` / `z-schedule-admin`
  的**生产代码里零调用**，只有 `JobInfoTest` 读它；
- 全仓 grep `MessageSource` / `LocaleResolver` / `basename` 在 `*.java` 与 `*.yml` 里
  **零命中** —— 没有任何 bean 去加载那两个资源包；
- `i18n/messages_zh_CN.properties` 与 `messages_en.properties` 各 6 个 key，
  这 6 个 key 在任何 `.java` 里**零引用**；
- 用户实际看到的中文是**写死在代码里**的：`JobInfoServiceImpl:98/144/152/213`
  （`"Cron表达式格式错误: "`、`"请先停止任务再修改Cron表达式"`、`"请先停止任务再删除"`）、
  `TriggerCodeEnum:31`（`EXECUTOR_BLOCKED(503, "执行器阻塞")`）。

资源包与代码里的文案并**不是 1:1**：`schedule.job.running=请先停止任务` 对应的代码文案是
`请先停止任务再修改Cron表达式` / `请先停止任务再删除`（多了后缀）；而
`schedule.alarm.success` / `schedule.alarm.fail` 对应的告警功能：
- 内置兜底 `DefaultAlarmService` 仍是桩（未配外部通道时只置 `alarmStatus=3`）；
- **已接线 z-msg 邮件通道**（2026-12-20）：配齐 `z.schedule.alarm.zmsg.enabled=true` + `base-url` + `api-key`
  时装配 `ZMsgAlarmService`（bean 名仍为 `alarmService`），走 `POST {base-url}/api/msg/send`
  （`X-Api-Key` 请求头，请求体 `channel/receiver/subject/content/biz_type/idempotency_key`）；
  HTTP 2xx 且 JSON `success=true` 才置 `alarm_status=2`，其余一切情况置 3。
  见 `ZMsgAlarmServiceTest` 与 `ZScheduleAlarmServiceWiringTest`。

⇒ 要真接上 i18n，需要先定：语言按配置固定还是按 `Accept-Language` 协商、回退到哪种语言、
6 条文案以哪一份为准；且改完会动到现有断言（`JobInfoServiceImplH2Test:379`、
`JobInfoControllerGroupAccessTest:199` 都在断言中文串）。这是产品决策，未擅自改。

---

## 🏗️ 项目结构

```
z-schedule/
├── pom.xml                          # 根聚合 POM：继承 z-boot-parent:1.2.4，<revision>=1.0.7，常开 flatten(oss)
├── z-schedule-core/                 # 无 Spring 依赖的底层：entity/model、10 个 ExecutorRouter、
│                                    #   枚举（阻塞/路由/过期/GLUE/状态/触发码）、IJobHandler、CronExpression、
│                                    #   ScheduleProperties（z.schedule.* 的载体）
├── z-schedule-spring-boot-starter/  # 调度中枢 + HTTP 层：cluster(Leader/Ring/Engine/LogCleanup)、
│                                    #   web/controller(7 支)、service(+impl)、domain/entity+mapper(6 张表)、
│                                    #   auth、filter、config(ZScheduleAutoConfiguration)
├── z-schedule-admin/                # 可启动演示应用（永不上 Maven Central）
│                                    #   只有 3 个类：ZScheduleAdminApplication / DevDataSourceConfig / DemoJobHandler
├── _frontend/                       # 容器目录（自身无 package.json），两个 npm 项目经 `file:` 互相消费
│   ├── z-schedule-suit/                  # @yuku123/z-schedule-suit（SPA 外壳，React 19 + Vite 6）
│   └── z-schedule-component/        # @yuku123/z-schedule-component（library mode）
├── deploy/                          # 三种模式 + k8s（见文末「部署」）
└── _doc/                            # 文档，见文末「文档目录」
```

`z-schedule-admin` **确实在** `<modules>` 里（reactor 第 `[4/4]` 个模块，享受统一构建），
"不发"与"不在 reactor"是两件事：它设了 `maven.deploy.skip=true`，且 `<parent>` 是
`spring-boot-starter-parent:2.7.12`（不继承本 pom 的 `central` profile），另外在 `central-publishing-maven-plugin`
里被显式列进 `excludeArtifacts`（该插件不认 `maven.deploy.skip`）。三重机制都实测过，产物只作 Docker 镜像源或本地
`java -jar` 演示。

顶层 `<dependencyManagement>` 把自家三个坐标逐条钉 `${project.version}`：继承来的 fleet 把它们钉在 repo1 的发布件，
仓内一旦领先于发布件，不改写就会把旧兄弟字节码打进新包里。

---

## 🔧 技术栈

| 层级 | 技术（全部取自 pom / 源码实测） |
|------|------|
| 语言 / 运行时 | Java 17（class-file major 61；口径由父链 pluginManagement 下发） |
| 框架 | Spring Boot 2.7.18（`z-boot-parent` 自带地板供；**仅 `z-schedule-admin` 自己的 parent 仍钉 2.7.12**） |
| 父链 | `z-boot-parent:1.2.4`（其父 `z-boot:1.0.19`）。第三方地板与兄弟仓权威表**都已并进 parent 自身**（`z-boot-dependencies` / `z-boot-fleet` 两个文件夹随 2026-10-08 火车制拓扑退役），现读 repo1 上那份 pom 得下面各格 |
| 持久层 | MyBatis-Plus 3.5.7（`mybatis-plus-extension`）+ Druid 1.2.23（两格均由地板供） |
| 数据库 | MySQL 8（`com.mysql:mysql-connector-j:8.0.33`，刻意留 8.0.33 不跟地板的 8.4.0；带 Boot 那条 `protobuf-java` exclusion）/ H2（dev profile 与单测） |
| 日志 | log4j2（api/core/jul/slf4j-impl 钉 **2.17.2**，`log4j-bom` 管 slf4j2-impl=2.20.0）+ slf4j |
| 工具库 | `z-util-core`、`z-boot-web-starter`、`z-boot-datasource-starter`（`ModuleDataSourceTemplate` 建 `dataSourceSchedule`） |
| 接口文档 | 无（本仓没引 springdoc/Knife4j，别按 z-ctc 那套找 `/doc.html`） |
| 前端 | React 19 + Ant Design 6 + Vite 6（`_frontend/`，独立 npm 工程） |
| 构建 | Maven（flatten-maven-plugin `oss` + surefire **本地钉 3.5.4**）· frontend-maven-plugin 1.15.0（node v18.17.0 / npm 9.6.7）· Docker / k8s |

---

## 🚀 快速开始

### 编译

```bash
mvn clean install -DskipTests
```

第三方版本一律由 `z-boot-parent:1.2.4` 供给（第三方地板与兄弟仓权威表均已并入 parent 自身），
模块 POM 里不应再出现字面版本钉；若报找不到版本，先确认本地/镜像能解析到
`io.github.yuku123:z-boot-parent:1.2.4`。

### 作为依赖接入一个 Spring Boot 应用

```xml
<dependency>
    <groupId>io.github.yuku123</groupId>
    <artifactId>z-schedule-spring-boot-starter</artifactId>
    <version>1.0.7</version>
</dependency>
```

**生效的配置前缀只有 `z.schedule.*` 与 `z.base.db.schedule.*`**：

| 前缀 | 载体 | 键 |
|------|------|-----|
| `z.schedule.*` | `@ConfigurationProperties("z.schedule")` → `ScheduleProperties` | `accessToken`（默认空）、`exposeBarePaths=false`（管理面裸路径闸门，见下）、`triggerPoolFastMax=200`、`triggerPoolSlowMax=200`、`triggerPoolSlowThreshold=5000`、`logRetentionDays=30`、`executorTimeout=0`、`remoteDispatchEnabled=true`（仅显式 `executorAddress` 或无本地 handler 且有活跃注册节点时走远端）、`remoteDispatchPath=/remote-executor/run`、`remoteDispatchConnectTimeoutMs=3000`、`remoteDispatchTimeoutMs=10000`；`i18n=zh_CN` **配了不生效**（见下方「能力边界」） |
| `z.base.db.schedule.*` | `ModuleDataSourceTemplate` 自建 `dataSourceSchedule` | `host`、`port`、`database`、`username`、`password`、`initial-size`、`min-idle`、`max-active`、`max-wait`、`connect-timeout-millis`、`socket-timeout-millis`、`disabled` |

两个容易踩的点：

1. `spring.datasource.*` 建的是**另一个**池（给 actuator 的 db 健康检查用），改它对吞吐无关 —— 引擎池是
   `dataSourceSchedule`，只读 `z.base.db.schedule.max-active`。250 真机 N=800 个 1Hz 任务 / 30s 窗口实测：
   `max-active` 20 ⇒ 316 次/s，40 ⇒ 540 次/s，80 ⇒ 808 次/s，忙连接峰值每次都正好等于上限 ⇒ 池就是那堵墙。
   admin 的 yml 因此显式给 40，但 starter 默认仍是 20，**嵌入方按自己库容量决定，抬之前先确认 MySQL 侧
   `max_connections` 有余量**。
2. admin `application.yml` 里那一段 `zschedule.*`（`admin.addresses` / `executor.appname` / `cluster.enabled` …）
   是从 xxl-job 风格样例抄来的**死配置**，本工程没有任何代码读它，不参与启动。真正生效的远端派发配置是上表的
   `z.schedule.remoteDispatch*` 以及任务记录上的 `executorAddress`。别照它配。

`z.schedule.accessToken` 不配 ⇒ `TokenAuthFilter` 跳过校验，`/api/schedule/**`（以及 `/dashboard`、`/actuator`）
对网络内任何人敞开，只打一条 warn。生产必须配，且**只经环境变量注入**。

**根级裸路径默认是关的**（`z.schedule.expose-bare-paths`，默认 `false`）：管理面（`/jobinfo`、`/jobgroup`、
`/joblog`、`/glue`、`/user`）挂在根级，而**宿主的登录闸门按路径前缀匹配**（z-opc 那种聚合进程只挡 `api`
那一段）⇒ 根级裸路径不在射程内，匿名直达业务层，含写端点。所以 starter 自带一道闸：裸路径**只认凭证**，
匿名请求被挡在业务层之前；持有会话令牌或共享密钥的请求照常放行。

| 部署形态 | 裸路径怎么算 | 配置 |
|---|---|---|
| 独立部署 `z-schedule-admin` | 它自带前端与登录口，裸路径就是它的正式 API 形状（实测端点在根路径，`/jobinfo/list` 200） | `z.schedule.expose-bare-paths=true`（admin 自己的 `application.yml` 已置） |
| 嵌进聚合宿主（z-opc 单 JVM） | 裸路径不在宿主登录闸门射程内 ⇒ 默认关闭，匿名进不去 | 保持默认（`false`），改走 `/api/schedule/**` |

`/executor/**`（执行器 M2M 回调，没有用户会话）与 `/dashboard*`（根级页面路径）**不受**这个开关影响 ——
挡住它们会打断执行器注册链路。

### 库要先有

建表脚本 [`_doc/002_deploy/init/z-schedule.sql`](_doc/002_deploy/init/z-schedule.sql)：6 张表
`z_schedule_job_info` / `_job_log` / `_job_group` / `_job_registry` / `_job_leader` / `_user`，
全部 `CREATE TABLE IF NOT EXISTS` + `INSERT IGNORE`；实测非注释行里 **0 条 DROP**，
[`_doc/005_testing/e2e/bootstrap_mysql.sh`](_doc/005_testing/e2e/bootstrap_mysql.sh) 建库前会先数这一条，不为 0 直接拒。

### 本地跑起 admin（三条路，实测状态各不相同）

`application.yml` 从不设 `server.*`，所以本机直跑绑的是 **8080 + 空前缀**；`18086` 与 `/meta` 只来自
`deploy/Dockerfile.backend` 的 ENV 与 compose 的环境变量。

```bash
# 路 1：dev profile（H2）跑源码 —— 必须显式关掉引擎自带的那支同名池
cd z-schedule-admin
mvn -B spring-boot:run -Dspring-boot.run.profiles=dev \
    -Dspring-boot.run.arguments=--z.base.db.schedule.disabled=true
```

⚠ 给 Maven 传应用参数只能走 `-Dspring-boot.run.*`；把 `--server.port=18086`、`--server.servlet.context-path=/meta`
直接跟在 `mvn` 后面会被 Maven 当场拒（`Unrecognized option`，rc=1，应用一次都没起来）—— 实测见
[`_doc/005_testing/e2e/README.md`](_doc/005_testing/e2e/README.md) §17。

```bash
# 路 2：用本树 package 出的 exec jar —— 不必再给 disabled=true
mvn -q -pl z-schedule-admin -am package -DskipTests
java -jar z-schedule-admin/target/z-schedule-admin-1.0.0-exec.jar
```

`#41` 之后 starter 的 `dataSourceSchedule` / `sqlSessionFactorySchedule` 各带一支
`@ConditionalOnMissingBean(name = …)`，改成按 **bean 名**退让，所以本树构件不给那句也起得来
（实测 `Tomcat started on port(s): 50974 (http) with context path '/meta'`，前后读数成对记在 §19）。
但 `~/.m2` 里那份已发布的 1.0.7 starter 与路 1 无关 —— 路 1 不带 `-am` 时依赖由 `~/.m2` 解析，
**仍要给**那句。

```bash
# 路 3：看界面
# 前端资源基路径 /meta/ 是构建时烤进 jar 的（vite base 默认 '/meta/'），
# 不给 --server.servlet.context-path=/meta 就是白屏：页面 200、它自己声明的两条资源 404（实测见 §18）
```

**两条路给的 H2 都是空库**（admin 无 `schema.sql`）⇒ 外壳 `/` 与 `/actuator/health` 是 200，
而 `/jobinfo/list`、`/dashboard/stats` 实测 500（table not found）。**dev profile 不是"零依赖可玩"。**

连真实 MySQL 时，所有凭据必须经环境变量注入，禁止写进 yml/jar/镜像层：

| 环境变量（admin `application.yml` 读） | 用途 |
|------|------|
| `SPRING_PROFILES_ACTIVE` | `default`（MySQL）/ `dev`（H2）/ `local`（MySQL + 本机私密 yml） |
| `SPRING_DATASOURCE_URL` / `SPRING_DATASOURCE_USERNAME` / `SPRING_DATASOURCE_PASSWORD` | Boot 自己的池（actuator 健康检查用） |
| `Z_BASE_DB_SCHEDULE_HOST` / `_PORT` / `_DATABASE` / `_USERNAME` / `_PASSWORD` | 引擎池 `dataSourceSchedule`（Spring 宽松绑定到 `z.base.db.schedule.*`） |
| `Z_SCHEDULE_DB_MAX_ACTIVE` | 引擎池上限（admin 默认 40） |
| `ZSCHEDULE_LOG_PATH` | 日志文件路径 |

`local` profile 的本机真实值放 `z-schedule-admin/src/main/resources/application-local.yml`（gitignored，
仓内只提供 [`application-local.yml.example`](z-schedule-admin/src/main/resources/application-local.yml.example)）。

---

## 🔌 API 一览

Controller 上没有 `/api/xxx` 这种统一服务前缀，实际路径是 **context-path + 下面的类级前缀**
（本机直跑前缀为空，容器上是 `/meta`）。仪表盘额外挂在 `/api/schedule` 上，供 vite dev proxy（`/api` → `:18086`）与
前端 SPA 用。

| 路径 | Controller | 主要端点 |
|------|------------|----------|
| `/jobinfo` | `JobInfoController` | `list`、`get`/`{id}`、`add`、`update`、`remove`、`start`、`stop`、`trigger`、`nextTriggerTime` |
| `/joblog` | `JobLogController` | `list`、`get`/`{id}`、`executionLog`、`clear` |
| `/jobgroup` | `JobGroupController` | `list`、`get`/`{id}`、`add`、`update`、`remove`、`registryNodes` |
| `/executor` | `ExecutorCallbackController` | `POST beat`/`run`/`kill`/`callback`、`GET log`/`activeCount` |
| `/remote-executor` | `RemoteExecutorController` | `POST run`（执行器侧接收远端派发，同步返回执行结果；路径避开 `/executor/**`） |
| `/glue` | `GlueController` | `POST save`、`GET get`/`versions` |
| `/user` | `UserController` | `list`、`add`、`update`、`remove`、`POST login`/`logout` |
| `/dashboard`（= `/api/schedule`） | `ScheduleDashboardController` | `""`、`stats`、`scheduleRecords`、`executorLoad`、`successRateTrend` |
| `/api/schedule-admin` | `ScheduleAdminController` | `GET`/`POST jobs`、`POST jobs/{id}/start`/`stop`/`trigger` |
| `/actuator/*` | Spring Boot | `health`、`info`，以及显式打开的 `health/liveness`、`health/readiness` |

`accessToken` 来源优先级：请求参数 `accessToken` > 请求头 `X-Access-Token`。

探针面两条真实缺陷（原文读数见 [`_doc/001_arch/01-admin.md`](_doc/001_arch/01-admin.md) 与
e2e README §10）：这段配置原先写作 `spring.actuator.*`（缩进在 `spring:` 之下），而 Boot 读顶层 `management.*`
⇒ 整块死配置，`/actuator/health/liveness`、`readiness` 天生 404，而 `deploy/k8s/01-deployment-backend.yaml` 的
探针指的就是这两条；另外 Boot 自动建的 readiness 组**不含数据源**（库挂了仍回 200 UP），现在 yml 里显式把
`db` 拉进 readiness、`liveness` 故意不含 db，`show-details` 收为 `when-authorized`。

---

## 🧪 测试

```bash
rm -rf */target/surefire-reports && mvn test
```

静态数 `@Test` 注解（本树实测）：`z-schedule-core` 45 + `starter` 284 + `admin` 6 = **335**。
surefire 实跑数以现跑为准，计数只吃 `*/target/surefire-reports/*.xml`、不吃 stdout；目录没清干净会多算一类。

已知两格必须知道的：

1. **surefire 版本决定"哪些测试会跑"**。不钉版本时 Maven 3.8.7 默认 surefire 2.12.4 没有 JUnit-Platform provider，
   admin 那 6 例 jupiter 用例会被**静默跳过**（不红、不报，只是计数少一截）；本机 3.9.14 默认 3.5.4 才跑。
   2026-09-27 两机实测：同一提交 **323 vs 329**。根 POM 因此**刻意本地覆盖**成 `3.5.4`（父链下发的是 2.22.2）。
   跨机对账量具是 [`_doc/005_testing/e2e/tally_surefire.py`](_doc/005_testing/e2e/tally_surefire.py)。
2. 绝大多数用例走 H2，**不需要外部 MySQL**；真机 E2E（自建 MySQL + 逐个接口打）是另一套量具，
   静态臂 `P24_A_ONLY=1 bash _doc/005_testing/e2e/p24.sh` 不碰 docker、任何机器都能跑。

---

## 🐳 部署

```bash
cd deploy
make help            # 查看全部目标
make dev             # Mode 1 合体（单容器，jar 内嵌前端）
make split           # Mode 2 分体（前端 nginx + 后端 jar）
make cluster         # Mode 3 集群（1 前端 + N=2 后端，可调 N=5）
make build           # 本地构建前后端镜像（不 push）
make push            # 构建并 push 到 ghcr.io
make k8s-apply       # K8s 一键部署（需 INGRESS_DOMAIN 与 DB_HOST/DB_NAME）
```

三种模式各对应一份 compose：`docker-compose.yml` / `docker-compose.split.yml` / `docker-compose.cluster.yml`；
k8s 清单在 `k8s/`，按 `00-namespace` → `05-ingress` 顺序 apply；分模式启动脚本在 `bin/start-mode1.sh` ~
`start-mode3.sh`，镜像构建在 `bin/build-images.sh`，反代模板是 `nginx.conf.template`。
镜像：`Dockerfile.backend`（来自 `z-schedule-admin` 的 exec jar，`ARG JAR_FILE` 是**通配**
`z-schedule-admin/target/*-exec.jar`，不是抄死版本号的字面量）+ `Dockerfile.frontend`（nginx）。

库坐标**五项都不许有静默默认值**：`DB_HOST` / `DB_PORT` / `DB_NAME` / `DB_USER` 用 `${V:?…}`（没写或留空都当场拒），
`DB_PASSWORD` 用 `${V?…}`（没写拒、显式留空放行 —— "无口令库"是合法形状）。这个不对称是在 250 的 compose 上实测
出来的判据，不是抄文档；理由与取证见 e2e README §11.5 / §12.3。样例只给键名：[`env/.env.example`](deploy/env/.env.example)。

⚠ 一个现在仍存在的坑：三份 compose 的镜像 tag 默认值是 `${IMAGE_VERSION:-1.0.4}`，
即 `.env` 里不设 `IMAGE_VERSION` 就会拉到 **1.0.4** 而不是当前版本 —— 部署前显式钉住。

前端外壳由 `frontend-maven-plugin` 在 `generate-resources` 跑 `_frontend/z-schedule-suit` 的 `npm run build`，
再由 `maven-resources-plugin` 把 `dist/` 复制到 `target/classes/static/`（不写回源码目录）。

---

## 📄 License

MIT，见根 [`LICENSE`](LICENSE)（`Copyright (c) 2026 z-opc-foundation`）；根 POM `<licenses>` 同样声明 MIT License。

---

## 文档目录

- [`_doc/008_troubleshooting/`](_doc/008_troubleshooting/) — 踩坑与失败要点（连接池超时实测）
本项目文档统一收口在 `_doc/` 下：

- [`_doc/001_arch/`](_doc/001_arch/) — 架构与模块说明：
  - [`00-overview.md`](_doc/001_arch/00-overview.md) — 项目总览（模块架构、核心功能、对外集成 / 上下游、技术特点、目录结构）
  - [`01-admin.md`](_doc/001_arch/01-admin.md) — 演示应用的定位、本地启动的真实前置、鉴权面、探针面
- [`_doc/002_deploy/`](_doc/002_deploy/) — 建表 SQL：
  - [`init/z-schedule.sql`](_doc/002_deploy/init/z-schedule.sql) — 全量建表脚本（6 张表，不含 DROP）。
    部署资产（compose / k8s / `bin/*.sh` / `Makefile`）在仓根 [`deploy/`](deploy/)，不在这里
- [`_doc/003_script/`](_doc/003_script/) — 运维脚本：
  - [`deploy_maven_center.sh`](_doc/003_script/deploy_maven_center.sh) — 发 Central（不可逆，需单独授权）
  - [`install-settings.sh`](_doc/003_script/install-settings.sh) — 本机 Maven settings/凭证骨架
- [`_doc/005_testing/`](_doc/005_testing/) — 端到端量具与验收档，`e2e/README.md` 是台账、`pNN.sh` 是分档的臂：
  - [`README.md`](_doc/005_testing/e2e/README.md) — 250 演练记录（可在新机重放）；§7 路由策略兑现差、§8 测试基线、
    §10 探针面、§11–§13 三种模式彩排、§14 抄死版本号、§17–§19 本地启动、§21–§22 跨机对账
  - 环境准备与跑法：[`bootstrap_mysql.sh`](_doc/005_testing/e2e/bootstrap_mysql.sh)、
    [`mysql.example.env`](_doc/005_testing/e2e/mysql.example.env)、
    [`run.sh`](_doc/005_testing/e2e/run.sh)、[`e2e.sh`](_doc/005_testing/e2e/e2e.sh)、
    [`svc_smoke.sh`](_doc/005_testing/e2e/svc_smoke.sh)、
    [`run_p20_and_restore.sh`](_doc/005_testing/e2e/run_p20_and_restore.sh)
  - 分档臂：[`p6.sh`](_doc/005_testing/e2e/p6.sh)、[`p10.sh`](_doc/005_testing/e2e/p10.sh)、
    [`p11.sh`](_doc/005_testing/e2e/p11.sh)、[`p12.sh`](_doc/005_testing/e2e/p12.sh)、
    [`p13.sh`](_doc/005_testing/e2e/p13.sh)、[`p14.sh`](_doc/005_testing/e2e/p14.sh)、
    [`p15.sh`](_doc/005_testing/e2e/p15.sh)、[`p16.sh`](_doc/005_testing/e2e/p16.sh)、
    [`p17.sh`](_doc/005_testing/e2e/p17.sh)、[`p18.sh`](_doc/005_testing/e2e/p18.sh)、
    [`p19.sh`](_doc/005_testing/e2e/p19.sh)、[`p20.sh`](_doc/005_testing/e2e/p20.sh)、
    [`p21.sh`](_doc/005_testing/e2e/p21.sh)、[`p22.sh`](_doc/005_testing/e2e/p22.sh)、
    [`p23.sh`](_doc/005_testing/e2e/p23.sh)、[`p24.sh`](_doc/005_testing/e2e/p24.sh)、
    [`p25.sh`](_doc/005_testing/e2e/p25.sh)、[`p26.sh`](_doc/005_testing/e2e/p26.sh)、
    [`p38_shapes.sh`](_doc/005_testing/e2e/p38_shapes.sh)、[`p44.sh`](_doc/005_testing/e2e/p44.sh)
  - 辅助尺与量具：[`q.sh`](_doc/005_testing/e2e/q.sh)、[`_q_digest.sql`](_doc/005_testing/e2e/_q_digest.sql)、
    [`ui_base_probe.sh`](_doc/005_testing/e2e/ui_base_probe.sh)、
    [`tally_surefire.py`](_doc/005_testing/e2e/tally_surefire.py)

`_doc` 的桶按需存在：本仓没有 `004_skill`（无已提交的 SKILL 定义），也没有 `006_release` /
`007_backlog` / `008_troubleshooting`（发布档在 lead 仓的 `006_发布与集成/`，坑记在
`_doc/005_testing/e2e/README.md` 里逐档记）。

部署面另在 [`deploy/`](deploy/)（compose / k8s / `bin/start-mode*.sh` / `Makefile`，
说明文档 [`deploy/README.md`](deploy/README.md)），前端工程在 [`_frontend/`](_frontend/)
（两个 npm 项目经 `file:` 协议互相消费，见 [`_frontend/README.md`](_frontend/README.md)）。

_Maintained by the z-opc-foundation organization._

<!-- icon: minimax image-01 placeholder -->

---

<!-- z-opc-foundation-sibling-registry:v1 -->
<!-- z-opc-foundation-sibling-registry:v1 -->
## 🔗 兄弟仓全景（z-opc-foundation 组织）

本仓隶属于 [z-opc-foundation](https://github.com/orgs/z-opc-foundation/repositories) 组织——一人公司基座的全部自研件（现存 93 仓，含私有仓；口径 2026-12-30 实读 lead 兄弟仓清单）。
> 产品成线后迁出本组织的仓（z-biz-erp / z-biz-rpa 迁入 [z-biz](https://github.com/orgs/z-biz) 组织）不在本清单内；已退役仓（z-agent-proxy / z-kb / z-ontology）迁至 [z-trash](https://github.com/z-trash) 组织 archived 只读。总清单权威持有处在 [z-opc-foundation-lead](https://github.com/z-opc-foundation/z-opc-foundation-lead) `008_组织规范/005_兄弟仓清单.md`。

| 仓 | 一句话说明 |
|---|---|
| [z-agent](https://github.com/z-opc-foundation/z-agent) | 云端 Agent 平台的库与 starter——ReAct/Plan 实现 + 注册中心 + REST 网关 + 只读控制面 |
| [z-agent-kernel](https://github.com/z-opc-foundation/z-agent-kernel) | Agent 框架基座——消息/工具/记忆/provider/会话 SPI + 轻量默认实现（纯 POJO 无 Spring） |
| [z-arthas](https://github.com/z-opc-foundation/z-arthas) | 纯 z-util 生态的 Java 在线诊断工具（对标 Arthas；原名 arthas，2026-12-24 正名）——attach 运行中 JVM，watch/trace/stack/monitor/tt/jad/dump/redefine/mc/ext；1.5.0 纯反射接入 z-jvm guest VM |
| [z-asset](https://github.com/z-opc-foundation/z-asset) | 企业资产台账——实物设备全生命周期 + 域名/证书/许可到期提醒 |
| [z-beat](https://github.com/z-opc-foundation/z-beat) | 轻量服务端日志采集代理（Z-BEAT）——按 z-observer 帧协议采集上报，配 z-observer / z-olap 消费 |
| [z-biz](https://github.com/z-opc-foundation/z-biz) | 商务外壳域——客户/合同/票据/对账四聚合 |
| [z-boot](https://github.com/z-opc-foundation/z-boot) | Spring Boot Starter 聚合仓 + 版本权威（火车制）——唯一消费入口 z-boot-parent |
| [z-bot](https://github.com/z-opc-foundation/z-bot) | 本地 agent 应用——终端 CLI + HTTP/SSE web 控制台 + 多通道 gateway（飞书/钉钉/webhook） |
| [z-cache](https://github.com/z-opc-foundation/z-cache) | RESP2 协议兼容的分布式内存缓存——Java 8 + Netty，Redis 客户端零修改直连 |
| [z-camuda](https://github.com/z-opc-foundation/z-camuda) | 【已退役·归档】基于 Camunda 的工作流封装层（原 z-wf 改名，与现行 z-wf 无共同历史） |
| [z-chaos](https://github.com/z-opc-foundation/z-chaos) | 纯 z-util 生态的 Java 混沌工程/故障注入工具（对标 ChaosBlade 的 JVM 方法级注入面）——attach 运行中 JVM，不改代码不重启，对指定类/方法注入延迟/异常/返回空值/比例抽样故障，destroy/reset 秒级回滚字节码 |
| [z-cognition](https://github.com/z-opc-foundation/z-cognition) | 业务认知域/认知舱——术语/概念/证据链 + memory/kb/ontology 渐进式模块 |
| [z-community](https://github.com/z-opc-foundation/z-community) | 社区线——技术社区/学习专栏/市场资源（自 z-team-org-community 独立成仓） |
| [z-config](https://github.com/z-opc-foundation/z-config) | 分布式配置中心 + 服务注册中心（类 Nacos）——Netty 长连接推送 + React 控制台 |
| [z-coord](https://github.com/z-opc-foundation/z-coord) | 分布式协调基础层（Raft 共识 + MVCC KV + Lease + Watch + Txn + 选主/锁/服务注册 recipe）——对标 etcd/ZooKeeper 内核，z-opcs/z-rpc 已依赖 |
| [z-crm](https://github.com/z-opc-foundation/z-crm) | 客户关系管理（CRM）——客户/联系人/商机/跟进/线索/合同/回款/任务/工单 9 表 + 总览统计，一个依赖拿到全套 `/api/crm/**` 与 `/z-crm/*` 前端面 |
| [z-ctc](https://github.com/z-opc-foundation/z-ctc) | 4A 中心——认证/授权/账户/审计，多租户 JWT + SSO 跨子域 |
| [z-db](https://github.com/z-opc-foundation/z-db) | 自研 Java 17 嵌入式关系型数据库——SQL/索引/事务/WAL+快照持久化 + JDBC 驱动 |
| [z-depot](https://github.com/z-opc-foundation/z-depot) | 自研制品仓库——Maven/npm/OCI 镜像与通用制品托管，替代外部 Nexus（2026-12-30 建仓并推送骨架） |
| [z-dms](https://github.com/z-opc-foundation/z-dms) | 数据源管控底座——统一登记、统一建池、统一探活、变更统一推送 |
| [z-docdb](https://github.com/z-opc-foundation/z-docdb) | 轻量嵌入式文档数据库（JSON 文档 + 过滤器 + 更新算子 + 二级索引 + 聚合）——存储引擎复用 z-util-kv，零第三方运行时依赖 |
| [z-env](https://github.com/z-opc-foundation/z-env) | 本地中间件与基础设施环境——31 个 docker-compose 场景 + make 一键运维 |
| [z-erp](https://github.com/z-opc-foundation/z-erp) | 进销存（ERP）全栈独立仓——物料/供应商/仓库/库存/采购/销售/退货/调拨/盘点 17 表 + 总览，出入库校验库存走事务回滚（⚠ 2026-11-18 旧 z-erp 迁入 z-biz 更名 z-biz-erp；本仓为 2026-12-19 同名重建新仓，与旧仓无共同历史） |
| [z-etl](https://github.com/z-opc-foundation/z-etl) | ETL 引擎——DataX 式线性作业 + Flink 式 DAG 流管道（键控状态/水位/窗口） |
| [z-ext](https://github.com/z-opc-foundation/z-ext) | Java 扩展点框架——@ExtPoint/@ExtImpl 运行期选实现，五档侵入方式 |
| [z-fms](https://github.com/z-opc-foundation/z-fms) | 新制造财务管理系统（FMS）——总账/凭证/科目/账簿/结账/应收应付/往来/资金/费用/成本/固定资产/工资/预算/发票税务/报表/分析/驾驶舱 16 域 + z-meta 元数据仓，`/api/fms/**` 与 `/z-fms/*` |
| [z-frontend-chart](https://github.com/z-opc-foundation/z-frontend-chart) | 平台共享图表包 @yuku123/z-frontend-chart——自研零依赖 Canvas 2D 引擎（16 类图型）+ ECharts 适配层 + ChartOption 契约（2026-12-19 自 z-frontend-render 隔离；0.3.0 图型大扩展） |
| [z-frontend-common](https://github.com/z-opc-foundation/z-frontend-common) | 全仓共享前端基座——AppLayout/LoginPage 等前端规范的唯一承载 |
| [z-frontend-markdown](https://github.com/z-opc-foundation/z-frontend-markdown) | Markdown 通用共享组件包（npm）——MarkdownLiveEditor/NoteMarkdown/MermaidBlock 单一真源 |
| [z-frontend-render](https://github.com/z-opc-foundation/z-frontend-render) | 平台共享前端渲染引擎——后端 schema 是唯一事实源，报表与低代码共用 |
| [z-graph](https://github.com/z-opc-foundation/z-graph) | 独立图数据库——MVCC 版本链存储 + OpenCypher 子集 + Bolt 风格协议 + React 控制台 |
| [z-gw](https://github.com/z-opc-foundation/z-gw) | 自研高性能 API 网关——Netty 手写运行时，Route/Predicate/Filter 模型可嵌 Spring Boot |
| [z-indexer](https://github.com/z-opc-foundation/z-indexer) | 【已抛弃·不克隆】代码索引服务——仓库注册表 + 定时重建索引 + 符号/调用链查询（CEO 2026-12-16 口径已抛弃，能力归 z-cognition 承接） |
| [z-introduce](https://github.com/z-opc-foundation/z-introduce) | 组织仓库展示站——全仓实测元数据汇总成可搜索静态站点 |
| [z-jvm](https://github.com/z-opc-foundation/z-jvm) | 用 Java 写的迷你 JVM——自研类加载 + 字节码解释器 + 宿主互操作；1.1.0 带 guest 诊断桥（可被 z-arthas attach 观测与热替换） |
| [z-kv](https://github.com/z-opc-foundation/z-kv) | 自研 Java 17 嵌入式有序 KV 引擎——LSM-Tree/WAL/SSTable/Bloom 过滤/快照/写批/分级压缩，零第三方运行时依赖（2026-12-30 建仓并推送；此前本地无 .git） |
| [z-laya](https://github.com/z-opc-foundation/z-laya) | 本地决策模型服务与语料/训练管理台——Jev 兼容的结构化判定（choice/score/noul 带概率），自养语料与模型（2026-12-30 建仓并推送；此前本地无 .git） |
| [z-lc](https://github.com/z-opc-foundation/z-lc) | 低代码平台——DB 驱动通用 CRUD 引擎 + 报表/模型设计框架 |
| [z-llm-agent](https://github.com/z-opc-foundation/z-llm-agent) | CLI Agent 服务化——把本机 CLI agent（CC/Hermes/Qoder 等）暴露成 OpenAI 兼容对话 API |
| [z-llm-gateway](https://github.com/z-opc-foundation/z-llm-gateway) | LLM 网关——OpenAI/Anthropic 双协议面 + 多 vendor 凭据池、限流与 token 记账 |
| [z-llm-msghub](https://github.com/z-opc-foundation/z-llm-msghub) | msgHub 中心消息路由——WebSocket 中心枢纽 + Agent 侧客户端 SDK |
| [z-mcp](https://github.com/z-opc-foundation/z-mcp) | MCP 服务端 + 上游聚合网关——Java 8 手写协议层，Spring Boot 自动装配 |
| [z-meta](https://github.com/z-opc-foundation/z-meta) | 元数据管理平台——租户/应用/接口清单登记 + @BizModel 业务模型采集 |
| [z-mill](https://github.com/z-opc-foundation/z-mill) | 资料磨坊——全格式文档转 Markdown/JSON/纯文本/HTML（对标 MinerU） |
| [z-mist](https://github.com/z-opc-foundation/z-mist) | KMS 分布式密钥/秘密管理平台——集中加密存储 + Netty 协议 + starter 嵌入 |
| [z-mq](https://github.com/z-opc-foundation/z-mq) | 自研分布式消息队列——NameServer+Broker+Store，形状对标 RocketMQ、自有 Netty 协议 |
| [z-msg](https://github.com/z-opc-foundation/z-msg) | 多通道消息 + WebSocket 实时下发基础设施——短信/邮件/站内信/Webhook/IM 平台 |
| [z-observer](https://github.com/z-opc-foundation/z-observer) | 可观测性域——指标/日志/链路 + 告警引擎 |
| [z-olap](https://github.com/z-opc-foundation/z-olap) | 自研 Java 17 嵌入式列式分析与日志数仓——时间分区/WAL/列式压缩段 + SQL 分析查询 + 保留与压缩 |
| [z-opc](https://github.com/z-opc-foundation/z-opc) | 一人公司统一后端+统一前端——单 JVM all-in-one 承载协作/Agent/RPA/交易/资产等业务域与自研中间件 |
| [z-opc-foundation-lead](https://github.com/z-opc-foundation/z-opc-foundation-lead) | 组织治理大脑——事实表、强制规范、跨仓工具集、新机器恢复钥匙（本清单权威持有处） |
| [z-opcs](https://github.com/z-opc-foundation/z-opcs) | 任务撮合/服务市场——用户付费发布诉求，持有者接单完成，金额自动瓜分 |
| [z-ops](https://github.com/z-opc-foundation/z-ops) | 个人公司运维平台——部署单元/镜像构建/WebShell/K8s 巡检 + Ops Agent 执行器 |
| [z-oss](https://github.com/z-opc-foundation/z-oss) | 对象存储服务——自持 local 后端 + aliyun/s3 对接层，starter 注入 OssTemplate |
| [z-product](https://github.com/z-opc-foundation/z-product) | 产品设计信息汇总仓（开发域 PM 工件） |
| [z-qa](https://github.com/z-opc-foundation/z-qa) | 步骤式 API 链路测试平台——用例/计划/执行/报告/质量看板（对标 TestRail·MeterSphere） |
| [z-rpc](https://github.com/z-opc-foundation/z-rpc) | Java 8 + Netty RPC 框架——微内核 + SPI 插件化，形状参照 Dubbo/gRPC |
| [z-rtc](https://github.com/z-opc-foundation/z-rtc) | 生产级实时音视频基础层（WebRTC 信令 + SDP/ICE 协商 + SFU 房间转发 + 媒体轨道模型）——对标 LiveKit/Janus 传输面，JDK 17 + Netty，与 z-voice-demo（ASR/TTS 对话）分工不重叠 |
| [z-schedule](https://github.com/z-opc-foundation/z-schedule) | 分布式任务调度中枢（对标 XXL-Job）——选主 + 时间环排期，starter 嵌入宿主 **（本仓）** |
| [z-script](https://github.com/z-opc-foundation/z-script) | 多 DSL 脚本平台 + Mock 平台——沙箱执行/版本灰度/可注册 MCP Tool，starter 内嵌 |
| [z-search](https://github.com/z-opc-foundation/z-search) | 自研 Java 17 全文检索与分析引擎——ES 风格 REST API + 控制台 |
| [z-security](https://github.com/z-opc-foundation/z-security) | 安全线缝合层（原名 z-biz-security，2026-12-15 正名）——场景化策略注册 + 四段流水线缝合与拦截判定 |
| [z-security-audit](https://github.com/z-opc-foundation/z-security-audit) | 审计与合规留痕（数据安全线留痕段）——事件模型 + 哈希链 + 事件出口 SPI + 留存期策略（原 z-audit，2026-12-21 核实 org 内已更名） |
| [z-security-baseline](https://github.com/z-opc-foundation/z-security-baseline) | 终端基线合规引擎（终端安全线预防面）——规则库 + 只读探针 + 判定 + 评分 + 报告 + CLI |
| [z-security-cloud](https://github.com/z-opc-foundation/z-security-cloud) | 云安全态势与权限治理工作台（安全线云原生面）——CSPM 配置检查 + CIEM 权限治理 + 暴露路径 |
| [z-security-compliance](https://github.com/z-opc-foundation/z-security-compliance) | 安全合规与治理工作台（安全线编排系统）——等保2.0/ISO27001 控制项 → 跨仓证据 → 四态评估 + 差距分析 |
| [z-security-detect](https://github.com/z-opc-foundation/z-security-detect) | 端点检测引擎（终端安全线判别面）——规则库 + 条件求值 + 窗口阈值 + 告警抑制 |
| [z-security-forensics](https://github.com/z-opc-foundation/z-security-forensics) | 终端取证引擎（终端安全线复盘面）——证据链 + 时间线 + 可核验取证包 |
| [z-security-llm](https://github.com/z-opc-foundation/z-security-llm) | LLM 应用安全守卫与评测工作台（安全线 AI 攻击面）——四点位护栏 + 工具分级策略 + 红队评测 |
| [z-security-mask](https://github.com/z-opc-foundation/z-security-mask) | 脱敏与遮蔽引擎（数据安全线脱敏段）——按敏感命中位置遮蔽，策略即数据（原 z-mask，2026-12-21 核实已更名） |
| [z-security-network](https://github.com/z-opc-foundation/z-security-network) | 网络安全策略审计台（安全线网络面）——规则表审计 + 遮蔽/冗余 + 推断暴露面 + 分段合规 |
| [z-security-redteam](https://github.com/z-opc-foundation/z-security-redteam) | 紫队与检测覆盖度工作台（安全线红队侧）——威胁画像 + 假设 + 覆盖度 + 检测工程待办 |
| [z-security-response](https://github.com/z-opc-foundation/z-security-response) | 响应处置引擎（终端安全线动手面）——剧本 + 审批闸 + 执行器 + 回滚 |
| [z-security-secret](https://github.com/z-opc-foundation/z-security-secret) | 凭据泄露检测台（安全线 secret 扫描面）——规则 + 掩码指纹 + 白名单 + 准入闸（不存原文不验活） |
| [z-security-sense](https://github.com/z-opc-foundation/z-security-sense) | 敏感识别与分类分级引擎（数据安全线底座）——规则目录 + 可插拔识别器 + 分类分级（原 z-sense，2026-12-21 核实已更名） |
| [z-security-supplychain](https://github.com/z-opc-foundation/z-security-supplychain) | 软件供应链安全与准入工作台（安全线供应链面）——SBOM + 依赖漏洞 + 许可证 + 制品验签 + 准入闸 |
| [z-security-telemetry](https://github.com/z-opc-foundation/z-security-telemetry) | 终端采集与遥测引擎（终端安全线事实来源）——事件模型 + 5 类探测器 + 编排 + 去重 + NDJSON 导出 |
| [z-security-threatintel](https://github.com/z-opc-foundation/z-security-threatintel) | 威胁情报与狩猎工作台（终端安全线情报面）——IOC 库 + 导入校验 + 指标比对 + 狩猎 |
| [z-security-threatmodel](https://github.com/z-opc-foundation/z-security-threatmodel) | 威胁建模与风险评估工作台（安全线设计期）——DFD + STRIDE + 攻击树 + DREAD + 覆盖矩阵 |
| [z-security-vuln](https://github.com/z-opc-foundation/z-security-vuln) | 脆弱性管理工作台（安全线处置闭环）——漏洞/资产目录 + 状态机 + SLA + 例外到期 + 逾期复测 |
| [z-security-watermark](https://github.com/z-opc-foundation/z-security-watermark) | 水印引擎（数据安全线水印段）——显式文字/图片隐写/盲水印，三种技术成对「打+验」（原 z-watermark，2026-12-21 核实已更名） |
| [z-skill](https://github.com/z-opc-foundation/z-skill) | Skill 平台聚合器——归一化各家 Skill 形状，再按各家 API 形状发回 |
| [z-surl](https://github.com/z-opc-foundation/z-surl) | 短网址服务——短码生成/解析/命中统计，starter 一行集成 |
| [z-task](https://github.com/z-opc-foundation/z-task) | 任务协作平台——项目空间/看板/任务卡片（看板范式，对标 Trello·Teambition） |
| [z-team](https://github.com/z-opc-foundation/z-team) | 数字员工协同域——全栈独立仓，自 z-opc 毕业 |
| [z-trade](https://github.com/z-opc-foundation/z-trade) | 交易域独立仓——自 z-opc reactor 迁出 |
| [z-training](https://github.com/z-opc-foundation/z-training) | 培训线——课程/路径/考试/素材/视频/积分（自 z-team-org-learning 独立成仓并更名 training） |
| [z-tsdb](https://github.com/z-opc-foundation/z-tsdb) | 自研 Java 17 嵌入式时序数据库——标签索引/时间分区/WAL/列式压缩段 + 降采样聚合 |
| [z-util](https://github.com/z-opc-foundation/z-util) | 底层 Java 工具库——89 个模块 POM，Java 8/17 口径，按需引用按需升级 |
| [z-vector](https://github.com/z-opc-foundation/z-vector) | 自研 Java 向量数据库——嵌入式+可独立部署，ANN+Payload 过滤，兼容 Qdrant REST |
| [z-voice-demo](https://github.com/z-opc-foundation/z-voice-demo) | 语音链路 demo——流式识别→kernel LLM→流式 TTS→可打断 的契约验证实现 |
| [z-webide](https://github.com/z-opc-foundation/z-webide) | 企业级 WebIDE 后端——Git 仓/共享目录秒变 code-server 实例，全生命周期管理 |
| [z-wf](https://github.com/z-opc-foundation/z-wf) | 自研流程引擎——不依赖 Camunda/Flowable，定义层与运行时全自研 |
