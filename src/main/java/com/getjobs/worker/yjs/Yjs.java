package com.getjobs.worker.yjs;

import com.getjobs.application.entity.YjsJobDataEntity;
import com.getjobs.application.service.AiGreetingService;
import com.getjobs.application.service.BossService;
import com.getjobs.application.service.ResumeService;
import com.getjobs.application.service.YjsService;
import com.getjobs.worker.match.BlacklistMatcher;
import com.getjobs.worker.match.GreetingGenerator;
import com.getjobs.worker.match.JobMatcher;
import com.getjobs.worker.match.MatchConfigService;
import com.getjobs.worker.match.MatchRules;
import com.getjobs.worker.utils.Job;
import com.getjobs.worker.utils.PlaywrightUtil;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.LoadState;
import com.microsoft.playwright.options.WaitForSelectorState;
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
 * 应届生求职网（yjs）worker。
 * 搜索：https://q.yingjiesheng.com/jobs/search/?keyword=xxx
 * 卡片：.sensors_exposure.item-content，sensorsdata JSON 含 jobId/jobTitle/companyName/jobSource
 * 详情：https://q.yingjiesheng.com/jobdetail/{jobId}.html
 * 投递：详情页点 .delivery-btn（立即申请），成功后页面出现「已申请」
 */
@Slf4j
@Component
@Scope("prototype")
@RequiredArgsConstructor
public class Yjs {

    private static final String SEARCH_BASE = "https://q.yingjiesheng.com/jobs/search/?keyword=";
    private static final String MYRESUME_URL = "https://q.yingjiesheng.com/pc/myresume";
    private static final Pattern JOB_ID_RE = Pattern.compile("/jobdetail/(\\d+)\\.html");
    private static final int MAX_PAGES = 10;

    private static final String READ_CARDS_JS = """
            () => JSON.stringify(Array.from(document.querySelectorAll('.sensors_exposure.item-content')).map(c => {
              const a = c.querySelector('a[href*="/jobdetail/"]');
              let sd = {};
              try { sd = JSON.parse(c.getAttribute('sensorsdata') || '{}'); } catch(e) {}
              const text = (c.innerText || '').replace(/\\s+/g, ' ').trim();
              let salary = '';
              try {
                const u = a ? new URL(a.href) : null;
                const p = u ? u.searchParams.get('property') : null;
                if (p) {
                  const j = JSON.parse(p);
                  if (j.monthSalary) salary = String(j.monthSalary).trim();
                }
              } catch(e) {}
              if (!salary) {
                const m = text.match(/[0-9]+(?:\\.[0-9]+)?[千万]?(?:-[0-9]+(?:\\.[0-9]+)?[千万]?)?[^ ]*(?:薪|元\\/[天月])?/);
                if (m) salary = m[0];
              }
              return {
                href: a ? a.href : '',
                jobId: sd.jobId ? String(sd.jobId) : '',
                title: sd.jobTitle || '',
                company: sd.companyName || '',
                salary: salary,
                tags: text
              };
            }))
            """;

    private static final String SUCCESS_TEXTS = "已申请|已投递|投递成功|申请成功";

    /**
     * 网申（xyz.51job.com FillInResume.aspx）多步表单自动填表脚本。
     * 仅在字段为空时填写；返回已填/缺失字段信息。
     */
    private static final String WEB_APPLY_FILL_JS = """
            (async () => {
              const sleep = ms => new Promise(r => setTimeout(r, ms));
              const out = { filled: [], missing: [] };
              const vis = e => !!(e.offsetWidth || e.offsetHeight || e.getClientRects().length);
              const isEmpty = e => {
                const v = (e.value || '').trim();
                return v === '' || v === '--请选择--' || v === '0' || v === '-1';
              };
              const fire = (e, t) => e.dispatchEvent(new Event(t, { bubbles: true }));
              const setText = (e, v) => { e.value = v; fire(e, 'input'); fire(e, 'change'); };
              const req = e => e.getAttribute('ismustused') === '1';
              const pick = (el, texts) => {
                const opts = Array.from(el.options || []);
                for (const t of texts) {
                  for (const o of opts) {
                    const tx = (o.text || '').trim();
                    if (tx === t || tx.indexOf(t) >= 0) {
                      el.value = o.value;
                      fire(el, 'change');
                      if (typeof el.onchange === 'function') { try { el.onchange(); } catch (err) {} }
                      return true;
                    }
                  }
                }
                return false;
              };
              const byId = id => document.getElementById(id);
              const all = Array.from(document.querySelectorAll('input, select, textarea'))
                .filter(e => e.type !== 'hidden' && vis(e));

              const COURSE = '数据结构与算法、计算机网络、操作系统、数据库原理、C/C++ 程序设计';
              const SELF = '网络工程专业在读，具备扎实的计算机网络基础，熟悉 TCP/IP、路由交换、VLAN、OSPF、ACL、NAT 等概念，持有 HCIP-Datacom 认证，参加过华为 ICT 大赛网络赛道并获省级奖项。能够使用 eNSP 完成设备配置、连通性调试与故障排查，习惯通过日志和状态信息定位问题。做事细致有耐心，责任心强，沟通协作良好，能够稳定到岗、认真完成日常运维与系统实施工作；学习能力强，愿意快速掌握公司业务流程。';
              const PROJ_NAME = '中型园区网络规划与部署';
              const PROJ_DESC = '围绕中小型园区网络的规划、部署与运维，独立完成需求分析、拓扑设计、设备选型与配置实施。基于 eNSP 搭建核心—汇聚—接入三层架构，用 VLAN 划分办公、教学、宿舍、服务器等业务分区；核心层配置 OSPF 多区域路由并做路由汇总，出口通过 BGP 与外部网络建立邻居并配置策略路由；采用 VRRP 做网关冗余，RSTP 与链路聚合消除环路并提升带宽；通过 ACL、NAT、DHCP 中继完成访问控制与地址规划，并完成 802.1X 认证与 AC+AP 无线组网。使用 ping、tracert、display 系列命令逐层定位并修复 DHCP 地址池耗尽、VLAN 间路由不通、OSPF 邻居建立失败、STP 环路等故障，整理排障步骤与命令清单。';
              const T = {
                '姓名': '李华',
                '出生日期': '2005-01',
                '电子邮件': 'example@example.com',
                '手机号码': '13800000000',
                '高中入学时间': '2021-09-01',
                '高中毕业时间': '2024-06-01',
                '高中学校': '河南省普通高中',
                '毕业时间': '2028-06-01',
                '主修课程': COURSE,
                '本科主修课程': COURSE,
                '担任职务': '心理协会会长；读书协会部长',
                '其他专业': '网络工程',
                '项目名称': PROJ_NAME,
                '描述': PROJ_DESC,
                '项目描述': PROJ_DESC,
                '自我评价': SELF
              };
              const hasProjectField = all.some(e => (e.getAttribute('cname') || '').trim() === '项目名称');

              for (const e of all) {
                const cn = (e.getAttribute('cname') || '').trim();
                if (e.tagName === 'SELECT') {
                  if (!isEmpty(e) || !req(e)) continue;
                  if (cn === '性别' && pick(e, ['男'])) out.filled.push(e.id + '=男');
                  else if (cn === '政治面貌' && pick(e, ['预备党员', '共青团员'])) out.filled.push(e.id + '=预备党员');
                  else if (cn === '最高学历' && pick(e, ['本科'])) out.filled.push(e.id + '=本科');
                  else if (cn === '毕业学校' && pick(e, ['示例大学'])) out.filled.push(e.id + '=示例大学');
                  else if (cn === '专业' && pick(e, ['网络工程'])) out.filled.push(e.id + '=网络工程');
                  else if (cn === '学习成绩排名' && pick(e, ['其他'])) out.filled.push(e.id + '=其他');
                  else if (cn === '是否留学生' && pick(e, ['否'])) out.filled.push(e.id + '=否');
                  else if (cn === '是否应届生' && pick(e, ['是'])) out.filled.push(e.id + '=是');
                  else if (isEmpty(e)) out.missing.push(e.id + ':' + cn + '(select)');
                  continue;
                }
                if (!isEmpty(e)) continue;
                const cn2 = cn;
                if (cn2 === '描述' && !hasProjectField) continue;
                if ((cn2 === '技能' || cn2 === '证书') && e.tagName === 'INPUT') continue;
                const val = T[cn2];
                if (val !== undefined && (hasProjectField || req(e) || cn2 !== '描述')) {
                  setText(e, val);
                  out.filled.push(e.id + '=' + val.slice(0, 16));
                } else if (req(e)) {
                  out.missing.push(e.id + ':' + cn2);
                }
              }

              if (hasProjectField) {
                const g = byId('ddl_CCE2_5_1');
                const c = byId('cc_CCE2_5_1');
                if (g && c && isEmpty(c)) {
                  const groups = ['运维/技术支持', '运维', '技术支持', '网络'];
                  for (const t of groups) {
                    const o = Array.from(g.options || []).find(x => (x.text || '').indexOf(t) >= 0);
                    if (o) {
                      g.value = o.value;
                      fire(g, 'change');
                      try { if (typeof window.DDL_OnChange1 === 'function') window.DDL_OnChange1('D_FUNTYPE', o.value, 'cc_CCE2_5_1'); } catch (err) {}
                      out.filled.push('职位组=' + o.text);
                      await sleep(900);
                      break;
                    }
                  }
                  if (c && isEmpty(c)) {
                    const subs = ['网络工程师', '网络运维', '网络管理员', '运维工程师', '云计算运维', '其他'];
                    for (const t of subs) {
                      const o = Array.from(c.options || []).find(x => (x.text || '').indexOf(t) >= 0);
                      if (o) { c.value = o.value; fire(c, 'change'); out.filled.push('职位=' + o.text); break; }
                    }
                  }
                }
              }

              const skillIds = ['cc_CCF1_6_1', 'cc_CCF1_6_2', 'cc_CCF1_6_3'];
              const certIds = ['cc_CCF2_6_1', 'cc_CCF2_6_2', 'cc_CCF2_6_3'];
              const skills = ['路由交换与网络协议（TCP/IP、VLAN、OSPF、VRRP、ACL/NAT）', 'Linux 命令与 Python 自动化脚本', 'Windows/Linux 系统排障与办公软件'];
              const certs = ['华为 HCIP-Datacom 认证', '大学英语六级（CET-6）', 'OpenAtom OpenHarmony 人才认证'];
              for (let i = 0; i < 3; i++) {
                const s = byId(skillIds[i]);
                if (s && vis(s) && isEmpty(s) && (s.getAttribute('cname') || '').trim() === '技能') {
                  setText(s, skills[i]);
                  out.filled.push(s.id + '=技能' + (i + 1));
                }
                const ce = byId(certIds[i]);
                if (ce && vis(ce) && isEmpty(ce) && (ce.getAttribute('cname') || '').trim() === '证书') {
                  setText(ce, certs[i]);
                  out.filled.push(ce.id + '=证书' + (i + 1));
                }
              }

              return JSON.stringify(out);
            })()
            """;

    @Setter
    private Page page;
    @Setter
    private YjsConfig config;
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
    private final YjsService yjsService;

    private final List<Job> resultList = new ArrayList<>();
    private final Set<String> seenJobIds = new HashSet<>();
    private Set<String> blackCompanies = Set.of();
    private Set<String> blackRecruiters = Set.of();
    private Set<String> blackJobs = Set.of();
    private String currentKeyword = "";
    private LocalDateTime startTime;
    private volatile boolean verifyDetected = false;
    /** 应届生每日投递上限（实测约 100 个/天；达到后平台仍可点申请但不再受理） */
    private static final int DAILY_DELIVERY_LIMIT = 100;
    private volatile boolean limitReached = false;
    private int todayDelivered = 0;
    private Page detailPage;
    private Page myresumePage;

    public interface ProgressCallback {
        void accept(String message, Integer current, Integer total);
    }

    public void prepare() {
        this.resultList.clear();
        this.seenJobIds.clear();
        this.verifyDetected = false;
        this.limitReached = false;
        this.todayDelivered = 0;
        this.startTime = LocalDateTime.now();
        loadBlacklist();
    }

    private void loadBlacklist() {
        try {
            if (bossService == null) return;
            this.blackCompanies = bossService.getBlackCompanies();
            this.blackRecruiters = bossService.getBlackRecruiters();
            this.blackJobs = bossService.getBlackJobs();
            log.info("应届生黑名单加载完成：公司 {} 条，岗位 {} 条，HR职位 {} 条",
                    blackCompanies.size(), blackJobs.size(), blackRecruiters.size());
        } catch (Exception e) {
            log.warn("应届生黑名单加载失败，本次不启用黑名单：{}", e.getMessage());
        }
    }

    public int execute() {
        if (page == null || config == null) {
            throw new IllegalStateException("应届生求职网未初始化 page/config");
        }
        if (shouldStop()) return 0;
        if (startTime == null) startTime = LocalDateTime.now();
        log.info("开始应届生求职网投递任务...");
        sendProgress("开始应届生求职网投递任务...", null, null);

        try {
            this.todayDelivered = yjsService.countDeliveredToday();
        } catch (Exception e) {
            this.todayDelivered = 0;
        }
        if (todayDelivered >= DAILY_DELIVERY_LIMIT) {
            limitReached = true;
            log.warn("应届生今日已投递 {} 个（每日上限约 {}），跳过本轮竞投", todayDelivered, DAILY_DELIVERY_LIMIT);
            sendProgress("应届生今日投递已达上限（" + todayDelivered + "），跳过本轮", null, null);
            return 0;
        }

        List<String> keywords = config.getKeywords();
        if (keywords == null || keywords.isEmpty()) {
            log.info("应届生：未配置关键词，退出");
            return 0;
        }
        int kwNo = 0;
        for (String keyword : keywords) {
            if (shouldStop()) break;
            if (limitReached) break;
            if (verifyDetected || isVerifyPage()) {
                verifyDetected = true;
                log.warn("应届生求职网触发访问验证，任务停止");
                sendProgress("应届生求职网触发访问验证，任务已停止；请完成验证后再重新开始", null, null);
                break;
            }
            kwNo++;
            currentKeyword = keyword;
            try {
                searchAndDeliverByKeyword(keyword, kwNo, keywords.size());
            } catch (Exception e) {
                log.warn("应届生关键词「{}」处理失败：{}", keyword, e.getMessage());
            }
        }
        if (detailPage != null) {
            try { detailPage.close(); } catch (Exception ignored) {}
            detailPage = null;
        }
        if (myresumePage != null) {
            try { myresumePage.close(); } catch (Exception ignored) {}
            myresumePage = null;
        }
        return resultList.size();
    }

    private String buildSearchUrl(String keyword) {
        StringBuilder sb = new StringBuilder(SEARCH_BASE)
                .append(URLEncoder.encode(keyword, StandardCharsets.UTF_8));
        String area = resolveJobArea();
        if (!area.isEmpty()) sb.append("&jobarea=").append(URLEncoder.encode(area, StandardCharsets.UTF_8));
        String jobterm = config == null || config.getJobterm() == null ? "" : config.getJobterm().trim();
        if (!jobterm.isEmpty()) sb.append("&jobterm=").append(jobterm);
        String salary = config == null || config.getSalary() == null ? "" : config.getSalary().trim();
        if (!salary.isEmpty()) sb.append("&saltype=").append(salary);
        return sb.toString();
    }

    private String resolveJobArea() {
        if (config == null) return "";
        String city = config.getCity() == null ? "" : config.getCity().trim();
        if (city.isEmpty()) return "";
        List<String> codes = new ArrayList<>();
        for (String c : city.split("[,，]")) {
            String code = YjsService.CITY_CODES.get(c.trim());
            if (code != null && !codes.contains(code)) codes.add(code);
        }
        return String.join(",", codes);
    }

    private void searchAndDeliverByKeyword(String keyword, int kwNo, int totalKw) {
        String url = buildSearchUrl(keyword);
        log.info("应届生搜索词：{} → {}（{}/{}）", keyword, url, kwNo, totalKw);
        page.navigate(url, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        page.waitForLoadState(LoadState.DOMCONTENTLOADED);
        PlaywrightUtil.sleep(2);
        if (isVerifyPage()) {
            log.warn("应届生搜索页触发访问验证，立即停止投递任务：{}", page.url());
            verifyDetected = true;
            sendProgress("应届生求职网触发访问验证，任务已停止；请完成验证后再重新开始", null, null);
            return;
        }

        try {
            page.waitForSelector(".sensors_exposure.item-content",
                    new Page.WaitForSelectorOptions().setTimeout(8000));
        } catch (Exception e) {
            if (isVerifyPage()) {
                verifyDetected = true;
                log.warn("应届生搜索页触发访问验证，立即停止投递任务：{}", page.url());
                sendProgress("应届生求职网触发访问验证，任务已停止；请完成验证后再重新开始", null, null);
                return;
            }
            log.info("应届生关键词「{}」未找到岗位卡片（可能无结果）：{}", keyword, page.url());
            return;
        }
        applyUiFilters(page);

        int processed = 0;
        int pageCount = 0;
        while (!shouldStop() && !verifyDetected && !limitReached && pageCount < MAX_PAGES) {
            List<Map<String, Object>> cards = readCards();
            if (cards.isEmpty()) break;

            for (Map<String, Object> c : cards) {
                if (shouldStop()) break;
                if (verifyDetected) break;
                if (limitReached) break;
                processed++;
                String href = str(c.get("href"));
                if (href.isEmpty()) continue;
                String jobId = extractJobId(href);
                if (jobId == null || jobId.isEmpty()) jobId = str(c.get("jobId"));
                if (jobId.isEmpty()) continue;
                try {
                    processCard(jobId, href, str(c.get("title")), str(c.get("company")),
                            str(c.get("salary")), str(c.get("tags")), processed);
                } catch (Exception e) {
                    log.debug("应届生处理岗位异常：{} - {}: {}", c.get("company"), c.get("title"), e.getMessage());
                }
            }

            var next = page.locator(".el-pagination .btn-next").first();
            boolean canNext = false;
            try {
                canNext = next.count() > 0 && !next.isDisabled();
                if (canNext) {
                    next.click();
                    PlaywrightUtil.sleep(2);
                    page.waitForLoadState(LoadState.DOMCONTENTLOADED);
                    PlaywrightUtil.sleep(1);
                }
            } catch (Exception e) {
                canNext = false;
            }
            if (!canNext) break;
            pageCount++;
        }
    }

    private void processCard(String jobId, String href, String title, String company, String salary,
                             String tags, int processed) {
        if (jobId == null || jobId.trim().isEmpty()) return;
        if (seenJobIds.contains(jobId)) return;
        seenJobIds.add(jobId);

        if (yjsService.existsByJobId(jobId)) {
            String status = yjsService.getDeliveryStatusByJobId(jobId);
            if ("已投递".equals(status) || "已过滤".equals(status)) {
                log.debug("应届生岗位已处理过（{}），跳过：{} - {}", status, company, title);
                return;
            }
        }

        if (!yjsService.existsByJobId(jobId)) {
            try {
                YjsJobDataEntity entity = new YjsJobDataEntity();
                entity.setJobId(jobId);
                entity.setJobTitle(title);
                entity.setJobLink(href);
                entity.setSalary(salary);
                entity.setCompanyName(company);
                entity.setDeliveryStatus("未投递");
                yjsService.insertJob(entity);
            } catch (Exception ignored) {}
        }

        String companyHit = BlacklistMatcher.firstHit(blackCompanies, company);
        if (companyHit != null) {
            log.info("被过滤（应届生）：公司黑名单命中「{}」 | 公司：{} | 岗位：{}", companyHit, company, title);
            yjsService.markFilteredByJobId(jobId);
            return;
        }
        String jobHit = BlacklistMatcher.firstHit(blackJobs, title);
        if (jobHit != null) {
            log.info("被过滤（应届生）：岗位黑名单命中「{}」 | 公司：{} | 岗位：{}", jobHit, company, title);
            yjsService.markFilteredByJobId(jobId);
            return;
        }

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
                    log.info("被过滤（应届生）：岗位匹配度不足 | 公司：{} | 岗位：{} | {}", company, title, reason);
                    yjsService.markFilteredByJobId(jobId);
                    return;
                }
            }
        }

        Page detail = ensureDetailPage();
        try {
            detail.navigate(href, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            PlaywrightUtil.sleep(3 + (int) (Math.random() * 4));
            if (isVerifyPage(detail)) {
                log.warn("应届生详情页触发访问验证，立即停止投递任务：{}", detail.url());
                verifyDetected = true;
                sendProgress("应届生求职网触发访问验证，任务已停止；请完成验证后再重新开始", null, null);
                return;
            }
            try {
                detail.waitForSelector(".detail-title-left-top, .detail-content-common.jobinfo",
                        new Page.WaitForSelectorOptions().setTimeout(8000));
            } catch (Exception e) {
                log.debug("应届生详情页未加载：{} - {}", company, title);
                return;
            }

            String detailTitle = extractDetailTitle(detail);
            if (detailTitle.isEmpty()) detailTitle = title;
            String detailCompany = extractDetailCompany(detail);
            if (detailCompany.isEmpty()) detailCompany = company;
            String detailSalary = extractDetailSalary(detail);
            if (detailSalary.isEmpty()) detailSalary = salary;
            String jdText = extractDetailJd(detail);

            String pageText = bodyText(detail);
            if (pageText.contains("已申请") || pageText.contains("已投递")) {
                yjsService.markDeliveredByJobId(jobId);
                log.debug("应届生平台显示已投递，跳过：{} - {}", detailCompany, detailTitle);
                return;
            }

            if (matchRules != null && matchRules.usable()) {
                JobMatcher.Result mr = JobMatcher.evaluate(matchRules, detailTitle, jdText,
                        detailCompany, null, detailSalary, tags);
                if (!mr.pass()) {
                    log.info("被过滤（应届生）：岗位匹配度不足 | 公司：{} | 岗位：{} | {}", detailCompany, detailTitle, mr.reason());
                    yjsService.markFilteredByJobId(jobId);
                    return;
                }
                log.debug("通过选岗（应届生）：{} - {} | {}", detailCompany, detailTitle, mr.reason());
            }

            // AI 招呼语（写入在线简历「个人优势」）与 AI 定制简历（上传附件简历）
            String aiGreeting = null;
            if (aiGreetingService != null && aiGreetingService.isEnabled() && !jdText.isBlank()) {
                AiGreetingService.Decision decision = aiGreetingService.generate(
                        "应届生求职网", currentKeyword, detailTitle, jdText);
                if (decision.skipCurrentJob()) {
                    log.info("AI判定不合适，跳过（应届生）：{} - {}", detailCompany, detailTitle);
                    yjsService.markFilteredByJobId(jobId);
                    return;
                }
                aiGreeting = decision.message();
            }
            if ((aiGreeting == null || aiGreeting.isBlank()) && matchRules != null && matchRules.usable()) {
                aiGreeting = GreetingGenerator.generate(matchRules.getGreeting(), detailTitle, jdText);
            }
            prepareResumeProfile(aiGreeting, detailCompany, detailTitle, jdText);

            ApplyOutcome outcome = applyOnDetail(detail);
            if (outcome == ApplyOutcome.APPLIED || outcome == ApplyOutcome.ALREADY_APPLIED) {
                yjsService.markDeliveredByJobId(jobId);
                if (outcome == ApplyOutcome.APPLIED) {
                    todayDelivered++;
                    Job job = new Job();
                    job.setHref(href);
                    job.setJobName(detailTitle);
                    job.setCompanyName(detailCompany);
                    job.setSalary(detailSalary);
                    job.setJobInfo(tags);
                    resultList.add(job);
                    log.info("应届生已投递：{} | {} | {}", detailCompany, detailTitle, detailSalary);
                    sendProgress("应届生已投递：" + detailCompany + " - " + detailTitle, processed, processed);
                    if (todayDelivered >= DAILY_DELIVERY_LIMIT) {
                        limitReached = true;
                        log.warn("应届生今日已投递 {} 个，达到每日上限（约 {}），停止本轮投递", todayDelivered, DAILY_DELIVERY_LIMIT);
                        sendProgress("应届生今日投递已达上限（" + todayDelivered + "），停止本轮投递", null, null);
                    }
                }
            } else if (outcome == ApplyOutcome.LIMIT_REACHED) {
                limitReached = true;
                log.warn("应届生平台提示投递已达上限：{} - {}，停止本轮投递", detailCompany, detailTitle);
                sendProgress("应届生今日投递已达上限，停止本轮投递", null, null);
            } else if (outcome == ApplyOutcome.FAILED) {
                log.debug("应届生投递未成功：{} - {}", detailCompany, detailTitle);
            }
            PlaywrightUtil.sleep(2);
        } catch (Exception e) {
            log.debug("应届生详情页处理异常：{} - {}: {}", company, title, e.getMessage());
        } finally {
            // 每个岗位处理完立即关闭详情页标签，避免标签页堆积
            if (detail != null) {
                try { detail.close(); } catch (Exception ignored) {}
            }
            if (this.detailPage == detail) {
                this.detailPage = null;
            }
            // 关闭其它临时标签页，但保留主标签与我的简历页（复用）
            try {
                if (page != null) {
                    for (Page p : new ArrayList<>(page.context().pages())) {
                        if (p == null || p.isClosed()) continue;
                        if (p == page || p == detail || p == myresumePage) continue;
                        try { p.close(); } catch (Exception ignored) {}
                    }
                }
            } catch (Exception ignored) {}
        }
    }

    private Page ensureDetailPage() {
        if (detailPage == null || detailPage.isClosed()) {
            detailPage = page.context().newPage();
            detailPage.setDefaultTimeout(30000);
        }
        return detailPage;
    }

    private void applyUiFilters(Page p) {
        if (config == null) return;
        try {
            clickMultiSelect(p, "学历要求", YjsService.labelFor(YjsService.DEGREE_OPTIONS, config.getDegree()));
            clickMultiSelect(p, "工作年限", YjsService.labelFor(YjsService.WORK_YEAR_OPTIONS, config.getWorkYear()));
            clickMultiSelect(p, "公司性质", YjsService.labelFor(YjsService.COTYPE_OPTIONS, config.getCotype()));
            clickMultiSelect(p, "公司规模", YjsService.labelFor(YjsService.COSIZE_OPTIONS, config.getCosize()));
        } catch (Exception e) {
            log.warn("应届生设置筛选失败：{}", e.getMessage());
        }
    }

    private void clickMultiSelect(Page p, String label, String optionLabel) {
        if (optionLabel == null || optionLabel.isEmpty() || "全部".equals(optionLabel)) return;
        try {
            Locator target = null;
            Locator all = p.locator(".mutiselect");
            int n = all.count();
            for (int i = 0; i < n; i++) {
                Locator m = all.nth(i);
                try {
                    if (!m.isVisible()) continue;
                    Locator v = m.locator(".val");
                    if (v.count() == 0) continue;
                    String t = v.first().innerText();
                    if (t != null && t.trim().startsWith(label)) {
                        target = m;
                        break;
                    }
                } catch (Exception ignored) {}
            }
            if (target == null) {
                log.warn("应届生未找到筛选项：{}", label);
                return;
            }
            target.locator(".mutiselect-input").first().click();
            PlaywrightUtil.sleep(1);
            Locator items = target.locator(".mutiselect-select-item");
            int cnt = items.count();
            boolean clicked = false;
            for (int i = 0; i < cnt; i++) {
                Locator it = items.nth(i);
                try {
                    if (!it.isVisible()) continue;
                    String t = it.innerText();
                    if (t != null && t.trim().equals(optionLabel)) {
                        it.click();
                        clicked = true;
                        break;
                    }
                } catch (Exception ignored) {}
            }
            if (!clicked) {
                log.warn("应届生筛选项「{}」未找到选项「{}」", label, optionLabel);
                return;
            }
            PlaywrightUtil.sleep(3);
            log.info("应届生已设置筛选：{} = {}", label, optionLabel);
        } catch (Exception e) {
            log.warn("应届生设置筛选「{}」失败：{}", label, e.getMessage());
        }
    }

    private Page ensureMyresumePage() {
        if (myresumePage == null || myresumePage.isClosed()) {
            myresumePage = page.context().newPage();
            myresumePage.setDefaultTimeout(30000);
        }
        return myresumePage;
    }

    private void prepareResumeProfile(String greeting, String company, String title, String jdText) {
        boolean hasGreeting = greeting != null && !greeting.isBlank();
        boolean hasResume = resumeService != null && jdText != null && !jdText.isBlank();
        if (!hasGreeting && !hasResume) return;
        try {
            Page mp = ensureMyresumePage();
            mp.navigate(MYRESUME_URL, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            PlaywrightUtil.sleep(2);
            try {
                mp.waitForSelector(".edu-wrap, .body-item-advantage",
                        new Page.WaitForSelectorOptions().setTimeout(10000));
            } catch (Exception e) {
                log.warn("应届生个人中心未加载：{} - {}", company, title);
                return;
            }
            if (hasGreeting) {
                updateSelfIntroduction(mp, greeting, company, title);
            }
            if (hasResume) {
                ResumeService.ResumeResult rr = resumeService.generate("应届生求职网", title, company, jdText);
                if (rr != null && rr.success()) {
                    uploadAttachment(mp, rr, company, title);
                } else if (rr != null) {
                    log.warn("应届生定制简历生成失败：{} - {}: {}", company, title, rr.message());
                }
            }
        } catch (Exception e) {
            log.warn("应届生准备简历/个人优势失败：{} - {}: {}", company, title, e.getMessage());
        }
    }

    private void updateSelfIntroduction(Page mp, String greeting, String company, String title) {
        try {
            String msg = greeting.trim();
            if (msg.length() > 500) msg = msg.substring(0, 500);
            Locator adv = mp.locator(".edu-wrap").filter(new Locator.FilterOptions().setHasText("个人优势")).first();
            if (adv.count() == 0) {
                log.warn("应届生未找到「个人优势」区域：{} - {}", company, title);
                return;
            }
            Locator op = adv.locator(".op-add").first();
            if (op.count() == 0) {
                log.warn("应届生未找到「个人优势」编辑按钮：{} - {}", company, title);
                return;
            }
            op.click();
            PlaywrightUtil.sleep(1);
            Locator ta = adv.locator("textarea.el-textarea__inner").first();
            try {
                ta.waitFor(new Locator.WaitForOptions().setTimeout(5000));
            } catch (Exception e) {
                log.warn("应届生「个人优势」输入框未出现：{} - {}", company, title);
                return;
            }
            ta.fill(msg);
            PlaywrightUtil.sleep(1);
            Locator save = adv.locator(".form-footer .btn-wrap button.el-button--primary").first();
            if (save.count() == 0) {
                log.warn("应届生未找到「个人优势」保存按钮：{} - {}", company, title);
                return;
            }
            save.click();
            PlaywrightUtil.sleep(2);
            String after = bodyText(mp);
            String check = msg.length() > 25 ? msg.substring(0, 25) : msg;
            if (after.contains(check)) {
                log.info("应届生已更新AI个人优势（招呼语）：{} | {}", company, title);
            } else {
                log.warn("应届生个人优势保存结果未确认：{} - {}", company, title);
            }
        } catch (Exception e) {
            log.warn("应届生更新个人优势异常：{} - {}: {}", company, title, e.getMessage());
        }
    }

    private void uploadAttachment(Page mp, ResumeService.ResumeResult rr, String company, String title) {
        try {
            String fileName = rr.fileName();
            // 删除按钮在 DOM 中但默认不可见（悬停才出现），用 JS 直接触发点击
            Object delRes = mp.evaluate("() => {"
                    + "const li = Array.from(document.querySelectorAll('.attach .file-op-wrap li'))"
                    + "  .find(x => (x.innerText || '').trim() === '删除');"
                    + "if (!li) return 'none'; li.click(); return 'clicked'; }");
            if ("clicked".equals(String.valueOf(delRes))) {
                PlaywrightUtil.sleep(1);
                Locator ok = mp.locator(".attachment-dialog .dialog-footer .btn").filter(new Locator.FilterOptions().setHasText("确认")).first();
                if (ok.count() == 0) {
                    ok = mp.locator(".attachment-dialog .dialog-footer .btn:not(.cancel)").last();
                }
                if (ok.count() > 0) {
                    ok.click();
                    PlaywrightUtil.sleep(3);
                }
            }
            Locator input = mp.locator(".attach input[type=file]").first();
            try {
                input.waitFor(new Locator.WaitForOptions().setTimeout(8000).setState(WaitForSelectorState.ATTACHED));
            } catch (Exception e) {
                log.warn("应届生未找到附件简历上传控件：{} - {}", company, title);
                return;
            }
            input.setInputFiles(Path.of(rr.path()));
            PlaywrightUtil.sleep(4);
            boolean found = false;
            String uploadedName = "";
            for (int i = 0; i < 20; i++) {
                try {
                    Locator nameEl = mp.locator(".attach .file .file-op-wrap .info .name").first();
                    if (nameEl.count() > 0) {
                        uploadedName = nameEl.innerText().trim();
                        found = true;
                        break;
                    }
                } catch (Exception ignored) {}
                PlaywrightUtil.sleep(1);
            }
            if (found) {
                log.info("应届生已上传AI定制简历：{} | {} | {}（{}）", company, title, fileName, uploadedName);
            } else {
                log.warn("应届生附件简历上传后未确认：{} - {} | {}", company, title, fileName);
            }
        } catch (Exception e) {
            log.warn("应届生上传附件简历失败：{} - {}: {}", company, title, e.getMessage());
        }
    }

    private enum ApplyOutcome { APPLIED, ALREADY_APPLIED, FAILED, SKIPPED, LIMIT_REACHED }

    private ApplyOutcome applyOnDetail(Page d) {
        try {
            String text = bodyText(d);
            if (text.contains("已申请") || text.contains("已投递")) return ApplyOutcome.ALREADY_APPLIED;
            Locator btn = d.locator(".delivery-btn, .delivery").first();
            if (btn.count() == 0 || !btn.isVisible()) {
                log.debug("应届生未找到「立即申请」按钮");
                return ApplyOutcome.SKIPPED;
            }
            List<Page> before = new ArrayList<>(d.context().pages());
            btn.click();
            PlaywrightUtil.sleep(2);
            // 若跳转了第三方网申页（-101 / window.open），进入网申自动填表流程
            Page popup = null;
            long waitStart = System.currentTimeMillis();
            while (popup == null && System.currentTimeMillis() - waitStart < 10000) {
                for (Page p : new ArrayList<>(d.context().pages())) {
                    if (p != null && !p.isClosed() && !before.contains(p)) { popup = p; break; }
                }
                if (popup == null) PlaywrightUtil.sleep(1);
            }
            if (popup == null) {
                try {
                    String t0 = bodyText(d).replaceAll("\\s+", " ");
                    String head = t0.length() > 300 ? t0.substring(0, 300) : t0;
                    String tail = t0.length() > 500 ? t0.substring(t0.length() - 500) : t0;
                    String dlg = "";
                    try {
                        dlg = String.valueOf(d.evaluate("() => JSON.stringify(Array.from(document.querySelectorAll('.el-dialog__wrapper,.el-message,.el-message-box,.el-dialog,.el-drawer,.ant-modal,.modal')).filter(e=>{const r=e.getBoundingClientRect(); return r.width>0&&r.height>0;}).map(e=>(e.innerText||'').replace(/\\s+/g,' ').slice(0,240)))"));
                    } catch (Exception ignored) {}
                    log.info("应届生点击申请后无新页面（pages={}）：{} || TAIL：{} || DIALOG：{}", d.context().pages().size(), head, tail, dlg);
                } catch (Exception ignored) {}
            }
            if (popup != null) {
                final Page webPage = popup;
                try {
                    log.info("应届生进入网申流程：{}", safeUrl(webPage));
                    ApplyOutcome outcome = handleWebApply(webPage);
                    log.info("应届生网申流程结束：{} | 结果 {}", safeUrl(webPage), outcome);
                    return outcome;
                } catch (Exception e) {
                    log.warn("应届生网申流程异常：{}", e.getMessage());
                    return ApplyOutcome.FAILED;
                } finally {
                    try { if (!webPage.isClosed()) webPage.close(); } catch (Exception ignored) {}
                }
            }
            // 可能弹出确认弹窗
            try {
                Locator dlgBtn = d.locator(".el-dialog__wrapper button:has-text('确定'), .el-dialog__wrapper button:has-text('立即投递'), .el-dialog__wrapper button:has-text('投递')").first();
                if (dlgBtn.count() > 0 && dlgBtn.isVisible()) {
                    dlgBtn.click();
                    PlaywrightUtil.sleep(2);
                }
            } catch (Exception ignored) {}
            String after = bodyText(d);
            if (after.contains("已申请") || after.contains("已投递")) {
                return ApplyOutcome.APPLIED;
            }
            if (after.contains("上限") || after.contains("已达今日") || after.contains("投递次数已满")) {
                return ApplyOutcome.LIMIT_REACHED;
            }
            return ApplyOutcome.FAILED;
        } catch (Exception e) {
            log.debug("应届生点击投递异常：{}", e.getMessage());
            return ApplyOutcome.FAILED;
        }
    }

    private String safeUrl(Page p) {
        try { return p == null ? "" : p.url(); } catch (Exception e) { return ""; }
    }

    /**
     * 驱动 51job 网申（xyz.51job.com）多步表单：志愿选择 → FillInResume 多步填表 → 提交。
     */
    private ApplyOutcome handleWebApply(Page webPage) {
        try { webPage.setDefaultTimeout(15000); } catch (Exception ignored) {}
        try {
            webPage.onDialog(dlg -> {
                log.info("应届生网申弹窗：{}", dlg.message());
                try { dlg.dismiss(); } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
        long deadline = System.currentTimeMillis() + 8 * 60 * 1000;
        int same = 0;
        while (System.currentTimeMillis() < deadline) {
            PlaywrightUtil.sleep(1500);
            String url = safeUrl(webPage);
            String text = bodyText(webPage);
            String sig = url + "|" + text.length();
            if (text.contains("投递成功") || url.contains("xyzsuccess")) {
                return ApplyOutcome.APPLIED;
            }
            if (url.contains("JobsSelect") || text.contains("请选择志愿")) {
                try {
                    Locator ok = webPage.locator("#btnOk, input[id$=btnOk]").first();
                    if (ok.count() > 0 && ok.isVisible()) {
                        ok.click();
                        PlaywrightUtil.sleep(2500);
                    } else {
                        log.warn("应届生网申：志愿选择页未找到确定按钮：{}", url);
                        return ApplyOutcome.FAILED;
                    }
                } catch (Exception e) {
                    log.debug("应届生网申选择志愿异常：{}", e.getMessage());
                }
                String nsig = safeUrl(webPage) + "|" + bodyText(webPage).length();
                same = nsig.equals(sig) ? same + 1 : 0;
                if (same >= 5) return ApplyOutcome.FAILED;
                continue;
            }
            if (url.contains("FillInResume") || (text.contains("基本信息") && text.contains("教育经历"))) {
                String filled = "";
                try {
                    Object res = webPage.evaluate(WEB_APPLY_FILL_JS);
                    filled = String.valueOf(res);
                } catch (Exception e) {
                    log.debug("应届生网申填表JS异常：{}", e.getMessage());
                }
                if (!filled.isEmpty() && !"null".equals(filled)) {
                    log.info("应届生网申自动填表：{}", filled);
                }
                Locator submit = webPage.locator("#imgbtnSubmit").first();
                Locator next = webPage.locator("#imgbtnNext").first();
                if (submit.count() > 0 && submit.isVisible()) {
                    submit.click();
                    PlaywrightUtil.sleep(3500);
                    String after = bodyText(webPage);
                    if (after.contains("投递成功") || safeUrl(webPage).contains("xyzsuccess")) {
                        return ApplyOutcome.APPLIED;
                    }
                } else if (next.count() > 0 && next.isVisible()) {
                    next.click();
                    PlaywrightUtil.sleep(2500);
                    try { webPage.waitForLoadState(LoadState.DOMCONTENTLOADED); } catch (Exception ignored) {}
                } else {
                    log.warn("应届生网申：填表页未找到下一步/提交按钮：{}", url);
                    return ApplyOutcome.FAILED;
                }
                String nsig = safeUrl(webPage) + "|" + bodyText(webPage).length();
                same = nsig.equals(sig) ? same + 1 : 0;
                if (same >= 4) {
                    String bt = bodyText(webPage);
                    log.warn("应届生网申：页面连续未推进（可能必填项未填/校验未通过）：{} | {}", safeUrl(webPage),
                            bt.substring(0, Math.min(300, bt.length())));
                    return ApplyOutcome.FAILED;
                }
                continue;
            }
            same++;
            if (same >= 15) {
                log.warn("应届生网申：停留在未知页面：{} | {}", url, text.substring(0, Math.min(200, text.length())));
                return ApplyOutcome.FAILED;
            }
        }
        log.warn("应届生网申流程超时：{}", safeUrl(webPage));
        return ApplyOutcome.FAILED;
    }

    private String extractDetailTitle(Page p) {
        try {
            Locator el = p.locator(".detail-title-left-top").first();
            if (el.count() == 0) return "";
            String t = el.innerText();
            if (t == null) return "";
            String[] lines = t.split("\\n");
            return lines.length > 0 ? lines[0].trim() : t.trim();
        } catch (Exception e) {
            return "";
        }
    }

    private String extractDetailSalary(Page p) {
        try {
            Locator el = p.locator(".detail-title-left-top").first();
            if (el.count() == 0) return "";
            String t = el.innerText();
            if (t == null) return "";
            String[] lines = t.split("\\n");
            return lines.length > 1 ? lines[1].trim() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private String extractDetailCompany(Page p) {
        try {
            Locator el = p.locator(".detail-content-compnav-center").first();
            if (el.count() == 0) return "";
            String t = el.innerText();
            return t == null ? "" : t.trim();
        } catch (Exception e) {
            return "";
        }
    }

    private String extractDetailJd(Page p) {
        try {
            Locator el = p.locator(".detail-content-common.jobinfo").first();
            if (el.count() == 0) return "";
            String t = el.innerText();
            return t == null ? "" : t.trim();
        } catch (Exception e) {
            return "";
        }
    }

    private List<Map<String, Object>> readCards() {
        try {
            Object raw = page.evaluate(READ_CARDS_JS);
            if (raw instanceof String s && !s.isBlank()) {
                return new ObjectMapper().readValue(s, new TypeReference<List<Map<String, Object>>>() {});
            }
        } catch (Exception e) {
            log.debug("应届生读取卡片失败：{}", e.getMessage());
        }
        return new ArrayList<>();
    }

    private boolean isVerifyPage() {
        return isVerifyPage(page);
    }

    private boolean isVerifyPage(Page p) {
        if (p == null) return false;
        try {
            String u = p.url();
            if (u != null && (u.contains("/verify") || u.contains("captcha"))) return true;
            Object bt = p.evaluate("() => document.body ? document.body.innerText : ''");
            String text = bt == null ? "" : String.valueOf(bt);
            return text.contains("访问验证") || text.contains("点击进行验证") || text.contains("请按住滑块");
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String extractJobId(String href) {
        if (href == null) return null;
        try {
            String path = URI.create(href).getPath();
            Matcher m = JOB_ID_RE.matcher(path);
            return m.find() ? m.group(1) : null;
        } catch (Exception e) {
            return null;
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
