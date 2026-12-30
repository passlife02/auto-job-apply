package com.getjobs.worker.zhilian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.getjobs.application.entity.ZhilianJobDataEntity;
import com.getjobs.application.service.AiGreetingService;
import com.getjobs.application.service.BossService;
import com.getjobs.application.service.ResumeService;
import com.getjobs.application.service.ZhilianService;
import com.getjobs.worker.match.BlacklistMatcher;
import com.getjobs.worker.match.GreetingGenerator;
import com.getjobs.worker.match.JobMatcher;
import com.getjobs.worker.match.MatchConfigService;
import com.getjobs.worker.match.MatchRules;
import com.getjobs.worker.utils.Job;
import com.getjobs.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 智联招聘 worker（2026 新版 /jobs/ 搜索页）。
 *
 * <p>新版智联搜索页是 Vue SPA：
 * <ul>
 *   <li>搜索地址：https://www.zhaopin.com/jobs/?kw=关键词[&jl=城市编码]（城市为“不限”时不传 jl）</li>
 *   <li>岗位数据在 window.__INITIAL_STATE__.positionList（含标题、公司、薪资、JD、投递状态）</li>
 *   <li>点击左侧 .job-card 右侧出现 .job-detail-summary，点 .job-detail-summary__apply 立即投递</li>
 *   <li>投递成功会弹 .deliver-greeting-modal（“已向对方发送简历和打招呼语”）</li>
 *   <li>分页为滚动加载/“加载更多”，没有旧版分页器</li>
 * </ul>
 */
@Slf4j
@Component
@Scope("prototype")
@RequiredArgsConstructor
public class ZhiLian {

    private static final String HOME_URL = "https://www.zhaopin.com/jobs/";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** 单关键词最多触发多少次“加载更多” */
    private static final int MAX_LOAD_MORE = 25;

    private static final String READ_STATE_JS = """
            () => {
              const s = window.__INITIAL_STATE__ || {};
              const list = Array.isArray(s.positionList) ? s.positionList : [];
              return {
                hasMore: s.hasMore !== false,
                items: list.map(it => {
                  let desc = '';
                  try {
                    const detailDesc = it && it.jobDetailData && it.jobDetailData.position && it.jobDetailData.position.desc;
                    const posDesc = it && it.position && it.position.desc;
                    if (detailDesc && detailDesc.description) desc = detailDesc.description;
                    else if (posDesc && posDesc.description) desc = posDesc.description;
                    if (!desc && it && it.jobSummary) desc = it.jobSummary;
                  } catch (e) {}
                  const base = (it && it.base) || {};
                  const staff = (it && it.staff) || (it && it.jobDetailData && it.jobDetailData.staff) || {};
                  const staffCard = (it && it.staffCard) || {};
                  return {
                    jobId: String((it && (it.jobId != null ? it.jobId : it.number)) || ''),
                    name: (it && (it.name || it.jobName)) || base.positionName || '',
                    companyName: (it && it.companyName) || '',
                    salary: (it && (it.salary60 || it.salary)) || base.salary || '',
                    city: (it && (it.workCity || it.cityDistrict)) || '',
                    education: (it && it.education) || base.education || '',
                    workingExp: (it && it.workingExp) || '',
                    positionUrl: (it && (it.positionUrl || it.positionURL)) || base.positionUrl || '',
                    applyType: it && it.applyType != null ? String(it.applyType) : '',
                    positionSourceType: it && it.positionSourceType != null ? String(it.positionSourceType) : '',
                    jobStatus: it && it.jobStatus != null ? String(it.jobStatus) : '',
                    hasAppliedPosition: !!(it && it.hasAppliedPosition),
                    atsHumanResource: !!(it && it.atsHumanResource),
                    publishTime: (it && (it.publishTime || it.publishDate)) || (it && it.jobDetailData && it.jobDetailData.position && (it.jobDetailData.position.publishTime || it.jobDetailData.position.publishDate)) || '',
                    hrName: staff.hrName || staff.name || staffCard.hrName || staffCard.name || '',
                    hrTitle: staff.hrTitle || staff.title || staff.hrPosition || staffCard.hrTitle || staffCard.title || staffCard.hrPosition || '',
                    description: desc
                  };
                })
              };
            }
            """;

    private static final String SCROLL_BOTTOM_JS = """
            () => {
              const sels = ['.job-list-panel', '.jobs-list-sort-scroll', '.job-split-layout', '.job-list',
                '.job-list-container', '[class*="job-list"]', '[class*="job-sort-scroll"]'];
              for (const s of sels) {
                try {
                  document.querySelectorAll(s).forEach(el => { el.scrollTop = el.scrollHeight; });
                } catch (e) {}
              }
              try { window.scrollTo(0, document.body ? document.body.scrollHeight : 0); } catch (e) {}
              return true;
            }
            """;

    @Setter
    private Page page;
    @Setter
    private ZhilianConfig config;
    @Setter
    private ProgressCallback progressCallback;
    @Setter
    private Supplier<Boolean> shouldStopCallback;

    @Autowired
    private MatchConfigService matchConfigService;
    @Autowired
    private BossService bossService;
    @Autowired
    private AiGreetingService aiGreetingService;
    @Autowired
    private ResumeService resumeService;
    private String currentKeyword = "";
    private Page imPage;
    private Set<String> blackCompanies = Set.of();
    private Set<String> blackRecruiters = Set.of();
    private Set<String> blackJobs = Set.of();
    private final ZhilianService zhilianService;
    private final List<Job> resultList = new ArrayList<>();
    private boolean isLimit = false;
    private boolean loginRequired = false;
    private LocalDateTime startTime;

    public interface ProgressCallback {
        void accept(String message, Integer current, Integer total);
    }

    public void prepare() {
        this.resultList.clear();
        this.isLimit = false;
        this.loginRequired = false;
        this.startTime = LocalDateTime.now();
        loadBlacklist();
    }

    private void loadBlacklist() {
        try {
            if (bossService == null) return;
            this.blackCompanies = bossService.getBlackCompanies();
            this.blackRecruiters = bossService.getBlackRecruiters();
            this.blackJobs = bossService.getBlackJobs();
            log.info("智联黑名单加载完成：公司 {} 条，岗位 {} 条，HR职位 {} 条",
                    blackCompanies.size(), blackJobs.size(), blackRecruiters.size());
        } catch (Exception e) {
            log.warn("智联黑名单加载失败，本次不启用黑名单：{}", e.getMessage());
        }
    }

    public int execute() {
        if (page == null || config == null) {
            throw new IllegalStateException("智联招聘未初始化 page/config");
        }
        if (shouldStop()) return 0;
        if (startTime == null) startTime = LocalDateTime.now();
        log.info("开始智联招聘投递任务...");
        sendProgress("开始智联招聘投递任务...", null, null);
        closeStaleDetailPages();

        try {
            List<String> keywords = config.getKeywords();
            if (keywords == null || keywords.isEmpty()) {
                log.warn("智联招聘未配置关键词，跳过");
                return 0;
            }

            for (String rawKeyword : keywords) {
                if (shouldStop() || isLimit || loginRequired) break;
                if (rawKeyword == null || rawKeyword.isBlank()) continue;
                try {
                    deliverByKeyword(rawKeyword.trim());
                } catch (Exception e) {
                    log.warn("智联关键词[{}]处理失败: {}", rawKeyword, e.getMessage());
                }
            }

            String msg = String.format("智联招聘投递完成，共投递 %d 个岗位", resultList.size());
            log.info(msg);
            sendProgress(msg, resultList.size(), resultList.size());
            return resultList.size();
        } finally {
            if (imPage != null) {
                try { imPage.close(); } catch (Exception ignored) {}
                imPage = null;
            }
        }
    }

    // ==================== 搜索与分页 ====================

    /**
     * 用“不限”城市时不能传 jl=0（新版会返回“暂未找到”），必须省略该参数。
     */
    private String buildSearchUrl(String keyword) {
        String encoded = URLEncoder.encode(keyword == null ? "" : keyword, StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(HOME_URL).append("?kw=").append(encoded);
        String city = config.getCityCode();
        if (city != null) {
            String c = city.trim();
            if (!c.isEmpty() && !"0".equals(c) && !"不限".equals(c)) {
                sb.append("&jl=").append(c);
            }
        }
        return sb.toString();
    }

    private void deliverByKeyword(String keyword) {
        this.currentKeyword = keyword == null ? "" : keyword;
        String url = buildSearchUrl(keyword);
        log.info("智联搜索关键词: {} -> {}", keyword, url);
        sendProgress("智联搜索关键词: " + keyword, null, null);

        List<Page> pagesBeforeKeyword = new ArrayList<>(page.context().pages());
        page.navigate(url);
        PlaywrightUtil.sleep(2);

        try {
        if (!waitForJobList()) {
            log.warn("智联关键词[{}]未加载到岗位列表（可能无结果或页面结构变化）", keyword);
            return;
        }
        if (isLoginRequired()) {
            loginRequired = true;
            log.warn("智联需要登录，请先登录后再试");
            sendProgress("智联需要登录，请先登录后再试", null, null);
            return;
        }

        Set<String> seenJobIds = new HashSet<>();
        int loadMoreTimes = 0;
        int processed = 0;

        while (!shouldStop() && !isLimit && !loginRequired) {
            StateSnapshot snap = readState();
            if (snap.items.isEmpty()) {
                PlaywrightUtil.sleep(2);
                snap = readState();
            }

            for (int i = 0; i < snap.items.size(); i++) {
                if (shouldStop() || isLimit || loginRequired) return;
                StateItem item = snap.items.get(i);
                if (item.jobId.isEmpty() || item.name.isEmpty()) continue;
                if (!seenJobIds.add(item.jobId)) continue;
                processed++;
                processItem(item, i, processed);
            }

            if (!snap.hasMore) break;
            if (loadMoreTimes >= MAX_LOAD_MORE) break;
            if (!loadMore(snap.items.size())) break;
            loadMoreTimes++;
        }
        log.info("智联关键词[{}]处理完成，累计处理 {} 个岗位，共投递 {} 个", keyword, processed, resultList.size());
        } finally {
            closeExtraPages(pagesBeforeKeyword);
        }
    }

    private boolean waitForJobList() {
        try {
            page.waitForSelector(".job-card, .job-list-panel, .jobs-list-sort-scroll",
                    new Page.WaitForSelectorOptions().setTimeout(15000));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 滚动/点击“加载更多”，直到状态里的 positionList 变长（或确认没有更多） */
    private boolean loadMore(int beforeCount) {
        try {
            for (int attempt = 0; attempt < 3; attempt++) {
                List<Page> pagesBefore = new ArrayList<>(page.context().pages());
                try {
                    // 只点“加载更多”按钮；页面里的“查看更多职位信息”之类的链接点开会
                    // 新开 jobdetail 标签页（实测每个关键词会多开 3 个），不能碰。
                    Locator more = page.locator("button:has-text('加载更多'), a:has-text('加载更多')");
                    if (more.count() > 0 && more.first().isVisible()) {
                        try {
                            more.first().click();
                            PlaywrightUtil.sleep(2);
                        } catch (Exception ignored) {}
                    }
                } catch (Exception ignored) {}
                try {
                    page.evaluate(SCROLL_BOTTOM_JS);
                } catch (Exception ignored) {}
                PlaywrightUtil.sleep(2);
                closeExtraPages(pagesBefore);
                StateSnapshot after = readState();
                if (after.items.size() > beforeCount) return true;
                if (!after.hasMore) return false;
            }
            return false;
        } catch (Exception e) {
            log.debug("智联加载更多失败: {}", e.getMessage());
            return false;
        }
    }

    // ==================== 岗位处理 ====================

    private void processItem(StateItem item, int index, int processedNo) {
        try {
            // 1) 入库（不存在时）
            if (!zhilianService.existsByJobId(item.jobId)) {
                ZhilianJobDataEntity entity = new ZhilianJobDataEntity();
                entity.setJobId(item.jobId);
                entity.setJobTitle(item.name);
                entity.setJobLink(item.positionUrl == null || item.positionUrl.isEmpty()
                        ? "https://www.zhaopin.com/jobdetail/" + item.jobId + ".htm" : item.positionUrl);
                entity.setSalary(item.salary);
                entity.setLocation(item.city);
                entity.setExperience(item.workingExp);
                entity.setDegree(item.education);
                entity.setCompanyName(item.companyName);
                entity.setDeliveryStatus("未投递");
                try {
                    zhilianService.insertJob(entity);
                } catch (Exception ignored) {}
            }

            // 2) 已投递过跳过
            String status = zhilianService.getDeliveryStatusByJobId(item.jobId);
            if ("已投递".equals(status)) {
                log.debug("智联岗位已投递过，跳过：{} - {}", item.companyName, item.name);
                return;
            }
            if (item.hasAppliedPosition) {
                zhilianService.markDeliveredByJobId(item.jobId);
                log.debug("智联平台显示已投递，跳过：{} - {}", item.companyName, item.name);
                return;
            }

            // 2.5) 黑名单过滤：公司 / 岗位 / HR 职位（与 Boss 共用同一份黑名单）
            String companyHit = BlacklistMatcher.firstHit(blackCompanies, item.companyName);
            if (companyHit != null) {
                log.info("被过滤（智联）：公司黑名单命中「{}」 | 公司：{} | 岗位：{}", companyHit, item.companyName, item.name);
                zhilianService.markFilteredByJobId(item.jobId);
                return;
            }
            String jobHit = BlacklistMatcher.firstHit(blackJobs, item.name);
            if (jobHit != null) {
                log.info("被过滤（智联）：岗位黑名单命中「{}」 | 公司：{} | 岗位：{}", jobHit, item.companyName, item.name);
                zhilianService.markFilteredByJobId(item.jobId);
                return;
            }
            String hrHit = BlacklistMatcher.firstHit(blackRecruiters, item.hrTitle);
            if (hrHit == null) hrHit = BlacklistMatcher.firstHit(blackRecruiters, item.hrName);
            if (hrHit != null) {
                log.info("被过滤（智联）：HR黑名单命中「{}」 | 公司：{} | 岗位：{} | HR：{}", hrHit, item.companyName, item.name, item.hrName);
                zhilianService.markFilteredByJobId(item.jobId);
                return;
            }

            // 3) 不可投类型跳过
            if ("4".equals(item.jobStatus) || "105".equals(item.jobStatus)) {
                log.debug("智联岗位已下线/状态不可投，跳过：{} - {}", item.companyName, item.name);
                return;
            }
            if ("4".equals(item.applyType) || "2".equals(item.positionSourceType) || item.atsHumanResource) {
                log.debug("智联岗位需官网/第三方投递或使用 ATS，跳过：{} - {}", item.companyName, item.name);
                return;
            }

            // 4) 本地选岗匹配（标题 + JD）
            String jdText = JobMatcher.stripHtml(item.description);
            MatchRules matchRules = matchConfigService != null ? matchConfigService.getRules() : null;
            if (matchRules != null && matchRules.usable()) {
                if (JobMatcher.isTooOld(matchRules, item.publishTime)) {
                    log.debug("智联岗位发布时间过旧，跳过：{} - {}", item.companyName, item.name);
                    return;
                }
                JobMatcher.Result mr = JobMatcher.evaluate(matchRules, item.name, jdText, item.companyName, item.education, item.salary, item.workingExp);
                if (!mr.pass()) {
                    log.info("被过滤（智联）：岗位匹配度不足 | 公司：{} | 岗位：{} | {}", item.companyName, item.name, mr.reason());
                    zhilianService.markFilteredByJobId(item.jobId);
                    return;
                }
                log.debug("通过选岗（智联）：{} - {} | {}", item.companyName, item.name, mr.reason());
            }

            // 4.5) AI 按职位要求生成打招呼语（智联平台自带招呼语已由平台自动发送，这里补充一条 AI 生成的）
            String aiGreeting = null;
            if (aiGreetingService != null && aiGreetingService.isEnabled() && !jdText.isBlank()) {
                AiGreetingService.Decision decision = aiGreetingService.generate("智联招聘", currentKeyword, item.name, jdText);
                if (decision.skipCurrentJob()) {
                    log.info("AI判定不合适，跳过（智联）：{} - {}", item.companyName, item.name);
                    zhilianService.markFilteredByJobId(item.jobId);
                    return;
                }
                aiGreeting = decision.message();
            }
            // AI 失败/未生成时，用本地规则兜底，确保投递后有一条招呼语
            if ((aiGreeting == null || aiGreeting.isBlank()) && matchRules != null && matchRules.usable()) {
                aiGreeting = GreetingGenerator.generate(matchRules.getGreeting(), item.name, jdText);
            }

            // 4.8) 先按岗位要求生成 AI 定制简历并上传为智联「附件简历」（必须成功才投递）
            ResumeService.ResumeResult tailored = buildTailoredResume(item, jdText);
            boolean tailoredUploaded = tailored != null && uploadTailoredResumeInNewPage(tailored);
            if (!tailoredUploaded) {
                log.warn("智联：AI定制附件简历未就绪，跳过该岗位不投递：{} - {}", item.companyName, item.name);
                return;
            }

            // 5) 点击卡片 → 右侧详情 → 立即投递
            ApplyOutcome outcome = applyItem(item, index);
            if (outcome == ApplyOutcome.APPLIED || outcome == ApplyOutcome.ALREADY_APPLIED) {
                zhilianService.markDeliveredByJobId(item.jobId);
                if (outcome == ApplyOutcome.APPLIED) {
                    Job job = new Job();
                    job.setHref(item.positionUrl);
                    job.setJobName(item.name);
                    job.setCompanyName(item.companyName);
                    job.setSalary(item.salary);
                    job.setJobArea(item.city);
                    job.setJobInfo((item.workingExp == null ? "" : item.workingExp) + " | " + (item.education == null ? "" : item.education));
                    resultList.add(job);
                    log.info("智联已投递：{} | {} | {}", item.companyName, item.name, item.salary);
                    sendProgress("智联已投递：" + item.companyName + " - " + item.name, processedNo, processedNo);
                    // 6) 在 IM 里发送 AI 招呼语 + 已上传的定制附件简历
                    sendGreetingAndResumeViaIm(item, aiGreeting, tailored, true);
                }
            } else if (outcome == ApplyOutcome.FAILED) {
                log.debug("智联投递未成功：{} - {}", item.companyName, item.name);
            }
        } catch (Exception e) {
            log.debug("智联处理岗位异常：{} - {}: {}", item.companyName, item.name, e.getMessage());
        }
    }

    private enum ApplyOutcome { APPLIED, ALREADY_APPLIED, FAILED, SKIPPED }

    private ApplyOutcome applyItem(StateItem item, int index) {
        List<Page> pagesBefore = new ArrayList<>(page.context().pages());
        try {
            Locator cards = page.locator(".job-card");
            Locator card = null;
            if (cards.count() > index) {
                card = cards.nth(index);
            } else if (cards.count() > 0) {
                // 兜底：按标题文本找卡片
                Locator byTitle = page.locator(".job-card").filter(
                        new Locator.FilterOptions().setHasText(item.name));
                if (byTitle.count() > 0) card = byTitle.first();
            }
            if (card == null) {
                log.debug("智联未找到岗位卡片：{}", item.name);
                return ApplyOutcome.SKIPPED;
            }

            card.scrollIntoViewIfNeeded();
            card.evaluate("el => el.click()");
            try {
                page.waitForSelector(".job-detail-summary__apply, .job-detail-summary",
                        new Page.WaitForSelectorOptions().setTimeout(10000));
            } catch (Exception e) {
                log.debug("智联详情面板未出现：{}", item.name);
                return ApplyOutcome.FAILED;
            }
            PlaywrightUtil.sleep(1);

            Locator applyBtn = page.locator("button.job-detail-summary__apply, .job-detail-summary__apply").first();
            if (applyBtn.count() == 0) {
                log.debug("智联未找到投递按钮：{}", item.name);
                return ApplyOutcome.SKIPPED;
            }
            String btnText = safeGetText(applyBtn);
            if (btnText.contains("继续沟通") || btnText.contains("已投递") || btnText.contains("已申请")) {
                return ApplyOutcome.ALREADY_APPLIED;
            }
            if (!btnText.contains("投递")) {
                log.debug("智联投递按钮文案异常（{}）：{}", item.name, btnText);
                return ApplyOutcome.SKIPPED;
            }

            applyBtn.evaluate("el => el.click()");

            // 等待投递反馈（最多约 10 秒）
            for (int i = 0; i < 10; i++) {
                PlaywrightUtil.sleep(1);
                if (isLoginRequired()) {
                    loginRequired = true;
                    log.warn("智联投递时要求登录，停止后续投递");
                    return ApplyOutcome.FAILED;
                }
                if (isLimitReached()) {
                    isLimit = true;
                    log.warn("智联今日投递已达上限，停止后续投递");
                    sendProgress("智联今日投递已达上限", null, null);
                    return ApplyOutcome.FAILED;
                }
                try {
                    Locator modal = page.locator(".deliver-greeting-modal");
                    if (modal.count() > 0 && modal.first().isVisible()) {
                        closeGreetingModal();
                        return ApplyOutcome.APPLIED;
                    }
                } catch (Exception ignored) {}
                String afterText = safeGetText(applyBtn);
                if (afterText.contains("继续沟通") || afterText.contains("已投递") || afterText.contains("已申请")) {
                    return ApplyOutcome.APPLIED;
                }
                String bodyText = "";
                try {
                    Object bt = page.evaluate("() => document.body ? document.body.innerText : ''");
                    bodyText = bt == null ? "" : String.valueOf(bt);
                } catch (Exception ignored) {}
                if (bodyText.contains("投递成功") || bodyText.contains("已向对方发送简历")) {
                    return ApplyOutcome.APPLIED;
                }
            }
            return ApplyOutcome.FAILED;
        } catch (Exception e) {
            log.debug("智联点击投递异常：{} - {}", item.name, e.getMessage());
            return ApplyOutcome.FAILED;
        } finally {
            closeExtraPages(pagesBefore);
        }
    }

    /**
     * 关闭投递过程中新打开的标签页（例如点击卡片后跳出的 jobdetail 页）
     */
    private void closeExtraPages(List<Page> pagesBefore) {
        try {
            for (Page p : new ArrayList<>(page.context().pages())) {
                if (p == page) continue;
                if (pagesBefore.contains(p)) continue;
                try {
                    p.close();
                    log.debug("智联关闭多余标签页: {}", p.url());
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    /**
     * 清理上次遗留的智联职位详情标签页
     */
    private void closeStaleDetailPages() {
        try {
            for (Page p : new ArrayList<>(page.context().pages())) {
                if (p == page) continue;
                String u = "";
                try { u = p.url(); } catch (Exception ignored) {}
                if (u != null && u.contains("zhaopin.com")) {
                    try { p.close(); } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {}
    }

    /** 生成该岗位的 AI 定制简历（PDF），失败返回 null */
    private ResumeService.ResumeResult buildTailoredResume(StateItem item, String jdText) {
        if (resumeService == null || jdText == null || jdText.isBlank()) return null;
        try {
            ResumeService.ResumeResult rr = resumeService.generate("智联招聘", item.name, item.companyName, jdText);
            if (rr == null || !rr.success()) {
                log.warn("智联AI定制简历生成失败：{} - {} | {}", item.companyName, item.name,
                        rr == null ? "null" : rr.message());
                return null;
            }
            log.info("智联AI定制简历已生成：{} | {} | {}", item.companyName, item.name, rr.fileName());
            return rr;
        } catch (Exception e) {
            log.warn("智联AI定制简历生成异常：{} - {}: {}", item.companyName, item.name, e.getMessage());
            return null;
        }
    }

    /** 新开临时标签页把 AI 定制简历上传为智联「附件简历」（在点击投递之前调用；失败则该岗位不投） */
    private boolean uploadTailoredResumeInNewPage(ResumeService.ResumeResult rr) {
        Page up = null;
        try {
            up = page.context().newPage();
            return uploadTailoredResume(up, rr);
        } catch (Exception e) {
            log.warn("智联上传AI定制附件简历异常：{}", e.getMessage());
            return false;
        } finally {
            if (up != null) {
                try { up.close(); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * 智联投递成功后，在临时标签页里：
     *  1) 打开 i.zhaopin.com/im 对应会话，补发 AI 打招呼语；
     *  2) 点「发简历」选择之前已上传的定制附件简历并发送（在线简历的默认发送之外，单独发送附件）。
     */
    private void sendGreetingAndResumeViaIm(StateItem item, String greeting, ResumeService.ResumeResult tailored, boolean preUploaded) {
        boolean hasGreeting = greeting != null && !greeting.isBlank();
        boolean hasTailored = tailored != null && tailored.success()
                && tailored.path() != null && !tailored.path().isBlank();
        if (!hasGreeting && !hasTailored) return;
        Page chat = null;
        boolean uploaded = preUploaded && hasTailored;
        try {
            chat = page.context().newPage();
            chat.navigate("https://i.zhaopin.com/im");
            chat.waitForSelector(".im-session-item",
                    new Page.WaitForSelectorOptions().setTimeout(15000));
            PlaywrightUtil.sleep(1);

            Locator target = waitForImSession(chat, item, 20);
            if (target == null) {
                log.warn("智联AI招呼/简历：未找到对应会话 | 公司：{} | 岗位：{}", item.companyName, item.name);
                return;
            }
            target.click();
            chat.waitForSelector("textarea.im-sender__input",
                    new Page.WaitForSelectorOptions().setTimeout(8000));

            if (hasGreeting) {
                Locator input = chat.locator("textarea.im-sender__input").first();
                input.fill(greeting);
                PlaywrightUtil.sleep(1);
                Locator sendBtn = chat.locator("button.im-sender__send-btn").first();
                if (sendBtn.count() > 0 && sendBtn.isVisible() && sendBtn.isEnabled()) {
                    sendBtn.click();
                } else {
                    input.press("Enter");
                }
                PlaywrightUtil.sleep(1);
                log.info("智联已发送AI招呼语：{} | {} | {}", item.companyName, item.name, greeting);
            }
            if (uploaded) {
                sendTailoredResumeInIm(chat, tailored.fileName());
            }
        } catch (Exception e) {
            log.warn("智联AI招呼/简历发送失败：{} - {}: {}", item.companyName, item.name, e.getMessage());
        } finally {
            if (chat != null) {
                try { chat.close(); } catch (Exception ignored) {}
            }
        }
    }

    /** 上传 AI 定制 PDF 为智联附件简历；附件位满 3 个时先删掉旧的 AI 生成 .pdf 附件腾位 */
    private boolean uploadTailoredResume(Page chat, ResumeService.ResumeResult rr) {
        try {
            chat.navigate("https://i.zhaopin.com/resume");
            chat.waitForSelector(".parse-item, button.upload__button",
                    new Page.WaitForSelectorOptions().setTimeout(15000));
            PlaywrightUtil.sleep(2);
            dismissUploadConfirmModal(chat);

            // 腾位：删除旧的 AI 生成附件（李华-*.pdf）
            for (int attempt = 0; attempt < 6; attempt++) {
                int count = chat.locator(".parse-item").count();
                if (count < 3) break;
                boolean deleted = deleteOldTailoredAttachment(chat);
                if (!deleted) break;
                PlaywrightUtil.sleep(2);
            }

            Locator upBtn = chat.locator("button.upload__button").first();
            if (upBtn.count() == 0 || !upBtn.isVisible()) {
                log.warn("智联定制简历上传失败：未找到「上传新附件」按钮（附件可能已满）");
                return false;
            }
            boolean opened = false;
            for (int attempt = 0; attempt < 5 && !opened; attempt++) {
                dismissUploadConfirmModal(chat);
                try {
                    upBtn.click(new Locator.ClickOptions().setTimeout(5000));
                    opened = true;
                } catch (Exception e) {
                    PlaywrightUtil.sleep(1);
                }
            }
            if (!opened) {
                log.warn("智联定制简历上传失败：点击「上传新附件」被弹窗阻挡");
                return false;
            }
            chat.waitForSelector(".resume-file-upload-file-modal",
                    new Page.WaitForSelectorOptions().setTimeout(10000));
            PlaywrightUtil.sleep(1);

            Locator fileInput = chat.locator(".resume-file-upload-file-modal input[type=file]").first();
            if (fileInput.count() == 0) {
                log.warn("智联定制简历上传失败：上传弹窗里未找到 file input");
                return false;
            }
            fileInput.setInputFiles(java.nio.file.Paths.get(rr.path()));
            // 选完文件后出现 PDF 预览，需要点「确定上传」才会真正上传
            Locator confirmBtn = chat.locator(".resume-file-upload-file-modal .file-preview-panel__button-primary").first();
            try {
                confirmBtn.waitFor(new Locator.WaitForOptions().setTimeout(10000));
            } catch (Exception ignored) {}
            if (confirmBtn.count() > 0 && confirmBtn.isVisible()) {
                confirmBtn.click();
            } else {
                // 兼容：按文字找「确定上传」
                try {
                    chat.locator(".resume-file-upload-file-modal button:has-text('确定上传')").first().click(
                            new Locator.ClickOptions().setTimeout(5000));
                } catch (Exception e) {
                    log.warn("智联定制简历上传：未找到「确定上传」按钮：{}", e.getMessage());
                }
            }
            PlaywrightUtil.sleep(3);

            String pdfName = rr.fileName() == null ? "" : rr.fileName();
            String baseName = pdfName.replaceAll("\\.pdf$", "");
            boolean ok = false;
            for (int i = 0; i < 20; i++) {
                String names = "";
                try {
                    Object raw = chat.evaluate(
                            "() => Array.from(document.querySelectorAll('.parse-item__left-title-text'))"
                                    + ".map(e => (e.innerText || '').trim()).join('\\n')");
                    names = raw == null ? "" : String.valueOf(raw);
                } catch (Exception ignored) {}
                if (!baseName.isEmpty() && names.contains(baseName)) {
                    ok = true;
                    break;
                }
                PlaywrightUtil.sleep(1);
            }
            if (!ok) {
                // 列表可能未自动刷新：重新进入简历页再看一次
                try {
                    chat.navigate("https://i.zhaopin.com/resume");
                    chat.waitForSelector(".parse-item, button.upload__button",
                            new Page.WaitForSelectorOptions().setTimeout(15000));
                    PlaywrightUtil.sleep(2);
                    Object raw = chat.evaluate(
                            "() => Array.from(document.querySelectorAll('.parse-item__left-title-text'))"
                                    + ".map(e => (e.innerText || '').trim()).join('\\n')");
                    String names = raw == null ? "" : String.valueOf(raw);
                    if (!baseName.isEmpty() && names.contains(baseName)) ok = true;
                } catch (Exception ignored) {}
            }
            if (ok) {
                log.info("智联已上传AI定制附件简历：{}", rr.fileName());
                dismissUploadConfirmModal(chat);
                try {
                    chat.locator(".resume-file-upload-file-modal .select-file-panel__close").first().click(
                            new Locator.ClickOptions().setTimeout(2000));
                } catch (Exception ignored) {}
            } else {
                log.warn("智联定制简历上传后未在附件列表中找到：{}", pdfName);
            }
            return ok;
        } catch (Exception e) {
            log.warn("智联定制简历上传异常：{}", e.getMessage());
            return false;
        }
    }

    /** 关掉上传成功后的「同步至在线简历」弹窗（不点同步，避免改动在线简历） */
    private void dismissUploadConfirmModal(Page chat) {
        try {
            Locator close = chat.locator(".upload-to-confirm__modal .upload-to-confirm__close").first();
            if (close.count() > 0 && close.isVisible()) {
                close.click(new Locator.ClickOptions().setTimeout(3000));
                PlaywrightUtil.sleep(1);
            }
        } catch (Exception ignored) {}
    }

    /** 删除一条旧的 AI 生成附件（李华-*.pdf，永不删 中文简历）；成功返回 true */
    private boolean deleteOldTailoredAttachment(Page chat) {
        try {
            Object raw = chat.evaluate(
                    "() => {\n"
                    + "  const items = Array.from(document.querySelectorAll('.parse-item'));\n"
                    + "  const t = items.find(e => {\n"
                    + "    const n = (e.querySelector('.parse-item__left-title-text')?.innerText || '').trim();\n"
                    + "    return n.startsWith('李华-') && n.endsWith('.pdf') && !n.includes('中文简历');\n"
                    + "  });\n"
                    + "  if (!t) return 'none';\n"
                    + "  const li = t.closest('li') || t;\n"
                    + "  const icon = li.querySelector('.parse-action-area__right__delete-icon');\n"
                    + "  if (!icon) return 'noicon';\n"
                    + "  icon.click();\n"
                    + "  return 'clicked:' + ((t.querySelector('.parse-item__left-title-text')?.innerText || '').trim());\n"
                    + "}");
            String res = raw == null ? "" : String.valueOf(raw);
            if (!res.startsWith("clicked:")) {
                log.warn("智联删除旧AI附件失败：{}", res);
                return false;
            }
            PlaywrightUtil.sleep(1);
            Object c = chat.evaluate(
                    "() => {\n"
                    + "  const wraps = Array.from(document.querySelectorAll('.ivu-modal-wrap'));\n"
                    + "  for (const w of wraps) {\n"
                    + "    if (getComputedStyle(w).display !== 'none' && (w.innerText || '').includes('确定删除该附件简历吗')) {\n"
                    + "      const b = w.querySelector('.ivu-modal-footer .ivu-btn-primary');\n"
                    + "      if (b) { b.click(); return true; }\n"
                    + "    }\n"
                    + "  }\n"
                    + "  return false;\n"
                    + "}");
            boolean confirmed = Boolean.TRUE.equals(c) || "true".equals(String.valueOf(c));
            PlaywrightUtil.sleep(2);
            log.info("智联已删除旧AI附件简历：{}", res.substring("clicked:".length()));
            return true;
        } catch (Exception e) {
            log.warn("智联删除旧AI附件异常：{}", e.getMessage());
            return false;
        }
    }

    /** 在 IM 聊天页点「发简历」，选中刚上传的 AI 定制附件简历并发送 */
    private void sendTailoredResumeInIm(Page chat, String fileName) {
        try {
            Locator chip = chat.locator(".im-send-resume-nav__chip").first();
            if (chip.count() == 0) {
                log.warn("智联发简历弹窗：未找到「发简历」按钮");
                return;
            }
            chip.click();
            chat.waitForSelector(".im-dialog__panel--send-resume",
                    new Page.WaitForSelectorOptions().setTimeout(8000));
            PlaywrightUtil.sleep(1);

            String base = (fileName == null ? "" : fileName).replaceAll("\\.pdf$", "").trim();
            Locator items = chat.locator(".im-dialog__panel--send-resume .im-resume-select__item");
            Locator targetItem = null;
            int n = items.count();
            for (int i = 0; i < n; i++) {
                String nm = safeGetText(items.nth(i).locator(".im-resume-select__name"));
                if (nm == null || nm.isBlank()) continue;
                if (!base.isEmpty() && (nm.contains(base) || base.contains(nm.replaceAll("\\.(pdf|docx?)$", "")))) {
                    targetItem = items.nth(i);
                    break;
                }
            }
            if (targetItem == null) {
                log.warn("智联发简历弹窗未找到定制附件：{}", fileName);
                try { chat.locator(".im-dialog__close").first().click(); } catch (Exception ignored) {}
                return;
            }
            targetItem.click();
            PlaywrightUtil.sleep(1);
            Locator send = chat.locator(".im-send-resume-modal__send-btn").first();
            if (send.count() == 0 || !send.isVisible()) {
                log.warn("智联发简历弹窗：未找到发送按钮");
                return;
            }
            send.click();
            PlaywrightUtil.sleep(2);
            log.info("智联已发送AI定制附件简历：{}", fileName);
        } catch (Exception e) {
            log.warn("智联发送定制附件简历失败：{}", e.getMessage());
        }
    }

    /** 轮询等待新会话出现（投递后新会话可能延迟几秒才进入列表，必要时刷新页面重查） */
    private Locator waitForImSession(Page chat, StateItem item, int maxSeconds) {
        for (int i = 0; i < maxSeconds; i++) {
            try {
                Locator s = findImSession(chat, item);
                if (s != null) return s;
            } catch (Exception ignored) {}
            PlaywrightUtil.sleep(1);
            if (i == 2 || i == 6 || i == 10) {
                try {
                    chat.reload();
                    chat.waitForSelector(".im-session-item",
                            new Page.WaitForSelectorOptions().setTimeout(8000));
                    PlaywrightUtil.sleep(1);
                } catch (Exception ignored) {}
            }
        }
        return null;
    }

    /** 在智联 IM 会话列表中找到对应岗位的会话（优先 岗位+公司 同时命中，其次岗位，其次公司简称/HR名） */
    private Locator findImSession(Page chat, StateItem item) {
        Locator sessions = chat.locator(".im-session-item");
        int n = sessions.count();
        Locator byTitle = null;
        Locator byCompany = null;
        String titlePrefix = (item.name == null) ? "" : item.name.replaceAll("\\s+", "");
        if (titlePrefix.length() > 12) titlePrefix = titlePrefix.substring(0, 12);
        String companyCore = (item.companyName == null) ? ""
                : item.companyName.replaceAll("(股份有限公司|有限责任公司|有限公司|公司)$", "").replaceAll("\\s+", "");
        if (companyCore.length() > 6) companyCore = companyCore.substring(0, 6);
        for (int i = 0; i < n; i++) {
            Locator s = sessions.nth(i);
            String text;
            try { text = s.innerText(); } catch (Exception e) { continue; }
            if (text == null) continue;
            String norm = text.replaceAll("\\s+", "");
            boolean hasTitle = item.name != null && !item.name.isBlank()
                    && (norm.contains(titlePrefix) || text.contains(item.name));
            boolean hasCompany = item.companyName != null && !item.companyName.isBlank()
                    && (text.contains(item.companyName) || (!companyCore.isEmpty() && norm.contains(companyCore)));
            boolean hasHr = item.hrName != null && !item.hrName.isBlank() && text.contains(item.hrName);
            if (hasTitle && hasCompany) return s;
            if (hasTitle && byTitle == null) byTitle = s;
            if (hasCompany && byCompany == null) byCompany = s;
            if (hasHr && hasTitle) return s;
        }
        return byTitle != null ? byTitle : byCompany;
    }

    private void closeGreetingModal() {
        try {
            Locator modal = page.locator(".deliver-greeting-modal").first();
            if (modal.count() > 0 && modal.isVisible()) {
                Locator close = modal.locator(".deliver-greeting-modal__close");
                if (close.count() > 0) {
                    close.first().click();
                } else {
                    Locator stay = modal.locator(".deliver-greeting-modal__btn--secondary");
                    if (stay.count() > 0) stay.first().click();
                }
                PlaywrightUtil.sleep(1);
            }
        } catch (Exception ignored) {}
        try {
            Locator c = page.locator(".deliver-greeting-modal__close, .el-dialog__headerbtn, .ant-modal-close");
            if (c.count() > 0 && c.first().isVisible()) c.first().click();
        } catch (Exception ignored) {}
    }

    private boolean isLoginRequired() {
        try {
            return page.locator(
                    ".job-list-login-gate, .job-list-login-gate__btn, .passport-login, .login-dialog, .login-modal, " +
                    "iframe[src*='passport'], iframe[src*='login'], #loginname, .login-submit-btn").count() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isLimitReached() {
        try {
            Object bt = page.evaluate("() => document.body ? document.body.innerText : ''");
            String body = bt == null ? "" : String.valueOf(bt);
            if (body.contains("今日投递已达上限") || body.contains("今日沟通已达上限")
                    || body.contains("投递次数已达上限") || body.contains("今日投递太多")) {
                return true;
            }
            // 兼容旧版上限提示
            int c = page.locator("//div[@class='a-job-apply-workflow']").count();
            if (c > 0) {
                String t = page.locator("//div[@class='a-job-apply-workflow']").first().textContent();
                if (t != null && t.contains("达到上限")) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    // ==================== 状态读取 ====================

    private static final class StateItem {
        String jobId = "";
        String name = "";
        String companyName = "";
        String salary = "";
        String city = "";
        String education = "";
        String workingExp = "";
        String positionUrl = "";
        String applyType = "";
        String positionSourceType = "";
        String jobStatus = "";
        boolean hasAppliedPosition;
        boolean atsHumanResource;
        String hrName = "";
        String hrTitle = "";
        String description = "";
        String publishTime = "";
    }

    private static final class StateSnapshot {
        final List<StateItem> items;
        final boolean hasMore;

        StateSnapshot(List<StateItem> items, boolean hasMore) {
            this.items = items;
            this.hasMore = hasMore;
        }
    }

    private StateSnapshot readState() {
        List<StateItem> items = new ArrayList<>();
        boolean hasMore = true;
        try {
            Object raw = page.evaluate(READ_STATE_JS);
            JsonNode root = MAPPER.valueToTree(raw);
            if (root != null && root.has("hasMore")) {
                hasMore = root.path("hasMore").asBoolean(true);
            }
            for (JsonNode n : root != null ? root.path("items") : null) {
                if (n == null) continue;
                StateItem it = new StateItem();
                it.jobId = text(n, "jobId");
                it.name = text(n, "name");
                it.companyName = text(n, "companyName");
                it.salary = text(n, "salary");
                it.city = text(n, "city");
                it.education = text(n, "education");
                it.workingExp = text(n, "workingExp");
                it.positionUrl = text(n, "positionUrl");
                it.applyType = text(n, "applyType");
                it.positionSourceType = text(n, "positionSourceType");
                it.jobStatus = text(n, "jobStatus");
                it.hasAppliedPosition = n.path("hasAppliedPosition").asBoolean(false);
                it.atsHumanResource = n.path("atsHumanResource").asBoolean(false);
                it.description = text(n, "description");
                it.publishTime = text(n, "publishTime");
                it.hrName = text(n, "hrName");
                it.hrTitle = text(n, "hrTitle");
                items.add(it);
            }
        } catch (Exception e) {
            log.debug("读取智联岗位列表状态失败: {}", e.getMessage());
        }
        return new StateSnapshot(items, hasMore);
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n == null ? null : n.get(field);
        return v == null || v.isNull() ? "" : v.asText("");
    }

    // ==================== 小工具 ====================

    private String safeGetText(Locator loc) {
        try {
            if (loc == null || loc.count() == 0) return "";
            String t = loc.first().textContent();
            return t == null ? "" : t.trim();
        } catch (Exception e) {
            return "";
        }
    }

    private void sendProgress(String message, Integer current, Integer total) {
        if (progressCallback != null) {
            progressCallback.accept(message, current, total);
        }
    }

    private boolean shouldStop() {
        return shouldStopCallback != null && shouldStopCallback.get();
    }
}
