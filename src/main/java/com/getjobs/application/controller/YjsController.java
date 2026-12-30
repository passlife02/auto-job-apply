package com.getjobs.application.controller;

import com.getjobs.application.entity.YjsConfigEntity;
import com.getjobs.application.service.CookieService;
import com.getjobs.application.service.YjsService;
import com.getjobs.worker.manager.PlaywrightManager;
import com.getjobs.worker.service.YjsJobService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** 应届生求职网控制器：配置/登录状态/任务管理/统计 */
@Slf4j
@RestController
@RequestMapping("/api/yjs")
@CrossOrigin(origins = "*")
public class YjsController {

    @Autowired
    private YjsService yjsService;

    @Autowired
    private PlaywrightManager playwrightManager;

    @Autowired
    private YjsJobService yjsJobService;

    @Autowired
    private CookieService cookieService;

    @GetMapping("/config")
    public Map<String, Object> getAllConfig() {
        Map<String, Object> result = new HashMap<>();
        YjsConfigEntity config = yjsService.getFirstConfig();
        if (config == null) config = new YjsConfigEntity();
        result.put("config", config);
        Map<String, Object> options = new HashMap<>();
        options.put("city", toOptions(yjsService.getCityOptions()));
        options.put("degree", toOptions(yjsService.getDegreeOptions()));
        options.put("jobterm", toOptions(yjsService.getJobtermOptions()));
        options.put("workYear", toOptions(yjsService.getWorkYearOptions()));
        options.put("salary", toOptions(yjsService.getSalaryOptions()));
        options.put("cotype", toOptions(yjsService.getCotypeOptions()));
        options.put("cosize", toOptions(yjsService.getCosizeOptions()));
        result.put("options", options);
        return result;
    }

    private static List<Map<String, String>> toOptions(Map<String, String> src) {
        List<Map<String, String>> list = new java.util.ArrayList<>();
        src.forEach((name, code) -> {
            Map<String, String> m = new HashMap<>();
            m.put("name", name);
            m.put("code", code == null ? "" : code);
            list.add(m);
        });
        return list;
    }

    @PutMapping("/config")
    public YjsConfigEntity updateConfig(@RequestBody YjsConfigEntity config) {
        return yjsService.updateConfig(config);
    }

    @GetMapping("/login-status")
    public ResponseEntity<Map<String, Object>> checkLoginStatus() {
        Map<String, Object> response = new HashMap<>();
        try {
            boolean isLoggedIn = playwrightManager.isLoggedIn("yjs");
            response.put("success", true);
            response.put("isLoggedIn", isLoggedIn);
            response.put("message", isLoggedIn ? "已登录" : "未登录");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("检查应届生登录状态失败", e);
            response.put("success", false);
            response.put("message", "检查登录状态失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> triggerLogin() {
        Map<String, Object> response = new HashMap<>();
        try {
            playwrightManager.triggerYjsLogin();
            response.put("success", true);
            response.put("message", "已打开应届生登录入口，请在浏览器登录");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("触发应届生登录失败", e);
            response.put("success", false);
            response.put("message", "触发登录失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping("/save-cookie")
    public ResponseEntity<Map<String, Object>> saveCookie() {
        Map<String, Object> response = new HashMap<>();
        try {
            playwrightManager.saveYjsCookiesToDb("manual save");
            response.put("success", true);
            response.put("message", "已主动保存应届生Cookie到数据库");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            response.put("success", false);
            response.put("message", "保存应届生Cookie失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logoutYjs() {
        Map<String, Object> response = new HashMap<>();
        try {
            playwrightManager.setLoginStatus("yjs", false);
            cookieService.clearCookieByPlatform("yjs", "manual logout");
            try {
                playwrightManager.clearYjsCookies();
            } catch (Exception e) {
                log.warn("清理应届生上下文Cookie时发生异常，但不影响退出流程: {}", e.getMessage());
            }
            response.put("success", true);
            response.put("message", "应届生求职网已退出登录");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("退出登录失败", e);
            response.put("success", false);
            response.put("message", "退出登录失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        return yjsService.getStats();
    }

    @GetMapping("/list")
    public Map<String, Object> list(@RequestParam(value = "page", required = false, defaultValue = "1") Integer page,
                                    @RequestParam(value = "size", required = false, defaultValue = "20") Integer size) {
        Map<String, Object> out = new HashMap<>();
        out.put("list", yjsService.getJobList(page, size));
        out.put("total", yjsService.getStats().get("totalCount"));
        out.put("page", page);
        out.put("size", size);
        return out;
    }

    @PostMapping("/start")
    public ResponseEntity<Map<String, Object>> startJob() {
        Map<String, Object> response = new HashMap<>();
        try {
            if (!playwrightManager.isLoggedIn("yjs")) {
                response.put("success", false);
                response.put("message", "请先登录应届生求职网");
                response.put("status", "not_logged_in");
                return ResponseEntity.badRequest().body(response);
            }
            if (yjsJobService.isRunning()) {
                response.put("success", false);
                response.put("message", "应届生任务已在运行中，请等待当前任务完成");
                response.put("status", "running");
                return ResponseEntity.badRequest().body(response);
            }
            CompletableFuture.runAsync(() -> yjsJobService.executeDelivery(progressMessage ->
                    log.info("[{}] {}", progressMessage.getPlatform(), progressMessage.getMessage())));
            response.put("success", true);
            response.put("message", "应届生任务启动成功");
            response.put("status", "started");
            log.info("通过API启动应届生求职网任务成功");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("启动应届生任务失败", e);
            response.put("success", false);
            response.put("message", "启动应届生任务失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stopJob() {
        Map<String, Object> response = new HashMap<>();
        try {
            if (!yjsJobService.isRunning()) {
                response.put("success", false);
                response.put("message", "没有正在运行的应届生任务");
                return ResponseEntity.badRequest().body(response);
            }
            yjsJobService.stopDelivery();
            response.put("success", true);
            response.put("message", "应届生任务停止请求已发送");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("停止应届生任务失败", e);
            response.put("success", false);
            response.put("message", "停止应届生任务失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status() {
        Map<String, Object> response = new HashMap<>();
        try {
            Map<String, Object> status = yjsJobService.getStatus();
            response.put("success", true);
            response.putAll(status);
            response.put("timestamp", System.currentTimeMillis());
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            response.put("success", false);
            response.put("message", "获取状态失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        Map<String, Object> response = new HashMap<>();
        response.put("success", true);
        response.put("service", "YjsController");
        response.put("status", "healthy");
        response.put("timestamp", System.currentTimeMillis());
        return ResponseEntity.ok(response);
    }
}
