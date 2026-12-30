package com.getjobs.worker.yupao;

import com.getjobs.application.entity.YupaoJobDataEntity;
import com.getjobs.application.service.AiGreetingService;
import com.getjobs.application.service.BossService;
import com.getjobs.application.service.ResumeService;
import com.getjobs.application.service.YupaoService;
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
import java.nio.file.Path;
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
 * 鱼泡直聘 worker。
 * 列表（搜索页）：https://www.yupao.com/topic/{cityCode}/?keywords=关键词（cityCode 形如 a1c0 / a149c0）
 * 注意：/zhaogong/{cityCode}/ 是普通职位列表，不认 keywords 参数；搜索必须走 /topic/。
 * 卡片：main [data-index] 内 a[href*="/zhaogong/"]；标题 h3 / 公司 a[href*="/qiye/"] / 薪资 h3 后兄弟节点 / 标签卡片文本
 * 详情：h1 标题、h1 兄弟节点薪资、a[href*="/qiye/"] 公司、含「岗位职责」的最短 div 为 JD
 * 投递：详情页「聊一聊」→ 页面内弹出 .fb-chat-editor 聊天框（div.fb-editor contenteditable）→ 发送 AI 招呼语
 */
@Slf4j
@Component
@Scope("prototype")
@RequiredArgsConstructor
public class Yupao {

    private static final String SEARCH_BASE = "https://www.yupao.com/topic/";
    private static final Pattern JOB_ID_RE = Pattern.compile("^/zhaogong/(\\d+)(?:/[A-Za-z0-9_-]+)?\\.html$");
    private static final int MAX_LOAD_MORE = 15;

    private static final String READ_CARDS_JS = """
            () => JSON.stringify(Array.from(document.querySelectorAll('main [data-index]')).map(c => {
              const a = c.querySelector('a[href*="/zhaogong/"]');
              const co = c.querySelector('a[href*="/qiye/"]');
              const lines = (c.innerText || '').split('\\n').map(x => x.trim()).filter(Boolean);
              const h3 = c.querySelector('h3');
              let title = (h3 && h3.textContent) ? h3.textContent.trim() : '';
              if (!title) title = lines[0] || '';
              let s = '';
              for (const ln of lines) {
                if (/[0-9]/.test(ln) && (ln.includes('/月') || ln.includes('元/天') || ln.includes('K/月'))) { s = ln; break; }
              }
              return {
                href: a ? a.href : '',
                title: title,
                company: co ? (co.innerText || '').trim() : '',
                salary: s,
                tags: (c.innerText || '').replace(/\\s+/g, ' ').trim()
              };
            }))
            """;

    private static final String SUCCESS_TEXTS = "已投递|已申请|申请成功|投递成功|继续聊|继续沟通|简历已发送";

    @Setter
    private Page page;
    @Setter
    private YupaoConfig config;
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
    private final YupaoService yupaoService;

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
            log.info("鱼泡黑名单加载完成：公司 {} 条，岗位 {} 条，HR职位 {} 条",
                    blackCompanies.size(), blackJobs.size(), blackRecruiters.size());
        } catch (Exception e) {
            log.warn("鱼泡黑名单加载失败，本次不启用黑名单：{}", e.getMessage());
        }
    }

    public int execute() {
        if (page == null || config == null) {
            throw new IllegalStateException("鱼泡直聘未初始化 page/config");
        }
        if (shouldStop()) return 0;
        if (startTime == null) startTime = LocalDateTime.now();
        log.info("开始鱼泡直聘投递任务...");
        sendProgress("开始鱼泡直聘投递任务...", null, null);

        List<String> keywords = config.getKeywords();
        if (keywords == null || keywords.isEmpty()) {
            log.info("鱼泡：未配置关键词，退出");
            return 0;
        }

        int kwNo = 0;
        for (String keyword : keywords) {
            if (shouldStop()) break;
            if (verifyDetected || isVerifyPage()) {
                verifyDetected = true;
                log.warn("鱼泡直聘触发访问验证，任务停止");
                sendProgress("鱼泡直聘触发访问验证，任务已停止；请完成验证后再重新开始", null, null);
                break;
            }
            kwNo++;
            currentKeyword = keyword;
            try {
                searchAndDeliverByKeyword(keyword, kwNo, keywords.size());
            } catch (Exception e) {
                log.warn("鱼泡关键词「{}」处理失败：{}", keyword, e.getMessage());
            }
        }
        if (detailPage != null && detailPage != verifyDetailPage) {
            try { detailPage.close(); } catch (Exception ignored) {}
            detailPage = null;
        }
        return resultList.size();
    }

    private void searchAndDeliverByKeyword(String keyword, int kwNo, int totalKw) {
        String salary = config.getSalary() == null ? "" : config.getSalary().trim();
        String salaryPath = salary.isEmpty() ? "" : "s_" + salary + "/";
        String url = SEARCH_BASE + config.getCityCode() + "/" + salaryPath + "?keywords="
                + URLEncoder.encode(keyword, StandardCharsets.UTF_8);
        log.info("鱼泡搜索词：{} → {}（{}/{}）", keyword, url, kwNo, totalKw);
        page.navigate(url, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        page.waitForLoadState(com.microsoft.playwright.options.LoadState.DOMCONTENTLOADED);
        PlaywrightUtil.sleep(2);
        if (isVerifyPage()) {
            log.warn("鱼泡搜索页触发访问验证，立即停止投递任务：{}", page.url());
            verifyDetected = true;
            sendProgress("鱼泡直聘触发访问验证，任务已停止；请完成验证后再重新开始", null, null);
            return;
        }

        try {
            page.waitForSelector("main [data-index]",
                    new Page.WaitForSelectorOptions().setTimeout(8000));
        } catch (Exception e) {
            if (isVerifyPage()) {
                verifyDetected = true;
                log.warn("鱼泡搜索页触发访问验证，立即停止投递任务：{}", page.url());
                sendProgress("鱼泡直聘触发访问验证，任务已停止；请完成验证后再重新开始", null, null);
                return;
            }
            log.info("鱼泡关键词「{}」未找到岗位卡片（可能无结果）：{}", keyword, page.url());
            return;
        }

        int processed = 0;
        int loadCount = 0;
        while (!shouldStop() && !verifyDetected && loadCount < MAX_LOAD_MORE) {
            List<Map<String, Object>> cards = readCards();
            if (cards.isEmpty()) break;

            for (Map<String, Object> c : cards) {
                if (shouldStop()) break;
                if (verifyDetected) break;
                processed++;
                String href = str(c.get("href"));
                if (href.isEmpty()) continue;
                String jobId = extractJobId(href);
                if (jobId == null) continue;

                try {
                    processCard(jobId, href, str(c.get("title")), str(c.get("company")),
                            str(c.get("salary")), str(c.get("tags")), processed);
                } catch (Exception e) {
                    log.debug("鱼泡处理岗位异常：{} - {}: {}", c.get("company"), c.get("title"), e.getMessage());
                }
            }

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

        if (yupaoService.existsByJobId(jobId)) {
            String status = yupaoService.getDeliveryStatusByJobId(jobId);
            if ("已投递".equals(status) || "已过滤".equals(status)) {
                log.debug("鱼泡岗位已处理过（{}），跳过：{} - {}", status, company, title);
                return;
            }
        }

        // 先插入一条记录（未投递），后续更新状态
        if (!yupaoService.existsByJobId(jobId)) {
            try {
                YupaoJobDataEntity entity = new YupaoJobDataEntity();
                entity.setJobId(jobId);
                entity.setJobTitle(title);
                entity.setJobLink(href);
                entity.setSalary(salary);
                entity.setCompanyName(company);
                entity.setDeliveryStatus("未投递");
                yupaoService.insertJob(entity);
            } catch (Exception ignored) {}
        }

        // 黑名单过滤
        String companyHit = BlacklistMatcher.firstHit(blackCompanies, company);
        if (companyHit != null) {
            log.info("被过滤（鱼泡）：公司黑名单命中「{}」 | 公司：{} | 岗位：{}", companyHit, company, title);
            yupaoService.markFilteredByJobId(jobId);
            return;
        }
        String jobHit = BlacklistMatcher.firstHit(blackJobs, title);
        if (jobHit != null) {
            log.info("被过滤（鱼泡）：岗位黑名单命中「{}」 | 公司：{} | 岗位：{}", jobHit, company, title);
            yupaoService.markFilteredByJobId(jobId);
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
                    log.info("被过滤（鱼泡）：岗位匹配度不足 | 公司：{} | 岗位：{} | {}", company, title, reason);
                    yupaoService.markFilteredByJobId(jobId);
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
                log.warn("鱼泡详情页触发访问验证，立即停止投递任务：{}", detailPage.url());
                verifyDetected = true;
                verifyDetailPage = detailPage;
                sendProgress("鱼泡直聘触发访问验证，任务已停止；请完成验证后再重新开始", null, null);
                return;
            }
            try {
                detailPage.waitForSelector("h1, .addig", new Page.WaitForSelectorOptions().setTimeout(8000));
            } catch (Exception e) {
                log.debug("鱼泡详情页未加载：{} - {}", company, title);
                return;
            }

            String jdText = extractDetailJd(detailPage);
            String detailCompany = extractDetailCompany(detailPage);
            if (detailCompany.isEmpty()) detailCompany = company;
            String detailTitle = safeText(detailPage.locator("h1").first());
            if (detailTitle.isEmpty()) detailTitle = title;
            String detailSalary = extractDetailSalary(detailPage);
            if (detailSalary.isEmpty()) detailSalary = salary;

            // 平台显示的投递状态
            String pageText = bodyText(detailPage);
            if (pageText.contains("已投递") || pageText.contains("已申请") || pageText.contains("继续沟通") || pageText.contains("继续聊")) {
                yupaoService.markDeliveredByJobId(jobId);
                log.debug("鱼泡平台显示已投递，跳过：{} - {}", detailCompany, detailTitle);
                return;
            }

            // 选岗匹配（标题 + JD + 公司 + 学历/薪资）
            if (matchRules != null && matchRules.usable()) {
                JobMatcher.Result mr = JobMatcher.evaluate(matchRules, detailTitle, jdText,
                        detailCompany, null, detailSalary, tags);
                if (!mr.pass()) {
                    log.info("被过滤（鱼泡）：岗位匹配度不足 | 公司：{} | 岗位：{} | {}", detailCompany, detailTitle, mr.reason());
                    yupaoService.markFilteredByJobId(jobId);
                    return;
                }
                log.debug("通过选岗（鱼泡）：{} - {} | {}", detailCompany, detailTitle, mr.reason());
            }

            // AI 招呼语
            String aiGreeting = null;
            if (aiGreetingService != null && aiGreetingService.isEnabled() && !jdText.isBlank()) {
                AiGreetingService.Decision decision = aiGreetingService.generate("鱼泡直聘", currentKeyword, detailTitle, jdText);
                if (decision.skipCurrentJob()) {
                    log.info("AI判定不合适，跳过（鱼泡）：{} - {}", detailCompany, detailTitle);
                    yupaoService.markFilteredByJobId(jobId);
                    return;
                }
                aiGreeting = decision.message();
            }
            if ((aiGreeting == null || aiGreeting.isBlank()) && matchRules != null && matchRules.usable()) {
                aiGreeting = GreetingGenerator.generate(matchRules.getGreeting(), detailTitle, jdText);
            }

            // 按岗位要求生成 AI 定制简历并上传为鱼泡附件简历（必须成功才投递：没有对口附件简历的岗位不投）
            if (resumeService == null) {
                log.warn("鱼泡：ResumeService 未注入，跳过该岗位不投递：{} - {}", detailCompany, detailTitle);
                return;
            }
            ResumeService.ResumeResult tailored = null;
            try {
                tailored = resumeService.generate("鱼泡直聘", detailTitle, detailCompany, jdText);
            } catch (Exception e) {
                log.warn("鱼泡定制简历生成异常：{} - {}: {}", detailCompany, detailTitle, e.getMessage());
            }
            if (tailored == null || !tailored.success()) {
                log.warn("鱼泡：AI定制附件简历未就绪，跳过该岗位不投递：{} - {}", detailCompany, detailTitle);
                yupaoService.markFilteredByJobId(jobId);
                return;
            }
            if (!uploadResumeAttachment(detailPage, tailored)) {
                log.warn("鱼泡：AI定制附件简历上传失败，跳过该岗位不投递：{} - {}", detailCompany, detailTitle);
                yupaoService.markFilteredByJobId(jobId);
                return;
            }

            // 投递
            ApplyOutcome outcome = applyOnDetail(detailPage);
            if (outcome == ApplyOutcome.APPLIED || outcome == ApplyOutcome.ALREADY_APPLIED) {
                yupaoService.markDeliveredByJobId(jobId);
                if (outcome == ApplyOutcome.APPLIED) {
                    Job job = new Job();
                    job.setHref(href);
                    job.setJobName(detailTitle);
                    job.setCompanyName(detailCompany);
                    job.setSalary(detailSalary);
                    job.setJobInfo(tags);
                    resultList.add(job);
                    log.info("鱼泡已投递：{} | {} | {}", detailCompany, detailTitle, detailSalary);
                    sendProgress("鱼泡已投递：" + detailCompany + " - " + detailTitle, processed, processed);
                    if (aiGreeting != null && !aiGreeting.isBlank()) {
                        sendGreeting(detailPage, aiGreeting, detailCompany, detailTitle);
                    }
                    sendTailoredResumeInChat(detailPage, detailTitle, detailCompany, tailored);
                }
            } else if (outcome == ApplyOutcome.FAILED) {
                log.debug("鱼泡投递未成功：{} - {}", detailCompany, detailTitle);
            }
            PlaywrightUtil.sleep(2);
        } catch (Exception e) {
            log.debug("鱼泡详情页处理异常：{} - {}: {}", company, title, e.getMessage());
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

    /** 关闭除主标签和详情页之外的临时标签页（如新窗口打开的聊天/上传页），避免标签页越积越多 */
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

    private String extractDetailSalary(Page p) {
        try {
            Object raw = p.evaluate("""
                    () => {
                      const h1 = document.querySelector('h1');
                      if (!h1) return '';
                      const el = h1.nextElementSibling;
                      return el ? (el.innerText || '').trim() : '';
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
            if (text.contains("继续沟通") || text.contains("继续聊") || text.contains("已投递") || text.contains("已申请")) {
                return ApplyOutcome.ALREADY_APPLIED;
            }

            // 2026-12-25 鱼泡详情页改版：原「聊一聊」按钮文案改为「免费聊」（未沟通时）/「继续聊」（已沟通后），
            // 另一个按钮「发送简历」是发附件简历入口。这里点击「免费聊」打开聊天抽屉即为投递。
            Locator chatBtn = detailPage.locator("span:has-text('聊一聊'), span:has-text('免费聊'), span:has-text('立即沟通'), button:has-text('聊一聊'), button:has-text('免费聊'), button:has-text('立即沟通'), a:has-text('聊一聊'), a:has-text('免费聊')").first();
            if (chatBtn.count() > 0 && chatBtn.isVisible()) {
                chatBtn.click();
            } else {
                Object clicked = detailPage.evaluate("""
                        () => {
                          const cands = Array.from(document.querySelectorAll('span,button,a,div')).filter(e => {
                            const t = (e.innerText || '').trim();
                            return t === '聊一聊' || t === '免费聊' || t === '立即沟通' || t === '继续沟通' || t === '继续聊';
                          });
                          cands.sort((x, y) => (x.innerText || '').length - (y.innerText || '').length);
                          if (cands.length) { cands[0].click(); return cands[0].innerText.trim(); }
                          return '';
                        }
                        """);
                if (clicked == null || String.valueOf(clicked).isEmpty()) {
                    log.debug("鱼泡未找到「聊一聊/免费聊」入口");
                    return ApplyOutcome.SKIPPED;
                }
            }

            try {
                detailPage.waitForSelector(".fb-editor[contenteditable='true'], .fb-chat-editor",
                        new Page.WaitForSelectorOptions().setTimeout(8000));
            } catch (Exception e) {
                log.debug("鱼泡点击聊一聊/免费聊后未出现聊天框");
            }
            PlaywrightUtil.sleep(2);
            String after = bodyText(detailPage);
            if (after.contains("发起了沟通") || detailPage.locator(".fb-editor").count() > 0) {
                return ApplyOutcome.APPLIED;
            }
            return ApplyOutcome.FAILED;
        } catch (Exception e) {
            log.debug("鱼泡点击投递异常：{}", e.getMessage());
            return ApplyOutcome.FAILED;
        }
    }

    /** 投递后（聊一聊已弹出聊天框）在 contenteditable 编辑器发送 AI 招呼语 */
    private void sendGreeting(Page detailPage, String greeting, String company, String title) {
        if (greeting == null || greeting.isBlank()) return;
        try {
            PlaywrightUtil.sleep(1);
            String msg = greeting.length() > 290 ? greeting.substring(0, 290) : greeting;
            Locator input = detailPage.locator(".fb-editor[contenteditable='true'], .fb-editor").first();
            if (input.count() == 0 || !input.isVisible()) {
                log.warn("鱼泡未找到聊天输入框，跳过发送 AI 招呼语：{} - {}", company, title);
                return;
            }
            input.click();
            input.fill(msg);
            PlaywrightUtil.sleep(1);
            // 用 JS 触发发送按钮 click：窗口较窄时按钮可能落在视口外，Playwright click 会超时；
            // JS click 不受视口限制（2026-12-25 实测窗口 515px 宽时 Playwright click 报 outside of the viewport）。
            Object jsClicked = null;
            try {
                jsClicked = detailPage.evaluate("""
                        () => {
                          const b = document.querySelector('.fb-chat-footer button.btn-send, button.btn-send');
                          if (!b || b.disabled) return false;
                          b.click();
                          return true;
                        }
                        """);
            } catch (Exception ignored) {}
            if (!(jsClicked instanceof Boolean) || !((Boolean) jsClicked)) {
                Locator sendBtn = detailPage.locator("button.btn-send, .fb-chat-footer button:has-text('发送')").first();
                if (sendBtn.count() > 0 && sendBtn.isVisible() && sendBtn.isEnabled()) {
                    sendBtn.click();
                } else {
                    input.press("Enter");
                }
            }
            PlaywrightUtil.sleep(1);
            log.info("鱼泡已发送AI招呼语：{} | {} | {}", company, title, msg);
        } catch (Exception e) {
            log.warn("鱼泡AI招呼语发送失败：{} - {}: {}", company, title, e.getMessage());
        }
    }

    /** 在鱼泡聊天窗「发简历」：选择已上传的定制附件简历并发送 */
    private void sendTailoredResumeInChat(Page detailPage, String title, String company, ResumeService.ResumeResult rr) {
        try {
            // 2026-12-25 鱼泡聊天工具栏改版：旧选择器 .aehig 已失效。
            // 新 DOM：.fb-chat-toolbar 内文案恰为「发简历」的 div.aeiag.aeiah；
            // 点击后弹 .ant-modal（标题「请选择需要投递的附件简历」），
            // 每行 .afhce（选中后 class 追加 afhdc），文件名 .afhch，发送按钮 button:has-text('发送')。
            // 全部用 JS 定位/点击，避免窗口较窄时 Playwright click 报 element is outside of the viewport。
            Object clicked = detailPage.evaluate("""
                    () => {
                      const tb = document.querySelector('.fb-chat-toolbar');
                      const root = tb || document;
                      const cands = Array.from(root.querySelectorAll('div, span, button, a'))
                          .filter(e => (e.innerText || '').trim() === '发简历');
                      if (!cands.length) return '';
                      const target = cands.find(e => !cands.some(o => o !== e && e.contains(o))) || cands[0];
                      target.click();
                      return 'ok';
                    }
                    """);
            if (clicked == null || String.valueOf(clicked).isEmpty()) {
                log.warn("鱼泡未找到「发简历」按钮：{} - {}", company, title);
                return;
            }

            // 等弹窗出现
            try {
                detailPage.waitForSelector(".ant-modal:has-text('请选择需要投递的附件简历')",
                        new Page.WaitForSelectorOptions().setTimeout(8000));
            } catch (Exception ignored) {}
            PlaywrightUtil.sleep(1);

            // 选目标行：先按本次定制文件名精确匹配，再退化为本工具生成过的其他简历文件名。
            // 2026-12-25 鱼泡改版后弹窗内 hash 类名又变了（行 .afhca、文件名 .afhcd、日期 .afhcf、大小 .afhcg、预览 .afhch），
            // 且选中后 class 追加 afhci。这里不再依赖类名：按文本找到文件名元素，再向上找到含「预览」的整行点击选中。
            List<String> generated = ResumeService.listGeneratedFileNames();
            Object picked = detailPage.evaluate("""
                    (arg) => {
                      const target = arg.target || '';
                      const cands = arg.candidates || [];
                      const modals = Array.from(document.querySelectorAll('.ant-modal'))
                          .filter(m => (m.innerText || '').includes('请选择需要投递的附件简历'));
                      const m = modals.find(x => { const r = x.getBoundingClientRect(); return r.width > 0 && r.height > 0; }) || modals[0];
                      if (!m) return 'no-modal';
                      const vis = e => { const r = e.getBoundingClientRect(); return r.width > 0 && r.height > 0; };
                      const leaves = Array.from(m.querySelectorAll('div, span, p'))
                          .filter(e => vis(e) && !e.children.length);
                      let nameEl = leaves.find(e => (e.innerText || '').trim() === target);
                      if (!nameEl) nameEl = leaves.find(e => { const t = (e.innerText || '').trim(); return t.length > 4 && t.length < 80 && cands.some(c => c && t === c); });
                      if (!nameEl) nameEl = leaves.find(e => { const t = (e.innerText || '').trim(); return t.length > 4 && t.length < 80 && cands.some(c => c && t.includes(c)); });
                      if (!nameEl) return 'no-item';
                      let row = nameEl;
                      while (row.parentElement && row.parentElement !== m && !(row.innerText || '').includes('预览')) {
                        row = row.parentElement;
                      }
                      (row || nameEl).click();
                      return 'picked:' + ((nameEl.innerText || '').trim());
                    }
                    """, Map.of("target", rr.fileName(), "candidates", generated));
            String pickedStr = picked == null ? "" : String.valueOf(picked);
            if (!pickedStr.startsWith("picked:")) {
                log.warn("鱼泡发简历弹窗未找到定制简历：{} - {} ({}) [{}]", company, title, rr.fileName(), pickedStr);
                return;
            }
            PlaywrightUtil.sleep(1);

            // 点弹窗里的「发送」按钮（弹窗内文本为「发送」的 button，类名 hash 不稳定故不依赖）
            Object sent = detailPage.evaluate("""
                    () => {
                      const modals = Array.from(document.querySelectorAll('.ant-modal'))
                          .filter(m => (m.innerText || '').includes('请选择需要投递的附件简历'));
                      const m = modals.find(x => { const r = x.getBoundingClientRect(); return r.width > 0 && r.height > 0; }) || modals[0];
                      if (!m) return 'no-modal';
                      const btn = Array.from(m.querySelectorAll('button')).find(b => (b.innerText || '').replace(/\\s+/g, '') === '发送');
                      if (!btn) return 'no-btn';
                      btn.click();
                      return 'sent';
                    }
                    """);
            if (!"sent".equals(String.valueOf(sent))) {
                log.warn("鱼泡未找到发简历弹窗的发送按钮：{} - {} [{}]", company, title, sent);
                return;
            }
            PlaywrightUtil.sleep(2);
            String after = bodyText(detailPage);
            if (after.contains("你的附件简历已发送给对方")
                    && (after.contains(rr.fileName()) || after.contains("点击预览附件简历"))) {
                log.info("鱼泡已发送定制简历：{} | {} | {}", company, title, rr.fileName());
            } else {
                log.warn("鱼泡定制简历发送后未确认成功：{} - {} ({})", company, title, pickedStr);
            }
        } catch (Exception e) {
            log.warn("鱼泡定制简历发送失败：{} - {}: {}", company, title, e.getMessage());
        }
    }

    /** 新开页面进入鱼泡个人中心上传定制简历附件（附件满 3 个时先删掉旧的定制版） */
    private boolean uploadResumeAttachment(Page detailPage, ResumeService.ResumeResult rr) {
        Page rp = null;
        try {
            rp = detailPage.context().newPage();
            rp.setDefaultTimeout(30000);
            rp.navigate("https://www.yupao.com/user/resume-info",
                    new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(30000));
            PlaywrightUtil.sleep(3);
            String pageText = bodyText(rp);
            int count = countYupaoAttachments(rp);
            Matcher m = Pattern.compile("附件简历\\s*\\(?(\\d)\\s*/\\s*3").matcher(pageText);
            int shown = m.find() ? Integer.parseInt(m.group(1)) : count;
            // 2026-12 鱼泡改版：列表项 .aghgi，文件名 .aghhg，添加按钮 .aghgg i.yp-tianjia（旧 .aggad i 已不存在）
            if (shown >= 3 || count >= 3) {
                deleteOldTailored(rp);
                for (int k = 0; k < 10; k++) {
                    PlaywrightUtil.sleep(1);
                    if (countYupaoAttachments(rp) < 3) break;
                }
            }
            int beforeCount = countYupaoAttachments(rp);
            // 2026-12-25 鱼泡 hash 类名又变（.aghgg 已不存在），改用稳定的图标类 .yp-tianjia
            rp.locator("i.yp-tianjia, .yp-tianjia").first().click(new Locator.ClickOptions().setTimeout(8000));
            PlaywrightUtil.sleep(2);
            try {
                rp.waitForSelector("#vitaeUpload", new Page.WaitForSelectorOptions()
                        .setState(com.microsoft.playwright.options.WaitForSelectorState.ATTACHED).setTimeout(8000));
            } catch (Exception ignored) {}
            rp.locator("#vitaeUpload, .ant-modal input[type=file], input[type=file]").first()
                    .setInputFiles(Path.of(rr.path()));
            PlaywrightUtil.sleep(3);
            // 选完文件后可能有「确定上传 / 确认」这一步
            for (int k = 0; k < 3; k++) {
                Locator confirm = rp.locator(
                        ".ant-modal:visible button:has-text('确定上传'), .ant-modal:visible button:has-text('确认上传')").first();
                if (confirm.count() > 0 && confirm.isVisible()) {
                    confirm.click(new Locator.ClickOptions().setTimeout(8000));
                    PlaywrightUtil.sleep(2);
                } else {
                    break;
                }
            }
            PlaywrightUtil.sleep(4);
            for (int i = 0; i < 10; i++) {
                Locator ig = rp.locator("text=忽略此条").first();
                if (ig.count() > 0 && ig.isVisible()) {
                    ig.click();
                    PlaywrightUtil.sleep(1);
                } else {
                    break;
                }
            }
            // 上传后列表刷新有延迟（实测 20~35 秒才出现），最多等 45 秒；文件名或用附件数量变化判定
            for (int i = 0; i < 45; i++) {
                String after = bodyText(rp);
                int nowCount = countYupaoAttachments(rp);
                if (after.contains(rr.fileName()) || nowCount > beforeCount) {
                    log.info("鱼泡定制简历上传完成：{}（附件 {} → {}）", rr.fileName(), beforeCount, nowCount);
                    return true;
                }
                PlaywrightUtil.sleep(1);
            }
            log.warn("鱼泡定制简历上传后未在附件列表中找到：{}", rr.fileName());
            return false;
        } catch (Exception e) {
            log.warn("鱼泡定制简历上传失败：{}", e.getMessage());
            return false;
        } finally {
            if (rp != null) {
                try { rp.close(); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * 鱼泡个人中心附件简历数量。
     * 2026-12-25 鱼泡前端 hash 类名（.aghgf/.aghgi/.aghgg…）随改版变化，这里改为纯文本读取：
     * 页面正文里「附件简历3/3」直接正则取分子；读不到时再数附件列表的下拉触发器个数。
     */
    private int countYupaoAttachments(Page rp) {
        try {
            Object raw = rp.evaluate("""
                    () => {
                      const t = document.body ? (document.body.innerText || '') : '';
                      const m = t.match(/附件简历\\s*\\(?(\\d+)\\s*\\/\\s*3/);
                      return m ? m[1] : '';
                    }
                    """);
            if (raw != null && !String.valueOf(raw).isBlank()) {
                return Integer.parseInt(String.valueOf(raw).trim());
            }
        } catch (Exception ignored) {}
        try {
            Object raw = rp.evaluate("() => document.querySelectorAll('.ant-dropdown-trigger').length");
            if (raw instanceof Number) return ((Number) raw).intValue();
        } catch (Exception ignored) {}
        return 0;
    }

    /**
     * 附件满 3 个时删掉旧的定制简历腾位。
     * 2026-12-25 鱼泡改版后 hash 类名不可靠：每行结构为
     * <div(整行)> 图标 + 文件名 + 大小/更新时间 + <div class="ant-dropdown-trigger">…</div> </div>，
     * 这里按 .ant-dropdown-trigger 的 DOM 顺序回溯整行文本，命中 isGeneratedResumeName 的第一行即删除。
     */
    private void deleteOldTailored(Page rp) {
        try {
            Object raw = rp.evaluate("""
                    () => {
                      const trigs = Array.from(document.querySelectorAll('.ant-dropdown-trigger'));
                      return JSON.stringify(trigs.map(t => {
                        const row = t.parentElement && t.parentElement.parentElement ? t.parentElement.parentElement : t;
                        return (row.innerText || '').replace(/\\s+/g, ' ').trim();
                      }));
                    }
                    """);
            List<String> rows = new ArrayList<>();
            try {
                if (raw != null) {
                    rows = new com.fasterxml.jackson.databind.ObjectMapper().readValue(String.valueOf(raw),
                            new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
                }
            } catch (Exception ignored) {}
            int idx = -1;
            for (int i = 0; i < rows.size(); i++) {
                if (isGeneratedResumeName(rows.get(i))) { idx = i; break; }
            }
            if (idx < 0) {
                log.warn("鱼泡附件已满且没有可删除的旧定制简历：{}", rows);
                return;
            }
            Locator dots = rp.locator(".ant-dropdown-trigger").nth(idx);
            boolean opened = false;
            for (int attempt = 0; attempt < 3 && !opened; attempt++) {
                try {
                    dots.hover(new Locator.HoverOptions().setTimeout(8000));
                } catch (Exception ignored) {}
                PlaywrightUtil.sleep(1);
                Locator delItem = rp.locator(
                        ".ant-dropdown:not(.ant-dropdown-hidden) .ant-dropdown-menu-item:has-text('删除')").first();
                if (delItem.count() > 0 && delItem.isVisible()) {
                    delItem.click(new Locator.ClickOptions().setTimeout(8000));
                    opened = true;
                } else {
                    try {
                        dots.evaluate("e => {['mouseover','mouseenter','mousemove'].forEach(n => e.dispatchEvent(new MouseEvent(n,{bubbles:true,cancelable:true,view:window})));}");
                    } catch (Exception ignored) {}
                    PlaywrightUtil.sleep(1);
                }
            }
            if (!opened) {
                log.warn("鱼泡删除旧定制简历失败：未找到可见的删除菜单项");
                return;
            }
            PlaywrightUtil.sleep(1);
            Locator confirm = rp.locator(".ant-modal:visible button:has-text('确定')").first();
            if (confirm.count() == 0 || !confirm.isVisible()) {
                confirm = rp.locator(".ant-modal button:has-text('确定')").first();
            }
            confirm.click(new Locator.ClickOptions().setTimeout(8000));
            PlaywrightUtil.sleep(2);
            log.info("鱼泡已删除旧定制简历腾出附件位（{}）", rows.get(idx));
        } catch (Exception e) {
            log.warn("鱼泡删除旧定制简历失败：{}", e.getMessage());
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
            log.debug("鱼泡读取卡片失败：{}", e.getMessage());
        }
        return new ArrayList<>();
    }

    /**
     * 识别本工具生成的简历（兼容旧命名「-定制版」与新命名）。
     * 2026-12-25：鱼泡上传时会截断过长的文件名（如「李华-河北衡水…要小.pdf」），
     * 页面行文本已不再是完整文件名，因此再用「生成文件名的前缀」做匹配（前缀长度 10~24）。
     * 用户自己上传的真实简历（李华-简历-网络运维版.docx）不在此列，不会被误删。
     */
    private boolean isGeneratedResumeName(String text) {
        if (text == null) return false;
        if (text.contains("定制版")) return true;
        String t = text.replaceAll("\\s+", " ");
        for (String n : ResumeService.listGeneratedFileNames()) {
            if (n.isEmpty()) continue;
            if (t.contains(n)) return true;
            String stem = n.endsWith(".pdf") ? n.substring(0, n.length() - 4) : n;
            for (int len = Math.min(stem.length(), 24); len >= 10; len--) {
                if (t.contains(stem.substring(0, len))) return true;
            }
        }
        return false;
    }

    private void scrollBottom() {
        try {
            page.evaluate("() => window.scrollTo(0, document.body ? document.body.scrollHeight : 0)");
        } catch (Exception ignored) {}
    }

    private void clickLoadMore() {
        try {
            // 只精确匹配文案为「加载更多/查看更多」的按钮或链接，并排除 target=_blank 的跳转链接。
            // 不能用 :has-text('查看更多') 子串匹配：鱼泡列表卡片里的「查看更多信息」是 target=_blank
            // 指向短链详情页 /zhaogong/{id}.html，每轮滚动都会新开一个重复标签页（曾刷出 15 个同一岗位标签）。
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
            if (u != null && u.contains("/web/verify")) return true;
            Object bt = p.evaluate("() => document.body ? document.body.innerText : ''");
            String text = bt == null ? "" : String.valueOf(bt);
            return text.contains("点击进行验证") || text.contains("访问验证");
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String extractJobId(String href) {
        if (href == null) return null;
        try {
            String path = URI.create(href).getPath();
            Matcher m = JOB_ID_RE.matcher(path);
            return m.matches() ? m.group(1) : null;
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
