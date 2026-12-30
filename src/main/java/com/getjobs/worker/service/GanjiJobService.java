package com.getjobs.worker.service;

import com.getjobs.application.service.ConfigService;
import com.getjobs.worker.dto.JobProgressMessage;
import com.getjobs.worker.manager.PlaywrightManager;
import com.getjobs.worker.ganji.Ganji;
import com.getjobs.worker.ganji.GanjiConfig;
import com.microsoft.playwright.Page;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/** 赶集招聘任务服务 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GanjiJobService implements JobPlatformService {
    private static final String PLATFORM = "ganji";

    private final PlaywrightManager playwrightManager;
    private final ObjectProvider<Ganji> ganjiProvider;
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
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "请先登录赶集招聘"));
                return;
            }

            isRunning = true;
            shouldStop = false;

            playwrightManager.pauseGanjiMonitoring();

            GanjiConfig config = configService.getGanjiConfig();
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "配置加载成功"));
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "开始投递任务..."));

            Ganji.ProgressCallback cb = (message, current, total) -> {
                if (current != null && total != null) {
                    progressCallback.accept(JobProgressMessage.progress(PLATFORM, message, current, total));
                } else {
                    progressCallback.accept(JobProgressMessage.info(PLATFORM, message));
                }
            };

            Ganji ganji = ganjiProvider.getObject();

            int deliveredCount = playwrightManager.callOnPlaywright(() -> {
                Page page = playwrightManager.getGanjiPage();
                if (page == null) {
                    throw new IllegalStateException("赶集招聘页面未初始化");
                }
                ganji.setPage(page);
                ganji.setConfig(config);
                ganji.setProgressCallback(cb);
                ganji.setShouldStopCallback(this::shouldStop);
                ganji.prepare();
                try {
                    page.bringToFront();
                    return ganji.execute();
                } finally {
                    playwrightManager.closeGanjiPage();
                }
            });

            progressCallback.accept(JobProgressMessage.success(PLATFORM,
                    String.format("投递任务完成，共投递%d个职位", deliveredCount)));
        } catch (Exception e) {
            log.error("赶集招聘投递任务执行失败", e);
            progressCallback.accept(JobProgressMessage.error(PLATFORM, "投递失败: " + e.getMessage()));
        } finally {
            isRunning = false;
            shouldStop = false;
            try {
                playwrightManager.resumeGanjiMonitoring();
            } catch (Exception ignored) {}
        }
    }

    @Override
    public void stopDelivery() {
        if (isRunning) {
            log.info("收到停止赶集招聘投递任务的请求");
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
