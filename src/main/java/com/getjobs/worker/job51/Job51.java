package com.getjobs.worker.job51;

import com.getjobs.application.service.Job51Service;
import com.getjobs.application.service.BossService;
import com.getjobs.application.service.ResumeService;
import com.getjobs.worker.match.BlacklistMatcher;
import com.getjobs.worker.match.JobMatcher;
import com.getjobs.worker.match.MatchConfigService;
import com.getjobs.worker.match.MatchRules;
import com.getjobs.worker.utils.JobUtils;
import com.getjobs.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.WaitForSelectorState;
import com.microsoft.playwright.options.WaitUntilState;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Scope;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Collections;
import java.util.Set;
import java.util.function.Supplier;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * @author loks666
 * 项目链接: <a href="https://github.com/loks666/get_jobs">https://github.com/loks666/get_jobs</a>
 * 前程无忧自动投递简历 - Playwright版本
 */
@Slf4j
@Component
@Scope("prototype")
@RequiredArgsConstructor
public class Job51 {

    // 显式setter，避免对 Lombok 的依赖导致编译问题
    @Setter
    private Page page;

    @Setter
    private Job51Config config;

    @Setter
    private ProgressCallback progressCallback;

    @Setter
    private Supplier<Boolean> shouldStopCallback;

    private final List<String> resultList = new ArrayList<>();
    private final Job51Service job51Service;
    @Autowired
    private MatchConfigService matchConfigService;
    @Autowired
    private BossService bossService;
    @Autowired
    private ResumeService resumeService;
    private Set<String> blackCompanies = Collections.emptySet();
    private Set<String> blackRecruiters = Collections.emptySet();
    private Set<String> blackJobs = Collections.emptySet();
    private boolean networkHooked = false;
    private boolean reachedDailyLimit = false;
    // 51job 每日附件简历上传有次数上限（实测每天约 10 份），连续上传失败即判定达上限并停止当日投递
    private volatile boolean uploadLimitReached = false;
    private int consecutiveUploadFailures = 0;
    // 同方向简历复用：51job 每日附件简历上传次数有限（约 10 份），同一方向（如「测试」）只生成上传一份，
    // 其他公司的同类岗位复用这份已上传的简历，不重复消耗上传次数
    private final java.util.Map<String, String> directionUploadedResume = new java.util.concurrent.ConcurrentHashMap<>();
    /** 方向→已上传简历名 的持久化文件：重启后端/新一轮任务后仍能复用今天已上传的简历，不重复消耗上传次数 */
    private static final java.nio.file.Path DIRECTION_MAP_FILE =
            java.nio.file.Paths.get(System.getProperty("user.dir"), "resume_work", "51job_direction_map.json");
    /** 本轮刚上传过新定制简历：需要刷新搜索页，投递弹窗里缓存的附件列表才会包含这份新简历 */
    private volatile boolean freshUpload51 = false;
    private volatile String deletedTailoredResumeName = null;
    private volatile boolean verifyDetected = false;
    private final java.util.Set<String> processedRequestIds = new java.util.HashSet<>();
    @Getter
    private int currentPageNum = 0;
    // 当前页从JSON拦截到的jobId列表
    private final java.util.List<Long> currentPageJobIds = new java.util.ArrayList<>();
    // 当前页从JSON拦截到的 jobId -> 岗位描述（51job 搜索接口的 jobDescribe）
    private final java.util.Map<Long, String> currentPageJdMap = new java.util.concurrent.ConcurrentHashMap<>();
    // 当前页从JSON拦截到的 jobId -> 学历要求
    private final java.util.Map<Long, String> currentPageDegreeMap = new java.util.concurrent.ConcurrentHashMap<>();
    // 当前页从JSON拦截到的 jobId -> 经验要求（如「3-5年」）
    private final java.util.Map<Long, String> currentPageExperienceMap = new java.util.concurrent.ConcurrentHashMap<>();
    // 当前页从JSON拦截到的 jobId -> 薪资文本
    private final java.util.Map<Long, String> currentPageSalaryMap = new java.util.concurrent.ConcurrentHashMap<>();

    private static final int DEFAULT_MAX_PAGE = 50;
    private static final String BASE_URL = "https://we.51job.com/pc/search?";

    /**
     * 进度回调接口
     */
    @FunctionalInterface
    public interface ProgressCallback {
        void accept(String message, Integer current, Integer total);
    }

    /**
     * 准备工作：加载配置、初始化数据
     */
    public void prepare() {
        resultList.clear();
        loadBlacklist();
    }

    private void loadBlacklist() {
        try {
            if (bossService == null) return;
            this.blackCompanies = bossService.getBlackCompanies();
            this.blackRecruiters = bossService.getBlackRecruiters();
            this.blackJobs = bossService.getBlackJobs();
            log.info("[51job] 黑名单加载完成：公司 {} 条，岗位 {} 条，HR职位 {} 条",
                    blackCompanies.size(), blackJobs.size(), blackRecruiters.size());
        } catch (Exception e) {
            log.warn("[51job] 黑名单加载失败，本次不启用黑名单：{}", e.getMessage());
        }
    }

    /**
     * 执行投递任务
     * @return 投递数量
     */
    public int execute() {
        long startTime = System.currentTimeMillis();
        loadDirectionResumeMap();

        try {
            // 检查配置是否有效
            if (config == null) {
                log.error("[51job] 配置为空，无法执行投递任务");
                sendProgress("配置为空，无法执行投递任务", null, null);
                return 0;
            }
            
            if (config.getKeywords() == null || config.getKeywords().isEmpty()) {
                log.warn("[51job] 关键词列表为空，无法执行投递任务");
                sendProgress("关键词列表为空，请先配置搜索关键词", null, null);
                return 0;
            }
            
            // 遍历所有关键词进行投递
            for (String keyword : config.getKeywords()) {
                if (shouldStop()) {
                    sendProgress("用户取消投递", null, null);
                    break;
                }
                if (verifyDetected) break;

                String searchUrl = buildSearchUrl(keyword);
                deliverByKeyword(keyword, searchUrl);
                if (verifyDetected) {
                    log.warn("[51job] 检测到访问验证，已停止所有关键词投递");
                    sendProgress("51job触发访问验证，任务已停止；请完成验证后再重新开始", null, null);
                    break;
                }
                // 达到当日投递上限后，立即停止后续关键词，不再继续投递
                if (reachedDailyLimit) {
                    log.info("[51job] 检测到今日投递已达上限，暂停投递后续关键词");
                    sendProgress("51job今日投递已达上限，已暂停投递", null, null);
                    break;
                }
                if (uploadLimitReached) {
                    log.warn("[51job] 今日附件简历上传已达上限，后续关键词仅复用已上传的同方向简历继续投递");
                }
            }

            long duration = System.currentTimeMillis() - startTime;
            String message = String.format("51job投递完成，共投递%d个简历，用时%s",
                resultList.size(), formatDuration(duration));
            sendProgress(message, null, null);

        } catch (Exception e) {
            log.error("51job投递过程出现异常", e);
            sendProgress("投递出现异常: " + e.getMessage(), null, null);
        }

        return resultList.size();
    }

    /**
     * 按关键词投递
     */
    private void deliverByKeyword(String keyword, String searchUrl) {
        try {
            // 收敛日志：不输出关键词级日志，仅保留页级摘要

            // 在跳转前监听 51job 搜索接口，抓取 JSON 并保存到数据库 + 打印诊断日志
            if (!networkHooked) {
                try {
                    page.onResponse(r -> {
                        try {
                            String url = r.url();
                            if (url != null && url.contains("/api/job/search-pc") && "GET".equalsIgnoreCase(r.request().method())) {
                                int status = 0;
                                try { status = r.status(); } catch (Throwable ignored) {}
                                String text = null;
                                try { text = r.text(); } catch (Throwable ignored) {}
                                int len = text == null ? 0 : text.length();
                                // 基于 URL 的 requestId + pageNum 做去重（51job 翻页时会复用同一个 requestId）
                                String requestId = null;
                                String pageNum = null;
                                try {
                                    java.net.URI u = new java.net.URI(url);
                                    String q = u.getQuery();
                                    if (q != null) {
                                        for (String part : q.split("&")) {
                                            int i = part.indexOf('=');
                                            if (i <= 0) continue;
                                            String k = part.substring(0, i);
                                            if ("requestId".equals(k)) {
                                                requestId = java.net.URLDecoder.decode(part.substring(i + 1), java.nio.charset.StandardCharsets.UTF_8);
                                            } else if ("pageNum".equals(k)) {
                                                pageNum = part.substring(i + 1);
                                            }
                                        }
                                    }
                                } catch (Exception ignored) {}
                                String dedupeKey = (requestId == null ? "" : requestId) + "#" + (pageNum == null ? "" : pageNum);
                                if (!dedupeKey.equals("#") && processedRequestIds.contains(dedupeKey)) {
                                    return;
                                }
                                if (text != null) {
                                    // 51job 搜索接口的响应 Content-Type 可能是 text/html，body 实为 JSON，不能只信头
                                    boolean looksJson = false;
                                    try {
                                        java.util.Map<String, String> headers = r.headers();
                                        if (headers != null) {
                                            String ct = headers.getOrDefault("content-type", headers.get("Content-Type"));
                                            if (ct != null && ct.toLowerCase().contains("json")) looksJson = true;
                                        }
                                    } catch (Throwable ignored) {}
                                    if (!looksJson) {
                                        String trimmed = text.trim();
                                        looksJson = trimmed.startsWith("{") || trimmed.startsWith("[");
                                    }
                                    log.info("[51job] 捕获搜索响应: status={} len={} looksJson={} url={}",
                                            status, len, looksJson, url.length() > 160 ? url.substring(0, 160) : url);
                                    if (looksJson) {
                                        // 解析并保存到数据库
                                        job51Service.parseAndPersistJob51SearchJson(text);
                                        // 📋 提取当前页的jobId列表并缓存
                                        List<Long> jobIds = extractJobIdsFromJson(text);
                                        if (jobIds != null && !jobIds.isEmpty()) {
                                            synchronized (currentPageJobIds) {
                                                currentPageJobIds.clear();
                                                currentPageJobIds.addAll(jobIds);
                                            }
                                        }
                                        java.util.Map<Long, String> jdMap = extractJobDescriptionsFromJson(text);
                                        if (!jdMap.isEmpty()) {
                                            currentPageJdMap.clear();
                                            currentPageJdMap.putAll(jdMap);
                                        }
                                        java.util.Map<Long, String> degreeMap = extractJobDegreesFromJson(text);
                                        if (!degreeMap.isEmpty()) {
                                            currentPageDegreeMap.clear();
            currentPageExperienceMap.clear();
                                            currentPageDegreeMap.putAll(degreeMap);
                                        }
                                        java.util.Map<Long, String> expMap = extractJobExperiencesFromJson(text);
                                        if (!expMap.isEmpty()) {
                                            currentPageExperienceMap.clear();
                                            currentPageExperienceMap.putAll(expMap);
                                        }
                                        java.util.Map<Long, String> salaryMap = extractJobSalariesFromJson(text);
                                        if (!salaryMap.isEmpty()) {
                                            currentPageSalaryMap.clear();
                                            currentPageSalaryMap.putAll(salaryMap);
                                        }
                                        if (!dedupeKey.equals("#")) processedRequestIds.add(dedupeKey);
                                    } // 非JSON静默跳过
                                }
                            }
                        } catch (Throwable e) {
                            // 静默错误
                        }
                    });
                    networkHooked = true;
                } catch (Throwable e) {
                    // 静默错误
                }
            }

            // 导航到搜索页面
            synchronized (currentPageJobIds) {
                currentPageJobIds.clear();
            }
            currentPageJdMap.clear();
            currentPageDegreeMap.clear();
            currentPageExperienceMap.clear();
            currentPageSalaryMap.clear();
            page.navigate(searchUrl);
            PlaywrightUtil.sleep(1);

            // 检查是否需要登录
            if (checkNeedLogin()) {
                sendProgress("需要重新登录，跳过关键词: " + keyword, null, null);
                return;
            }

            // 点击排序选项（选择第一个排序方式）
            try {
                Locator sortOptions = page.locator("div.ss");
                if (sortOptions.count() > 0) {
                    sortOptions.first().click();
                    PlaywrightUtil.sleep(1);
                }
            } catch (Exception e) { /* 静默 */ }

            // 等待岗位列表或分页控件出现
            try {
                page.waitForSelector("button.btn.apply, ul.el-pager li.number",
                        new Page.WaitForSelectorOptions().setTimeout(10000));
            } catch (Exception ignored) {}

            // 遍历页面投递
            for (int pageNum = 1; pageNum <= DEFAULT_MAX_PAGE; pageNum++) {
                if (shouldStop()) {
                    sendProgress("用户取消投递", null, null);
                    return;
                }

                sendProgress(String.format("正在投递第%d页", pageNum), pageNum, DEFAULT_MAX_PAGE);
                currentPageNum = pageNum;

                // 跳转到指定页码
                if (pageNum > 1 && !jumpToPage(pageNum)) {
                    break;
                }

                PlaywrightUtil.sleep(2);

                // 检查是否出现访问验证
                if (checkAccessVerification()) {
                    return;
                }

                // 检测“无职位”文案，提前结束当前关键词
                try {
                    if (detectNoJobs51job()) {
                        sendProgress("该关键词暂无职位，提前结束", null, null);
                        break;
                    }
                } catch (Exception ignored) {}

                // 投递当前页面的所有职位
                deliverCurrentPage();
                if (reachedDailyLimit) break;
                if (uploadLimitReached) break;

                PlaywrightUtil.sleep(3);
            }

            // 关键词完成不输出日志
        } catch (Exception e) { /* 静默 */ }
    }

    /**
     * 投递当前页面的所有职位（逐卡点击“投递”按钮并处理弹窗）
     */
    private void deliverCurrentPage() {
        deliverCurrentPage(0);
    }

    private void deliverCurrentPage(int reloadDepth) {
        try {
            PlaywrightUtil.sleep(1);

            Locator applyButtons = page.locator("button.btn.apply");
            int jobCount = applyButtons.count();
            if (jobCount == 0) {
                return;
            }

            MatchRules matchRules = matchConfigService != null ? matchConfigService.getRules() : null;
            boolean ruleEnabled = matchRules != null && matchRules.usable();

            for (int i = 0; i < jobCount; i++) {
                if (shouldStop()) {
                    return;
                }
                try {
                    Locator btn = page.locator("button.btn.apply").nth(i);
                    String btnText = btn.innerText() == null ? "" : btn.innerText().trim();
                    if (btnText.contains("已申请")) {
                        continue;
                    }
                    if (!btnText.contains("投递")) {
                        continue;
                    }

                    // 从卡片传感器数据读取 jobId / 标题 / 标签 / 来源
                    String sensors = String.valueOf(btn.evaluate(
                            "el => { let n = el; for (let k = 0; k < 12 && n; k++) { if (n.getAttribute && n.getAttribute('sensorsdata')) return n.getAttribute('sensorsdata'); n = n.parentElement; } return ''; }"));
                    Long jobId = null;
                    String title = null;
                    String label = "";
                    String source = "";
                    try {
                        if (sensors != null && sensors.startsWith("{")) {
                            JsonNode sd = new ObjectMapper().readTree(sensors);
                            if (sd.hasNonNull("jobId")) jobId = sd.get("jobId").asLong();
                            title = sd.path("jobTitle").asText(null);
                            label = sd.path("jobLabel").asText("");
                            source = sd.path("jobSource").asText("");
                        }
                    } catch (Exception ignored) {}

                    if (jobId == null) {
                        synchronized (currentPageJobIds) {
                            if (i < currentPageJobIds.size()) jobId = currentPageJobIds.get(i);
                        }
                    }
                    String company = "";
                    Locator companies = page.locator("[class*='cname text-cut']");
                    if (i < companies.count()) company = companies.nth(i).textContent();
                    if (title == null || title.isBlank()) {
                        Locator titles = page.locator("[class*='jname text-cut']");
                        title = i < titles.count() ? titles.nth(i).textContent() : "未知职位";
                    }
                    company = company == null ? "未知公司" : company.trim();
                    title = title == null ? "未知职位" : title.trim();

                    // 校招网申职位会跳转到应届生平台，跳过
                    if ("校招".equals(label) || "网申".equals(source)) {
                        log.info("[51job] 跳过校招网申岗位（需前往应届生平台）：{} | {}", company, title);
                        continue;
                    }

                    if (jobId != null && job51Service.isDelivered(jobId)) {
                        log.debug("已投递过，跳过：{} | {}", company, title);
                        continue;
                    }

                    String companyHit = BlacklistMatcher.firstHit(blackCompanies, company);
                    if (companyHit != null) {
                        log.info("被过滤（51job）：公司黑名单命中「{}」 | 公司：{} | 岗位：{}", companyHit, company, title);
                        continue;
                    }
                    String jobHit = BlacklistMatcher.firstHit(blackJobs, title);
                    if (jobHit != null) {
                        log.info("被过滤（51job）：岗位黑名单命中「{}」 | 公司：{} | 岗位：{}", jobHit, company, title);
                        continue;
                    }
                    String jd = jobId != null ? currentPageJdMap.get(jobId) : null;
                    if (ruleEnabled) {
                        String degree = jobId != null ? currentPageDegreeMap.get(jobId) : null;
                        String salary = jobId != null ? currentPageSalaryMap.get(jobId) : null;
                        String exp = jobId != null ? currentPageExperienceMap.get(jobId) : null;
                        JobMatcher.Result mr = JobMatcher.evaluate(matchRules, title, jd == null ? "" : jd, company, degree, salary, exp);
                        if (!mr.pass()) {
                            log.info("被过滤（51job）：岗位匹配度不足 | 公司：{} | 岗位：{} | {}", company, title, mr.reason());
                            continue;
                        }
                    }

                    String tailoredName = prepareOrReuseResume51(title, company, jd);
                    if (tailoredName == null) {
                        log.warn("[51job] 定制附件简历未就绪，跳过该岗位不投递：{} | {}", company, title);
                        continue;
                    }
                    if (freshUpload51 && reloadDepth < 2) {
                        // 51job 的投递弹窗用的是页面加载时缓存的附件简历列表：刚上传的新简历不刷新页面就看不到，
                        // 所以上传成功后刷新本页，再从头扫描这一页（已申请/已投递的卡片会被跳过）
                        freshUpload51 = false;
                        log.info("[51job] 已上传新的定制简历，刷新本页以刷新投递弹窗附件列表：{} | {}", company, title);
                        PlaywrightUtil.sleep(6);
                        try {
                            page.reload(new Page.ReloadOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(30000));
                        } catch (Exception ignored) {}
                        PlaywrightUtil.sleep(3);
                        deliverCurrentPage(reloadDepth + 1);
                        return;
                    }
                    freshUpload51 = false;
                    applyJob51Card(i, jobId, title, company, tailoredName);
                    PlaywrightUtil.sleep(1);
                } catch (Exception e) {
                    log.debug("51job 处理岗位异常: {}", e.getMessage());
                }
            }
        } catch (Exception e) {
            log.error("投递当前页面失败", e);
        }
    }

    /**
     * 51job 投递单张卡片（点“投递”按钮 → 处理附件简历弹窗 → 等待投递成功）
     */
    private void applyJob51Card(int index, Long jobId, String title, String company, String tailoredName) {
        try {
            Locator btn = page.locator("button.btn.apply").nth(index);
            btn.click(new Locator.ClickOptions().setForce(true).setTimeout(3000));
            PlaywrightUtil.sleep(1);

            String dlg = visibleDialogText51();
            if (dlg == null) {
                String bt = btn.innerText() == null ? "" : btn.innerText().trim();
                if (bt.contains("已申请") && jobId != null) {
                    job51Service.markDelivered(jobId);
                    resultList.add(company + " | " + title);
                }
                return;
            }
            if (dlg.contains("即将跳转应届生平台")) {
                log.info("[51job] 跳过校招网申岗位：{} | {}", company, title);
                page.keyboard().press("Escape");
                sleepMs(500);
                return;
            }
            if (dlg.contains("选择需要同步发送的附件简历")) {
                // 只选本次岗位的定制简历；弹窗里找不到就取消投递（绝不回退选中文简历/第一份）
                // 51job 附件列表/弹窗会截断过长名称（约 16 字，如「李华-技术支持工程师（射频方向）-」），需做前缀兼容匹配
                // 弹窗先出现、附件列表是异步渲染的：轮询最多约 12 秒等 .attachment_item 出现后再选
                Object picked = null;
                for (int t = 0; t < 24; t++) {
                    picked = page.evaluate("(nm) => { const ws = Array.from(document.querySelectorAll('.el-dialog__wrapper')); let d = null; for (const w of ws) { const st = getComputedStyle(w); const r = w.getBoundingClientRect(); if (st.display !== 'none' && st.visibility !== 'hidden' && r.width > 50 && r.height > 30) { d = w.querySelector('.el-dialog') || w; break; } } if (!d) return false; const items = Array.from(d.querySelectorAll('.attachment_item')); const nmOf = x => { const e = x.querySelector('.name'); return ((e ? e.innerText : x.innerText) || '').trim(); }; const hit = (a, b) => { if (!a || !b) return false; if (a === b || a.includes(b) || b.includes(a)) return true; const n = Math.min(a.length, b.length); return n >= 6 && (a.startsWith(b) || b.startsWith(a)); }; let target = null; if (nm) target = items.find(x => hit(nmOf(x), nm)); if (!target) return false; target.click(); return true; }", tailoredName == null ? "" : tailoredName);
                    if (picked instanceof Boolean && ((Boolean) picked)) {
                        break;
                    }
                    sleepMs(500);
                }
                if (!(picked instanceof Boolean) || !((Boolean) picked)) {
                    log.warn("[51job] 投递弹窗未找到定制附件简历，取消本次投递：{} | {} | {}", company, title, tailoredName);
                    page.keyboard().press("Escape");
                    sleepMs(500);
                    return;
                }
                sleepMs(500);
                page.evaluate("() => { const ws = Array.from(document.querySelectorAll('.el-dialog__wrapper')); let d = null; for (const w of ws) { const st = getComputedStyle(w); const r = w.getBoundingClientRect(); if (st.display !== 'none' && st.visibility !== 'hidden' && r.width > 50 && r.height > 30) { d = w.querySelector('.el-dialog') || w; break; } } if (!d) return; const b = Array.from(d.querySelectorAll('button')).find(x => (x.innerText || '').includes('发送')); if (b) b.click(); }");
                sleepMs(1500);
            } else if (dlg.contains("立即申请")) {
                page.evaluate("() => { const ws = Array.from(document.querySelectorAll('.el-dialog__wrapper')); let d = null; for (const w of ws) { const st = getComputedStyle(w); const r = w.getBoundingClientRect(); if (st.display !== 'none' && st.visibility !== 'hidden' && r.width > 50 && r.height > 30) { d = w.querySelector('.el-dialog') || w; break; } } if (!d) return; const b = Array.from(d.querySelectorAll('button')).find(x => (x.innerText || '').includes('立即申请')); if (b) b.click(); }");
                sleepMs(1500);
            }

            // 等待投递成功弹窗（最多约 5.6 秒）
            for (int t = 0; t < 8; t++) {
                String t2 = visibleDialogText51();
                if (t2 != null && (t2.contains("投递成功") || t2.contains("即将跳转应届生平台"))) {
                    break;
                }
                sleepMs(700);
            }

            String fin = visibleDialogText51();
            if (fin != null && fin.contains("投递成功")) {
                if (jobId != null) {
                    job51Service.markDelivered(jobId);
                }
                resultList.add(company + " | " + title);
                log.info("[51job] 投递成功：{} | {} | jobId={}", company, title, jobId);
                closeSuccessDialog51();
                sleepMs(800);
                return;
            }

            if (fin != null) {
                log.debug("[51job] 投递弹窗未成功（{} | {}）: {}", company, title, fin.replace('\n', ' '));
            }
            page.keyboard().press("Escape");
            sleepMs(500);
        } catch (Exception e) {
            log.debug("51job 投递异常 {} | {}: {}", company, title, e.getMessage());
        }
    }

    /**
     * 51job 每日附件简历上传次数有限（约 10 份）：同一方向（测试/运维/技术支持/开发…）只生成上传一份简历，
     * 其他公司的同类岗位直接复用这份已上传的简历，不用再消耗上传次数。
     */
    private String prepareOrReuseResume51(String title, String company, String jd) {
        freshUpload51 = false;
        String direction = resumeDirection51(title);
        String cached = directionUploadedResume.get(direction);
        if (cached != null && !cached.isEmpty()) {
            log.info("[51job] 复用同方向已上传简历「{}」（方向：{}）| 公司：{} | 岗位：{}", cached, direction, company, title);
            return cached;
        }
        if (uploadLimitReached) {
            log.warn("[51job] 今日附件简历上传已达上限，且方向「{}」暂无已上传简历可复用：{} | {}", direction, company, title);
            return null;
        }
        String uploaded = prepareTailoredResume51(title, company, jd);
        if (uploaded != null) {
            directionUploadedResume.put(direction, uploaded);
            saveDirectionResumeMap();
            freshUpload51 = true;
            log.info("[51job] 方向「{}」启用共用简历「{}」（后续同方向岗位复用）", direction, uploaded);
        }
        return uploaded;
    }

    /** 读取「方向→已上传简历」持久化映射（重启后可继续复用今天已上传的简历） */
    private void loadDirectionResumeMap() {
        try {
            if (!java.nio.file.Files.exists(DIRECTION_MAP_FILE)) return;
            JsonNode root = new ObjectMapper().readTree(DIRECTION_MAP_FILE.toFile());
            root.fields().forEachRemaining(e -> {
                if (e.getValue() != null && e.getValue().isTextual() && !e.getValue().asText().isEmpty()) {
                    directionUploadedResume.putIfAbsent(e.getKey(), e.getValue().asText());
                }
            });
            log.info("[51job] 已恢复同方向共用简历映射：{}", directionUploadedResume);
        } catch (Exception e) {
            log.warn("[51job] 读取同方向共用简历映射失败：{}", e.getMessage());
        }
    }

    /** 保存「方向→已上传简历」持久化映射 */
    private void saveDirectionResumeMap() {
        try {
            java.nio.file.Files.createDirectories(DIRECTION_MAP_FILE.getParent());
            new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(DIRECTION_MAP_FILE.toFile(), directionUploadedResume);
        } catch (Exception e) {
            log.warn("[51job] 保存同方向共用简历映射失败：{}", e.getMessage());
        }
    }

    /** 把岗位名称归一成简历复用方向（同方向岗位共用一份已上传的定制简历） */
    static String resumeDirection51(String title) {
        String t = title == null ? "" : title.replaceAll("\\s+", "").toLowerCase();
        if (t.isEmpty()) return "其他";
        if (t.contains("测试") || t.contains("试验") || t.contains("qa") || t.contains("质量") || t.contains("验证")) return "测试";
        if (t.contains("运维") || t.contains("网络") || t.contains("数通") || t.contains("系统管理") || t.contains("it支持")
                || t.contains("桌面") || t.contains("机房") || t.contains("安全") || t.contains("通信") || t.contains("弱电")) return "运维网络";
        if (t.contains("技术支持") || t.contains("实施") || t.contains("售前") || t.contains("售后")
                || t.contains("交付") || t.contains("顾问") || t.contains("客服") || t.contains("支持")) return "技术支持";
        if (t.contains("电力") || t.contains("储能") || t.contains("新能源") || t.contains("风电")
                || t.contains("光伏") || t.contains("能源")) return "能源电力";
        if (t.contains("嵌入式") || t.contains("单片机") || t.contains("硬件") || t.contains("电子")
                || t.contains("射频") || t.contains("fpga") || t.contains("电气") || t.contains("自动化")) return "嵌入式硬件";
        if (t.contains("前端") || t.contains("web") || t.contains("vue") || t.contains("react")) return "前端";
        if (t.contains("算法") || t.contains("机器学习") || t.contains("深度学习") || t.contains("人工智能")
                || t.contains("大数据") || t.contains("数据分析") || t.contains("数据开发")) return "算法数据";
        if (t.contains("开发") || t.contains("后端") || t.contains("java") || t.contains("python")
                || t.contains("全栈") || t.contains("软件") || t.contains("unity") || t.contains("游戏")) return "软件开发";
        if (t.contains("产品") || t.contains("运营") || t.contains("项目") || t.contains("销售")) return "产品运营";
        return "其他";
    }

    /** 旧定制简历被删后，清掉指向它的方向复用记录（该方向下次遇到岗位会重新生成上传） */
    private void invalidateDirectionResume51(String deletedName) {
        if (deletedName == null || deletedName.isBlank()) return;
        if (directionUploadedResume.entrySet().removeIf(e -> nameMatches51(deletedName, e.getValue()))) {
            saveDirectionResumeMap();
        }
    }

    /** 附件列表 JSON 里是否存在匹配的简历名（大小写不敏感） */
    private boolean listHasResume51(String namesJson, String base) {
        try {
            JsonNode arr = new ObjectMapper().readTree(namesJson);
            if (arr != null && arr.isArray()) {
                for (JsonNode n : arr) {
                    if (nameMatches51(n.asText(""), base)) return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    /** 按 JD 生成定制 PDF 简历并上传到 51job 简历中心，返回附件名（不含 .pdf）供投递弹窗选择 */
    private String prepareTailoredResume51(String title, String company, String jd) {
        if (resumeService == null) return null;
        try {
            ResumeService.ResumeResult rr = resumeService.generate("前程无忧", title, company, jd == null ? "" : jd);
            if (!rr.success()) {
                log.warn("[51job] 定制简历生成失败：{} - {}: {}", company, title, rr.message());
                return null;
            }
            String name = rr.fileName() == null ? "" : rr.fileName();
            if (name.toLowerCase().endsWith(".pdf")) name = name.substring(0, name.length() - 4);
            if (!uploadResume51(rr)) {
                log.warn("[51job] 定制简历上传失败：{} - {}", company, title);
                consecutiveUploadFailures++;
                if (consecutiveUploadFailures >= 2 && !uploadLimitReached) {
                    uploadLimitReached = true;
                    log.warn("[51job] 定制简历连续上传失败 {} 次，判定今日附件简历上传次数已达上限，停止今日 51job 投递", consecutiveUploadFailures);
                    sendProgress("51job今日附件简历上传已达上限，任务停止", null, null);
                }
                return null;
            }
            consecutiveUploadFailures = 0;
            return name;
        } catch (Exception e) {
            log.warn("[51job] 定制简历处理异常：{} - {}: {}", company, title, e.getMessage());
            return null;
        }
    }

    /** 在 51job 简历中心上传定制简历（同名先删；满 3 个附件时删旧的定制简历腾位） */
    private boolean uploadResume51(ResumeService.ResumeResult rr) {
        Page rp = null;
        try {
            rp = page.context().newPage();
            rp.setDefaultTimeout(30000);
            rp.navigate("https://www.51job.com/resume/center",
                    new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(30000));
            PlaywrightUtil.sleep(4);

            String base = rr.fileName() == null ? "" : rr.fileName();
            if (base.toLowerCase().endsWith(".pdf")) base = base.substring(0, base.length() - 4);
            deletedTailoredResumeName = null;

            if (deleteResumeByName51(rp, base)) {
                PlaywrightUtil.sleep(2);
            }

            int count = rp.locator(".myFile.resume").count();
            if (count >= 3) {
                if (deleteOldTailored51(rp)) {
                    invalidateDirectionResume51(deletedTailoredResumeName);
                    PlaywrightUtil.sleep(2);
                } else {
                    log.warn("[51job] 附件简历已满（{} 个）且没有旧的定制简历可删", count);
                    return false;
                }
            }

            rp.evaluate("() => { const b = document.querySelectorAll('.upload_btn')[0]; if (b) b.click(); }");
            PlaywrightUtil.sleep(1);
            rp.locator("input[type=file]").first().setInputFiles(java.nio.file.Paths.get(rr.path()));
            PlaywrightUtil.sleep(3);
            Locator addBtn = rp.locator("button:has-text('确认添加')").first();
            for (int k = 0; k < 20; k++) {
                if (addBtn.count() > 0 && addBtn.isVisible()) {
                    addBtn.click(new Locator.ClickOptions().setTimeout(8000));
                    PlaywrightUtil.sleep(3);
                    break;
                }
                PlaywrightUtil.sleep(1);
            }
            // 上传后列表可能延迟刷新：轮询最多 20 秒确认新简历出现（大小写不敏感匹配）
            String ns = "[]";
            boolean found = false;
            for (int w = 0; w < 20; w++) {
                Object names = rp.evaluate("() => JSON.stringify(Array.from(document.querySelectorAll('.myFile.resume .name')).map(e=>e.innerText.trim()))");
                ns = String.valueOf(names);
                found = ns.contains(base) || listHasResume51(ns, base);
                if (found) break;
                PlaywrightUtil.sleep(1);
            }
            if (found) {
                invalidateDirectionResume51(deletedTailoredResumeName);
                log.info("[51job] 定制简历上传成功：{}", rr.fileName());
                return true;
            }
            log.warn("[51job] 定制简历上传后未在附件列表中找到：{} | names={}", rr.fileName(), ns);
            return false;
        } catch (Exception e) {
            log.warn("[51job] 定制简历上传失败：{}", e.getMessage());
            return false;
        } finally {
            if (rp != null) {
                try { rp.close(); } catch (Exception ignored) {}
            }
        }
    }

    private boolean deleteResumeByName51(Page rp, String name) {
        try {
            Locator items = rp.locator(".myFile.resume");
            int n = items.count();
            for (int i = 0; i < n; i++) {
                String nm = items.nth(i).locator(".name").innerText();
                if (nameMatches51(nm, name)) {
                    return deleteResumeItem51(rp, items.nth(i));
                }
            }
        } catch (Exception e) {
            log.warn("[51job] 删除同名附件失败: {}", e.getMessage());
        }
        return false;
    }

    private boolean deleteOldTailored51(Page rp) {
        try {
            Locator items = rp.locator(".myFile.resume");
            int n = items.count();
            for (int i = 0; i < n; i++) {
                String nm = items.nth(i).locator(".name").innerText();
                if (isGeneratedResumeName51(nm)) {
                    boolean ok = deleteResumeItem51(rp, items.nth(i));
                    if (ok) {
                        deletedTailoredResumeName = nm;
                        log.info("[51job] 已删除旧定制简历腾位：{}", nm);
                        return true;
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[51job] 删除旧定制简历失败: {}", e.getMessage());
        }
        return false;
    }

    private boolean deleteResumeItem51(Page rp, Locator item) {
        try {
            item.locator(".moreIcon").hover();
            PlaywrightUtil.sleep(1);
            Locator del = rp.locator(".el-tooltip__popper .tooltip-item", new Page.LocatorOptions().setHasText("删除")).first();
            if (del.count() == 0 || !del.isVisible()) return false;
            del.click(new Locator.ClickOptions().setTimeout(8000));
            PlaywrightUtil.sleep(1);
            Locator ok = rp.locator(".el-message-box__wrapper button", new Page.LocatorOptions().setHasText("确定")).first();
            if (ok.count() > 0 && ok.isVisible()) ok.click();
            PlaywrightUtil.sleep(2);
            return true;
        } catch (Exception e) {
            log.warn("[51job] 删除附件失败: {}", e.getMessage());
            return false;
        }
    }

    /** 识别本工具生成的简历（兼容旧命名「-定制版」与新命名） */
    private boolean isGeneratedResumeName51(String text) {
        if (text == null) return false;
        if (text.contains("定制版")) return true;
        for (String n : ResumeService.listGeneratedFileNames()) {
            String base = n.toLowerCase().endsWith(".pdf") ? n.substring(0, n.length() - 4) : n;
            if (!base.isEmpty() && nameMatches51(text, base)) return true;
        }
        return false;
    }

    /** 51job 附件列表/弹窗会把过长名称截断显示（如「李华-技术支持工程师（射频方向）-」），做前缀兼容匹配 */
    private boolean nameMatches51(String display, String full) {
        if (display == null || full == null) return false;
        String d = display.trim().toLowerCase();
        String f = full.trim().toLowerCase();
        if (d.isEmpty() || f.isEmpty()) return false;
        if (d.equals(f)) return true;
        if (d.length() >= 6 && f.startsWith(d)) return true;
        if (f.length() >= 6 && d.startsWith(f)) return true;
        if (d.length() >= 6 && d.contains(f)) return true;
        if (f.length() >= 6 && f.contains(d)) return true;
        return false;
    }

    /**
     * 当前可见的 ElementUI 弹窗文本（无则 null）
     */
    private String visibleDialogText51() {
        try {
            Object o = page.evaluate("() => { const ws = Array.from(document.querySelectorAll('.el-dialog__wrapper')); for (const w of ws) { const st = getComputedStyle(w); const r = w.getBoundingClientRect(); if (st.display !== 'none' && st.visibility !== 'hidden' && r.width > 50 && r.height > 30) { const d = w.querySelector('.el-dialog') || w; return (d.innerText || '').trim(); } } return null; }");
            return o == null ? null : String.valueOf(o);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 关闭 51job 投递成功弹窗（success-popup）
     */
    private void closeSuccessDialog51() {
        try {
            page.keyboard().press("Escape");
            sleepMs(600);
            if (visibleDialogText51() != null) {
                page.evaluate("() => { const ws = Array.from(document.querySelectorAll('.el-dialog__wrapper')); for (const w of ws) { const st = getComputedStyle(w); if (st.display !== 'none') { const b = w.querySelector('.close-button'); if (b) { b.click(); return; } } } }");
                sleepMs(400);
            }
            if (visibleDialogText51() != null) {
                closeAnyModalOverlays();
            }
        } catch (Exception ignored) {}
    }

    /**
     * 毫秒级休眠（PlaywrightUtil.sleep 的单位是秒，不能直接传毫秒）
     */
    private void sleepMs(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 点击批量投递按钮
     */
    private void clickBatchDeliverButton() {
        int retryCount = 0;
        boolean success = false;

        while (!success && retryCount < 5) {
            try {
                if (shouldStop()) {
                    return;
                }

                // 查找批量投递按钮
                Locator parent = page.locator("div.tabs_in");
                Locator buttons = parent.locator("button.p_but");

                if (buttons.count() > 1) {
                    PlaywrightUtil.sleep(1);
                    buttons.nth(1).click();
                    
                    // 🚨 点击后立即检测“日投递上限”提示（短暂出现，需快速多次检测）
                    for (int i = 0; i < 10; i++) {
                        try { Thread.sleep(200); } catch (InterruptedException ignored) {} // 每200ms检测一次
                        if (detectDailyLimitToast51job()) {
                            reachedDailyLimit = true;
                            log.warn("点击投递按钮后，检测到 51job 日投递上限提示，停止投递");
                            sendProgress("检测到日投递上限，任务已停止", null, null);
                            return;
                        }
                    }
                    
                    success = true;
                } else {
                    break;
                }
            } catch (Exception e) {
                retryCount++;
                PlaywrightUtil.sleep(1);
            }
        }
    }

    /**
     * 处理投递成功弹窗
     */
    private void handleDeliverySuccessDialog() {
        try {
            PlaywrightUtil.sleep(2);

            Locator successContent = page.locator("//div[@class='successContent']");
            if (successContent.count() > 0) {
                String text = successContent.textContent();
                if (text != null && text.contains("快来扫码下载")) {
                    log.info("检测到下载App弹窗，关闭中...");
                    // 关闭弹窗
                    Locator closeButton = page.locator("[class*='van-icon van-icon-cross van-popup__close-icon van-popup__close-icon--top-right']");
                    if (closeButton.count() > 0) {
                        closeButton.click();
                        log.info("成功关闭下载App弹窗");
                    }
                }
            }

            // 兼容提示弹框：投递成功N个，未投递M个（更稳健选择器）
            Locator elDialogBody = page.locator(".el-dialog__body");
            if (elDialogBody.count() > 0) {
                String dialogText = elDialogBody.first().innerText();
                if (dialogText != null && dialogText.contains("投递成功")) {
                    Integer successNum = null;
                    Integer failNum = null;
                    try {
                        java.util.regex.Matcher m1 = java.util.regex.Pattern.compile("投递成功\\D*(\\d+)").matcher(dialogText);
                        if (m1.find()) successNum = Integer.parseInt(m1.group(1));
                        java.util.regex.Matcher m2 = java.util.regex.Pattern.compile("未投递\\D*(\\d+)").matcher(dialogText);
                        if (m2.find()) failNum = Integer.parseInt(m2.group(1));
                    } catch (Exception ignored) {}
                    log.info("[51job] 投递结果：成功 {} 个，未投递 {} 个", successNum, failNum);
                    sendProgress(String.format("投递结果：成功 %s 个，未投递 %s 个", successNum == null ? "?" : successNum, failNum == null ? "?" : failNum), null, null);

                    // ✅ 投递成功后，标记数据库中的岗位为已投递
                    if (successNum != null && successNum > 0) {
                        try {
                            List<Long> deliveredIds = new ArrayList<>();
                            synchronized (currentPageJobIds) {
                                deliveredIds.addAll(currentPageJobIds);
                            }
                            if (!deliveredIds.isEmpty()) {
                                // 只标记成功投递的数量（取成功数和缓存数的较小值）
                                int markCount = Math.min(successNum, deliveredIds.size());
                                List<Long> toMark = deliveredIds.subList(0, markCount);
                                job51Service.markDeliveredBatch(toMark);
                                log.info("[51job] 标记已投递 {} 个职位", toMark.size());
                            } else {
                                log.warn("[51job] 当前页没有缓存的jobId，无法标记投递状态");
                            }
                        } catch (Exception e) {
                            log.warn("[51job] 标记投递状态失败: {}", e.getMessage());
                        }
                    } else {
                        log.warn("[51job] 投递成功数量为0或未解析到，不标记投递状态");
                    }

                    // 优先点击“确定/关闭”按钮，其次点右上角关闭，再次退格键
                    try {
                        Locator okBtn = page.locator(".el-dialog__footer button:has-text('确定'), .el-message-box__btns button:has-text('确定')");
                        if (okBtn.count() > 0) {
                            okBtn.first().click();
                        } else {
                            // 1) 点击关闭图标的父按钮
                            Locator iconClose = page.locator("i.el-dialog__close.el-icon.el-icon-close");
                            boolean closed = false;
                            if (iconClose.count() > 0 && iconClose.first().isVisible()) {
                                try {
                                    // 有些站点图标本身不接收点击，点击其父按钮更稳定
                                    iconClose.first().evaluate("el => el.parentElement && el.parentElement.click()");
                                    closed = true;
                                } catch (Exception ignored) {}
                            }
                            // 2) 直接点击 header 关闭按钮（带 aria-label="Close"）
                            if (!closed) {
                                Locator headerBtn = page.locator("button.el-dialog__headerbtn, .el-dialog__header button.el-dialog__headerbtn, button[aria-label='Close']");
                                if (headerBtn.count() > 0 && headerBtn.first().isVisible()) {
                                    try {
                                        headerBtn.first().click(new Locator.ClickOptions().setForce(true).setTimeout(2000));
                                        closed = true;
                                    } catch (Exception ignored) {}
                                }
                            }
                            // 3) JS 兜底点击
                            if (!closed) {
                                try {
                                    page.evaluate("document.querySelector('button.el-dialog__headerbtn')?.click() || document.querySelector('button[aria-label=\\'Close\\']')?.click() ");
                                    closed = true;
                                } catch (Exception ignored) {}
                            }
                            // 4) 最终兜底：按 ESC
                            if (!closed) {
                                page.keyboard().press("Escape");
                            }
                        }
                        PlaywrightUtil.sleep(1);
                    } catch (Exception ignored) {}
                }
            }

            // 统一尝试关闭任何残留的弹框覆盖层
            closeAnyModalOverlays();
            // 弹窗处理后再次检测是否出现“日投递上限”提示
            try {
                if (detectDailyLimitToast51job()) {
                    reachedDailyLimit = true;
                    log.warn("处理成功弹窗后，检测到 51job 日投递上限提示，停止当前页");
                }
            } catch (Exception ignored) {}
        } catch (Exception e) {
            log.debug("未找到投递成功弹窗或处理失败: {}", e.getMessage());
        }
    }

    /**
     * 处理单独投递申请弹窗
     */
    private void handleSeparateDeliveryDialog() {
        try {
            Locator dialogContent = page.locator("//div[@class='el-dialog__body']/span");
            if (dialogContent.count() > 0) {
                String text = dialogContent.textContent();
                if (text != null && text.contains("需要到企业招聘平台单独申请")) {
                    log.info("检测到单独投递申请弹窗，关闭中...");
                    // 关闭弹窗
                    Locator closeButton = page.locator("#app > div > div.post > div > div > div.j_result > div > div:nth-child(2) > div > div:nth-child(2) > div:nth-child(2) > div > div.el-dialog__header > button > i");
                    if (closeButton.count() > 0) {
                        closeButton.click();
                        log.info("成功关闭单独投递申请弹窗");
                    }
                }
            }
        } catch (Exception e) {
            log.debug("未找到单独投递申请弹窗或处理失败: {}", e.getMessage());
        }
    }

    /**
     * 跳转到指定页码（新版 ElementUI 分页器 ul.el-pager li.number）
     */
    private boolean jumpToPage(int pageNum) {
        for (int retry = 0; retry < 3; retry++) {
            try {
                if (shouldStop()) {
                    return false;
                }

                // 跳页前先尝试关闭可能遮挡操作的弹框
                closeAnyModalOverlays();

                Object activeObj = page.evaluate("() => { const a = document.querySelector('ul.el-pager li.number.active'); return a ? (a.innerText || '').trim() : ''; }");
                String active = activeObj == null ? "" : String.valueOf(activeObj).trim();
                if (String.valueOf(pageNum).equals(active)) {
                    return true;
                }

                // 清空上一页缓存数据
                synchronized (currentPageJobIds) {
                    currentPageJobIds.clear();
                }
            currentPageJdMap.clear();
            currentPageDegreeMap.clear();
            currentPageExperienceMap.clear();
            currentPageSalaryMap.clear();

                boolean clicked = Boolean.TRUE.equals(page.evaluate(
                        "(n) => { const lis = Array.from(document.querySelectorAll('ul.el-pager li.number')); const li = lis.find(x => (x.innerText || '').trim() === n); if (li) { li.click(); return true; } return false; }",
                        String.valueOf(pageNum)));
                if (!clicked) {
                    clicked = Boolean.TRUE.equals(page.evaluate(
                            "() => { const b = document.querySelector('div.el-pagination button.btn-next'); if (b && !b.disabled && !(b.className || '').includes('disabled')) { b.click(); return true; } return false; }"));
                }
                if (!clicked) {
                    log.warn("51job 未找到第{}页的分页控件", pageNum);
                    return false;
                }

                boolean ok = false;
                for (int t = 0; t < 20; t++) {
                    sleepMs(500);
                    Object a = page.evaluate("() => { const a = document.querySelector('ul.el-pager li.number.active'); return a ? (a.innerText || '').trim() : ''; }");
                    if (String.valueOf(pageNum).equals(a == null ? "" : String.valueOf(a).trim())) {
                        ok = true;
                        break;
                    }
                }
                if (!ok) {
                    log.warn("51job 翻页后未确认当前页为第{}页", pageNum);
                    return false;
                }

                // 滚动到页面顶部
                page.evaluate("window.scrollTo(0, 0)");
                PlaywrightUtil.sleep(2);

                log.info("成功跳转到第{}页", pageNum);
                return true;
            } catch (Exception e) {
                log.warn("跳转到第{}页失败，重试第{}次: {}", pageNum, retry + 1, e.getMessage());
                PlaywrightUtil.sleep(1);

                // 检查是否出现异常，如果出现则刷新页面
                if (checkAccessVerification()) {
                    return false;
                }
                page.reload();
                PlaywrightUtil.sleep(2);
            }
        }
        return false;
    }

    /**
     * 统一关闭可能出现的弹框覆盖层（ElementUI/VanPopup 等）。
     */
    private void closeAnyModalOverlays() {
        try {
            boolean closedOnce = false;
            for (int t = 0; t < 3; t++) {
                boolean closedThisRound = false;
                Locator headerClose = page.locator("button.el-dialog__headerbtn, button[aria-label='Close']");
                if (headerClose.count() > 0 && headerClose.first().isVisible()) {
                    try {
                        headerClose.first().click(new Locator.ClickOptions().setForce(true).setTimeout(2000));
                        closedThisRound = true;
                    } catch (Exception ignored) {}
                }
                // 直接点击关闭图标或其父按钮
                Locator iconClose = page.locator("i.el-dialog__close.el-icon.el-icon-close");
                if (iconClose.count() > 0 && iconClose.first().isVisible()) {
                    try {
                        iconClose.first().evaluate("el => el.parentElement && el.parentElement.click()");
                        closedThisRound = true;
                    } catch (Exception ignored) {}
                }
                Locator okBtn = page.locator(".el-dialog__footer button:has-text('确定'), .el-message-box__btns button:has-text('确定')");
                if (okBtn.count() > 0 && okBtn.first().isVisible()) {
                    okBtn.first().click();
                    closedThisRound = true;
                }
                // JS 一次性点击所有可能的关闭按钮，作为强兜底
                if (!closedThisRound) {
                    try {
                        page.evaluate("document.querySelectorAll('button.el-dialog__headerbtn, button[aria-label=\\'Close\\']').forEach(b=>b.click())");
                    } catch (Exception ignored) {}
                }
                Locator popupClose = page.locator(".van-popup__close-icon, .van-icon-cross");
                if (popupClose.count() > 0 && popupClose.first().isVisible()) {
                    popupClose.first().click();
                    closedThisRound = true;
                }
                if (!closedThisRound) break;
                closedOnce = true;
                PlaywrightUtil.sleep(1);
            }
            if (closedOnce) {
                // 等待弹层移除
                try { page.waitForSelector(".el-dialog__wrapper, .van-popup", new Page.WaitForSelectorOptions().setState(WaitForSelectorState.DETACHED).setTimeout(2000)); } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            log.debug("关闭弹框覆盖层失败: {}", e.getMessage());
        }
    }

    /**
     * 检查是否需要登录
     */
    private boolean checkNeedLogin() {
        try {
            Locator loginElement = page.locator("//a[contains(@class, 'uname')]");
            if (loginElement.count() > 0) {
                String text = loginElement.textContent();
                return text != null && text.contains("登录");
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 检测 51job 页面是否出现“日投递上限”提示的浮框（短暂存在，需及时检查）。
     */
    private boolean detectDailyLimitToast51job() {
        try {
            String[] kws = new String[]{
                    "今日投递太多", "您今日投递太多", "休息一下明天再来", "达到上限", "次数过多"
            };
            for (String kw : kws) {
                Locator textToast = page.locator("text=" + kw);
                if (textToast.count() > 0 && textToast.first().isVisible()) {
                    return true;
                }
            }
            Locator msg = page.locator(".el-message, .el-message--info, .toast, .message, div[role='alert'], .el-notification__content");
            if (msg.count() > 0) {
                java.util.List<String> texts = new java.util.ArrayList<>();
                try { texts = msg.allInnerTexts(); } catch (Exception ignored) {}
                for (String t : texts) {
                    if (t == null) continue;
                    String tt = t.replace('\n', ' ').trim();
                    for (String kw : kws) {
                        if (tt.contains(kw)) return true;
                    }
                }
            }
            Object foundObj = page.evaluate("() => { const kws = ['今日投递太多','您今日投递太多','休息一下明天再来','达到上限','次数过多']; const bodyText = document.body ? (document.body.innerText || '') : ''; return kws.some(k=>bodyText.includes(k)); }");
            if (foundObj instanceof Boolean) {
                return (Boolean) foundObj;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 检查是否出现访问验证
     */
    private boolean checkAccessVerification() {
        try {
            Locator wafTitle = page.locator("//p[@class='waf-nc-title']");
            Locator wafScript = page.locator("script[name^='aliyunwaf_']");
            Locator verifyText = page.locator("text=访问验证, text=请按住滑块");
            if ((wafTitle.count() > 0 && wafTitle.first().isVisible()) || wafScript.count() > 0 || verifyText.count() > 0) {
                log.error("出现访问验证，需要手动处理");
                verifyDetected = true;
                return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 检测 51job 页面是否显示“无职位/没有符合条件的职位”等提示。
     */
    private boolean detectNoJobs51job() {
        try {
            String[] kws = new String[]{
                    "暂无职位", "没有符合条件的职位", "暂无符合条件职位", "暂无符合职位", "暂无相关职位"
            };
            for (String kw : kws) {
                Locator t = page.locator("text=" + kw);
                if (t.count() > 0 && t.first().isVisible()) {
                    return true;
                }
            }
            // 常见空态容器（若存在则进一步通过文本确认）
            Locator empty = page.locator(".el-empty, .empty, .no-result, .no_res");
            if (empty.count() > 0) {
                java.util.List<String> texts = new java.util.ArrayList<>();
                try { texts = empty.allInnerTexts(); } catch (Exception ignored) {}
                for (String t : texts) {
                    if (t == null) continue;
                    String tt = t.replace('\n', ' ').trim();
                    for (String kw : kws) {
                        if (tt.contains(kw)) return true;
                    }
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 构建搜索URL
     */
    private String buildSearchUrl(String keyword) {
        StringBuilder url = new StringBuilder(BASE_URL);
        url.append(JobUtils.appendListParam("jobArea", config.getJobArea()));
        url.append(JobUtils.appendListParam("salary", config.getSalary()));
        url.append("&keyword=").append(URLEncoder.encode(keyword == null ? "" : keyword, StandardCharsets.UTF_8));
        return url.toString();
    }

    /**
     * 采集当前页所有岗位的 jobId（解析 jobdetail 链接/数据属性）
     */
    private List<Long> collectJobIdsOnPage() {
        List<Long> ids = new ArrayList<>();
        try {
            // 1) 解析常见 jobdetail 链接形态
            Locator anchors = page.locator(
                    "a[href*='/pc/jobdetail?jobId='], " +
                    "a[href*='/pc/jobdetail'], " +
                    "a[href*='jobs.51job.com/'], " +
                    "a.jname[href]"
            );
            int count = anchors.count();
            for (int i = 0; i < count; i++) {
                try {
                    String href = anchors.nth(i).getAttribute("href");
                    Long id = parseJobIdFromHref(href);
                    if (id != null) ids.add(id);
                } catch (Exception ignored) {}
            }

            // 2) 解析卡片上的数据属性（部分页面存在）
            try {
                Locator cards = page.locator("[data-jobid], [data-analysis-jobid], [data-job-id]");
                int c = cards.count();
                for (int i = 0; i < c; i++) {
                    try {
                        String v = null;
                        Locator card = cards.nth(i);
                        v = v == null ? card.getAttribute("data-jobid") : v;
                        v = v == null ? card.getAttribute("data-analysis-jobid") : v;
                        v = v == null ? card.getAttribute("data-job-id") : v;
                        if (v != null) {
                            try {
                                Long id = Long.parseLong(v.replaceAll("[^0-9]", ""));
                                if (id != null) ids.add(id);
                            } catch (Exception ignored) {}
                        }
                    } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}

            // 去重
            java.util.Set<Long> uniq = new java.util.LinkedHashSet<>(ids);
            ids = new java.util.ArrayList<>(uniq);

            // 记录采集到的数量与部分样例，便于诊断
            try {
                if (!ids.isEmpty()) {
                    String sample = ids.stream().limit(5).map(String::valueOf).collect(java.util.stream.Collectors.joining(", "));
                    log.info("[51job] 当前页采集到 {} 个 jobId, 示例: {}", ids.size(), sample);
                } else {
                    // 采集为空：按用户约定视为达到投递上限/页面结构变化，立即通知并停止
                    log.warn("[51job] 当前页未采集到任何 jobId，可能页面结构变化或选择器不匹配");
                    // 向前端推送警告，便于按钮重置
                    sendProgress("[51job] 当前页未采集到任何 jobId，可能页面结构变化或选择器不匹配", null, null);
                    // 设置达上限标记，外层循环将终止
                    reachedDailyLimit = true;
                }
            } catch (Exception ignored) {}
        } catch (Exception e) {
            log.debug("采集当前页 jobId 失败: {}", e.getMessage());
        }
        return ids;
    }

    private Long parseJobIdFromHref(String href) {
        if (href == null || href.isEmpty()) return null;
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("[?&]jobId=(\\d+)").matcher(href);
            if (m.find()) {
                return Long.parseLong(m.group(1));
            }
            java.util.regex.Matcher m2 = java.util.regex.Pattern.compile("/(\\d+)\\.html").matcher(href);
            if (m2.find()) {
                return Long.parseLong(m2.group(1));
            }
            // 兜底：从路径段中找较长数字片段
            java.util.regex.Matcher m3 = java.util.regex.Pattern.compile("(\\d{5,})").matcher(href);
            if (m3.find()) {
                return Long.parseLong(m3.group(1));
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * 格式化时长
     */
    private String formatDuration(long millis) {
        long seconds = millis / 1000;
        long minutes = seconds / 60;
        long hours = minutes / 60;

        if (hours > 0) {
            return String.format("%d小时%d分钟", hours, minutes % 60);
        } else if (minutes > 0) {
            return String.format("%d分钟%d秒", minutes, seconds % 60);
        } else {
            return String.format("%d秒", seconds);
        }
    }

    /**
     * 发送进度消息
     */
    private void sendProgress(String message, Integer current, Integer total) {
        if (progressCallback != null) {
            progressCallback.accept(message, current, total);
        }
    }

    /**
     * 检查是否应该停止
     */
    private boolean shouldStop() {
        return shouldStopCallback != null && shouldStopCallback.get();
    }

    /**
     * 从 JSON 中取岗位列表（兼容多种命名）
     */
    private JsonNode findJobListFromJson(JsonNode root) {
        JsonNode list = root.path("data").path("items");
        if (!list.isArray()) list = root.path("data").path("jobList");
        if (!list.isArray()) list = root.path("data").path("list");
        if (!list.isArray()) list = root.path("data").path("jobs");
        if (!list.isArray()) list = root.path("resultbody").path("job").path("items");
        if (!list.isArray()) list = root.path("job").path("items");
        if (!list.isArray()) list = root.path("resultbody").path("items");
        return list.isArray() ? list : null;
    }

    /**
     * 从JSON文本中提取jobId列表
     */
    private List<Long> extractJobIdsFromJson(String json) {
        List<Long> jobIds = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) {
            return jobIds;
        }
        
        try {
            ObjectMapper mapper = new ObjectMapper();
            JsonNode root = mapper.readTree(json);
            JsonNode list = findJobListFromJson(root);
            if (list == null) {
                return jobIds;
            }
            
            // 提取每个jobId
            for (JsonNode item : list) {
                JsonNode jobIdNode = item.path("jobId");
                if (!jobIdNode.isMissingNode() && !jobIdNode.isNull()) {
                    try {
                        Long jobId = jobIdNode.asLong();
                        if (jobId != null && jobId > 0) {
                            jobIds.add(jobId);
                        }
                    } catch (Exception e) {
                        // 忽略单个解析失败
                    }
                }
            }
            
        } catch (Exception e) {
            log.warn("[51job] 解析JSON提取jobId失败: {}", e.getMessage());
        }
        
        return jobIds;
    }

    /**
     * 从 51job 搜索接口 JSON 中提取 jobId -> jobDescribe（岗位描述）
     */
    private java.util.Map<Long, String> extractJobDescriptionsFromJson(String json) {
        java.util.Map<Long, String> map = new java.util.HashMap<>();
        if (json == null || json.trim().isEmpty()) {
            return map;
        }
        try {
            ObjectMapper mapper = new ObjectMapper();
            JsonNode root = mapper.readTree(json);
            JsonNode list = findJobListFromJson(root);
            if (list == null) {
                return map;
            }
            for (JsonNode item : list) {
                JsonNode jobIdNode = item.path("jobId");
                if (jobIdNode.isMissingNode() || jobIdNode.isNull()) {
                    continue;
                }
                long id = jobIdNode.asLong();
                String desc = item.path("jobDescribe").asText("");
                if (id > 0 && desc != null && !desc.isBlank()) {
                    map.put(id, desc);
                }
            }
        } catch (Exception e) {
            log.debug("[51job] 解析JSON提取岗位描述失败: {}", e.getMessage());
        }
        return map;
    }

    /**
     * 从 51job 搜索接口 JSON 中提取 jobId -> 学历要求（degreeString）
     */
    private java.util.Map<Long, String> extractJobDegreesFromJson(String json) {
        java.util.Map<Long, String> map = new java.util.HashMap<>();
        if (json == null || json.trim().isEmpty()) {
            return map;
        }
        try {
            ObjectMapper mapper = new ObjectMapper();
            JsonNode root = mapper.readTree(json);
            JsonNode list = findJobListFromJson(root);
            if (list == null) {
                return map;
            }
            for (JsonNode item : list) {
                JsonNode jobIdNode = item.path("jobId");
                if (jobIdNode.isMissingNode() || jobIdNode.isNull()) {
                    continue;
                }
                long id = jobIdNode.asLong();
                String degree = item.path("degreeString").asText("");
                if (degree.isBlank()) degree = item.path("degree").asText("");
                if (degree.isBlank()) degree = item.path("requireEduLevel").asText("");
                if (id > 0 && degree != null && !degree.isBlank()) {
                    map.put(id, degree);
                }
            }
        } catch (Exception e) {
            log.debug("[51job] 解析JSON提取学历要求失败: {}", e.getMessage());
        }
        return map;
    }

    /**
     * 从 51job 搜索接口 JSON 中提取 jobId -> 经验要求（字段名各接口略有差异，逐个兼容）
     */
    private java.util.Map<Long, String> extractJobExperiencesFromJson(String json) {
        java.util.Map<Long, String> map = new java.util.HashMap<>();
        if (json == null || json.trim().isEmpty()) {
            return map;
        }
        String[] fields = {"workYearString", "workYear", "experienceString", "jobExperience", "workExp", "requireWorkExp", "expString"};
        try {
            ObjectMapper mapper = new ObjectMapper();
            JsonNode root = mapper.readTree(json);
            JsonNode list = findJobListFromJson(root);
            if (list == null) {
                return map;
            }
            for (JsonNode item : list) {
                JsonNode jobIdNode = item.path("jobId");
                if (jobIdNode.isMissingNode() || jobIdNode.isNull()) {
                    continue;
                }
                long id = jobIdNode.asLong();
                String exp = "";
                for (String f : fields) {
                    String v = item.path(f).asText("");
                    if (v != null && !v.isBlank()) { exp = v; break; }
                }
                if (id > 0 && !exp.isBlank()) {
                    map.put(id, exp);
                }
            }
        } catch (Exception e) {
            log.debug("[51job] 解析JSON提取经验要求失败: {}", e.getMessage());
        }
        return map;
    }

    /**
     * 从 51job 搜索接口 JSON 中提取 jobId -> 薪资文本
     */
    private java.util.Map<Long, String> extractJobSalariesFromJson(String json) {
        java.util.Map<Long, String> map = new java.util.HashMap<>();
        if (json == null || json.trim().isEmpty()) {
            return map;
        }
        try {
            ObjectMapper mapper = new ObjectMapper();
            JsonNode root = mapper.readTree(json);
            JsonNode list = findJobListFromJson(root);
            if (list == null) {
                return map;
            }
            for (JsonNode item : list) {
                JsonNode jobIdNode = item.path("jobId");
                if (jobIdNode.isMissingNode() || jobIdNode.isNull()) {
                    continue;
                }
                long id = jobIdNode.asLong();
                String salary = item.path("provideSalaryString").asText("");
                if (salary.isBlank()) salary = item.path("salaryDesc").asText("");
                if (salary.isBlank()) salary = item.path("salary").asText("");
                if (salary.isBlank()) salary = item.path("salaryText").asText("");
                if (id > 0 && salary != null && !salary.isBlank()) {
                    map.put(id, salary);
                }
            }
        } catch (Exception e) {
            log.debug("[51job] 解析JSON提取薪资失败: {}", e.getMessage());
        }
        return map;
    }
}
