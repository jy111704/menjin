package com.campus.vehicle.controller;

import com.campus.vehicle.common.BizException;
import com.campus.vehicle.common.R;
import com.campus.vehicle.security.RequireRole;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 远程摄像头：手机页面持续推帧，门岗核验页按门岗读取最新一帧做车牌识别。
 * 只保存在内存中，不落盘，超过 12 秒没有新帧视为离线。
 */
@RestController
@RequestMapping("/api/camera")
@RequireRole({"ADMIN", "GUARD"})
public class RemoteCameraController {

    private static final long STALE_MILLIS = 12_000L;
    private static final long KEEP_MILLIS = 60_000L;
    private static final long MAX_BYTES = 8L * 1024 * 1024;

    private final Map<Long, Frame> frames = new ConcurrentHashMap<>();

    /** 手机端推流：上传当前抓拍帧 */
    @PostMapping(value = "/{gateId}/frame", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public R<Map<String, Object>> push(@PathVariable Long gateId, @RequestPart("file") MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BizException("画面数据为空");
        }
        if (file.getSize() > MAX_BYTES) {
            throw new BizException("画面过大，请降低分辨率后重试");
        }
        String contentType = file.getContentType();
        if (contentType == null || !contentType.toLowerCase().startsWith("image/")) {
            throw new BizException("仅支持图片画面");
        }
        long now = System.currentTimeMillis();
        try {
            frames.put(gateId, new Frame(file.getBytes(), contentType, now));
        } catch (IOException e) {
            throw new BizException("读取画面失败，请重试");
        }
        frames.entrySet().removeIf(e -> !e.getKey().equals(gateId) && now - e.getValue().at > KEEP_MILLIS);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("receivedAt", now);
        return R.ok(data);
    }

    /** 门岗核验页读取最新一帧 */
    @GetMapping("/{gateId}/frame")
    public ResponseEntity<byte[]> latest(@PathVariable Long gateId) {
        Frame frame = frames.get(gateId);
        if (frame == null || System.currentTimeMillis() - frame.at > STALE_MILLIS) {
            return ResponseEntity.status(404)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("{\"code\":404,\"msg\":\"远程摄像头暂无画面\"}".getBytes(StandardCharsets.UTF_8));
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(frame.contentType))
                .cacheControl(CacheControl.noStore())
                .header("X-Frame-Time", String.valueOf(frame.at))
                .body(frame.data);
    }

    /** 摄像头在线状态 */
    @GetMapping("/{gateId}/status")
    public R<Map<String, Object>> status(@PathVariable Long gateId) {
        Frame frame = frames.get(gateId);
        long now = System.currentTimeMillis();
        boolean online = frame != null && now - frame.at <= STALE_MILLIS;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("online", online);
        data.put("lastFrameAt", frame == null ? 0L : frame.at);
        data.put("ageMs", frame == null ? -1L : now - frame.at);
        return R.ok(data);
    }

    private record Frame(byte[] data, String contentType, long at) {
    }
}
