package com.getjobs.worker.liepin;

import com.getjobs.worker.utils.PlaywrightUtil;
import com.getjobs.worker.match.BlacklistMatcher;
import com.getjobs.worker.match.GreetingGenerator;
import com.getjobs.worker.match.JobMatcher;
import com.getjobs.worker.match.MatchConfigService;
import com.getjobs.worker.match.MatchRules;
import com.getjobs.application.service.LiepinService;
import com.getjobs.application.service.BossService;
import com.getjobs.application.service.AiGreetingService;
import com.getjobs.application.service.ResumeService;
import com.getjobs.application.entity.LiepinEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.WaitForSelectorState;
import com.microsoft.playwright.options.WaitUntilState;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;

// 移除保存页面源码相关的导入
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Collections;
import java.util.Set;
import java.util.function.Supplier;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;

import static com.getjobs.worker.liepin.Locators.*;


/**
 * @author loks666
 * 项目链接: <a href="https://github.com/loks666/get_jobs">https://github.com/loks666/get_jobs</a>
 */
@Slf4j
@Component
@Scope("prototype")
public class Liepin {
    static {
        // 在类加载时就设置日志文件名，确保Logger初始化时能获取到正确的属性
        System.setProperty("log.name", "liepin");
    }

    private int maxPage = 50;
    private final List<String> resultList = new ArrayList<>();
    private final List<LiepinEntity> lastApiEntities = new ArrayList<>();
    private boolean monitoringRegistered = false;
    @Setter
    private LiepinConfig config;
    @Getter
    private Date startDate;
    @Setter
    private Page page;
    @Autowired
    private LiepinService liepinService;
    @Autowired
    private MatchConfigService matchConfigService;
    @Autowired
    private BossService bossService;
    @Autowired
    private AiGreetingService aiGreetingService;
    @Autowired
    private ResumeService resumeService;
    private String currentKeyword = "";
    private Set<String> blacklistCompanies = Collections.emptySet();
    private Set<String> blacklistRecruiters = Collections.emptySet();
    private Set<String> blacklistJobs = Collections.emptySet();

    public interface ProgressCallback {
        void onProgress(String message, Integer current, Integer total);
    }

    @Setter
    private ProgressCallback progressCallback;
    @Setter
    private Supplier<Boolean> shouldStopCallback;

    public void prepare() {
        this.startDate = new Date();
        this.resultList.clear();
        loadBlacklist();

        // 监控猎聘接口请求与返回，输出被拦截的URL（精确匹配PC搜索相关接口）
        if (page != null && !monitoringRegistered) {
            // 请求拦截日志（仅搜索岗位接口）
            page.onRequest(req -> {
                try {
                    String url = req.url();
                    if (url != null && url.contains("com.liepin.searchfront4c.pc-search-job")
                            && !url.contains("com.liepin.searchfront4c.pc-search-job-cond-init")) {
                        // log.info("[拦截][请求] {}", url);
                    }
                } catch (Exception ignored) {}
            });
            page.onResponse((Response response) -> {
                try {
                    String url = response.url();
                    if (url != null && response.status() == 200 &&
                            url.contains("com.liepin.searchfront4c.pc-search-job") &&
                            !url.contains("com.liepin.searchfront4c.pc-search-job-cond-init")) {
                        log.info("[拦截][响应] {}", url);
                        String contentType = null;
                        try { contentType = response.headers().get("content-type"); } catch (Exception ignored) {}
                        if (contentType == null || contentType.contains("application/json")) {
                            String text = response.text();
                            if (text != null && !text.isEmpty()) {
                                // 尝试解析，若结构不符合则在方法内直接返回
                                parseAndPersistLiepinData(text);
                            }
                        }
                    }
                } catch (Exception e) {
                    log.warn("监控猎聘接口响应时发生错误: {}", e.getMessage());
                }
            });
            monitoringRegistered = true;
        }
    }

    private void loadBlacklist() {
        try {
            if (bossService == null) return;
            this.blacklistCompanies = bossService.getBlackCompanies();
            this.blacklistRecruiters = bossService.getBlackRecruiters();
            this.blacklistJobs = bossService.getBlackJobs();
            log.info("猎聘黑名单加载完成：公司 {} 条，岗位 {} 条，HR职位 {} 条",
                    blacklistCompanies.size(), blacklistJobs.size(), blacklistRecruiters.size());
        } catch (Exception e) {
            log.warn("猎聘黑名单加载失败，本次不启用黑名单：{}", e.getMessage());
        }
    }

    public int execute() {
        if (page == null) {
            throw new IllegalStateException("Liepin.page 未设置");
        }
        if (config == null) {
            throw new IllegalStateException("Liepin.config 未设置");
        }

        // 在开始执行前确保已注册接口监听
        prepare();

        List<String> keywords = config.getKeywords();
        if (keywords == null || keywords.isEmpty()) {
            log.warn("未配置关键词，执行结束");
            return 0;
        }

        for (String keyword : keywords) {
            if (shouldStop()) {
                info("收到停止指令，提前结束关键词循环");
                break;
            }
            try {
                submit(keyword);
            } catch (Exception e) {
                log.warn("关键词【{}】投递异常，跳过继续下一个关键词: {}", keyword, e.getMessage());
            }
        }
        return resultList.size();
    }

    // ========== 解析接口JSON并保存到数据库 ==========
    private void parseAndPersistLiepinData(String json) {
        try {
            ObjectMapper mapper = new ObjectMapper();
            JsonNode root = mapper.readTree(json);
            // 兼容两种结构：data.data.jobCardList 或 data.jobCardList
            JsonNode cardList = root.path("data").path("data").path("jobCardList");
            if (!cardList.isArray()) {
                cardList = root.path("data").path("jobCardList");
            }
            if (!cardList.isArray()) {
                return;
            }
            lastApiEntities.clear();
            for (JsonNode item : cardList) {
                JsonNode job = item.path("job");
                JsonNode comp = item.path("comp");
                JsonNode recruiter = item.path("recruiter");

                Long jobId = readLong(job.path("jobId"));
                if (jobId == null) {
                    continue;
                }

                LiepinEntity entity = new LiepinEntity();
                entity.setJobId(jobId);
                entity.setJobTitle(readText(job.path("title")));
                entity.setJobLink(readText(job.path("link")));
                entity.setJobSalaryText(readText(job.path("salary")));
                entity.setJobArea(readText(job.path("dq")));
                entity.setJobEduReq(readText(job.path("requireEduLevel")));
                entity.setJobExpReq(readText(job.path("requireWorkYears")));
                entity.setJobPublishTime(readText(job.path("refreshTime")));

                entity.setCompId(readLong(comp.path("compId")));
                entity.setCompName(readText(comp.path("compName")));
                entity.setCompIndustry(readText(comp.path("compIndustry")));
                entity.setCompScale(readText(comp.path("compScale")));

                entity.setHrId(readText(recruiter.path("recruiterId")));
                entity.setHrName(readText(recruiter.path("recruiterName")));
                entity.setHrTitle(readText(recruiter.path("recruiterTitle")));
                entity.setHrImId(readText(recruiter.path("imId")));

                // 缓存到内存供页面投递显示使用（避免从页面读取文本）
                lastApiEntities.add(entity);
            }
            // 批量持久化：仅不存在时插入，默认 delivered=0
            try {
                liepinService.insertSnapshotsIfNotExistsBatch(lastApiEntities);
            } catch (Exception e) {
                log.warn("批量保存猎聘岗位数据失败: {}", e.getMessage());
            }
        } catch (Exception e) {
            log.warn("解析猎聘JSON失败: {}", e.getMessage());
        }
    }

    private String readText(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        String v = node.asText();
        return (v == null || v.isEmpty()) ? null : v;
    }

    private Long readLong(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        try {
            if (node.isNumber()) {
                long v = node.asLong();
                return v == 0 ? null : v;
            }
            if (node.isTextual()) {
                String t = node.asText();
                if (t == null || t.isEmpty()) return null;
                long v = Long.parseLong(t.trim());
                return v == 0 ? null : v;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private String safeText(String s) {
        if (s == null) return null;
        return s.replaceAll("\n", " ").replaceAll("【 ", "[").replaceAll(" 】", "]");
    }

    private boolean shouldStop() {
        return shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get());
    }

    private void info(String msg) {
        if (progressCallback != null) {
            progressCallback.onProgress(msg, null, null);
        } else {
            log.info(msg);
        }
    }

    private void submit(String keyword) {
        // 清洗关键词：去掉前后引号与多余空白
        String cleanKeyword = keyword == null ? "" : keyword.replace("\"", "").trim();
        currentKeyword = cleanKeyword;
        lastApiEntities.clear();
        String searchUrl = getSearchUrl() + "&key=" + URLEncoder.encode(cleanKeyword, StandardCharsets.UTF_8);
        if (!navigateToSearchWithRetry(searchUrl, cleanKeyword)) {
            return;
        }
        
        // 等待分页元素加载。结果很少/没有结果时可能根本没有分页组件，这不算错误：
        // 不能让它把整个关键词任务以 TimeoutError 的形式打断（之前“28实习”就因此失败）。
        try {
            page.waitForSelector(PAGINATION_BOX, new Page.WaitForSelectorOptions().setTimeout(10000));
        } catch (Exception e) {
            log.warn("[{}] 未等到分页组件（可能无结果或结果只有一页），按单页继续", cleanKeyword);
        }
        Locator paginationBox = page.locator(PAGINATION_BOX);
        if (paginationBox.count() > 0) {
            Locator lis = paginationBox.locator("li");
            setMaxPage(lis);
        } else {
            maxPage = 1;
        }
        
        for (int i = 0; i < maxPage; i++) {
            if (shouldStop()) {
                info("收到停止指令，结束分页循环");
                return;
            }
            try {
                // 尝试关闭订阅弹窗
                Locator closeBtn = page.locator(SUBSCRIBE_CLOSE_BTN);
                if (closeBtn.count() > 0) {
                    closeBtn.click();
                }
            } catch (Exception ignored) {
            }
            
            // 等待岗位卡片挂载（不要求可见，避免因遮挡造成超时）；没卡片说明该关键词无结果，直接结束
            try {
                page.waitForSelector(
                    JOB_CARDS,
                    new Page.WaitForSelectorOptions()
                        .setState(WaitForSelectorState.ATTACHED)
                        .setTimeout(15000)
                );
            } catch (Exception e) {
                log.warn("[{}] 未找到岗位卡片，跳过该关键词", cleanKeyword);
                return;
            }
            // 接口响应在卡片渲染前就已到达并被 onResponse 处理，这里不能再等 30 秒默认超时，
            // 否则每页白白卡住半分钟。lastApiEntities 为空时才短暂等一下。
            if (lastApiEntities.isEmpty()) {
                try {
                    page.waitForResponse(r -> {
                        try {
                            String u = r.url();
                            return u != null && u.contains("com.liepin.searchfront4c.pc-search-job") && r.status() == 200;
                        } catch (Exception ignored) { return false; }
                    }, new Page.WaitForResponseOptions().setTimeout(3000), () -> {});
                } catch (Exception ignored) {}
            }
            if (isSecurityCheckPage()) {
                log.warn("[{}] 猎聘触发安全验证，终止当前关键词", cleanKeyword);
                return;
            }
            info(String.format("正在投递【%s】第【%d】页...", cleanKeyword, i + 1));
            submitJob();
            info(String.format("已投递第【%d】页所有的岗位...", i + 1));
            
            // 查找下一页按钮（AntD v5 结构）
            paginationBox = page.locator(PAGINATION_BOX);
            Locator nextLi = paginationBox.locator(NEXT_PAGE);
            if (nextLi.count() > 0) {
                String cls = nextLi.first().getAttribute("class");
                boolean disabled = cls != null && cls.contains("ant-pagination-disabled");
                if (!disabled) {
                    lastApiEntities.clear(); // 下一页接口数据到达前不要沿用上一页的
                    Locator btn = nextLi.first().locator("button.ant-pagination-item-link");
                    if (btn.count() > 0) {
                        btn.first().click();
                    } else {
                        nextLi.first().click();
                    }
                } else {
                    break;
                }
            } else {
                break;
            }
        }
        info(String.format("【%s】关键词投递完成！", cleanKeyword));
    }

    /**
     * 是否被猎聘安全验证 / 风控页拦截（如 safe.liepin.com 行为异常页）
     */
    private boolean isSecurityCheckPage() {
        try {
            String url = page.url();
            if (url != null) {
                String u = url.toLowerCase();
                if (u.contains("safe.liepin.com") || u.contains("captcha") || u.contains("verify")
                        || u.contains("passport.liepin.com")) {
                    return true;
                }
            }
            Object o = page.evaluate("() => { const t = document.body ? (document.body.innerText || '') : ''; return t.includes('行为异常') || t.includes('安全验证') || t.includes('请完成验证') || t.includes('验证中心'); }");
            return Boolean.TRUE.equals(o);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 打开搜索页；遇到安全验证页时等待后重试，最多 3 次
     */
    private boolean navigateToSearchWithRetry(String searchUrl, String cleanKeyword) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            page.navigate(searchUrl);
            PlaywrightUtil.sleep(2);
            if (!isSecurityCheckPage()) {
                return true;
            }
            log.warn("[{}] 猎聘触发安全验证（第 {}/3 次），等待后重试：{}", cleanKeyword, attempt, page.url());
            if (attempt < 3) {
                PlaywrightUtil.sleep(attempt * 6);
            }
        }
        log.warn("[{}] 猎聘安全验证未解除，跳过该关键词", cleanKeyword);
        return false;
    }

    private String getSearchUrl() {
        String baseUrl = "https://www.liepin.com/zhaopin/?";
        StringBuilder sb = new StringBuilder(baseUrl);
        // 直接拼接参数，参数为空则忽略
        if (config.getCityCode() != null && !config.getCityCode().isEmpty()) {
            sb.append("city=").append(config.getCityCode()).append("&");
            sb.append("dq=").append(config.getCityCode()).append("&");
        }
        if (config.getSalary() != null && !config.getSalary().isEmpty()) {
            sb.append("salary=").append(config.getSalary()).append("&");
        }
        sb.append("currentPage=0");
        return sb.toString();
    }

    private void setMaxPage(Locator lis) {
        try {
            int count = lis.count();
            if (count >= 2) {
                String pageText = lis.nth(count - 2).textContent();
                int page = Integer.parseInt(pageText);
                if (page > 1) {
                    maxPage = page;
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void submitJob() {
        // 获取hr数量
        Locator jobCards = page.locator(JOB_CARDS);
        int count = jobCards.count();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (shouldStop()) {
                info("收到停止指令，结束卡片遍历");
                return;
            }
            // 获取当前岗位卡片（用于后续操作与缺省展示）
            Locator currentJobCard = page.locator(JOB_CARDS).nth(i);
            // 从接口数据获取展示所需字段，若接口数据缺失则使用缺省占位，仍尝试打招呼
            String jobName = null;
            String companyName = null;
            String salary = null;
            String recruiterName = null;
            if (i < lastApiEntities.size()) {
                LiepinEntity apiEntity = lastApiEntities.get(i);
                jobName = safeText(apiEntity.getJobTitle());
                companyName = safeText(apiEntity.getCompName());
                salary = safeText(apiEntity.getJobSalaryText());
                recruiterName = safeText(apiEntity.getHrName());
            }
            if (recruiterName == null) recruiterName = "HR";
            if (jobName == null) jobName = "岗位";
            if (companyName == null) companyName = "公司";
            if (salary == null) salary = "";

            // 提取 jobId（用于去重与更新投递状态）、链接与发布时间
            Long jobIdForUpdate = null;
            String jobLink = null;
            String publishTime = null;
            String degreeReq = null;
            String expReq = null;
            if (i < lastApiEntities.size()) {
                LiepinEntity apiEntity = lastApiEntities.get(i);
                jobIdForUpdate = apiEntity.getJobId();
                jobLink = apiEntity.getJobLink();
                publishTime = apiEntity.getJobPublishTime();
                degreeReq = apiEntity.getJobEduReq();
                expReq = apiEntity.getJobExpReq();
            }
            if (jobIdForUpdate == null) {
                jobIdForUpdate = extractJobIdFromCard(currentJobCard);
            }

            // 已投递过的岗位跳过，避免重复消耗沟通机会
            if (jobIdForUpdate != null && liepinService.isDelivered(jobIdForUpdate)) {
                log.debug("岗位已投递过，跳过：{} - {}", companyName, jobName);
                continue;
            }

            // 黑名单过滤：公司 / 岗位 / HR 职位（与 Boss 共用同一份黑名单）
            String companyHit = BlacklistMatcher.firstHit(blacklistCompanies, companyName);
            if (companyHit != null) {
                log.info("被过滤（猎聘）：公司黑名单命中「{}」 | 公司：{} | 岗位：{}", companyHit, companyName, jobName);
                continue;
            }
            String jobHit = BlacklistMatcher.firstHit(blacklistJobs, jobName);
            if (jobHit != null) {
                log.info("被过滤（猎聘）：岗位黑名单命中「{}」 | 公司：{} | 岗位：{}", jobHit, companyName, jobName);
                continue;
            }
            String hrHit = BlacklistMatcher.firstHit(blacklistRecruiters, recruiterName);
            if (hrHit != null) {
                log.info("被过滤（猎聘）：HR黑名单命中「{}」 | 公司：{} | 岗位：{} | HR：{}", hrHit, companyName, jobName, recruiterName);
                continue;
            }

            // 本地选岗匹配 + 打招呼语（AI 按 JD 生成，失败回退本地模板）
            MatchRules matchRules = matchConfigService != null ? matchConfigService.getRules() : null;
            String jdText = "";
            String localGreeting = null;
            if (matchRules != null && matchRules.usable()) {
                if (JobMatcher.isTooOld(matchRules, publishTime)) {
                    log.debug("岗位发布时间过旧，跳过：{} - {} ({})", companyName, jobName, publishTime);
                    continue;
                }
                jdText = fetchJobDescription(jobLink);
                JobMatcher.Result mr = JobMatcher.evaluate(matchRules, jobName, jdText, companyName, degreeReq, salary, expReq);
                if (!mr.pass()) {
                    log.info("被过滤（猎聘）：岗位匹配度不足 | 公司：{} | 岗位：{} | {}", companyName, jobName, mr.reason());
                    continue;
                }
                log.debug("通过选岗（猎聘）：{} - {} | {}", companyName, jobName, mr.reason());
            }
            boolean aiEnabled = aiGreetingService != null && aiGreetingService.isEnabled();
            if (aiEnabled) {
                if (jdText.isEmpty()) jdText = fetchJobDescription(jobLink);
                if (!jdText.isEmpty()) {
                    AiGreetingService.Decision decision = aiGreetingService.generate("猎聘", currentKeyword, jobName, jdText);
                    if (decision.skipCurrentJob()) {
                        log.info("AI判定不合适，跳过（猎聘）：{} - {}", companyName, jobName);
                        continue;
                    }
                    localGreeting = decision.message();
                }
            }
            if (localGreeting == null || localGreeting.isBlank()) {
                if (matchRules != null && matchRules.usable()) {
                    localGreeting = GreetingGenerator.generate(matchRules.getGreeting(), jobName, jdText);
                }
            }
            // 生成 AI 定制简历并上传为猎聘附件简历（必须成功才投递：没有对口附件简历的岗位不投）
            ResumeService.ResumeResult tailoredResume = prepareTailoredResume(jobName, companyName, jdText);
            if (tailoredResume == null || !tailoredResume.success()) {
                log.warn("猎聘：AI定制附件简历未就绪，跳过该岗位不投递：{} - {}", companyName, jobName);
                continue;
            }
            
            try {
                // 使用JavaScript滚动到卡片位置，更稳定
                try {
                    // 先滚动到卡片位置
                    page.evaluate("(element) => element.scrollIntoView({behavior: 'instant', block: 'center'})", currentJobCard.elementHandle());
                    // PlaywrightUtil.sleep(1); // 等待滚动完成
                    
                    // 再次确保元素在视窗中
                    page.evaluate("(element) => { const rect = element.getBoundingClientRect(); if (rect.top < 0 || rect.bottom > window.innerHeight) { element.scrollIntoView({behavior: 'instant', block: 'center'}); } }", currentJobCard.elementHandle());
                    // PlaywrightUtil.sleep(1);
                } catch (Exception scrollError) {
                    log.warn("JavaScript滚动失败，尝试页面滚动: {}", scrollError.getMessage());
                    // 备用方案：滚动页面到大概位置
                    page.evaluate("window.scrollBy(0, " + (i * 200) + ")");
                    // PlaywrightUtil.sleep(1);
                }
                
                // 查找HR区域 - 尝试多种可能的HR标签选择器
                Locator hrArea = null;
                String[] hrSelectors = {
                    ".recruiter-info-box",  // 根据页面源码，这是主要的HR区域类名
                    ".recruiter-info, .hr-info, .contact-info",
                    "[class*='recruiter'], [class*='hr-'], [class*='contact']",
                    ".job-card-footer, .card-footer",
                    ".job-bottom, .bottom-info"
                };
                
                for (String selector : hrSelectors) {
                    Locator tempHrArea = currentJobCard.locator(selector);
                    if (tempHrArea.count() > 0) {
                        hrArea = tempHrArea.first();
                        log.debug("找到HR区域，使用选择器: {}", selector);
                        break;
                    }
                }
                
                // 如果找不到特定的HR区域，使用整个卡片
                if (hrArea == null) {
                    log.debug("未找到特定HR区域，使用整个岗位卡片");
                    hrArea = currentJobCard;
                }
                
                // 鼠标悬停到HR区域，触发按钮显示 - 简化悬停逻辑
                boolean hoverSuccess = false;
                int hoverRetries = 3;
                for (int retry = 0; retry < hoverRetries; retry++) {
                    try {
                        // 检查HR区域是否可见，如果不可见则跳过悬停
                        if (!hrArea.isVisible()) {
                            log.debug("HR区域不可见，跳过悬停操作");
                            hoverSuccess = true; // 设为成功，继续后续流程
                            break;
                        }
                        
                        // 直接悬停，不再进行复杂的微调
                        hrArea.hover(new Locator.HoverOptions().setTimeout(5000));
                        hoverSuccess = true;
                        break;
                    } catch (Exception hoverError) {
                        log.warn("第{}次悬停失败: {}", retry + 1, hoverError.getMessage());
                        if (retry < hoverRetries - 1) {
                            // 重试前重新滚动确保元素可见
                            try {
                                page.evaluate("(element) => element.scrollIntoView({behavior: 'instant', block: 'center'})", currentJobCard.elementHandle());
                                Thread.sleep(500); // 等待滚动完成
                            } catch (Exception e) {
                                log.warn("重试前滚动失败: {}", e.getMessage());
                            }
                        }
                    }
                }
                
                if (!hoverSuccess) {
                    log.warn("悬停操作失败，但继续查找按钮");
                    // 不再跳过，而是继续查找按钮，因为有些按钮可能不需要悬停就能显示
                }
                
                // PlaywrightUtil.sleep(1); // 等待按钮显示
                
                // 获取hr名字
                // 已从接口获取 HR 名字，无需再从页面读
                
            } catch (Exception e) {
                log.error("处理岗位卡片失败: {}", e.getMessage());
                continue;
            }
            
            // 查找聊一聊按钮
            Locator button = null;
            String buttonText = "";
            try {
                // 在当前岗位卡片中查找按钮，尝试多种选择器
                
                String[] buttonSelectors = {
                    "button.ant-btn.ant-btn-primary.ant-btn-round",
                    "button.ant-btn.ant-btn-round.ant-btn-primary", 
                    "button[class*='ant-btn'][class*='primary']",
                    "button[class*='ant-btn'][class*='round']",
                    "button[class*='chat'], button[class*='talk']",
                    ".chat-btn, .talk-btn, .contact-btn",
                    "button:has-text('聊一聊')",
                    "button" // 最后尝试所有按钮
                };
                
                for (String selector : buttonSelectors) {
                    try {
                        Locator tempButtons = currentJobCard.locator(selector);
                        int buttonCount = tempButtons.count();
                        log.debug("选择器 '{}' 找到 {} 个按钮", selector, buttonCount);
                        
                        for (int j = 0; j < buttonCount; j++) {
                            Locator tempButton = tempButtons.nth(j);
                            try {
                                if (tempButton.isVisible()) {
                                    String text = tempButton.textContent();
                                    log.debug("按钮文本: '{}'", text);
                                    if (text != null && !text.trim().isEmpty()) {
                                        button = tempButton;
                                        buttonText = text.trim();
                                        // 聊一聊 / 立即沟通 都算发起沟通按钮（猎聘改版后文案有变化）
                                        if (isChatButtonText(text)) {
                                            log.debug("找到目标按钮: '{}'", text);
                                            break;
                                        }
                                    }
                                }
                            } catch (Exception ignore) {
                                log.debug("获取按钮文本失败: {}", ignore.getMessage());
                            }
                        }
                        
                        if (button != null && isChatButtonText(buttonText)) {
                            break;
                        }
                    } catch (Exception e) {
                        log.debug("选择器 '{}' 查找失败: {}", selector, e.getMessage());
                    }
                }
                
            } catch (Exception e) {
                log.error("查找按钮失败: {}", e.getMessage());
                // 不再保存页面源码
                continue;
            }

            // 兜底：猎聘改版后按钮可能不是 <button>，或需要 hover 后才渲染 —— 用 JS 在卡片内/附近扫描聊天按钮
            if (button == null || !isChatButtonText(buttonText)) {
                Locator jsButton = findChatButtonByJs(currentJobCard);
                if (jsButton != null) {
                    try {
                        String jsText = jsButton.textContent();
                        if (jsText != null && !jsText.trim().isEmpty()) {
                            button = jsButton;
                            buttonText = jsText.trim();
                        }
                    } catch (Exception ignore) {}
                }
            }

            // 新版搜索页（双栏）：卡片本身没有聊天按钮，点击卡片后右侧详情面板才出现「聊一聊」
            if (button == null || !isChatButtonText(buttonText)) {
                try {
                    page.evaluate("(el) => el.click()", currentJobCard.elementHandle());
                    PlaywrightUtil.sleep(2);
                    String[] detailSelectors = {
                            "button:has-text('聊一聊')",
                            "button:has-text('立即沟通')",
                            "button:has-text('继续聊')"
                    };
                    for (String sel : detailSelectors) {
                        try {
                            Locator temp = page.locator(sel).first();
                            if (temp.count() > 0 && temp.isVisible()) {
                                String text = temp.textContent();
                                if (text != null && !text.trim().isEmpty()) {
                                    button = temp;
                                    buttonText = text.trim();
                                    log.debug("详情面板找到聊天按钮: '{}'", buttonText);
                                    break;
                                }
                            }
                        } catch (Exception ignore) {}
                    }
                } catch (Exception detailErr) {
                    log.debug("猎聘点击卡片/查找详情聊天按钮失败：{}", detailErr.getMessage());
                }
            }
            
            // 检查按钮文本并点击
            if (button != null && isChatButtonText(buttonText)) {
                try {
                    // 在点击按钮前进行鼠标微调，先向右移动2像素，再向左移动2像素
                    try {
                        var boundingBox = button.boundingBox();
                        if (boundingBox != null) {
                            double centerX = boundingBox.x + boundingBox.width / 2;
                            double centerY = boundingBox.y + boundingBox.height / 2;
                            
                            // 先移动到按钮中心
                            page.mouse().move(centerX, centerY);
                            Thread.sleep(50);
                            
                            // 向右移动2像素
                            page.mouse().move(centerX + 2, centerY);
                            Thread.sleep(50);
                            
                            // 向左移动2像素（回到中心再向左2像素）
                            page.mouse().move(centerX - 2, centerY);
                            Thread.sleep(50);
                            
                            // 回到中心位置
                            page.mouse().move(centerX, centerY);
                            Thread.sleep(50);
                            
                            log.debug("完成鼠标微调，准备点击按钮");
                        }
                    } catch (Exception moveError) {
                        log.warn("鼠标微调失败，直接点击按钮: {}", moveError.getMessage());
                    }
                    
                    button.click();
                    // PlaywrightUtil.sleep(1); // 等待点击响应
                    
                    // 猎聘会自动发送打招呼语，所以我们只需要关闭聊天窗口
                    try {
                        // 等待聊天界面加载
                        page.waitForSelector(CHAT_HEADER, new Page.WaitForSelectorOptions().setTimeout(3000));

                        // 新版弹窗先出现容器、输入框稍后渲染，等输入框出现再发送
                        try {
                            page.waitForSelector(".im-ui-textarea, textarea.ant-im-input, textarea[placeholder*='输入']",
                                    new Page.WaitForSelectorOptions().setTimeout(5000));
                        } catch (Exception ignoreInput) {}

                        // 发送本地生成的打招呼语（如有），失败不影响投递结果
                        sendLocalGreeting(localGreeting);
                        // 通过聊天窗口的「发简历」发送 AI 定制附件简历
                        if (tailoredResume != null && tailoredResume.success()) {
                            sendTailoredResumeInChat(tailoredResume.fileName());
                        }
                        
                        // 直接关闭聊天窗口（兼容新版 .im-ui-basic-chat-modal 与旧版 .__im_basic__header-wrap）
                        Locator close = page.locator(CHAT_CLOSE);
                        if (close.count() > 0) {
                            PlaywrightUtil.sleep(1);
                            close.first().click();
                        }
                        // 关闭可能同时打开的「我的沟通」侧边抽屉，避免挡住后续岗位的点击
                        try {
                            Locator drawerClose = page.locator(".ant-im-drawer .ant-im-drawer-close, .ant-im-drawer-close");
                            if (drawerClose.count() > 0 && drawerClose.first().isVisible()) {
                                drawerClose.first().click();
                            }
                        } catch (Exception ignoredDrawer) {}
                        
                        resultList.add(sb.append("【").append(companyName).append(" ").append(jobName).append(" ").append(salary).append(" ").append(recruiterName).append(" ").append("】").toString());
                        sb.setLength(0);
                        // 点击成功后标记为已投递
                        if (jobIdForUpdate != null) {
                            liepinService.markDelivered(jobIdForUpdate);
                        }
                        
                    } catch (Exception e) {
                        log.warn("关闭聊天窗口失败，但投递可能已成功: {}", e.getMessage());
                        // 即使关闭失败，也认为投递成功
                        resultList.add(sb.append("【").append(companyName).append(" ").append(jobName).append(" ").append(salary).append(" ").append(recruiterName).append(" ").append("】").toString());
                        sb.setLength(0);
                        if (jobIdForUpdate != null) {
                            liepinService.markDelivered(jobIdForUpdate);
                        }
                    }
                    
                } catch (Exception e) {
                    log.error("点击按钮失败: {}", e.getMessage());
                }
            } else {
                // 如果按钮是“继续聊”，视为已投递
                if (button != null && buttonText.contains("继续聊") && jobIdForUpdate != null) {
                    liepinService.markDelivered(jobIdForUpdate);
                }
                if (button != null) {
                    log.info("跳过岗位（按钮文本不匹配）: 【{}】的【{}·{}】岗位，按钮文本: '{}'", companyName, jobName, salary, buttonText);
                } else {
                    log.warn("猎聘未找到可点击的聊天按钮（已通过匹配）：公司：{} | 岗位：{}", companyName, jobName);
                }
            }
        }
    }

    // 从岗位卡片的 data 属性中提取 jobId（兼容 lastApiEntities 缺失场景）
    private Long extractJobIdFromCard(Locator card) {
        try {
            // 新版页面：jobId 在"聊一聊"容器的 data-tlg-ext 里（%7B%22jobId%22%3A%22...）
            Locator chatBox = card.locator("[data-tlg-elem-id='c_pc_search_job_listcard_chat_btn']");
            if (chatBox.count() > 0) {
                String chatExt = chatBox.first().getAttribute("data-tlg-ext");
                if (chatExt != null && !chatExt.isEmpty()) {
                    String decoded = java.net.URLDecoder.decode(chatExt, java.nio.charset.StandardCharsets.UTF_8);
                    String id = new com.fasterxml.jackson.databind.ObjectMapper().readTree(decoded).path("jobId").asText(null);
                    if (id != null && !id.isEmpty()) {
                        return Long.parseLong(id);
                    }
                }
            }
        } catch (Exception ignore) {}
        try {
            String ext = card.getAttribute("data-tlg-ext");
            if (ext != null && !ext.isEmpty()) {
                try {
                    String decoded = java.net.URLDecoder.decode(ext, java.nio.charset.StandardCharsets.UTF_8);
                    com.fasterxml.jackson.databind.JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(decoded);
                    String jobIdStr = node.path("jobId").asText(null);
                    if (jobIdStr != null && !jobIdStr.isEmpty()) {
                        return Long.parseLong(jobIdStr);
                    }
                } catch (Exception ignore) {
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\\\\"jobId\\\\\":\\\\\"(\\d+)\\\\\"").matcher(ext);
                    if (m.find()) {
                        return Long.parseLong(m.group(1));
                    }
                }
            }
            String scm = card.getAttribute("data-tlg-scm");
            if (scm != null) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("jobId=(\\d+)").matcher(scm);
                if (m.find()) {
                    return Long.parseLong(m.group(1));
                }
            }
        } catch (Exception ignore) {}
        return null;
    }

    /** 猎聘改版后发起沟通按钮文案可能是「聊一聊」或「立即沟通」，两者都视为可点击 */
    private boolean isChatButtonText(String text) {
        if (text == null) return false;
        return text.contains("聊一聊") || text.contains("立即沟通");
    }

    /** 兜底查找猎聘聊天按钮：模拟 hover 事件 + JS 扫描非 button 元素/相邻区域，命中后打标记再用 Locator 点击 */
    private Locator findChatButtonByJs(Locator card) {
        if (card == null) return null;
        try {
            page.evaluate("() => { document.querySelectorAll('[data-aitousu-chat-btn]').forEach(function(e){ e.removeAttribute('data-aitousu-chat-btn'); }); }");
            String text = "";
            for (int attempt = 0; attempt < 5 && text.isEmpty(); attempt++) {
                try {
                    page.evaluate("""
                        (el) => {
                          const r = el.getBoundingClientRect();
                          const cx = Math.min(Math.max(r.left + r.width / 2, 1), Math.max(window.innerWidth - 1, 1));
                          const cy = Math.min(Math.max(r.top + r.height / 2, 1), Math.max(window.innerHeight - 1, 1));
                          const targets = [el];
                          if (el.parentElement) targets.push(el.parentElement);
                          const ap = el.querySelector("[class*='recruiter'], [class*='hr'], [class*='footer'], [class*='action'], [class*='operat']");
                          if (ap) targets.push(ap);
                          const hit = document.elementFromPoint(cx, cy);
                          if (hit) targets.push(hit);
                          for (const t of targets) {
                            for (const type of ['mouseover', 'mousemove', 'mouseenter']) {
                              try { t.dispatchEvent(new MouseEvent(type, { bubbles: type !== 'mouseenter', cancelable: true, view: window, clientX: cx, clientY: cy })); } catch (e) {}
                            }
                            if (typeof PointerEvent === 'function') {
                              for (const type of ['pointerover', 'pointermove', 'pointerenter']) {
                                try { t.dispatchEvent(new PointerEvent(type, { bubbles: type !== 'pointerenter', cancelable: true, view: window, clientX: cx, clientY: cy })); } catch (e) {}
                              }
                            }
                          }
                        }
                        """, card.elementHandle());
                } catch (Exception ignore) {}
                Thread.sleep(400);
                Object res = card.evaluate("""
                        (card) => {
                          const re = /聊一聊|立即沟通/;
                          const visible = (el) => {
                            const r = el.getBoundingClientRect();
                            if (r.width < 2 || r.height < 2) return false;
                            const s = getComputedStyle(el);
                            return s.display !== 'none' && s.visibility !== 'hidden' && parseFloat(s.opacity || '1') > 0;
                          };
                          const scope = card.closest("[class*='jobCardPcContainer'], [class*='job-card-pc-container']") || card.closest('li') || card;
                          const cands = Array.from(scope.querySelectorAll('button, a, [role="button"], span, div'));
                          for (const el of cands) {
                            const t = (el.innerText || el.textContent || '').trim();
                            if (!t || t.length > 30 || !re.test(t)) continue;
                            if (!visible(el)) continue;
                            el.setAttribute('data-aitousu-chat-btn', '1');
                            return t;
                          }
                          const cr = card.getBoundingClientRect();
                          let best = null, bestD = 1e9;
                          for (const el of document.querySelectorAll('button, a, [role="button"]')) {
                            const t = (el.innerText || el.textContent || '').trim();
                            if (!t || t.length > 30 || !re.test(t)) continue;
                            if (!visible(el)) continue;
                            const r = el.getBoundingClientRect();
                            if (r.left < cr.left - 80 || r.right > cr.right + 80 || r.top < cr.top - 80 || r.bottom > cr.bottom + 80) continue;
                            const d = Math.hypot(r.left + r.width / 2 - (cr.left + cr.width / 2), r.top + r.height / 2 - (cr.top + cr.height / 2));
                            if (d < bestD) { bestD = d; best = el; }
                          }
                          if (best) { best.setAttribute('data-aitousu-chat-btn', '1'); return (best.innerText || best.textContent || '').trim(); }
                          return '';
                        }
                        """);
                text = res == null ? "" : String.valueOf(res).trim();
            }
            if (text.isEmpty()) return null;
            Locator marked = page.locator("[data-aitousu-chat-btn]").first();
            if (marked.count() == 0) return null;
            log.debug("JS 兜底找到聊天按钮: '{}'", text);
            return marked;
        } catch (Exception e) {
            log.debug("JS 查找聊天按钮失败: {}", e.getMessage());
            return null;
        }
    }

    /** 抓取猎聘岗位详情页 JD 纯文本（失败时返回空串，不影响主流程） */
    private String fetchJobDescription(String jobLink) {
        if (jobLink == null || jobLink.isBlank()) return "";
        try {
            Object res = page.evaluate(
                    "async (link) => { try {" +
                    "  const r = await fetch(link, { credentials: 'include' });" +
                    "  if (!r.ok) return '';" +
                    "  const html = await r.text();" +
                    "  const doc = new DOMParser().parseFromString(html, 'text/html');" +
                    "  const el = doc.querySelector(\"[class*='job-intro-content'], .introduce-content, [class*='job-description'], .job-description, .job-intro, [class*='describe-content']\") || doc.body;" +
                    "  return el ? (el.textContent || '').slice(0, 6000) : '';" +
                    "} catch (e) { return ''; } }",
                    jobLink);
            return res == null ? "" : JobMatcher.stripHtml(String.valueOf(res));
        } catch (Exception e) {
            log.debug("猎聘 JD 抓取失败：{}", e.getMessage());
            return "";
        }
    }

    /** 在刚打开的聊天窗口中发送本地生成的打招呼语（失败只记日志，不影响投递结果） */
    private void sendLocalGreeting(String greeting) {
        if (greeting == null || greeting.isBlank()) return;
        try {
            String[] candidates = {
                    "textarea.im-ui-textarea",
                    "textarea.ant-im-input",
                    "textarea[placeholder*='输入']",
                    "textarea[placeholder*='消息']",
                    ".im-ui-basic-chat-modal [contenteditable='true']",
                    "[contenteditable='true']",
                    "textarea"
            };
            Locator input = findVisibleLast(candidates);
            if (input == null) {
                log.warn("猎聘未找到聊天输入框，跳过后发送本地打招呼语");
                return;
            }
            input.click();
            try {
                input.fill(greeting);
            } catch (Exception e) {
                // contenteditable 可能不支持 fill，退化为按键输入
                input.pressSequentially(greeting);
            }
            PlaywrightUtil.sleep(1);
            String[] sendSelectors = {
                    "button.im-ui-basic-send-btn",
                    "button:has-text('发送')",
                    "[class*='send-btn']",
                    "[class*='sendBtn']",
                    "button[class*='send']"
            };
            Locator sendBtn = findVisibleLast(sendSelectors);
            boolean sent = false;
            if (sendBtn != null) {
                sendBtn.click();
                sent = true;
            }
            if (!sent) {
                input.press("Enter");
            }
            PlaywrightUtil.sleep(1);
            log.info("猎聘已发送打招呼语：{}", greeting);
        } catch (Exception e) {
            log.warn("发送猎聘打招呼语失败：{}", e.getMessage());
        }
    }

    /**
     * 生成 AI 定制简历并上传到猎聘「附件简历」（最多 3 份：先删旧的 AI 生成 PDF，再上传新的）。
     * 返回的 ResumeResult.fileName() 是实际上传时的文件名（猎聘要求不含扩展名不超过 20 字）。
     */
    private ResumeService.ResumeResult prepareTailoredResume(String jobName, String companyName, String jdText) {
        if (resumeService == null) return null;
        try {
            ResumeService.ResumeResult rr = resumeService.generate("猎聘", jobName, companyName, jdText == null ? "" : jdText);
            if (rr == null || !rr.success()) {
                log.warn("猎聘定制简历生成失败：{} - {}：{}", companyName, jobName, rr == null ? "null" : rr.message());
                return null;
            }
            log.info("猎聘AI定制简历已生成：{} | {}", companyName, rr.fileName());
            String name = rr.fileName();
            String base = name.endsWith(".pdf") ? name.substring(0, name.length() - 4) : name;
            String uploadBase = base.length() > 20 ? base.substring(0, 20) : base;
            String uploadPath = rr.path();
            if (!uploadBase.equals(base)) {
                Path src = Paths.get(rr.path());
                Path dst = src.resolveSibling(uploadBase + ".pdf");
                Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                uploadPath = dst.toString();
            }
            String uploadFile = uploadBase + ".pdf";
            boolean ok = uploadTailoredResumeToLiepin(uploadPath, uploadFile);
            if (!ok) {
                log.warn("猎聘AI定制简历上传失败：{} - {}", companyName, rr.fileName());
                return null;
            }
            log.info("猎聘AI定制附件简历已上传：{} | {}", companyName, uploadFile);
            return new ResumeService.ResumeResult(true, rr.path(), uploadFile, "OK");
        } catch (Exception e) {
            log.warn("猎聘AI定制简历准备失败：{} - {}：{}", companyName, jobName, e.getMessage());
            return null;
        }
    }

    private static String stripPdfExt(String name) {
        if (name == null) return "";
        String t = name.trim();
        return t.toLowerCase().endsWith(".pdf") ? t.substring(0, t.length() - 4) : t;
    }

    private List<String> listLiepinAttachments(Page p) {
        List<String> out = new ArrayList<>();
        try {
            Object raw = p.evaluate("() => JSON.stringify(Array.from(document.querySelectorAll('.attachmentCard--XzM2N .fileName--XzM2N')).map(e => (e.innerText || '').trim()))");
            if (raw != null) {
                List<?> parsed = new ObjectMapper().readValue(String.valueOf(raw), List.class);
                for (Object o : parsed) if (o != null) out.add(String.valueOf(o));
            }
        } catch (Exception e) {
            log.debug("猎聘读取附件列表失败：{}", e.getMessage());
        }
        return out;
    }

    private void deleteLiepinAttachment(Page p, String fileName) {
        try {
            String base = stripPdfExt(fileName);
            // 省略号是 ant-c-dropdown（hover 触发）：必须用 Playwright 的真实鼠标点击（会先移动指针触发 hover），JS 的 click()/mouseenter 不会展开菜单
            Locator cards = p.locator(".attachmentCard--XzM2N").filter(new Locator.FilterOptions().setHasText(base));
            if (cards.count() == 0) {
                log.warn("猎聘删除附件：未找到附件卡片 {}", fileName);
                return;
            }
            dismissSyncGuideModal(p);
            Locator more = cards.first().locator(".moreIcon--XzBkN").first();
            try {
                more.click(new Locator.ClickOptions().setTimeout(5000));
            } catch (Exception clickErr) {
                // 被引导弹窗遮挡或动画抖动时 Playwright click 会超时 → 关弹窗后用 JS 派发鼠标事件展开菜单
                dismissSyncGuideModal(p);
                PlaywrightUtil.sleep(1);
                p.evaluate("(el) => { el.dispatchEvent(new MouseEvent('mouseenter', {bubbles:true})); el.dispatchEvent(new MouseEvent('mouseover', {bubbles:true})); el.click(); }", more.elementHandle());
                PlaywrightUtil.sleep(1);
            }
            PlaywrightUtil.sleep(1);
            Locator delItem = p.locator(".ant-c-dropdown-menu-item:visible")
                    .filter(new Locator.FilterOptions().setHasText("删除")).first();
            if (delItem.count() == 0) {
                log.warn("猎聘删除附件：下拉菜单未出现「删除」选项 {}", fileName);
                return;
            }
            delItem.click(new Locator.ClickOptions().setTimeout(5000));
            PlaywrightUtil.sleep(1);
            // 确认按钮文案是「确 定」（ant 会在两字中文按钮中间插入空格），用去掉空白后的文本匹配最稳
            Object okClicked = p.evaluate("() => { const btns = Array.from(document.querySelectorAll('.ant-c-modal-confirm button, .ant-c-modal button')).filter(b => b.offsetParent !== null && (b.innerText || '').replace(/\\s+/g, '') === '确定'); if (btns.length) { btns[0].click(); return true; } return false; }");
            if (!Boolean.TRUE.equals(okClicked)) {
                log.warn("猎聘删除附件：未出现确认弹窗 {}", fileName);
                return;
            }
            PlaywrightUtil.sleep(2);
            boolean still = false;
            for (String nm : listLiepinAttachments(p)) {
                if (nm != null && nm.contains(base)) { still = true; break; }
            }
            if (still) {
                log.warn("猎聘删除附件后列表中仍存在：{}", fileName);
            } else {
                log.info("猎聘已删除旧附件简历：{}", fileName);
            }
        } catch (Exception e) {
            log.warn("猎聘删除旧附件简历失败：{}：{}", fileName, e.getMessage());
        }
    }

    private boolean uploadTailoredResumeToLiepin(String filePath, String uploadFile) {
        Page rp = null;
        try {
            String uploadBase = stripPdfExt(uploadFile);
            rp = page.context().newPage();
            rp.setDefaultTimeout(30000);
            rp.navigate("https://c.liepin.com/resume/edit",
                    new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(30000));
            PlaywrightUtil.sleep(3);
            try {
                rp.waitForSelector("#attachment-section, .attachmentCard--XzM2N, [data-testid='attachment-resume-add-btn']",
                        new Page.WaitForSelectorOptions().setTimeout(15000));
            } catch (Exception ignored) {}
            // 0) 关闭「经历可同步至在线简历」引导弹窗（该弹窗延迟出现，会拦截附件卡片上的省略号点击）
            for (int attempt = 0; attempt < 6; attempt++) {
                dismissSyncGuideModal(rp);
                PlaywrightUtil.sleep(1);
            }
            // 1) 删除之前上传的 AI 定制简历（都是 .pdf），腾出位置
            for (String nm : listLiepinAttachments(rp)) {
                if (nm != null && nm.toLowerCase().endsWith(".pdf")) deleteLiepinAttachment(rp, nm);
            }
            // 2) 删除同名旧附件
            for (String nm : listLiepinAttachments(rp)) {
                if (uploadBase.equals(stripPdfExt(nm))) deleteLiepinAttachment(rp, nm);
            }
            // 3) 点 + 打开上传弹窗，选文件上传
            Locator addBtn = rp.locator("[data-testid='attachment-resume-add-btn']").first();
            if (addBtn.count() == 0) {
                log.warn("猎聘上传附件：未找到添加按钮（附件槽位可能仍满）");
                return false;
            }
            addBtn.click(new Locator.ClickOptions().setTimeout(5000));
            PlaywrightUtil.sleep(1);
            rp.waitForSelector(".ant-c-modal input[type=file]", new Page.WaitForSelectorOptions()
                    .setState(WaitForSelectorState.ATTACHED).setTimeout(15000));
            rp.locator(".ant-c-modal input[type=file]").first().setInputFiles(Paths.get(filePath));
            boolean appeared = false;
            for (int i = 0; i < 40; i++) {
                PlaywrightUtil.sleep(1);
                for (String nm : listLiepinAttachments(rp)) {
                    if (uploadBase.equals(stripPdfExt(nm))) { appeared = true; break; }
                }
                if (appeared) break;
            }
            return appeared;
        } catch (Exception e) {
            log.warn("猎聘上传附件简历异常：{}", e.getMessage());
            return false;
        } finally {
            if (rp != null) { try { rp.close(); } catch (Exception ignored) {} }
        }
    }

    /** 关闭猎聘简历页的「经历可同步至在线简历」引导弹窗（用 JS 点关闭，避免遮罩拦截点击） */
    private void dismissSyncGuideModal(Page p) {
        try {
            Object r = p.evaluate("() => { const m = document.querySelector('.guideSyncResumeModal--XzBhN'); if (!m) return 'absent'; if (getComputedStyle(m).display === 'none') return 'hidden'; const b = m.querySelector('.ant-c-modal-close'); if (b) { b.click(); return 'closed'; } return 'nocloser'; }");
            if ("closed".equals(String.valueOf(r))) {
                log.info("猎聘已关闭简历同步引导弹窗");
            }
        } catch (Exception e) {
            log.debug("关闭猎聘简历同步引导弹窗失败：{}", e.getMessage());
        }
    }

    /** 在已打开的猎聘聊天窗里点「发简历」→ 选中 AI 定制附件 → 立即投递 */
    private void sendTailoredResumeInChat(String uploadFile) {
        try {
            String targetBase = stripPdfExt(uploadFile);
            Locator resumeBtn = page.locator(".im-ui-action-button.action-resume").first();
            if (resumeBtn.count() == 0 || !resumeBtn.isVisible()) {
                log.warn("猎聘聊天窗未找到「发简历」按钮，跳过发送AI定制附件简历");
                return;
            }
            try {
                resumeBtn.click(new Locator.ClickOptions().setTimeout(5000));
            } catch (Exception clickErr) {
                // 聊天窗可能在视口外（element is outside of the viewport）→ 退回 JS 点击
                resumeBtn.evaluate("el => el.click()");
            }
            page.waitForSelector(".ant-im-modal:has-text('选择附件简历')", new Page.WaitForSelectorOptions().setTimeout(8000));
            PlaywrightUtil.sleep(1);
            Locator label = page.locator(".ant-im-modal:has-text('选择附件简历') .ant-im-radio-wrapper").filter(new Locator.FilterOptions().setHasText(targetBase)).first();
            if (label.count() == 0) {
                log.warn("猎聘「选择附件简历」弹窗中未找到AI定制简历：{}", targetBase);
                return;
            }
            label.click(new Locator.ClickOptions().setTimeout(5000));
            PlaywrightUtil.sleep(1);
            Locator sendBtn = page.locator(".ant-im-modal:has-text('选择附件简历') button:has-text('立即投递')").first();
            if (sendBtn.count() == 0) {
                log.warn("猎聘「选择附件简历」弹窗中未找到「立即投递」按钮");
                return;
            }
            sendBtn.click(new Locator.ClickOptions().setTimeout(5000));
            PlaywrightUtil.sleep(2);
            log.info("猎聘已发送AI定制附件简历：{}", uploadFile);
        } catch (Exception e) {
            log.warn("猎聘发送AI定制附件简历失败：{}", e.getMessage());
        }
    }

    /**
     * 从选择器里选最后一个可见的匹配元素。
     * 注意：不能对 locator(...).last() 调 count()（Playwright 里 nth 选择器的 count 恒为 0），
     * 必须先在基础 locator 上 count()，再逐个 nth(i) 检查可见性。
     */
    private Locator findVisibleLast(String... selectors) {
        for (String sel : selectors) {
            try {
                Locator all = page.locator(sel);
                int n = all.count();
                for (int i = n - 1; i >= 0; i--) {
                    Locator el = all.nth(i);
                    if (el.isVisible()) return el;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }
}
