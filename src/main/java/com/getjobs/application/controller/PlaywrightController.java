package com.getjobs.application.controller;

import com.getjobs.worker.manager.PlaywrightManager;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.WaitForSelectorState;
import com.microsoft.playwright.options.WaitUntilState;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.ArrayList;
import java.util.List;

/**
 * Playwright管理控制器
 * 用于测试和管理Playwright实例
 */
@RestController
@RequestMapping("/api/playwright")
public class PlaywrightController {

    private final PlaywrightManager playwrightManager;

    public PlaywrightController(PlaywrightManager playwrightManager) {
        this.playwrightManager = playwrightManager;
    }

    /**
     * 获取Playwright状态信息
     */
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getStatus() {
        Map<String, Object> status = new HashMap<>();
        status.put("initialized", playwrightManager.isInitialized());
        status.put("cdpPort", playwrightManager.getCdpPort());
        status.put("hasBossPage", playwrightManager.isPlatformPageOpen("boss"));
        // 改用持久化上下文后没有独立的 Browser 对象，context 即代表浏览器本身
        status.put("hasBrowser", playwrightManager.getContext() != null);
        status.put("bossLoggedIn", playwrightManager.isLoggedIn("boss"));

        return ResponseEntity.ok(status);
    }

    /**
     * 指纹自检：确认当前浏览器有没有暴露自动化特征。
     * <p>
     * 期望值：
     * navigator.webdriver = false（真实 Chrome 就是 false，undefined 反而是老式 stealth 脚本的痕迹）；
     * userAgentData 必须存在且 platform/brands 与 UA 自洽；cdc_ 残留为空。
     */
    @GetMapping("/fingerprint")
    public ResponseEntity<Map<String, Object>> fingerprint() {
        try {
            // Playwright 调用必须走专用线程，不能直接在 http-nio 线程上调
            Object raw = playwrightManager.callOnPlaywright(() -> playwrightManager.getBossPage().evaluate("""
                    () => {
                        const uaData = navigator.userAgentData;
                        return {
                            'navigator.webdriver': String(navigator.webdriver),
                            'userAgent': navigator.userAgent,
                            'navigator.platform': navigator.platform,
                            'uaData.platform': uaData ? uaData.platform : '(缺失-异常)',
                            'uaData.brands': uaData && uaData.brands
                                ? uaData.brands.map(b => b.brand + ' ' + b.version).join(', ')
                                : '(缺失-异常)',
                            'cdc_残留': Object.keys(window).filter(k => k.startsWith('cdc_')).join(',') || '(无)',
                            'url': location.href
                        };
                    }"""));
            Map<String, Object> result = new HashMap<>();
            result.put("success", true);
            result.put("fingerprint", raw);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            Map<String, Object> error = new HashMap<>();
            error.put("success", false);
            error.put("error", e.getMessage());
            return ResponseEntity.internalServerError().body(error);
        }
    }

    /**
     * 诊断：对比"常驻的 bossPage 标签页"和"新开的受控标签页"加载同一地址的表现。
     * <p>
     * 现象是 bossPage 一直转圈加载不完，但在同一个浏览器里手动新开标签页打开同样的地址却正常。
     * 同浏览器同 profile 同指纹，差别只可能在标签页本身，这里把这个变量隔离出来。
     */
    @GetMapping("/diagnose")
    public ResponseEntity<Map<String, Object>> diagnose(
            @RequestParam(defaultValue = "https://www.zhipin.com/web/geek/jobs?query=Java&city=101020100") String url) {
        Map<String, Object> out = new LinkedHashMap<>();
        String probeJs = """
                () => ({
                  readyState: document.readyState,
                  title: document.title,
                  url: location.href,
                  bodyLength: document.body ? document.body.innerHTML.length : 0,
                  jobCards: document.querySelectorAll('li.job-card-box, li.job-card-wrapper').length,
                  listContainers: document.querySelectorAll('ul.rec-job-list, ul.job-list-box, .job-list-box').length,
                  pending: performance.getEntriesByType('resource')
                             .filter(r => r.responseEnd === 0).map(r => r.name).slice(0, 8)
                })""";
        // 刻意不碰常驻的 bossPage：它一旦卡在"永久加载"，evaluate 会无限期阻塞（没有默认超时），
        // 整个诊断请求也会跟着挂死。这里只用全新的受控标签页做对照。
        String[] targets = {"https://www.zhipin.com", url};
        try {
            playwrightManager.callOnPlaywright(() -> {
                for (String target : targets) {
                    Map<String, Object> result = new LinkedHashMap<>();
                    Page probe = null;
                    long start = System.currentTimeMillis();
                    try {
                        probe = playwrightManager.getContext().newPage();
                        probe.setDefaultTimeout(20_000);
                        probe.navigate(target, new Page.NavigateOptions()
                                .setTimeout(20_000)
                                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                        result.put("navigateMs", System.currentTimeMillis() - start);
                        probe.waitForTimeout(5_000);
                        result.put("currentUrl", probe.url());
                        result.put("probe", probe.evaluate(probeJs));
                    } catch (Exception e) {
                        result.put("elapsedMs", System.currentTimeMillis() - start);
                        result.put("error", e.getMessage() == null ? e.toString()
                                : e.getMessage().split("\n")[0]);
                    } finally {
                        if (probe != null) {
                            try {
                                probe.close();
                            } catch (Exception ignored) {
                            }
                        }
                    }
                    out.put(target, result);
                }
                return null;
            });
            out.put("success", true);
        } catch (Exception e) {
            out.put("success", false);
            out.put("error", e.getMessage());
        }
        return ResponseEntity.ok(out);
    }

    /**
     * 猎聘诊断：在常驻的猎聘标签页上取卡片 HTML 与聊天按钮相关信息
     */
    @GetMapping("/liepin-cards")
    public ResponseEntity<Map<String, Object>> liepinCards(
            @RequestParam(defaultValue = "0") int index,
            @RequestParam(defaultValue = "0") int hover,
            @RequestParam(defaultValue = "0") int click) {
        try {
            Object raw = playwrightManager.callOnPlaywright(() -> {
                Page p = playwrightManager.getLiepinPage();
                if (click == 1) {
                    p.evaluate("""
(i) => {
                        const cards = document.querySelectorAll("div[class*='jobCardPcContainer'], div[class*='job-card-pc-container']");
                        const el = cards[i];
                        if (!el) return;
                        el.click();
                    }""", index);
                    p.waitForTimeout(2000);
                }
                if (hover == 1) {
                    p.evaluate("""
(i) => {
                        const cards = document.querySelectorAll("div[class*='jobCardPcContainer'], div[class*='job-card-pc-container']");
                        const el = cards[i];
                        if (!el) return;
                        const r = el.getBoundingClientRect();
                        const cx = r.left + r.width / 2, cy = r.top + r.height / 2;
                        for (const t of [el, el.parentElement]) {
                            for (const type of ['mouseover','mousemove','mouseenter']) {
                                try { t.dispatchEvent(new MouseEvent(type, {bubbles: type !== 'mouseenter', cancelable: true, view: window, clientX: cx, clientY: cy})); } catch (e) {}
                            }
                        }
                    }""", index);
                    p.waitForTimeout(800);
                }
                return p.evaluate("""
(i) => {
                    const cards = document.querySelectorAll("div[class*='jobCardPcContainer'], div[class*='job-card-pc-container']");
                    const el = cards[i];
                    const btns = el ? Array.from(el.querySelectorAll('button, a, [role="button"]')).map(b => (b.innerText || b.textContent || '').trim().slice(0,30)).filter(Boolean) : [];
                    return {
                        url: location.href.slice(0,200),
                        title: document.title,
                        cardCount: cards.length,
                        firstHtml: el ? el.outerHTML.slice(0, 4000) : '',
                        btns: btns.slice(0,10),
                        chatBtnBoxCount: document.querySelectorAll('.chatBtnBox').length,
                        hasRecruiterInfoBox: !!document.querySelector('.recruiter-info-box'),
                        hasRecruiterInfoBox2: !!document.querySelector('.recruiterInfoBox'),
                        drawerCount: document.querySelectorAll('[class*="ant-im-drawer"]').length,
                        drawerText: (() => { const d = document.querySelector('[class*="ant-im-drawer"]'); return d ? (d.innerText || '').replace(/\\s+/g,' ').slice(0, 1200) : ''; })(),
                        drawerHtml: (() => { const d = document.querySelector('[class*="ant-im-drawer"]'); return d ? d.outerHTML.slice(0, 8000) : ''; })(),
                        textareas: Array.from(document.querySelectorAll('textarea')).map(t => ({cls: t.className, ph: t.placeholder || '', vis: t.offsetParent !== null})).slice(0, 8),
                        editables: Array.from(document.querySelectorAll('[contenteditable="true"]')).map(t => ({cls: t.className, vis: t.offsetParent !== null})).slice(0, 8),
                        pageButtons: Array.from(document.querySelectorAll('button, a, [role="button"]')).map(b => (b.innerText || b.textContent || '').trim().replace(/\\s+/g,' ').slice(0,20)).filter(Boolean).slice(0,40),
                        bodyText: (document.body.innerText || '').replace(/\\s+/g,' ').slice(0, 800)
                    };
                }""", index);
            });
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("data", raw);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("success", false);
            error.put("error", e.getMessage());
            return ResponseEntity.internalServerError().body(error);
        }
    }

    /**
     * 猎聘聊天窗口 DOM 探针：点卡片 → 点详情面板「聊一聊」→ 抓取聊天窗口 DOM
     */
    @GetMapping("/liepin-chat-probe")
    public ResponseEntity<Map<String, Object>> liepinChatProbe(@RequestParam(defaultValue = "0") int index) {
        try {
            Object raw = playwrightManager.callOnPlaywright(() -> {
                Page p = playwrightManager.getLiepinPage();
                p.evaluate("""
(i) => {
                    const cards = document.querySelectorAll("div[class*='jobCardPcContainer'], div[class*='job-card-pc-container']");
                    const el = cards[i];
                    if (el) el.click();
                }""", index);
                p.waitForTimeout(1500);
                p.evaluate("""
() => {
                    const btns = Array.from(document.querySelectorAll('button'));
                    const b = btns.find(x => ((x.innerText || x.textContent || '').trim()).includes('聊一聊'));
                    if (b) b.click();
                }""");
                p.waitForTimeout(2500);
                return p.evaluate("""
() => {
                    const drawer = document.querySelector('[class*="ant-im-drawer"]') || document.querySelector('[class*="im-ui"]');
                    const modal = document.querySelector('.im-ui-basic-chat-modal') || document.querySelector('[class*="ant-im-modal"]');
                    const drawerEls = Array.from(document.querySelectorAll('[class*="ant-im"], [class*="im-ui"]')).slice(0, 30).map(e => e.className);
                    const txt = drawer ? (drawer.innerText || '').replace(/\\s+/g,' ').slice(0, 1500) : '';
                    const html = drawer ? drawer.outerHTML.slice(0, 12000) : '';
                    const modalHtml = modal ? modal.outerHTML.slice(0, 12000) : '';
                    const modalText = modal ? (modal.innerText || '').replace(/\\s+/g,' ').slice(0, 1200) : '';
                    const areas = Array.from(document.querySelectorAll('textarea, [contenteditable="true"], input')).map(e => ({tag: e.tagName, cls: (e.className || '').toString(), ph: e.getAttribute('placeholder') || '', vis: e.offsetParent !== null})).slice(0, 20);
                    const btns = Array.from(document.querySelectorAll('button')).map(b => ({cls: (b.className || '').toString().slice(0,80), text: (b.innerText || b.textContent || '').trim().slice(0,20), vis: b.offsetParent !== null})).slice(-40);
                    return {drawerFound: !!drawer, modalFound: !!modal, drawerEls, txt, html, modalHtml, modalText, areas, btns};
                }""");
            });
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("data", raw);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("success", false);
            error.put("error", e.getMessage());
            return ResponseEntity.internalServerError().body(error);
        }
    }

    /**
     * 测试Boss导航功能
     */
    @GetMapping("/test-navigate")
    public ResponseEntity<Map<String, String>> testNavigate() {
        try {
            playwrightManager.getBossPage().navigate("https://www.zhipin.com");
            String title = playwrightManager.getBossPage().title();

            Map<String, String> result = new HashMap<>();
            result.put("success", "true");
            result.put("title", title);
            result.put("url", playwrightManager.getBossPage().url());

            return ResponseEntity.ok(result);
        } catch (Exception e) {
            Map<String, String> error = new HashMap<>();
            error.put("success", "false");
            error.put("error", e.getMessage());
            return ResponseEntity.internalServerError().body(error);
        }
    }

    /**
     * 鱼泡直聘页面诊断（可传 url 导航后抓取）
     */
    @GetMapping("/yupao-probe")
    public ResponseEntity<Map<String, Object>> yupaoProbe(@RequestParam(required = false) String url,
                                                          @RequestParam(required = false) String click) {
        try {
            Object raw = playwrightManager.callOnPlaywright(() -> {
                Page p = playwrightManager.getYupaoPage();
                if (url != null && !url.isBlank()) {
                    p.navigate(url, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(30000));
                    p.waitForTimeout(4000);
                }
                String clickResult = "";
                if (click != null && !click.isBlank()) {
                    try {
                        Locator loc = p.locator(click).first();
                        if (loc.count() > 0) {
                            loc.click();
                            p.waitForTimeout(3000);
                            clickResult = "clicked";
                        } else {
                            clickResult = "not-found";
                        }
                    } catch (Exception ce) {
                        clickResult = "click-error:" + ce.getMessage();
                    }
                }
                final String clickRes = clickResult;
                final java.util.List<Map<String, String>> pagesInfo = new java.util.ArrayList<>();
                try {
                    for (Page pp : p.context().pages()) {
                        Map<String, String> m = new LinkedHashMap<>();
                        m.put("url", pp.url());
                        try { m.put("title", pp.title()); } catch (Exception e) { m.put("title", ""); }
                        pagesInfo.add(m);
                    }
                } catch (Exception e) {
                    Map<String, String> m = new LinkedHashMap<>();
                    m.put("url", "pages-error:" + e.getMessage());
                    pagesInfo.add(m);
                }
                Object evalRaw = p.evaluate("""
                        () => {
                          const q = s => document.querySelectorAll(s).length;
                          const firstCard = document.querySelector('main [data-index]');
                          return {
                            url: location.href,
                            title: document.title,
                            counts: {
                              mainDataIndex: q('main [data-index]'),
                              zhaogongLink: q('a[href*="/zhaogong/"]'),
                              acccc: q('.acccc'),
                              accch: q('.accch'),
                              accci: q('.accci'),
                              qiye: q('a[href*="/qiye/"]'),
                              mainR: q('#mainR'),
                              h1: q('h1')
                            },
                            firstCardHtml: firstCard ? firstCard.outerHTML.slice(0, 6000) : '',
                            firstLink: (document.querySelector('a[href*="/zhaogong/"]') || {}).href || '',
                            h1Outer: (document.querySelector('h1') || {}).outerHTML || '',
                            clickResult: '%s',
                            iframes: document.querySelectorAll('iframe').length,
                            imLinks: Array.from(document.querySelectorAll('a[href*="im"], [class*="im-"], [class*="chat"]')).map(x => (x.outerHTML || '').slice(0, 300)).slice(0, 20),
                            chatEditorHtml: (() => { const e = document.querySelector('.fb-chat-editor'); return e ? e.outerHTML.slice(0, 8000) : ''; })(),
                            chatEditorInputs: (() => {
                              const e = document.querySelector('.fb-chat-editor');
                              if (!e) return [];
                              return Array.from(e.querySelectorAll('textarea, input, [contenteditable="true"], [contenteditable=""]'))
                                .map(x => ({ tag: x.tagName, cls: (x.className || '').toString().slice(0, 120), id: x.id || '', ph: x.placeholder || x.getAttribute('data-placeholder') || '', html: x.outerHTML.slice(0, 400) }))
                                .slice(0, 10);
                            })(),
                            chatRecordText: (() => { const e = document.querySelector('.chat-record-page'); return e ? (e.innerText || '').replace(/\\s+/g, ' ').slice(0, 900) : ''; })(),
                            buttons: Array.from(document.querySelectorAll('button, a[role="button"], .ant-btn')).map(b => ({
                              t: (b.innerText || '').trim().replace(/\\s+/g, ' ').slice(0, 30),
                              c: (b.className || '').toString().slice(0, 120)
                            })).filter(x => x.t).slice(0, 40),
                            bodyHtml: (document.body ? document.body.innerHTML : '').slice(0, 16000),
                            bodyHead: (document.body ? document.body.innerText : '').slice(0, 1500)
                          };
                        }
                        """.replace("%s", clickRes.replace("'", "")));
                Map<String, Object> out = new LinkedHashMap<>();
                if (evalRaw instanceof Map<?, ?> mm) {
                    for (Map.Entry<?, ?> en : mm.entrySet()) {
                        out.put(String.valueOf(en.getKey()), en.getValue());
                    }
                }
                out.put("pagesInfo", pagesInfo);
                return out;
            });
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("data", raw);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("success", false);
            error.put("error", e.getMessage());
            return ResponseEntity.internalServerError().body(error);
        }
    }

    /** 通用探测：在 yupao 页里执行任意 JS（可先导航 url），返回 evaluate 结果 */
    @GetMapping("/eval")
    public ResponseEntity<Map<String, Object>> evalJs(@RequestParam(required = false) String url,
                                                      @RequestParam(defaultValue = "4000") int waitMs,
                                                      @RequestParam String js,
                                                      @RequestParam(required = false) String clickSel,
                                                      @RequestParam(defaultValue = "2500") int clickWaitMs,
                                                      @RequestParam(required = false, defaultValue = "yupao") String target) {
        try {
            Object raw = playwrightManager.callOnPlaywright(() -> {
                Page p = switch (target == null ? "yupao" : target.toLowerCase()) {
                    case "ganji" -> playwrightManager.getGanjiPage();
                    case "zhilian" -> playwrightManager.getZhilianPage();
                    case "liepin" -> playwrightManager.getLiepinPage();
                    case "boss" -> playwrightManager.getBossPage();
                    case "51job" -> playwrightManager.getJob51Page();
                    case "yjs" -> playwrightManager.getYjsPage();
                    default -> playwrightManager.getYupaoPage();
                };
                if (url != null && !url.isBlank()) {
                    p.navigate(url, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(30000));
                    p.waitForTimeout(waitMs);
                }
                Object out = p.evaluate(js);
                if (clickSel != null && !clickSel.isBlank()) {
                    p.locator(clickSel).first().click(new Locator.ClickOptions().setTimeout(8000));
                    p.waitForTimeout(clickWaitMs);
                }
                List<String> pages = new ArrayList<>();
                for (Page pg : p.context().pages()) {
                    try {
                        String u = pg.url();
                        String t = pg.title();
                        if (t != null && t.length() > 40) t = t.substring(0, 40);
                        pages.add(u + " | " + t);
                    } catch (Exception e) {
                        pages.add("(closed)");
                    }
                }
                return Map.of("value", out == null ? "" : out, "pages", pages);
            });
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("result", raw);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("success", false);
            error.put("error", e.getMessage());
            return ResponseEntity.internalServerError().body(error);
        }
    }

    /** 诊断：列出当前 context 所有标签页的 URL/标题/正文前 400 字 */
    @GetMapping("/tabs")
    public ResponseEntity<Map<String, Object>> tabs() {
        try {
            Object raw = playwrightManager.callOnPlaywright(() -> {
                List<Map<String, Object>> list = new ArrayList<>();
                for (Page pg : playwrightManager.getContext().pages()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    try {
                        m.put("url", pg.url());
                        try { m.put("title", pg.title()); } catch (Exception ignored) {}
                        String text = "";
                        try {
                            Object bt = pg.evaluate("() => document.body ? document.body.innerText : ''");
                            text = bt == null ? "" : String.valueOf(bt);
                        } catch (Exception ignored) {}
                        if (text.length() > 400) text = text.substring(0, 400);
                        m.put("text", text);
                    } catch (Exception e) {
                        m.put("err", String.valueOf(e.getMessage()));
                    }
                    list.add(m);
                }
                return list;
            });
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("result", raw);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("success", false);
            error.put("error", e.getMessage());
            return ResponseEntity.internalServerError().body(error);
        }
    }

    /** 测试：把指定文件上传为鱼泡附件简历 */
    @PostMapping("/zhilian-upload-resume")
    public ResponseEntity<Map<String, Object>> zhilianUploadResume(@RequestParam String filePath) {
        try {
            Object raw = playwrightManager.callOnPlaywright(() -> {
                Page p = playwrightManager.getZhilianPage();
                List<String> net = new ArrayList<>();
                p.onResponse(resp -> {
                    try {
                        String u = resp.url();
                        if (u != null && (u.contains("resume") || u.contains("upload") || u.contains("attach"))) {
                            String body = "";
                            try { body = resp.text(); } catch (Exception ignored) {}
                            if (body != null && body.length() > 600) body = body.substring(0, 600);
                            net.add(resp.status() + " " + u + " :: " + body);
                        }
                    } catch (Exception ignored) {}
                });
                p.navigate("https://i.zhaopin.com/resume",
                        new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(30000));
                p.waitForSelector(".parse-item, button.upload__button",
                        new Page.WaitForSelectorOptions().setTimeout(15000));
                p.waitForTimeout(2000);
                p.locator("button.upload__button").first().click();
                p.waitForSelector(".resume-file-upload-file-modal",
                        new Page.WaitForSelectorOptions().setTimeout(10000));
                p.waitForTimeout(800);
                p.locator(".resume-file-upload-file-modal input[type=file]").first().setInputFiles(java.nio.file.Paths.get(filePath));
                p.waitForTimeout(6000);
                Object dump = p.evaluate("() => JSON.stringify({url: location.href, items: Array.from(document.querySelectorAll('.parse-item__left-title-text')).map(e=>(e.innerText||'').trim()), modals: Array.from(document.querySelectorAll('.a-modal, .resume-file-upload-file-modal')).filter(e=>getComputedStyle(e).display!=='none').map(e=>(e.innerText||'').slice(0,200)), toasts: Array.from(document.querySelectorAll('.el-message, .a-message, .ant-message, [class*=toast], [class*=message]')).map(e=>(e.innerText||'').trim()).filter(Boolean).slice(0,10)})");
                return Map.of("dump", String.valueOf(dump), "net", net);
            });
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("result", raw);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("success", false);
            error.put("error", e.getMessage());
            return ResponseEntity.internalServerError().body(error);
        }
    }

    /** 调试：测试应届生附件简历上传，返回上传前后 DOM 与相关网络响应 */
    @PostMapping("/yjs-upload-resume")
    public ResponseEntity<Map<String, Object>> yjsUploadResume(@RequestParam String filePath) {
        try {
            Object raw = playwrightManager.callOnPlaywright(() -> {
                Page p = playwrightManager.getYjsPage();
                List<String> net = new ArrayList<>();
                p.onResponse(resp -> {
                    try {
                        String u = resp.url();
                        if (u != null && (u.contains("resume") || u.contains("upload") || u.contains("attach"))) {
                            String body = "";
                            try { body = resp.text(); } catch (Exception ignored) {}
                            if (body != null && body.length() > 400) body = body.substring(0, 400);
                            net.add(resp.status() + " " + u + " :: " + body);
                        }
                    } catch (Exception ignored) {}
                });
                p.navigate("https://q.yingjiesheng.com/pc/myresume", new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(30000));
                p.waitForTimeout(5000);
                String before = String.valueOf(p.evaluate("() => (document.querySelector('.attach')||{}).outerHTML || ''"));
                p.locator(".attach input[type=file]").first().setInputFiles(java.nio.file.Paths.get(filePath));
                p.waitForTimeout(4000);
                String dump = "";
                for (int i = 0; i < 8; i++) {
                    Object d = p.evaluate("() => JSON.stringify({attach: (document.querySelector('.attach')||{}).outerHTML||'', toasts: Array.from(document.querySelectorAll('.el-message, .el-message-box, .el-dialog__wrapper')).map(e=>(e.innerText||'').trim()).filter(Boolean).slice(0,5), tail: (document.body.innerText||'').slice(-500)})");
                    dump = String.valueOf(d);
                    if (dump.contains("删除") || dump.contains(".pdf") || dump.contains(".docx")) break;
                    p.waitForTimeout(2000);
                }
                return Map.of("before", before, "dump", dump, "net", net);
            });
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("result", raw);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("success", false);
            error.put("error", e.getMessage());
            return ResponseEntity.internalServerError().body(error);
        }
    }

    /** 测试：把指定文件上传为鱼泡附件简历 */
    @PostMapping("/yupao-upload-resume")
    public ResponseEntity<Map<String, Object>> yupaoUploadResume(@RequestParam String filePath) {
        try {
            Object out = playwrightManager.callOnPlaywright(() -> {
                Page p = playwrightManager.getYupaoPage();
                p.navigate("https://www.yupao.com/user/resume-info",
                        new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(30000));
                p.waitForTimeout(3500);
                Map<String, Object> dbg = new LinkedHashMap<>();
                try { dbg.put("header", p.locator(".aghgf").first().innerText(new Locator.InnerTextOptions().setTimeout(3000))); } catch (Exception e) { dbg.put("headerErr", e.getMessage()); }
                p.locator(".aghgg i, .aghgg .yp-tianjia").first().click(new Locator.ClickOptions().setTimeout(8000));
                p.waitForTimeout(2000);
                try { dbg.put("modalTitle", p.locator(".ant-modal.agjhh").first().innerText(new Locator.InnerTextOptions().setTimeout(3000))); } catch (Exception e) { dbg.put("modalErr", e.getMessage()); }
                p.locator("#vitaeUpload").first().setInputFiles(java.nio.file.Paths.get(filePath));
                p.waitForTimeout(3000);
                try { dbg.put("after3s", String.valueOf(p.evaluate("() => (document.body.innerText || '').slice(0, 1200)"))); } catch (Exception ignore) {}
                try { dbg.put("modalTextAfter3s", p.locator(".ant-modal:visible").first().innerText(new Locator.InnerTextOptions().setTimeout(2000))); } catch (Exception e) { dbg.put("modalTextAfter3sErr", e.getMessage()); }
                try { dbg.put("modalHtmlAfter3s", p.locator(".ant-modal:visible").first().evaluate("e => e.outerHTML.replace(/\\s+/g,' ').slice(0,2500)").toString()); } catch (Exception ignore) {}
                p.waitForTimeout(3000);
                try { dbg.put("after6s", String.valueOf(p.evaluate("() => (document.body.innerText || '').slice(0, 800)"))); } catch (Exception ignore) {}
                try { dbg.put("buttons", String.valueOf(p.evaluate("() => Array.from(document.querySelectorAll('button')).filter(b=>b.offsetParent).map(b=>(b.className||'')+' :: '+(b.innerText||'').trim()).slice(0,30)"))); } catch (Exception ignore) {}
                return dbg;
            });
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("result", out);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("success", false);
            error.put("error", e.getMessage());
            return ResponseEntity.internalServerError().body(error);
        }
    }

    /** 调试：复现应届生任务里的「点击申请」→ 是否弹出网申标签（mode=newpage|samepage） */
    @GetMapping("/yjs-repro-popup")
    public ResponseEntity<Map<String, Object>> yjsReproPopup(@RequestParam String url,
                                                             @RequestParam(defaultValue = "newpage") String mode,
                                                             @RequestParam(defaultValue = "6000") int waitBeforeClick,
                                                             @RequestParam(defaultValue = "12000") int waitAfterClick,
                                                             @RequestParam(defaultValue = "false") boolean focusOther,
                                                             @RequestParam(defaultValue = "false") boolean withMyresume) {
        try {
            Object raw = playwrightManager.callOnPlaywright(() -> {
                Page main = playwrightManager.getYjsPage();
                Page d = "samepage".equals(mode) ? main : main.context().newPage();
                Map<String, Object> out = new LinkedHashMap<>();
                try {
                    d.setDefaultTimeout(30000);
                    d.navigate(url, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(30000));
                    d.waitForTimeout(waitBeforeClick);
                    if (focusOther && main != d) {
                        try { main.bringToFront(); } catch (Exception ignored) {}
                        main.waitForTimeout(800);
                    }
                    Page mp = null;
                    if (withMyresume) {
                        mp = main.context().newPage();
                        mp.setDefaultTimeout(30000);
                        mp.navigate("https://q.yingjiesheng.com/pc/myresume", new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(30000));
                        mp.waitForTimeout(4000);
                    }
                    List<Page> before = new ArrayList<>(d.context().pages());
                    Locator btn = d.locator(".delivery-btn, .delivery").first();
                    out.put("btnCount", btn.count());
                    try { out.put("isVisible", btn.isVisible()); } catch (Exception ignored) {}
                    long t0 = System.currentTimeMillis();
                    btn.click(new Locator.ClickOptions().setTimeout(8000));
                    out.put("clickMs", System.currentTimeMillis() - t0);
                    Page popup = null;
                    long ws = System.currentTimeMillis();
                    while (popup == null && System.currentTimeMillis() - ws < waitAfterClick) {
                        for (Page p : new ArrayList<>(d.context().pages())) {
                            if (p != null && !p.isClosed() && !before.contains(p)) { popup = p; break; }
                        }
                        if (popup == null) d.waitForTimeout(500);
                    }
                    out.put("waitMs", System.currentTimeMillis() - ws);
                    out.put("popup", popup != null ? popup.url() : "none");
                    out.put("pagesBefore", before.size());
                    List<String> all = new ArrayList<>();
                    for (Page p : d.context().pages()) { try { all.add(p.url()); } catch (Exception ignored) {} }
                    out.put("pages", all);
                    try { out.put("textAfter", String.valueOf(d.evaluate("() => (document.body.innerText||'').replace(/\\s+/g,' ').slice(-200)"))); } catch (Exception ignored) {}
                    try { out.put("tailAfter", String.valueOf(d.evaluate("() => (document.body.innerText||'').replace(/\\s+/g,' ').slice(-600)"))); } catch (Exception ignored) {}
                    try { out.put("dialogs", String.valueOf(d.evaluate("() => JSON.stringify(Array.from(document.querySelectorAll('.el-dialog__wrapper,.el-message,.el-message-box,.el-dialog,.el-drawer')).filter(e=>{const r=e.getBoundingClientRect(); return r.width>0&&r.height>0;}).map(e=>(e.innerText||'').replace(/\\s+/g,' ').slice(0,300)))"))); } catch (Exception ignored) {}
                    if (popup != null) { try { popup.close(); } catch (Exception ignored) {} }
                    if (mp != null) { try { mp.close(); } catch (Exception ignored) {} }
                } finally {
                    if (d != main) { try { d.close(); } catch (Exception ignored) {} }
                }
                return out;
            });
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("result", raw);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("success", false);
            error.put("error", e.getMessage());
            return ResponseEntity.internalServerError().body(error);
        }
    }

    /** 测试：51job 简历中心附件简历上传（可先删除指定名称的旧附件腾位） */
    @PostMapping("/job51-upload-resume")
    public ResponseEntity<Map<String, Object>> job51UploadResume(@RequestParam String filePath,
                                                                 @RequestParam(required = false) String deleteName) {
        try {
            Object out = playwrightManager.callOnPlaywright(() -> {
                Page base = playwrightManager.getJob51Page();
                Page rp = base.context().newPage();
                try {
                    rp.setDefaultTimeout(30000);
                    rp.navigate("https://www.51job.com/resume/center",
                            new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(30000));
                    rp.waitForTimeout(3500);
                    if (deleteName != null && !deleteName.isBlank()) {
                        Locator items = rp.locator(".myFile.resume");
                        int n = items.count();
                        for (int i = 0; i < n; i++) {
                            String nm = items.nth(i).locator(".name").innerText();
                            if (nm != null && nm.contains(deleteName)) {
                                items.nth(i).locator(".moreIcon").hover();
                                rp.waitForTimeout(800);
                                Locator del = rp.locator(".el-tooltip__popper .tooltip-item", new Page.LocatorOptions().setHasText("删除")).first();
                                if (del.count() > 0 && del.isVisible()) {
                                    del.click();
                                    rp.waitForTimeout(800);
                                    Locator ok = rp.locator(".el-message-box__wrapper button", new Page.LocatorOptions().setHasText("确定")).first();
                                    if (ok.count() > 0 && ok.isVisible()) ok.click();
                                    rp.waitForTimeout(2000);
                                }
                                break;
                            }
                        }
                    }
                    rp.evaluate("() => { const b = document.querySelectorAll('.upload_btn')[0]; if (b) b.click(); }");
                    rp.waitForTimeout(1200);
                    rp.locator("input[type=file]").first().setInputFiles(java.nio.file.Paths.get(filePath));
                    rp.waitForTimeout(3000);
                    // 上传弹窗里的「确认添加」按钮：等它出现并可见后点击
                    try {
                        Locator addBtn = rp.locator("button:has-text('确认添加')").first();
                        for (int k = 0; k < 20; k++) {
                            if (addBtn.count() > 0 && addBtn.isVisible()) {
                                addBtn.click(new Locator.ClickOptions().setTimeout(8000));
                                rp.waitForTimeout(3000);
                                break;
                            }
                            rp.waitForTimeout(1000);
                        }
                    } catch (Exception ignored) {}
                    String text = String.valueOf(rp.evaluate("() => (document.body.innerText || '').slice(0, 1500)"));
                    Object dlg = rp.evaluate("() => JSON.stringify(Array.from(document.querySelectorAll('.el-dialog__wrapper')).filter(w=>getComputedStyle(w).display!=='none').map(w=>(w.innerText||'').slice(0,300)))");
                    Object names = rp.evaluate("() => JSON.stringify(Array.from(document.querySelectorAll('.myFile.resume .name')).map(e=>e.innerText.trim()))");
                    Object dlgHtml = rp.evaluate("() => { const w=Array.from(document.querySelectorAll('.el-dialog__wrapper')).find(w=>getComputedStyle(w).display!=='none'); return w ? (w.innerHTML||'').slice(0,4000) : ''; }");
                    Object btnTexts = rp.evaluate("() => JSON.stringify(Array.from(document.querySelectorAll('.el-dialog__wrapper button, .el-dialog__wrapper a, .el-dialog__wrapper span, .el-dialog__wrapper div')).filter(e=>getComputedStyle(e).display!=='none' && (e.textContent||'').trim().length>0 && (e.textContent||'').trim().length<20).map(e=>e.tagName+':'+(e.className||'')+':'+(e.textContent||'').trim()).slice(0,80))");
                    Object msgs = rp.evaluate("() => JSON.stringify(Array.from(document.querySelectorAll('.el-message, .el-notification, .el-message-box__message')).map(e=>(e.innerText||'').trim()).filter(Boolean))");
                    Object countTxt = rp.evaluate("() => (document.body.innerText.match(/附件简历[^\\n]{0,20}/g) || []).slice(0,5)");
                    return Map.of("text", text, "dialog", String.valueOf(dlg), "names", String.valueOf(names), "dlgHtml", String.valueOf(dlgHtml), "btnTexts", String.valueOf(btnTexts), "msgs", String.valueOf(msgs), "countTxt", String.valueOf(countTxt));
                } finally {
                    try { rp.close(); } catch (Exception ignored) {}
                }
            });
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("result", out);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("success", false);
            error.put("error", e.getMessage());
            return ResponseEntity.internalServerError().body(error);
        }
    }

    /** 测试：把指定文件上传为猎聘附件简历（先删旧的 .pdf 定制简历腾位） */
    @PostMapping("/liepin-upload-resume")
    public ResponseEntity<Map<String, Object>> liepinUploadResume(@RequestParam String filePath) {
        try {
            Object raw = playwrightManager.callOnPlaywright(() -> {
                Page base = playwrightManager.getLiepinPage();
                Page rp = base.context().newPage();
                try {
                    rp.setDefaultTimeout(30000);
                    rp.navigate("https://c.liepin.com/resume/edit",
                            new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(30000));
                    rp.waitForTimeout(3000);
                    rp.waitForSelector(".attachmentCard--XzM2N, [data-testid='attachment-resume-add-btn']",
                            new Page.WaitForSelectorOptions().setTimeout(15000));
                    Object before = rp.evaluate("() => JSON.stringify(Array.from(document.querySelectorAll('.attachmentCard--XzM2N .fileName--XzM2N')).map(e => (e.innerText || '').trim()))");
                    rp.evaluate("() => { const cards = Array.from(document.querySelectorAll('.attachmentCard--XzM2N')); for (const c of cards) { if ((c.innerText || '').toLowerCase().includes('.pdf')) { const m = c.querySelector('.moreIcon--XzBkN'); if (m) { m.dispatchEvent(new MouseEvent('mouseenter', {bubbles: true})); m.click(); break; } } } }");
                    rp.waitForTimeout(1000);
                    rp.evaluate("() => { const items = Array.from(document.querySelectorAll('.ant-c-dropdown-menu-item, li')).filter(e => e.offsetParent !== null && (e.innerText || '').trim() === '删除'); if (items.length) items[0].click(); }");
                    rp.waitForTimeout(1000);
                    rp.evaluate("() => { const btns = Array.from(document.querySelectorAll('.ant-c-modal-confirm button, .ant-c-modal button')).filter(b => (b.innerText || '').replace(/\\s+/g, '') === '确定'); if (btns.length) btns[0].click(); }");
                    rp.waitForTimeout(2000);
                    rp.evaluate("() => { const b = document.querySelector('[data-testid=\"attachment-resume-add-btn\"]'); if (b) b.click(); }");
                    rp.waitForTimeout(1000);
                    rp.waitForSelector(".ant-c-modal input[type=file]", new Page.WaitForSelectorOptions()
                            .setState(WaitForSelectorState.ATTACHED).setTimeout(10000));
                    rp.locator(".ant-c-modal input[type=file]").first().setInputFiles(java.nio.file.Paths.get(filePath));
                    rp.waitForTimeout(6000);
                    Object after = rp.evaluate("() => JSON.stringify(Array.from(document.querySelectorAll('.attachmentCard--XzM2N .fileName--XzM2N')).map(e => (e.innerText || '').trim()))");
                    Object modalTxt = rp.evaluate("() => JSON.stringify(Array.from(document.querySelectorAll('.ant-c-modal')).filter(e => e.offsetParent !== null).map(e => (e.innerText || '').slice(0, 200)))");
                    Object toasts = rp.evaluate("() => JSON.stringify(Array.from(document.querySelectorAll('.ant-c-message, .ant-message')).map(e => (e.innerText || '').trim()).filter(Boolean).slice(0, 5))");
                    return Map.of("url", rp.url(), "before", String.valueOf(before), "after", String.valueOf(after), "modalTxt", String.valueOf(modalTxt), "toasts", String.valueOf(toasts));
                } finally {
                    try { rp.close(); } catch (Exception ignored) {}
                }
            });
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("result", raw);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("success", false);
            error.put("error", e.getMessage());
            return ResponseEntity.internalServerError().body(error);
        }
    }
}
