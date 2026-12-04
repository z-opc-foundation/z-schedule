package com.zifang.z.schedule.web.adminbypass;

import com.zifang.util.core.meta.Result;
import com.zifang.z.meta.api.annotation.BizApi;
import com.zifang.z.meta.api.annotation.BizField;
import com.zifang.z.meta.api.annotation.BizParam;
import com.zifang.z.schedule.core.model.JobInfo;
import com.zifang.z.schedule.core.model.ReturnT;
import com.zifang.z.schedule.web.service.JobInfoService;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 调度中心控制台旁路，挂在 {@code /api/schedule-admin/**}。
 *
 * <p><b>为什么需要它</b>：{@code ZScheduleAutoConfiguration} 虽然被主启动类 {@code @Import}，
 * 但 z-schedule-spring-boot-starter 自带的 7 个 Controller（含 {@code JobInfoController}）
 * 在 {@code ZOpcAllInOneStarter} 的 {@code ComponentScan.excludeFilters} 里被排除
 * （bean 名与主仓其他 Controller 冲突），所以 {@code /api/schedule/jobinfo/**} 在宿主里不存在。
 * 这里按同一条「同 JVM 直注服务 + 平台 SSO」的路子补一个窄面，只服务 RPA 工作台的触发器页。</p>
 *
 * <p><b>只有一种任务</b>：执行器固定为 {@code scriptJobHandler}，{@code scriptCode} 填在
 * {@code executor_param}。RPA 皮的「触发器」就是「按 cron 跑某个脚本」，不开放任意 handler。</p>
 */
@RestController
@RequestMapping("/api/schedule-admin")
public class ScheduleAdminController {

    /** 固定执行器：见 {@link ScriptJobHandler}。 */
    private static final String SCRIPT_HANDLER = "scriptJobHandler";

    @Resource
    private JobInfoService jobInfoService;

    @GetMapping("/jobs")
    @BizApi(summary = "jobs", description = "", tags = { "z-opc" })
    public Result<List<Map<String, Object>>> jobs() {
        List<JobInfo> rows = jobInfoService.getAll();
        List<Map<String, Object>> out = new ArrayList<>();
        for (JobInfo j : rows) {
            if (!SCRIPT_HANDLER.equals(j.getExecutorHandler())) {
                continue;
            }
            out.add(project(j));
        }
        return Result.success(out);
    }

    @PostMapping("/jobs")
    @BizApi(summary = "add", description = "", tags = { "z-opc" })
    public Result<String> add(@RequestBody @BizParam(name = "body", type = BizField.FieldType.JSON, description = "", position = BizParam.Position.BODY) Map<String, Object> body) {
        String description = text(body.get("job_desc"));
        String cron = text(body.get("job_cron"));
        String scriptCode = text(body.get("script_code"));
        if (description == null) {
            return Result.fail("任务描述不能为空");
        }
        if (scriptCode == null) {
            return Result.fail("script_code 不能为空");
        }
        JobInfo job = new JobInfo();
        job.setJobGroup(intOf(body.get("job_group"), 0));
        job.setJobDesc(description);
        job.setJobCron(cron);
        job.setAuthor(text(body.get("author")));
        job.setExecutorHandler(SCRIPT_HANDLER);
        job.setExecutorParam(scriptCode);
        job.setExecutorRouteStrategy("FIRST");
        job.setExecutorBlockStrategy("SERIAL_EXECUTION");
        ReturnT<String> ret = jobInfoService.add(job);
        if (!ret.isSuccess()) {
            return Result.fail(ret.getMsg());
        }
        // add 恒落 stopped 态；触发器页创建后直接生效，所以紧接着 start。
        int id = Integer.parseInt(ret.getContent());
        ReturnT<String> started = jobInfoService.start(id);
        return started.isSuccess()
                ? Result.success(String.valueOf(id))
                : Result.fail("任务已创建但启动失败: " + started.getMsg());
    }

    @PostMapping("/jobs/{id}/start")
    @BizApi(summary = "start", description = "", tags = { "z-opc" })
    public Result<String> start(@PathVariable @BizParam(name = "id", type = BizField.FieldType.INTEGER, description = "", position = BizParam.Position.PATH) int id) {
        return toResult(jobInfoService.start(id));
    }

    @PostMapping("/jobs/{id}/stop")
    @BizApi(summary = "stop", description = "", tags = { "z-opc" })
    public Result<String> stop(@PathVariable @BizParam(name = "id", type = BizField.FieldType.INTEGER, description = "", position = BizParam.Position.PATH) int id) {
        return toResult(jobInfoService.stop(id));
    }

    @PostMapping("/jobs/{id}/trigger")
    @BizApi(summary = "trigger", description = "", tags = { "z-opc" })
    public Result<String> trigger(@PathVariable @BizParam(name = "id", type = BizField.FieldType.INTEGER, description = "", position = BizParam.Position.PATH) int id) {
        return toResult(jobInfoService.trigger(id));
    }

    @DeleteMapping("/jobs/{id}")
    @BizApi(summary = "delete", description = "", tags = { "z-opc" })
    public Result<String> delete(@PathVariable @BizParam(name = "id", type = BizField.FieldType.INTEGER, description = "", position = BizParam.Position.PATH) int id) {
        return toResult(jobInfoService.delete(id));
    }

    private Result<String> toResult(ReturnT<String> ret) {
        return ret.isSuccess() ? Result.success(ret.getMsg()) : Result.fail(ret.getMsg());
    }

    private Map<String, Object> project(JobInfo j) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", j.getId());
        m.put("job_group", j.getJobGroup());
        m.put("job_desc", j.getJobDesc());
        m.put("job_cron", j.getJobCron());
        m.put("script_code", j.getExecutorParam());
        m.put("trigger_status", j.getTriggerStatus());
        m.put("trigger_last_time", j.getTriggerLastTime());
        m.put("trigger_next_time", j.getTriggerNextTime());
        m.put("author", j.getAuthor());
        m.put("update_time", j.getUpdateTime());
        return m;
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }

    private static int intOf(Object value, int fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}



