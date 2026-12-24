package com.campus.vehicle.service;

import com.campus.vehicle.common.BizException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 短信验证码：演示模式直接在接口返回验证码，不发真实短信。
 * 5 分钟有效、同一手机号 60 秒内只能发送一次、连续输错 5 次作废。
 */
@Slf4j
@Service
public class SmsCodeService {

    private static final long TTL_MILLIS = 5 * 60_000L;
    private static final long COOLDOWN_MILLIS = 60_000L;
    private static final int MAX_ATTEMPTS = 5;
    private static final String PHONE_REGEX = "^1[3-9]\\d{9}$";

    /** 演示模式：mock 时接口回传 demoCode；后续接真实短信只需替换发送实现 */
    @Value("${campus.sms.provider:mock}")
    private String provider;

    private final Map<String, CodeEntry> codes = new ConcurrentHashMap<>();
    private final Map<String, Long> sentAt = new ConcurrentHashMap<>();

    public Map<String, Object> send(String rawPhone) {
        String phone = rawPhone == null ? "" : rawPhone.trim();
        if (!phone.matches(PHONE_REGEX)) {
            throw new BizException("手机号格式不正确");
        }
        long now = System.currentTimeMillis();
        Long last = sentAt.get(phone);
        if (last != null && now - last < COOLDOWN_MILLIS) {
            long wait = (COOLDOWN_MILLIS - (now - last) + 999) / 1000;
            throw new BizException("验证码发送过于频繁，请 " + wait + " 秒后再试");
        }

        String code = String.format("%06d", ThreadLocalRandom.current().nextInt(1_000_000));
        codes.put(phone, new CodeEntry(code, now + TTL_MILLIS));
        sentAt.put(phone, now);
        cleanExpired(now);

        boolean mock = !"tencent".equalsIgnoreCase(provider);
        if (!mock) {
            // 预留真实短信通道，未配置时仍按演示模式处理，保证流程可用
            mock = true;
        }

        log.info("短信验证码已生成 phone={}****{} provider={} ttlSeconds={}",
                phone.substring(0, 3), phone.substring(7), provider, TTL_MILLIS / 1000);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("expiresIn", TTL_MILLIS / 1000);
        result.put("cooldown", COOLDOWN_MILLIS / 1000);
        result.put("demo", mock);
        if (mock) {
            result.put("demoCode", code);
        }
        return result;
    }

    public void verifyAndConsume(String rawPhone, String rawCode) {
        String phone = rawPhone == null ? "" : rawPhone.trim();
        String code = rawCode == null ? "" : rawCode.trim();
        if (!phone.matches(PHONE_REGEX)) {
            throw new BizException("手机号格式不正确");
        }
        if (!code.matches("^\\d{6}$")) {
            throw new BizException("请输入 6 位短信验证码");
        }
        CodeEntry entry = codes.get(phone);
        long now = System.currentTimeMillis();
        if (entry == null) {
            throw new BizException("请先获取短信验证码");
        }
        synchronized (entry) {
            if (now > entry.expiresAt) {
                codes.remove(phone, entry);
                throw new BizException("验证码已过期，请重新获取");
            }
            if (!entry.code.equals(code)) {
                entry.attempts++;
                if (entry.attempts >= MAX_ATTEMPTS) {
                    codes.remove(phone, entry);
                    throw new BizException("验证码错误次数过多，请重新获取");
                }
                throw new BizException("验证码错误");
            }
            codes.remove(phone, entry);
        }
    }

    private void cleanExpired(long now) {
        codes.entrySet().removeIf(e -> now > e.getValue().expiresAt);
        sentAt.entrySet().removeIf(e -> now - e.getValue() > COOLDOWN_MILLIS * 2);
    }

    private static final class CodeEntry {
        private final String code;
        private final long expiresAt;
        private int attempts;

        private CodeEntry(String code, long expiresAt) {
            this.code = code;
            this.expiresAt = expiresAt;
        }
    }
}
