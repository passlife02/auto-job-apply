package com.getjobs.application.controller;

import com.getjobs.application.entity.YupaoConfigEntity;
import com.getjobs.application.service.CookieService;
import com.getjobs.application.service.YupaoService;
import com.getjobs.worker.manager.PlaywrightManager;
import com.getjobs.worker.service.YupaoJobService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** 鱼泡直聘控制器：配置/登录状态/任务管理/统计 */
@Slf4j
@RestController
@RequestMapping("/api/yupao")
@CrossOrigin(origins = "*")
public class YupaoController {

    @Autowired
    private YupaoService yupaoService;

    @Autowired
    private PlaywrightManager playwrightManager;

    @Autowired
    private YupaoJobService yupaoJobService;

    @Autowired
    private CookieService cookieService;

    @GetMapping("/config")
    public Map<String, Object> getAllConfig() {
        Map<String, Object> result = new HashMap<>();
        YupaoConfigEntity config = yupaoService.getFirstConfig();
        if (config == null) config = new YupaoConfigEntity();

        List<Map<String, String>> cityOptions = new ArrayList<>();
        yupaoService.getCityOptions().forEach((name, code) -> {
            Map<String, String> m = new HashMap<>();
            m.put("name", name);
            m.put("code", code);
            cityOptions.add(m);
        });
        Map<String, List<Map<String, String>>> options = new HashMap<>();
        options.put("city", cityOptions);
        List<Map<String, String>> salaryOptions = new ArrayList<>();
        yupaoService.getSalaryOptions().forEach((name, code) -> {
            Map<String, String> m = new HashMap<>();
            m.put("name", name);
            m.put("code", code);
            salaryOptions.add(m);
        });
        options.put("salary", salaryOptions);
        result.put("config", config);
        result.put("options", options);
        return result;
    }

    @PutMapping("/config")
    public YupaoConfigEntity updateConfig(@RequestBody YupaoConfigEntity config) {
        return yupaoService.updateConfig(config);
    }

    @GetMapping("/config/options/city")
    public List<Map<String, String>> getCityOptions() {
        List<Map<String, String>> cityOptions = new ArrayList<>();
        yupaoService.getCityOptions().forEach((name, code) -> {
            Map<String, String> m = new HashMap<>();
            m.put("name", name);
            m.put("code", code);
            cityOptions.add(m);
        });
        return cityOptions;
    }

    @GetMapping("/login-status")
    public ResponseEntity<Map<String, Object>> checkLoginStatus() {
        Map<String, Object> response = new HashMap<>();
        try {
            boolean isLoggedIn = playwrightManager.isLoggedIn("yupao");
            response.put("success", true);
            response.put("isLoggedIn", isLoggedIn);
            response.put("message", isLoggedIn ? "已登录" : "未登录");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("检查鱼泡登录状态失败", e);
            response.put("success", false);
            response.put("message", "检查登录状态失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> triggerLogin() {
        Map<String, Object> response = new HashMap<>();
        try {
            playwrightManager.triggerYupaoLogin();
            response.put("success", true);
            response.put("message", "已打开鱼泡登录入口，请在浏览器扫码登录");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("触发鱼泡登录失败", e);
            response.put("success", false);
            response.put("message", "触发登录失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping("/save-cookie")
    public ResponseEntity<Map<String, Object>> saveCookie() {
        Map<String, Object> response = new HashMap<>();
        try {
            playwrightManager.saveYupaoCookiesToDb("manual save");
            response.put("success", true);
            response.put("message", "已主动保存鱼泡Cookie到数据库");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            response.put("success", false);
            response.put("message", "保存鱼泡Cookie失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * 退出登录：清空数据库Cookie并清理运行中的上下文Cookie
     */
    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logoutYupao() {
        Map<String, Object> response = new HashMap<>();
        try {
            playwrightManager.setLoginStatus("yupao", false);
            cookieService.clearCookieByPlatform("yupao", "manual logout");
            try {
                playwrightManager.clearYupaoCookies();
            } catch (Exception e) {
                log.warn("清理鱼泡上下文Cookie时发生异常，但不影响退出流程: {}", e.getMessage());
            }
            response.put("success", true);
            response.put("message", "鱼泡直聘已退出登录，数据库Cookie和上下文Cookie均已清理");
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
        return yupaoService.getStats();
    }

    @GetMapping("/list")
    public Map<String, Object> list(@RequestParam(value = "page", required = false, defaultValue = "1") Integer page,
                                    @RequestParam(value = "size", required = false, defaultValue = "20") Integer size) {
        Map<String, Object> out = new HashMap<>();
        out.put("list", yupaoService.getJobList(page, size));
        out.put("total", yupaoService.getStats().get("totalCount"));
        out.put("page", page);
        out.put("size", size);
        return out;
    }

    @PostMapping("/start")
    public ResponseEntity<Map<String, Object>> startJob() {
        Map<String, Object> response = new HashMap<>();
        try {
            if (!playwrightManager.isLoggedIn("yupao")) {
                response.put("success", false);
                response.put("message", "请先登录鱼泡直聘");
                response.put("status", "not_logged_in");
                return ResponseEntity.badRequest().body(response);
            }
            if (yupaoJobService.isRunning()) {
                response.put("success", false);
                response.put("message", "鱼泡直聘任务已在运行中，请等待当前任务完成");
                response.put("status", "running");
                return ResponseEntity.badRequest().body(response);
            }
            CompletableFuture.runAsync(() -> yupaoJobService.executeDelivery(progressMessage ->
                    log.info("[{}] {}", progressMessage.getPlatform(), progressMessage.getMessage())));
            response.put("success", true);
            response.put("message", "鱼泡直聘任务启动成功");
            response.put("status", "started");
            log.info("通过API启动鱼泡直聘任务成功");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("启动鱼泡直聘任务失败", e);
            response.put("success", false);
            response.put("message", "启动鱼泡直聘任务失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stopJob() {
        Map<String, Object> response = new HashMap<>();
        try {
            if (!yupaoJobService.isRunning()) {
                response.put("success", false);
                response.put("message", "没有正在运行的鱼泡直聘任务");
                return ResponseEntity.badRequest().body(response);
            }
            yupaoJobService.stopDelivery();
            response.put("success", true);
            response.put("message", "鱼泡直聘任务停止请求已发送");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("停止鱼泡直聘任务失败", e);
            response.put("success", false);
            response.put("message", "停止鱼泡直聘任务失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status() {
        Map<String, Object> response = new HashMap<>();
        try {
            Map<String, Object> status = yupaoJobService.getStatus();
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
        response.put("service", "YupaoController");
        response.put("status", "healthy");
        response.put("timestamp", System.currentTimeMillis());
        return ResponseEntity.ok(response);
    }
}
