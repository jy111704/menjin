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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 远程摄像头：手机页面持续推帧，门岗核验页按门岗读取最新帧做车牌识别。
 * 只保存在内存中，不落盘，超过 12 秒没有新帧视为离线。
 * 核验页支持 after 长轮询：有新帧立即返回，减少预览和识别延迟。
 */
@RestController
@RequestMapping("/api/camera")
@RequireRole({"ADMIN", "GUARD"})
public class RemoteCameraController {

    private static final long STALE_MILLIS = 12_000L;
    private static final long KEEP_MILLIS = 60_000L;
    private static final long MAX_BYTES = 8L * 1024 * 1024;
    private static final long LONG_POLL_MILLIS = 8_000L;

    private final Map<Long, Frame> frames = new ConcurrentHashMap<>();
    private final Map<Long, List<DeferredResult<ResponseEntity<byte[]>>>> waiters = new ConcurrentHashMap<>();

    /** 手机端推流（multipart 兼容旧页面） */
    @PostMapping(value = "/{gateId}/frame", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public R<Map<String, Object>> push(@PathVariable Long gateId, @RequestPart("file") MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BizException("画面数据为空");
        }
        if (file.getSize() > MAX_BYTES) {
            throw new BizException("画面过大，请降低分辨率后重试");
        }
        try {
            return store(gateId, file.getBytes(), file.getContentType());
        } catch (IOException e) {
            throw new BizException("读取画面失败，请重试");
        }
    }

    /** 手机端推流（原始 JPEG，减少表单开销，速度更快） */
    @PostMapping(value = "/{gateId}/frame", consumes = "image/*")
    public R<Map<String, Object>> pushRaw(@PathVariable Long gateId,
                                          @RequestHeader(value = "Content-Type", required = false) String contentType,
                                          @RequestBody byte[] data) {
        if (data == null || data.length == 0) {
            throw new BizException("画面数据为空");
        }
        if (data.length > MAX_BYTES) {
            throw new BizException("画面过大，请降低分辨率后重试");
        }
        return store(gateId, data, contentType);
    }

    /** 门岗核验页立即读取最新一帧（兼容旧调用） */
    @GetMapping(value = "/{gateId}/frame", params = "!after")
    public ResponseEntity<byte[]> latest(@PathVariable Long gateId) {
        Frame frame = frames.get(gateId);
        if (frame == null || System.currentTimeMillis() - frame.at > STALE_MILLIS) {
            return ResponseEntity.status(404)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("{\"code\":404,\"msg\":\"远程摄像头暂无画面\"}".getBytes(StandardCharsets.UTF_8));
        }
        return frameResponse(frame);
    }

    /** 门岗核验页长轮询：有比 after 更新的画面立即返回，超时返回 204 */
    @GetMapping(value = "/{gateId}/frame", params = "after")
    public DeferredResult<ResponseEntity<byte[]>> awaitFrame(@PathVariable Long gateId,
                                                             @RequestParam long after) {
        Frame frame = frames.get(gateId);
        if (frame != null && frame.at > after) {
            DeferredResult<ResponseEntity<byte[]>> done = new DeferredResult<>();
            done.setResult(frameResponse(frame));
            return done;
        }
        DeferredResult<ResponseEntity<byte[]>> deferred = new DeferredResult<>(
                LONG_POLL_MILLIS, ResponseEntity.noContent().build());
        List<DeferredResult<ResponseEntity<byte[]>>> list =
                waiters.computeIfAbsent(gateId, k -> new CopyOnWriteArrayList<>());
        list.add(deferred);
        deferred.onTimeout(() -> list.remove(deferred));
        deferred.onCompletion(() -> list.remove(deferred));
        Frame latest = frames.get(gateId);
        if (latest != null && latest.at > after && !deferred.isSetOrExpired() && list.remove(deferred)) {
            deferred.setResult(frameResponse(latest));
        }
        return deferred;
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

    private R<Map<String, Object>> store(Long gateId, byte[] data, String contentType) {
        if (contentType == null || !contentType.toLowerCase().startsWith("image/")) {
            throw new BizException("仅支持图片画面");
        }
        long now = System.currentTimeMillis();
        Frame frame = new Frame(data, contentType, now);
        frames.put(gateId, frame);
        frames.entrySet().removeIf(e -> !e.getKey().equals(gateId) && now - e.getValue().at > KEEP_MILLIS);
        wakeWaiters(gateId, frame);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("receivedAt", now);
        return R.ok(result);
    }

    private void wakeWaiters(Long gateId, Frame frame) {
        List<DeferredResult<ResponseEntity<byte[]>>> list = waiters.get(gateId);
        if (list == null || list.isEmpty()) {
            return;
        }
        ResponseEntity<byte[]> response = frameResponse(frame);
        for (DeferredResult<ResponseEntity<byte[]>> deferred : new ArrayList<>(list)) {
            if (list.remove(deferred) && !deferred.isSetOrExpired()) {
                deferred.setResult(response);
            }
        }
    }

    private ResponseEntity<byte[]> frameResponse(Frame frame) {
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(frame.contentType))
                .cacheControl(CacheControl.noStore())
                .header("X-Frame-Time", String.valueOf(frame.at))
                .body(frame.data);
    }

    private record Frame(byte[] data, String contentType, long at) {
    }
}
