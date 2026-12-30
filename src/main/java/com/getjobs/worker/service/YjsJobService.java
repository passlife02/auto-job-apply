package com.getjobs.worker.service;

import com.getjobs.application.service.ConfigService;
import com.getjobs.worker.dto.JobProgressMessage;
import com.getjobs.worker.manager.PlaywrightManager;
import com.getjobs.worker.yjs.Yjs;
import com.getjobs.worker.yjs.YjsConfig;
import com.microsoft.playwright.Page;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/** 应届生求职网任务服务 */
@Slf4j
@Service
@RequiredArgsConstructor
public class YjsJobService implements JobPlatformService {
    private static final String PLATFORM = "yjs";

    private final PlaywrightManager playwrightManager;
    private final ObjectProvider<Yjs> yjsProvider;
    private final ConfigService configService;

    private volatile boolean isRunning = false;
    private volatile boolean shouldStop = false;

    @Override
    public void executeDelivery(Consumer<JobProgressMessage> progressCallback) {
        if (isRunning) {
            progressCallback.accept(JobProgressMessage.warning(PLATFORM, "任务已在运行中"));
            return;
        }
        try {
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "检查浏览器状态..."));
            playwrightManager.ensureReady();

            if (!playwrightManager.isLoggedIn(PLATFORM)) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "请先登录应届生求职网"));
                return;
            }

            isRunning = true;
            shouldStop = false;

            playwrightManager.pauseYjsMonitoring();

            YjsConfig config = configService.getYjsConfig();
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "配置加载成功"));
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "开始投递任务..."));

            Yjs.ProgressCallback cb = (message, current, total) -> {
                if (current != null && total != null) {
                    progressCallback.accept(JobProgressMessage.progress(PLATFORM, message, current, total));
                } else {
                    progressCallback.accept(JobProgressMessage.info(PLATFORM, message));
                }
            };

            Yjs yjs = yjsProvider.getObject();

            int deliveredCount = playwrightManager.callOnPlaywright(() -> {
                Page page = playwrightManager.getYjsPage();
                if (page == null) {
                    throw new IllegalStateException("应届生求职网页面未初始化");
                }
                yjs.setPage(page);
                yjs.setConfig(config);
                yjs.setProgressCallback(cb);
                yjs.setShouldStopCallback(this::shouldStop);
                yjs.prepare();
                try {
                    page.bringToFront();
                    return yjs.execute();
                } finally {
                    playwrightManager.closeYjsPage();
                }
            });

            progressCallback.accept(JobProgressMessage.success(PLATFORM,
                    String.format("投递任务完成，共投递%d个职位", deliveredCount)));
        } catch (Exception e) {
            log.error("应届生求职网投递任务执行失败", e);
            progressCallback.accept(JobProgressMessage.error(PLATFORM, "投递失败: " + e.getMessage()));
        } finally {
            isRunning = false;
            shouldStop = false;
            try {
                playwrightManager.resumeYjsMonitoring();
            } catch (Exception ignored) {}
        }
    }

    @Override
    public void stopDelivery() {
        if (isRunning) {
            log.info("收到停止应届生求职网投递任务的请求");
            shouldStop = true;
        }
    }

    @Override
    public Map<String, Object> getStatus() {
        Map<String, Object> status = new HashMap<>();
        status.put("platform", PLATFORM);
        status.put("isRunning", isRunning);
        status.put("isLoggedIn", playwrightManager.isLoggedIn(PLATFORM));
        return status;
    }

    @Override
    public String getPlatformName() {
        return PLATFORM;
    }

    @Override
    public boolean isRunning() {
        return isRunning;
    }

    public boolean shouldStop() {
        return shouldStop;
    }
}
