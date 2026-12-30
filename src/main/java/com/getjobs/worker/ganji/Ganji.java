package com.getjobs.worker.ganji;

import com.getjobs.application.entity.GanjiJobDataEntity;
import com.getjobs.application.service.AiGreetingService;
import com.getjobs.application.service.BossService;
import com.getjobs.application.service.GanjiService;
import com.getjobs.worker.match.BlacklistMatcher;
import com.getjobs.worker.match.GreetingGenerator;
import com.getjobs.worker.match.JobMatcher;
import com.getjobs.worker.match.MatchConfigService;
import com.getjobs.worker.match.MatchRules;
import com.getjobs.worker.utils.Job;
import com.getjobs.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.WaitUntilState;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 赶集招聘 worker。
 * 列表：https://www.ganji.com/zhaogong/{cityCode}/?keywords=关键词（cityCode 形如 a1c0 / a149c0）
 * 卡片：main [data-index] 内 a[href*="/zhaogong/"]；标题 h3 / 公司 a[href*="/qiye/"] / 薪资 h3 后兄弟节点 / 标签卡片文本
 * 详情：h1 标题、h1 兄弟节点薪资、a[href*="/qiye/"] 公司、含「岗位职责」的最短 div 为 JD
 * 投递：详情页「聊一聊」→ 页面内弹出 .fb-chat-editor 聊天框（div.fb-editor contenteditable）→ 发送 AI 招呼语
 */
@Slf4j
@Component
@Scope("prototype")
@RequiredArgsConstructor
public class Ganji {

    private static final String SEARCH_BASE = "https://www.ganji.com/zhaogong/";
    private static final Pattern JOB_ID_RE = Pattern.compile("^/zhaogong/(\\d+)(?:/[A-Za-z0-9_-]+)?\\.html$");
    private static final int MAX_LOAD_MORE = 15;

    private static final String READ_CARDS_JS = """
            () => JSON.stringify(Array.from(document.querySelectorAll('li.job_item')).map(li => {
              const jn = li.querySelector('.job_name a[href]');
              const sal = li.querySelector('.job_salary');
              const co = li.querySelector('.comp_name a');
              const req = li.querySelector('.job_require');
              let t = jn ? (jn.innerText || '').replace(/\\s+/g, ' ').trim() : '';
              const parts = t.split('|');
              if (parts.length > 1) t = parts[parts.length - 1].trim();
              return {
                href: jn ? jn.href : '',
                title: t,
                company: co ? (co.innerText || '').trim() : '',
                salary: sal ? (sal.innerText || '').trim() : '',
                tags: req ? (req.innerText || '').replace(/\\s+/g, ' ').trim() : ''
              };
            }))
            """;

    private static final String SUCCESS_TEXTS = "已投递|已申请|申请成功|投递成功|继续聊|继续沟通|简历已发送";

    @Setter
    private Page page;
    @Setter
    private GanjiConfig config;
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
    private final GanjiService ganjiService;

    private final List<Job> resultList = new ArrayList<>();
    private final Set<String> seenJobIds = new HashSet<>();
    private Set<String> blackCompanies = Set.of();
    private Set<String> blackRecruiters = Set.of();
    private Set<String> blackJobs = Set.of();
    private String currentKeyword = "";
    private LocalDateTime startTime;
    private volatile boolean verifyDetected = false;
    private Page verifyDetailPage;
    private Page detailPage;

    public interface ProgressCallback {
        void accept(String message, Integer current, Integer total);
    }

    public void prepare() {
        this.resultList.clear();
        this.seenJobIds.clear();
        this.verifyDetected = false;
        this.verifyDetailPage = null;
        this.startTime = LocalDateTime.now();
        loadBlacklist();
    }

    private void loadBlacklist() {
        try {
            if (bossService == null) return;
            this.blackCompanies = bossService.getBlackCompanies();
            this.blackRecruiters = bossService.getBlackRecruiters();
            this.blackJobs = bossService.getBlackJobs();
            log.info("赶集黑名单加载完成：公司 {} 条，岗位 {} 条，HR职位 {} 条",
                    blackCompanies.size(), blackJobs.size(), blackRecruiters.size());
        } catch (Exception e) {
            log.warn("赶集黑名单加载失败，本次不启用黑名单：{}", e.getMessage());
        }
    }

    public int execute() {
        if (page == null || config == null) {
            throw new IllegalStateException("赶集招聘未初始化 page/config");
        }
        if (shouldStop()) return 0;
        if (startTime == null) startTime = LocalDateTime.now();
        log.info("开始赶集招聘投递任务...");
        sendProgress("开始赶集招聘投递任务...", null, null);

        List<String> keywords = config.getKeywords();
        if (keywords == null || keywords.isEmpty()) {
            log.info("赶集：未配置关键词，退出");
            return 0;
        }

        int kwNo = 0;
        for (String keyword : keywords) {
            if (shouldStop()) break;
            if (verifyDetected || isVerifyPage()) {
                verifyDetected = true;
                log.warn("赶集招聘触发访问验证，任务停止");
                sendProgress("赶集招聘触发访问验证，任务已停止；请完成验证后再重新开始", null, null);
                break;
            }
            kwNo++;
            currentKeyword = keyword;
            try {
                searchAndDeliverByKeyword(keyword, kwNo, keywords.size());
            } catch (Exception e) {
                log.warn("赶集关键词「{}」处理失败：{}", keyword, e.getMessage());
            }
        }
        if (detailPage != null && detailPage != verifyDetailPage) {
            try { detailPage.close(); } catch (Exception ignored) {}
            detailPage = null;
        }
        return resultList.size();
    }

    private void searchAndDeliverByKeyword(String keyword, int kwNo, int totalKw) {
        String url = "https://" + config.getCityCode() + ".58.com/job.shtml?key="
                + URLEncoder.encode(keyword, StandardCharsets.UTF_8);
        log.info("赶集搜索词：{} → {}（{}/{}）", keyword, url, kwNo, totalKw);
        page.navigate(url, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        page.waitForLoadState(com.microsoft.playwright.options.LoadState.DOMCONTENTLOADED);
        PlaywrightUtil.sleep(2);
        if (isVerifyPage()) {
            log.warn("赶集搜索页触发访问验证，立即停止投递任务：{}", page.url());
            verifyDetected = true;
            sendProgress("赶集招聘触发访问验证，任务已停止；请完成验证后再重新开始", null, null);
            return;
        }

        applyFiltersIfAny();

        try {
            page.waitForSelector("li.job_item",
                    new Page.WaitForSelectorOptions().setTimeout(8000));
        } catch (Exception e) {
            if (isVerifyPage()) {
                verifyDetected = true;
                log.warn("赶集搜索页触发访问验证，立即停止投递任务：{}", page.url());
                sendProgress("赶集招聘触发访问验证，任务已停止；请完成验证后再重新开始", null, null);
                return;
            }
            log.info("赶集关键词「{}」未找到岗位卡片（可能无结果）：{}", keyword, page.url());
            return;
        }

        int processed = 0;
        int loadCount = 0;
        while (!shouldStop() && !verifyDetected && loadCount < MAX_LOAD_MORE) {
            List<Map<String, Object>> cards = readCards();
            log.info("赶集读到 {} 张卡片", cards.size());
            if (cards.isEmpty()) break;
            int skipEmptyHref = 0, skipNullId = 0, skipSeen = 0, skipKnown = 0;
            int processedBefore = processed;
            java.util.Set<String> hrefSet = new java.util.HashSet<>();
            for (Map<String, Object> c : cards) hrefSet.add(str(c.get("href")));
            log.info("赶集卡片去重：总 {} / 不同 href {} / 首3标题 {} / {} / {}",
                    cards.size(), hrefSet.size(),
                    cards.size() > 0 ? str(cards.get(0).get("title")) : "",
                    cards.size() > 1 ? str(cards.get(1).get("title")) : "",
                    cards.size() > 2 ? str(cards.get(2).get("title")) : "");

            for (Map<String, Object> c : cards) {
                if (shouldStop()) break;
                if (verifyDetected) break;
                processed++;
                String href = str(c.get("href"));
                if (processed <= 3) {
                    log.info("赶集卡片调试：idx={} href={} jobId={} title={} company={}",
                            processed - processedBefore,
                            href.substring(0, Math.min(120, href.length())),
                            extractJobId(href), str(c.get("title")), str(c.get("company")));
                }
                if (href.isEmpty()) { skipEmptyHref++; continue; }
                String jobId = extractJobId(href);
                if (jobId == null) { skipNullId++; continue; }
                if (seenJobIds.contains(jobId)) { skipSeen++; continue; }
                if (ganjiService.existsByJobId(jobId)) {
                    String st = ganjiService.getDeliveryStatusByJobId(jobId);
                    if (skipKnown < 2) {
                        log.info("赶集DB命中：jobId={} status={}", jobId, st);
                    }
                    if ("已投递".equals(st) || "已过滤".equals(st)) { skipKnown++; continue; }
                }

                try {
                    processCard(jobId, href, str(c.get("title")), str(c.get("company")),
                            str(c.get("salary")), str(c.get("tags")), processed);
                } catch (Exception e) {
                    log.info("赶集处理岗位异常：{} - {}: {}", c.get("company"), c.get("title"), e.toString());
                }
            }
            log.info("赶集本页循环：卡 {} / 进处理 {} / 空链接 {} / 无ID {} / 重复 {} / 已处理 {}",
                    cards.size(), processed - processedBefore, skipEmptyHref, skipNullId, skipSeen, skipKnown);

            // 滚动 + 加载更多
            int before = cards.size();
            scrollBottom();
            PlaywrightUtil.sleep(1);
            clickLoadMore();
            // 兜底：滚动加载时若页面弹出了新标签（window.open / target=_blank），立即关闭
            closeExtraPages();
            PlaywrightUtil.sleep(1);
            if (verifyDetected) break;
            List<Map<String, Object>> after = readCards();
            if (after.isEmpty() || after.size() <= before) break;
            loadCount++;
        }
    }

    private void processCard(String jobId, String href, String title, String company, String salary,
                             String tags, int processed) {
        if (jobId == null || jobId.trim().isEmpty()) return;
        if (seenJobIds.contains(jobId)) return;
        seenJobIds.add(jobId);

        if (ganjiService.existsByJobId(jobId)) {
            String status = ganjiService.getDeliveryStatusByJobId(jobId);
            if ("已投递".equals(status) || "已过滤".equals(status)) {
                log.debug("赶集岗位已处理过（{}），跳过：{} - {}", status, company, title);
                return;
            }
        }

        // 先插入一条记录（未投递），后续更新状态
        if (!ganjiService.existsByJobId(jobId)) {
            try {
                GanjiJobDataEntity entity = new GanjiJobDataEntity();
                entity.setJobId(jobId);
                entity.setJobTitle(title);
                entity.setJobLink(href);
                entity.setSalary(salary);
                entity.setCompanyName(company);
                entity.setDeliveryStatus("未投递");
                ganjiService.insertJob(entity);
            } catch (Exception ignored) {}
        }

        // 黑名单过滤
        String companyHit = BlacklistMatcher.firstHit(blackCompanies, company);
        if (companyHit != null) {
            log.info("被过滤（赶集）：公司黑名单命中「{}」 | 公司：{} | 岗位：{}", companyHit, company, title);
            ganjiService.markFilteredByJobId(jobId);
            return;
        }
        String jobHit = BlacklistMatcher.firstHit(blackJobs, title);
        if (jobHit != null) {
            log.info("被过滤（赶集）：岗位黑名单命中「{}」 | 公司：{} | 岗位：{}", jobHit, company, title);
            ganjiService.markFilteredByJobId(jobId);
            return;
        }

        // 卡片级硬过滤（薪资/学历/标题/公司/排除词）—— 命中就不打开详情页，减少反爬触发
        MatchRules matchRules = matchConfigService != null ? matchConfigService.getRules() : null;
        if (matchRules != null && matchRules.usable()) {
            String cardDegree = extractDegreeFromTags(tags);
            JobMatcher.Result pre = JobMatcher.evaluate(matchRules, title, "", company, cardDegree, salary, tags);
            if (!pre.pass()) {
                String reason = pre.reason() == null ? "" : pre.reason();
                boolean hard = reason.startsWith("公司名") || reason.startsWith("学历") || reason.startsWith("经验")
                        || reason.startsWith("岗位内容") || reason.startsWith("薪资")
                        || reason.startsWith("标题命中") || reason.contains("标题未命中强方向词");
                if (hard) {
                    log.info("被过滤（赶集）：岗位匹配度不足 | 公司：{} | 岗位：{} | {}", company, title, reason);
                    ganjiService.markFilteredByJobId(jobId);
                    return;
                }
            }
        }

        // 复用同一个详情页标签，解析 JD + 投递
        Page detailPage = ensureDetailPage();
        try {
            detailPage.navigate(href, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            PlaywrightUtil.sleep(3 + (int) (Math.random() * 4));
            if (isVerifyPage(detailPage)) {
                log.warn("赶集详情页触发访问验证，立即停止投递任务：{}", detailPage.url());
                verifyDetected = true;
                verifyDetailPage = detailPage;
                sendProgress("赶集招聘触发访问验证，任务已停止；请完成验证后再重新开始", null, null);
                return;
            }
            try {
                detailPage.waitForSelector(".applyJobBtn, .pos_operate, .pos_base", new Page.WaitForSelectorOptions().setTimeout(8000));
            } catch (Exception e) {
                log.debug("赶集详情页未加载：{} - {}", company, title);
                return;
            }

            String jdText = extractDetailJd(detailPage);
            String detailCompany = extractDetailCompany(detailPage);
            if (detailCompany.isEmpty()) detailCompany = company;
            String detailTitle = extractDetailTitle(detailPage);
            if (detailTitle.isEmpty()) detailTitle = title;
            String detailSalary = extractDetailSalary(detailPage);
            if (detailSalary.isEmpty()) detailSalary = salary;

            // 平台显示的投递状态
            String pageText = bodyText(detailPage);
            if (pageText.contains("已投递") || pageText.contains("已申请") || pageText.contains("继续沟通") || pageText.contains("继续聊")) {
                ganjiService.markDeliveredByJobId(jobId);
                log.debug("赶集平台显示已投递，跳过：{} - {}", detailCompany, detailTitle);
                return;
            }

            // 选岗匹配（标题 + JD + 公司 + 学历/薪资）
            if (matchRules != null && matchRules.usable()) {
                JobMatcher.Result mr = JobMatcher.evaluate(matchRules, detailTitle, jdText,
                        detailCompany, null, detailSalary, tags);
                if (!mr.pass()) {
                    log.info("被过滤（赶集）：岗位匹配度不足 | 公司：{} | 岗位：{} | {}", detailCompany, detailTitle, mr.reason());
                    ganjiService.markFilteredByJobId(jobId);
                    return;
                }
                log.debug("通过选岗（赶集）：{} - {} | {}", detailCompany, detailTitle, mr.reason());
            }

            // AI 招呼语
            String aiGreeting = null;
            if (aiGreetingService != null && aiGreetingService.isEnabled() && !jdText.isBlank()) {
                AiGreetingService.Decision decision = aiGreetingService.generate("赶集招聘", currentKeyword, detailTitle, jdText);
                if (decision.skipCurrentJob()) {
                    log.info("AI判定不合适，跳过（赶集）：{} - {}", detailCompany, detailTitle);
                    ganjiService.markFilteredByJobId(jobId);
                    return;
                }
                aiGreeting = decision.message();
            }
            if ((aiGreeting == null || aiGreeting.isBlank()) && matchRules != null && matchRules.usable()) {
                aiGreeting = GreetingGenerator.generate(matchRules.getGreeting(), detailTitle, jdText);
            }

            // 投递
            ApplyOutcome outcome = applyOnDetail(detailPage);
            if (outcome == ApplyOutcome.APPLIED || outcome == ApplyOutcome.ALREADY_APPLIED) {
                ganjiService.markDeliveredByJobId(jobId);
                if (outcome == ApplyOutcome.APPLIED) {
                    Job job = new Job();
                    job.setHref(href);
                    job.setJobName(detailTitle);
                    job.setCompanyName(detailCompany);
                    job.setSalary(detailSalary);
                    job.setJobInfo(tags);
                    resultList.add(job);
                    log.info("赶集已投递：{} | {} | {}", detailCompany, detailTitle, detailSalary);
                    sendProgress("赶集已投递：" + detailCompany + " - " + detailTitle, processed, processed);
                    if (aiGreeting != null && !aiGreeting.isBlank()) {
                        sendGreeting(detailPage, aiGreeting, detailCompany, detailTitle);
                    }
                }
            } else if (outcome == ApplyOutcome.FAILED) {
                log.debug("赶集投递未成功：{} - {}", detailCompany, detailTitle);
            }
            PlaywrightUtil.sleep(2);
        } catch (Exception e) {
            log.debug("赶集详情页处理异常：{} - {}: {}", company, title, e.getMessage());
        } finally {
            // 每个岗位处理完（成功/跳过/异常）立即关闭详情页标签，避免标签页堆积
            if (detailPage != null && detailPage != verifyDetailPage) {
                try { detailPage.close(); } catch (Exception ignored) {}
            }
            if (this.detailPage != null && this.detailPage != verifyDetailPage) {
                this.detailPage = null;
            }
            closeExtraPages();
        }
    }

    /** 关闭除主标签和详情页之外的临时标签页，避免标签页越积越多 */
    private void closeExtraPages() {
        try {
            if (page == null) return;
            for (Page p : new java.util.ArrayList<>(page.context().pages())) {
                if (p == null || p.isClosed()) continue;
                if (p == page || p == detailPage) continue;
                try { p.close(); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    private Page ensureDetailPage() {
        if (detailPage == null || detailPage.isClosed()) {
            detailPage = page.context().newPage();
            detailPage.setDefaultTimeout(30000);
        }
        return detailPage;
    }

    private enum ApplyOutcome { APPLIED, ALREADY_APPLIED, FAILED, SKIPPED }

    private String extractDetailJd(Page p) {
        try {
            Object raw = p.evaluate("""
                    () => {
                      const divs = Array.from(document.querySelectorAll('div'));
                      const cands = divs.filter(d => {
                        const t = d.innerText || '';
                        return t.includes('岗位职责') && t.length < 5000;
                      });
                      cands.sort((x, y) => (x.innerText || '').length - (y.innerText || '').length);
                      return cands.length ? (cands[0].innerText || '').trim() : '';
                    }
                    """);
            return raw == null ? "" : String.valueOf(raw);
        } catch (Exception e) {
            return "";
        }
    }

    private String extractDetailTitle(Page p) {
        try {
            Object raw = p.evaluate("""
                    () => {
                      const lines = (document.body ? document.body.innerText : '').split('\\n').map(s => s.trim()).filter(Boolean);
                      const i = lines.findIndex(l => /元\\/(月|天|时)|K\\/月|千\\/月|万\\/月/.test(l));
                      if (i > 0) return lines[i - 1];
                      const t = document.title || '';
                      return t.split('_')[0].trim();
                    }
                    """);
            return raw == null ? "" : String.valueOf(raw).trim();
        } catch (Exception e) {
            return "";
        }
    }

    private String extractDetailSalary(Page p) {
        try {
            Object raw = p.evaluate("""
                    () => {
                      const lines = (document.body ? document.body.innerText : '').split('\\n').map(s => s.trim()).filter(Boolean);
                      const hit = lines.find(l => /元\\/(月|天|时)|K\\/月|千\\/月|万\\/月/.test(l) && l.length < 40);
                      return hit || '';
                    }
                    """);
            return raw == null ? "" : String.valueOf(raw).trim();
        } catch (Exception e) {
            return "";
        }
    }

    private String extractDetailCompany(Page p) {
        try {
            Object raw = p.evaluate("""
                    () => {
                      const links = Array.from(document.querySelectorAll('a[href*="/qiye/"]'));
                      const good = links.find(a => /\\/qiye\\/\\d+\\.html/.test(a.getAttribute('href') || '')
                          && !(a.innerText || '').includes('查看全部') && (a.innerText || '').trim().length > 1);
                      return good ? (good.innerText || '').trim() : '';
                    }
                    """);
            return raw == null ? "" : String.valueOf(raw).trim();
        } catch (Exception e) {
            return "";
        }
    }

    private ApplyOutcome applyOnDetail(Page detailPage) {
        try {
            String text = bodyText(detailPage);
            if (text.contains("已申请") || text.contains("已投递")) {
                return ApplyOutcome.ALREADY_APPLIED;
            }
            Object r = detailPage.evaluate("""
                    () => {
                      const b = document.querySelector('.applyJobBtn');
                      if (b) { b.click(); return 'clicked'; }
                      return '';
                    }
                    """);
            if (r == null || String.valueOf(r).isEmpty()) {
                log.debug("赶集未找到申请职位按钮");
                return ApplyOutcome.SKIPPED;
            }
            PlaywrightUtil.sleep(2);
            try {
                detailPage.waitForSelector(".layer_applybtn", new Page.WaitForSelectorOptions().setTimeout(5000));
                detailPage.evaluate("() => { const b = document.querySelector('.layer_applybtn'); if (b) b.click(); }");
                PlaywrightUtil.sleep(2);
            } catch (Exception e) {
                log.debug("赶集未出现确认弹层或点击失败：{}", e.getMessage());
            }
            String after = bodyText(detailPage);
            if (after.contains("已申请") || after.contains("已投递") || after.contains("申请成功")) {
                return ApplyOutcome.APPLIED;
            }
            return ApplyOutcome.FAILED;
        } catch (Exception e) {
            log.debug("赶集点击投递异常：{}", e.getMessage());
            return ApplyOutcome.FAILED;
        }
    }

    /** 投递后打开 58 微聊(webim) 发送 AI 招呼语 */
    private void sendGreeting(Page detailPage, String greeting, String company, String title) {
        if (greeting == null || greeting.isBlank()) return;
        Page chat = null;
        try {
            String msg = greeting.length() > 500 ? greeting.substring(0, 500) : greeting;
            chat = detailPage.context().newPage();
            chat.setDefaultTimeout(30000);
            chat.navigate("https://webim.58.com/indexNew?p=rb",
                    new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(60000));
            try { chat.waitForLoadState(com.microsoft.playwright.options.LoadState.DOMCONTENTLOADED); } catch (Exception ignored) {}
            PlaywrightUtil.sleep(3);
            Locator sessions = chat.locator("li.im-session");
            int n = sessions.count();
            boolean clicked = false;
            for (int i = 0; i < n; i++) {
                String t = "";
                try { t = sessions.nth(i).innerText(); } catch (Exception ignored) {}
                if (t != null && ((company != null && !company.isEmpty() && t.contains(company))
                        || (title != null && !title.isEmpty() && t.contains(title)))) {
                    sessions.nth(i).evaluate("el => { el.scrollIntoView({block:'center'}); el.click(); }");
                    clicked = true;
                    break;
                }
            }
            if (!clicked && n > 0) { sessions.nth(0).evaluate("el => { el.scrollIntoView({block:'center'}); el.click(); }"); clicked = true; }
            PlaywrightUtil.sleep(2);
            try { chat.waitForSelector(".im-input-richtext", new Page.WaitForSelectorOptions().setTimeout(10000)); } catch (Exception ignored) {}
            Locator input = chat.locator(".im-input-richtext").first();
            if (input.count() == 0) {
                log.warn("赶集未找到微聊输入框，跳过发送 AI 招呼语：{} - {}", company, title);
                return;
            }
            input.click();
            input.fill(msg);
            PlaywrightUtil.sleep(1);
            Locator send = chat.locator(".im-send").first();
            if (send.count() > 0 && send.isVisible() && send.isEnabled()) send.click();
            else input.press("Enter");
            PlaywrightUtil.sleep(1);
            log.info("赶集已发送AI招呼语：{} | {} | {}", company, title, msg);
        } catch (Exception e) {
            log.warn("赶集AI招呼语发送失败：{} - {}: {}", company, title, e.getMessage());
        } finally {
            if (chat != null) { try { chat.close(); } catch (Exception ignored) {} }
        }
    }

    /** 应用配置的 58 筛选（薪资/学历/经验）：必须沿当前页 anchor 的完整 href 链式导航 */
    private void applyFiltersIfAny() {
        String salary = config.getSalary() == null ? "" : config.getSalary().trim();
        String edu = config.getEdu() == null ? "" : config.getEdu().trim();
        String exp = config.getExp() == null ? "" : config.getExp().trim();
        if (verifyDetected) return;
        if (!salary.isEmpty()) applyAnchorFilter("#filterSalary", "pve_5354_" + salary);
        if (!edu.isEmpty()) applyAnchorFilter("#filterEdu", "pve_5356_" + edu);
        if (!exp.isEmpty()) applyAnchorFilter("#filterExp", "pve_5357_" + exp);
    }

    private void applyAnchorFilter(String section, String marker) {
        if (verifyDetected) return;
        try {
            Object hrefObj = page.evaluate(
                    "([section, marker]) => { const a = [...document.querySelectorAll(section + ' a')].find(x => ((x.getAttribute('href') || '')).includes(marker)); return a ? a.href : ''; }",
                    java.util.List.of(section, marker));
            String href = hrefObj == null ? "" : hrefObj.toString();
            if (href.isEmpty()) {
                log.info("赶集未找到筛选链接：{} ({})", marker, section);
                return;
            }
            log.info("赶集应用筛选：{} → {}", marker, href);
            page.navigate(href, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            page.waitForLoadState(com.microsoft.playwright.options.LoadState.DOMCONTENTLOADED);
            PlaywrightUtil.sleep(2);
            if (isVerifyPage()) {
                log.warn("赶集筛选后触发访问验证，立即停止投递任务：{}", page.url());
                verifyDetected = true;
                sendProgress("赶集招聘触发访问验证，任务已停止；请完成验证后再重新开始", null, null);
            }
        } catch (Exception e) {
            log.debug("赶集应用筛选失败 {}：{}", marker, e.getMessage());
        }
    }

    private List<Map<String, Object>> readCards() {
        try {
            Object raw = page.evaluate(READ_CARDS_JS);
            if (raw instanceof String s && !s.isBlank()) {
                return new com.fasterxml.jackson.databind.ObjectMapper().readValue(
                        s, new com.fasterxml.jackson.core.type.TypeReference<List<Map<String, Object>>>() {});
            }
        } catch (Exception e) {
            log.debug("赶集读取卡片失败：{}", e.getMessage());
        }
        return new ArrayList<>();
    }

    private void scrollBottom() {
        try {
            page.evaluate("() => window.scrollTo(0, document.body ? document.body.scrollHeight : 0)");
        } catch (Exception ignored) {}
    }

    private void clickLoadMore() {
        try {
            // 只精确匹配文案为「加载更多/查看更多」的按钮或链接，并排除 target=_blank 的跳转链接。
            // 不能用 :has-text('查看更多') 子串匹配：列表卡片里的「查看更多信息」可能是 target=_blank 跳转，会新开重复标签页。
            page.evaluate("""
                    () => {
                      const els = Array.from(document.querySelectorAll('button, a'));
                      const isVisible = (e) => { const r = e.getBoundingClientRect(); return r.width > 0 && r.height > 0; };
                      const t = els.find(e => {
                        const s = (e.innerText || '').trim();
                        if (s !== '加载更多' && s !== '查看更多') return false;
                        if (e.tagName === 'A' && e.getAttribute('target') === '_blank') return false;
                        return isVisible(e);
                      });
                      if (t) t.click();
                    }
                    """);
        } catch (Exception ignored) {}
    }

    private boolean isVerifyPage() {
        return isVerifyPage(page);
    }

    private boolean isVerifyPage(Page p) {
        if (p == null) return false;
        try {
            String u = p.url();
            if (u != null && (u.contains("/web/verify") || u.contains("antibot") || u.contains("verifycode"))) return true;
            Object bt = p.evaluate("() => document.body ? document.body.innerText : ''");
            String text = bt == null ? "" : String.valueOf(bt);
            return text.contains("点击进行验证") || text.contains("访问验证") || text.contains("请输入验证码");
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String extractJobId(String href) {
        if (href == null) return null;
        try {
            Matcher m = Pattern.compile("entinfo=(\\d+)").matcher(href);
            if (m.find()) return m.group(1);
            m = Pattern.compile("/(\\d{10,})x\\.shtml").matcher(href);
            if (m.find()) return m.group(1);
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String safeText(Locator loc) {
        try {
            if (loc == null || loc.count() == 0) return "";
            String t = loc.innerText();
            return t == null ? "" : t.replaceAll("\\s+", " ").trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static String bodyText(Page p) {
        try {
            Object bt = p.evaluate("() => document.body ? document.body.innerText : ''");
            return bt == null ? "" : String.valueOf(bt);
        } catch (Exception e) {
            return "";
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static String extractDegreeFromTags(String tags) {
        if (tags == null || tags.isEmpty()) return "";
        String[] degrees = {"初中及以下", "初中", "高中", "中专", "中技", "大专", "学历不限", "硕士", "博士", "研究生", "MBA"};
        for (String d : degrees) {
            if (tags.contains(d)) return d;
        }
        return "";
    }

    private boolean shouldStop() {
        return shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get());
    }

    private void sendProgress(String msg, Integer cur, Integer total) {
        if (progressCallback != null) progressCallback.accept(msg, cur, total);
    }
}
