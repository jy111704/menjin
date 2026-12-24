package com.campus.vehicle.controller;

import com.campus.vehicle.common.R;
import com.campus.vehicle.dto.VisitorApplyRequest;
import com.campus.vehicle.entity.VisitorApply;
import com.campus.vehicle.service.ConfigService;
import com.campus.vehicle.service.SmsCodeService;
import com.campus.vehicle.service.VisitorApplyService;
import com.campus.vehicle.util.IpUtil;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 访客自助端：无需登录，凭申请单号 + 手机号查询
 */
@RestController
@RequestMapping("/api/public")
@RequiredArgsConstructor
public class PublicController {

    private final VisitorApplyService applyService;
    private final ConfigService configService;
    private final SmsCodeService smsCodeService;

    @GetMapping("/health")
    public R<String> health() {
        return R.ok("ok");
    }

    /** 申请须知：由后台参数实时驱动，前端表单据此做出提示与校验 */
    @GetMapping("/notice")
    public R<Map<String, Object>> notice() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("autoAudit", configService.getBool("audit.auto.enable", true));
        data.put("advanceDays", configService.getInt("audit.advance.days", 7));
        data.put("maxValidHours", configService.getInt("pass.max.valid.hours", 24));
        data.put("advanceMinutes", configService.getInt("pass.advance.minutes", 120));
        data.put("worktimeStart", configService.get("audit.worktime.start", "06:00"));
        data.put("worktimeEnd", configService.get("audit.worktime.end", "23:00"));
        data.put("today", LocalDate.now().toString());
        return R.ok(data);
    }

    @PostMapping("/sms/send")
    public R<Map<String, Object>> sendSms(@RequestBody Map<String, String> body) {
        return R.ok(smsCodeService.send(body == null ? null : body.get("phone")));
    }

    @PostMapping("/apply")
    public R<VisitorApply> apply(@Valid @RequestBody VisitorApplyRequest request, HttpServletRequest servletRequest) {
        return R.ok(applyService.submit(request, IpUtil.of(servletRequest)));
    }

    @GetMapping("/apply/{applyNo}")
    public R<VisitorApply> query(@PathVariable String applyNo, @RequestParam String phone) {
        return R.ok(applyService.query(applyNo, phone));
    }

    @PostMapping("/apply/{applyNo}/cancel")
    public R<VisitorApply> cancel(@PathVariable String applyNo, @RequestParam String phone) {
        return R.ok(applyService.cancel(applyNo, phone, false));
    }
}
