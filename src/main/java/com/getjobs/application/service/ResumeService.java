package com.getjobs.application.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 按岗位 JD 生成定制简历（AI 改写 + HTML 模板 + Chrome 无头打印 PDF）。
 *
 * <p>候选人设定：李华，示例大学（双一流）网络工程 本科在读（2024.09-2028.06，2028 届），
 * 英语六级已过、四级 560 分，无实习/工作经历，只有课程与个人项目经验。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ResumeService {

    private final AiService aiService;

    private static final String CHROME = "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe";
    private static final Path OUT_DIR = Paths.get("resume_work", "generated_resumes");
    private static final Path PHOTO = Paths.get("resume_work", "头像照片.jpg");
    private static final String CONTACT_EMAIL = "example@example.com";
    private static final String SCHOOL = "示例大学（双一流）";
    private static final String MAJOR = "网络工程";
    private static final String COURSES = "数据结构与算法、计算机网络、操作系统、数据库原理、C/C++ 程序设计、Python 程序设计；接受过 ACM 算法竞赛训练（排序/查找/图论/DP）";

    /** 固定校园经历：原样保留，不依赖 AI 输出 */
    private static final String[][] CAMPUS = {
            {"示例大学 心理健康协会", "会长", "2024 – 2025",
                    "统筹协会运营与制度建设，独立策划并落地多场校级心理健康活动；协调 30 余人团队，线上线下参与超 500 人。"},
            {"示例大学 读书协会", "项目部部长", "2024 – 2025",
                    "独立策划图书推广项目全流程，产出 20 余篇书评，负责内容审核与多渠道推广。"}
    };

    /** 固定荣誉与证书：全部保留 */
    private static final String[] FIXED_HONORS = {
            "2024 / 2025 年华为 ICT 大赛（网络赛道、云赛道）省级三等奖",
            "2025 年“某省级竞赛”竞赛省级二等奖",
            "OpenAtom OpenHarmony 人才认证",
            "华为 HCIP-Datacom 认证",
            "英语六级（CET-6）已过",
            "英语四级（CET-4）560 分"
    };

    /** 基础素材与固定信息（姓名/联系方式/学校/学历/届别/英语成绩不得修改；不编造实习与工作经历） */
    private static final String BASE_RESUME =
            "李华，示例城市（可接受外派/异地），example@example.com，13800000000。"
            + "教育背景：示例大学（双一流）· 网络工程（本科），2024.09-2028.06（2028 届本科在读）。"
            + "没有正式工作经历，也没有实习经历，只有课程与个人项目经验。"
            + "主修：数据结构与算法、计算机网络、操作系统、数据库原理、C/C++ 程序设计、Python 程序设计；接受过 ACM 算法竞赛训练（排序/查找/图论/DP）。\n"
            + "专业技能：网络/数通（TCP/IP、VLAN、RSTP、链路聚合、VRRP、OSPF、BGP、ACL/NAT/DHCP、WLAN；华为 VRP 命令行，HCIP-Datacom）；"
            + "Python（批量任务调度与自动化脚本）、C#（熟练）、C/C++（能读能改）、SQL；"
            + "编程能力：对象池、事件/委托、状态机、网格 A* 寻路、数据驱动配置、批处理任务队列与断点续跑；"
            + "Unity 2D 与图形：uGUI（纯代码构建界面、ScrollRect + RectMask2D 列表）、SpriteRenderer 层序、Physics2D、Animator、ParticleSystem、ShaderLab 着色器；"
            + "内容与多媒体：ffmpeg 程序化剪辑、Pillow 批量合成与排版、图像生成 API 的批量生产与一致性控制；"
            + "工程化与英语：Git、Linux 常用命令、Unity Profiler / Frame Debugger、脚本化打包、Excel → JSON 配置管线、SQLite 存档；英语六级（CET-6）已过，英语四级（CET-4）560 分。\n"
            + "校园经历：示例大学 心理健康协会 · 会长（2024 – 2025）：统筹协会运营与制度建设，独立策划并落地多场校级心理健康活动；协调 30 余人团队，线上线下参与超 500 人。"
            + "示例大学 读书协会 · 项目部部长（2024 – 2025）：独立策划图书推广项目全流程，产出 20 余篇书评，负责内容审核与多渠道推广。\n"
            + "素材项目（仅供参考，可按岗位重新设计）：1）某2D射击游戏·竞技场——2D 俯视角波次生存射击，2026.10-2026.11，"
            + "技术栈 Unity 2022.3 / Built-in RP / C# / uGUI / Physics2D / SQLite；"
            + "玩法完整度（30 波 + 无尽模式、近战蓄力、远程弹道、手榴弹爆炸与自伤、可破坏栅栏、汽油桶连锁爆炸、两种 BOSS）；"
            + "成长体系（武器改造与装备强化双线各 10 级、铁匠打造与修理、商人交易与救济、里程碑成就、怪物图鉴、世界观条目）；"
            + "引擎侧实现（全 uGUI 代码构建界面、ScrollRect + RectMask2D 长列表、物品浮窗、鼠标悬停/按下动效反馈统一到 UiPressFx）；"
            + "性能（敌人/子弹/飘字/伤害特效统一对象池；120 敌人压力测试稳定 27~33 FPS，常规 30 波 60 FPS）；"
            + "AI 与寻路（自写网格 A* + GridNav，配合三档卡死恢复）；"
            + "地图系统（5 套布局启动时一次性构建、运行期只做 SetActive 激活 + 重烤导航，实测切换 0~13 ms，黑屏过场）；"
            + "配置与存档（策划表 Excel → JSON，JsonUtility 读取；SQLite 单文件存档）；"
            + "表现层（自写水面着色器 Ares/WaterSurface、受击上抬、屏幕抖动、分层伤害飘字）；交付（Pipeline 脚本化打包、工程裁剪、依赖锁校验、设计文档 + 演示视频）。"
            + "2）中型园区网络规划与部署——基于 eNSP 的三层架构设计与运维，2025.09-2026.05，"
            + "技术栈 eNSP / 华为 VRP / VLAN / RSTP / 链路聚合 / VRRP / OSPF / BGP / ACL / NAT / DHCP / WLAN；"
            + "拓扑与分区（核心—汇聚—接入三层，2 核心 + 4 汇聚 + 12 接入，办公/教学/宿舍/服务器四分区，约 600 终端）；"
            + "二层设计（按部门划分业务 VLAN 与管理 VLAN，接入层开启 RSTP 消除环路，双上行链路做链路聚合提升带宽并冗余；服务器区独立 VLAN + 端口隔离）；"
            + "三层与网关冗余（汇聚层 VRRP 双网关主备，网关故障时终端免配置切换；核心层 OSPF 多区域并做路由汇总收敛 LSDB；出口用 BGP 与外部建立邻居，配路由策略做选路与路由过滤）；"
            + "安全与地址管理（ACL 控制分区互访，服务器区只按最小端口集合放行；NAT 实现内网访问公网并隐藏内部地址；DHCP 中继统一由核心分发地址）；"
            + "无线接入（AC + AP 组网，按身份区分 SSID 与权限，接入侧配合 802.1X / Portal 认证，并规划 AP 功率与信道避免同频干扰）；"
            + "排障与演练（display / ping / tracert 逐层定位，复现并恢复过链路中断、STP 环路、地址冲突、OSPF 邻居建立失败等故障，整理排障手册）。\n"
            + "荣誉与证书：2024/2025 年华为 ICT 大赛（网络赛道、云赛道）省级三等奖；2025 年“某省级竞赛”竞赛省级二等奖；OpenAtom OpenHarmony 人才认证；华为 HCIP-Datacom 认证；英语六级（CET-6）已过、英语四级（CET-4）560 分。\n"
            + "自我评价：工程习惯（需求拆解 → 最小可运行版本 → 逐轮打磨；每轮反馈做到可运行、可复现、可回归）；"
            + "排错方式（习惯分层定位——先用日志/抓包/命令行输出确认现象，再逐层缩小范围）；"
            + "学习方式（优先读官方文档与厂商手册，而不是凭记忆写命令/API）。";

    public record ResumeResult(boolean success, String path, String fileName, String message) {}

    /**
     * 按岗位 JD 生成定制 PDF 简历。
     */
    public ResumeResult generate(String platform, String jobName, String company, String jd) {
        try {
            Files.createDirectories(OUT_DIR);
            String html = buildTailoredHtml(jobName, company, jd);
            if (html == null) {
                return new ResumeResult(false, null, null, "AI返回内容解析失败或AI调用失败");
            }
            String safeJob = sanitize(jobName);
            String fileName = "李华-" + safeJob + ".pdf";
            Path htmlPath = OUT_DIR.resolve("tmp-" + System.currentTimeMillis() + ".html");
            Path pdfPath = OUT_DIR.resolve(fileName);
            Files.writeString(htmlPath, html, StandardCharsets.UTF_8);
            boolean ok = renderPdf(htmlPath, pdfPath);
            Files.deleteIfExists(htmlPath);
            if (!ok || !Files.exists(pdfPath)) {
                return new ResumeResult(false, null, null, "PDF 渲染失败");
            }
            log.info("定制简历生成成功: {} ({})", pdfPath, company);
            return new ResumeResult(true, pdfPath.toAbsolutePath().toString(), fileName, "OK");
        } catch (Exception e) {
            log.error("定制简历生成异常", e);
            return new ResumeResult(false, null, null, "异常: " + e.getMessage());
        }
    }

    /**
     * 调 AI 生成 JSON 并套模板，返回完整 HTML；失败返回 null。
     * 固定事实：没有实习/工作经历；教育背景 / 校园经历 / 荣誉证书由代码兜底，不依赖 AI 输出。
     */
    private String buildTailoredHtml(String jobName, String company, String jd) {
        try {
            String jdText = (jd == null || jd.isBlank()) ? "(无详细岗位描述，按职位名称推断)" : jd;
            String prompt = buildPrompt(jobName, company, jdText);
            String aiResult;
            try {
                aiResult = aiService.sendRequest(prompt);
            } catch (Exception e) {
                log.warn("定制简历 AI 调用失败: {}", e.getMessage());
                return null;
            }
            JSONObject json = extractJson(aiResult);
            if (json == null) {
                log.warn("定制简历 AI 返回内容解析失败: {}", trunc(aiResult, 300));
                return null;
            }
            json.put("work", new JSONArray());
            json.put("education", new JSONArray().put(new JSONObject()
                    .put("school", SCHOOL).put("major", MAJOR).put("degree", "本科")
                    .put("period", "2024.09-2028.06").put("courses", COURSES)));
            json.put("campus", campusJson());
            json.put("honors", mergeHonors(json.optJSONArray("honors")));
            return buildHtml(jobName, json);
        } catch (Exception e) {
            log.warn("定制简历 HTML 生成失败: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 生成定制简历 HTML 临时文件（供 Boss「图片简历」截图用，调用方负责用完后删除）。
     * @return 生成的 html 绝对路径；失败返回 null
     */
    public Path generateHtmlFile(String platform, String jobName, String company, String jd) {
        try {
            Files.createDirectories(OUT_DIR);
            String html = buildTailoredHtml(jobName, company, jd);
            if (html == null) return null;
            Path htmlPath = OUT_DIR.resolve("tmpimg-" + System.currentTimeMillis() + ".html");
            Files.writeString(htmlPath, html, StandardCharsets.UTF_8);
            return htmlPath.toAbsolutePath();
        } catch (Exception e) {
            log.error("定制简历 HTML 文件生成异常", e);
            return null;
        }
    }

    private String buildPrompt(String jobName, String company, String jd) {
        return "你是资深简历定制生成助手。请针对给定岗位的职位描述（JD），为求职者「李华」生成一份对口的定制简历内容，并严格输出 JSON（不要输出任何其它文字，不要 markdown 代码块）。\n"
                + "候选人固定身份信息（必须原样保留，不得修改、不得补充虚构）：\n"
                + "- 姓名：李华；联系方式：示例城市（可接受外派/异地） · example@example.com · 13800000000。\n"
                + "- 学历：示例大学（双一流）· 网络工程（本科），本科在读，2028 届（2024.09-2028.06）。学校、专业、届别、毕业时间固定，不能写成 27 届或已毕业，也不要改成其它专业。\n"
                + "- 英语：英语六级（CET-6）已过，英语四级（CET-4）560 分；JD 要求英语四级或英语能力时，必须在技能或荣誉中写明这一点。\n"
                + "- 没有正式工作经历，也没有实习经历：work 必须是空数组，全篇不得编造或暗示任何实习、工作经历。\n"
                + "- 校园经历固定为以下两条，必须原样保留（可拆成 points），不得增删改写：1）示例大学 心理健康协会 · 会长（2024 – 2025）：统筹协会运营与制度建设，独立策划并落地多场校级心理健康活动；协调 30 余人团队，线上线下参与超 500 人。2）示例大学 读书协会 · 项目部部长（2024 – 2025）：独立策划图书推广项目全流程，产出 20 余篇书评，负责内容审核与多渠道推广。\n"
                + "- 荣誉与证书固定保留全部 6 项，不得遗漏或改写：2024 / 2025 年华为 ICT 大赛（网络赛道、云赛道）省级三等奖；2025 年“某省级竞赛”竞赛省级二等奖；OpenAtom OpenHarmony 人才认证；华为 HCIP-Datacom 认证；英语六级（CET-6）已过；英语四级（CET-4）560 分。\n"
                + "需要按岗位定制的部分是「专业技能」和「项目经历」：\n"
                + "- 项目经历至少 2 段（写 2~3 段，每段 3~5 条 points）：必须针对本岗位 JD 重新设计，项目名称、技术栈、功能点要直接对应该 JD 的岗位职责与技术要求，写成 GitHub 仓库项目工程（有仓库、README、提交记录与模块分工，校内开源项目或自建仓库均可）；每个 JD 换一套不同的项目，不要各岗位复用同一批项目。\n"
                + "- 专业技能要把岗位要求的能力写进去（用词适度），让招聘方一眼看出方向对口。\n"
                + "- 严禁照搬、节选或改写参考素材里的真实项目（2D 俯视角射击游戏、中型园区网络规划部署、批量媒体处理脚本等）。参考素材只用于核对基本信息和可迁移的通用技能，不要把这些项目原样或换皮写进简历。\n"
                + "- 真实技能基础：网络/数通（TCP/IP、VLAN、OSPF、VRRP、BGP、ACL/NAT、DHCP、WLAN、华为 VRP、HCIP-Datacom 认证）、Python、C#（熟练）、C/C++（能读能改）、SQL、Linux 常用命令、Git、Unity、ffmpeg/Pillow 等；可按 JD 侧重调整技能顺序，但不要编造完全无关且超出本科生水平的技术栈。\n"
                + "写作要求：\n"
                + "1. 对口第一：项目经历和技能都要覆盖 JD 里的核心职责与任职要求（逐项对应也行），让招聘方一眼看出方向匹配；措辞适度、数据与规模保守可信，符合本科在读生的水平（如 3 个模块、30 条用例、50 并发、2 周完成），不要写百万级用户、千万级数据、独立负责核心系统之类夸张内容；不要出现「精通」「专家」「资深」「全部满足」「100%」之类的用词。\n"
                + "2. projects 只能写项目，不要写实习或工作；项目一律写成 GitHub 仓库项目工程（开源仓库或自建仓库均可），全篇严禁出现「课程设计」「课程作业」「课程项目」「个人练手」「个人项目」「练手项目」等字样；role 写成「GitHub 仓库项目 · 主要开发者」这类表述，规模要合理可信。\n"
                + "3. education 固定写 1 条，学校专业写法不得改动：{\"school\":\"示例大学（双一流）\",\"major\":\"网络工程\",\"degree\":\"本科\",\"period\":\"2024.09-2028.06\",\"courses\":\"数据结构与算法、计算机网络、操作系统、数据库原理、C/C++ 程序设计、Python 程序设计\"}。\n"
                + "4. skills 写 5~8 条「类别：内容」，至少覆盖 JD 里要求的核心能力，措辞适度（熟悉 / 了解 / 能使用 等）；写出来的技能一律用肯定语气，不要写任何自我贬低或承认不擅长的内容（如“还在补课”“不太熟”“没做过”“愿意边做边学”）；没把握的要求直接略过不写。\n"
                + "5. honors 必须原样包含上面固定列出的全部 6 项荣誉与证书，不得遗漏。\n"
                + "6. summary 写 2~3 句自我评价，诚恳、贴合岗位，不要过度推销自己。\n"
                + "7. 全篇不得出现与固定事实矛盾的信息（不得写已毕业、工作年限、实习经历、27 届、其它专业、其它邮箱等）。\n"
                + "8. 输出结构严格如下：\n"
                + "{\n  \"education\": [{\"school\": \"示例大学（双一流）\", \"major\": \"网络工程\", \"degree\": \"本科\", \"period\": \"2024.09-2028.06\", \"courses\": \"主修课程\"}],\n"
                + "  \"work\": [],\n"
                + "  \"campus\": [\n    {\"org\": \"示例大学 心理健康协会\", \"role\": \"会长\", \"period\": \"2024 – 2025\", \"points\": [\"...\"]},\n"
                + "    {\"org\": \"示例大学 读书协会\", \"role\": \"项目部部长\", \"period\": \"2024 – 2025\", \"points\": [\"...\"]}\n  ],\n"
                + "  \"skills\": [\"类别：内容\", ...],\n"
                + "  \"projects\": [\n    {\"name\": \"项目名称\", \"period\": \"2025.10-2026.02\", \"role\": \"担任角色\", \"tech\": \"技术栈\", \"points\": [\"...\", \"...\"]},\n"
                + "    {\"name\": \"项目名称2\", \"period\": \"2024.03-2024.09\", \"role\": \"...\", \"tech\": \"...\", \"points\": [\"...\", \"...\"]}\n  ],\n"
                + "  \"honors\": [\"...\"],\n"
                + "  \"summary\": \"自我评价（2~3 句）\"\n}\n"
                + "岗位名称：" + nvl(jobName) + "\n"
                + "公司：" + nvl(company) + "\n"
                + "职位描述：\n" + jd + "\n\n"
                + "参考素材（仅用于核对候选人的基本信息与可迁移的通用技能；项目经历必须按上面的要求围绕本 JD 重新设计，不要照抄这里的项目）：\n" + BASE_RESUME;
    }

    private JSONObject extractJson(String s) {
        if (s == null) return null;
        String t = s.trim();
        int start = t.indexOf('{');
        int end = t.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        try {
            return new JSONObject(t.substring(start, end + 1));
        } catch (Exception e) {
            log.warn("解析简历 JSON 失败: {}", e.getMessage());
            return null;
        }
    }

    private String buildHtml(String jobName, JSONObject json) {
        StringBuilder sb = new StringBuilder();
        String photoData = "";
        try {
            if (Files.exists(PHOTO)) {
                photoData = "data:image/jpeg;base64," + java.util.Base64.getEncoder().encodeToString(Files.readAllBytes(PHOTO));
            }
        } catch (Exception e) {
            log.warn("读取头像照片失败: {}", e.getMessage());
        }
        sb.append("<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\"><title>").append(esc(jobName)).append("</title><style>")
          .append("@page{size:A4;margin:12mm 11mm;} *{box-sizing:border-box;}")
          .append("body{margin:0;font-family:'Microsoft YaHei','PingFang SC',sans-serif;font-size:10pt;line-height:1.55;color:#222;}")
          .append(".hdr{display:flex;justify-content:space-between;align-items:flex-start;}")
          .append(".hdr-left{flex:1;min-width:0;}")
          .append(".photo{width:24mm;height:auto;margin-left:6mm;border:1px solid #e0e0e0;border-radius:2px;}")
          .append(".name{font-size:24pt;font-weight:700;letter-spacing:2px;}")
          .append(".contact{font-size:9pt;color:#555;margin-top:4px;}")
          .append(".sec{font-size:12pt;font-weight:700;color:#b03a2e;border-bottom:1.5px solid #b03a2e;margin-top:12px;padding-bottom:2px;}")
          .append(".item{margin-top:6px;}")
          .append(".title{font-weight:700;font-size:11pt;}")
          .append(".meta{font-size:9pt;color:#666;float:right;}")
          .append("ul{margin:3px 0 0 0;padding-left:16px;} li{margin:2px 0;}")
          .append(".clear{clear:both;}")
          .append("</style></head><body>");
        sb.append("<div class=\"hdr\"><div class=\"hdr-left\">");
        sb.append("<div class=\"name\">李华</div>");
        sb.append("<div class=\"contact\">示例城市（可接受外派/异地） · ").append(CONTACT_EMAIL)
          .append(" · 13800000000 · 求职意向：").append(esc(jobName)).append("</div>");
        sb.append("</div>");
        if (!photoData.isEmpty()) {
            sb.append("<img class=\"photo\" src=\"").append(photoData).append("\" alt=\"\">");
        }
        sb.append("</div>");

        sb.append("<div class=\"sec\">教育背景</div>");
        JSONArray educations = json.optJSONArray("education");
        boolean renderedEdu = false;
        if (educations != null && educations.length() > 0) {
            for (int i = 0; i < educations.length(); i++) {
                JSONObject e = educations.optJSONObject(i);
                if (e == null) continue;
                String school = e.optString("school");
                String major = e.optString("major");
                String degree = e.optString("degree");
                if (school.isBlank() && major.isBlank()) continue;
                renderedEdu = true;
                sb.append("<div class=\"item\"><span class=\"title\">").append(esc(school));
                if (!major.isBlank()) sb.append(" · ").append(esc(major));
                if (!degree.isBlank()) sb.append("（").append(esc(degree)).append("）");
                sb.append("</span><span class=\"meta\">").append(esc(e.optString("period"))).append("</span><div class=\"clear\"></div>");
                if (!e.optString("courses").isBlank()) {
                    sb.append("<div>主修：").append(esc(e.optString("courses"))).append("</div>");
                }
                sb.append("</div>");
            }
        }
        if (!renderedEdu) {
            sb.append("<div class=\"item\"><span class=\"title\">").append(SCHOOL).append(" · ").append(MAJOR).append("（本科）</span><span class=\"meta\">2024.09 – 2028.06</span><div class=\"clear\"></div>");
            sb.append("<div>主修：").append(COURSES).append("。</div></div>");
        }

        // 工作经历
        JSONArray works = json.optJSONArray("work");
        if (works != null && works.length() > 0) {
            sb.append("<div class=\"sec\">工作经历</div>");
            for (int i = 0; i < works.length(); i++) {
                JSONObject w = works.optJSONObject(i);
                if (w == null) continue;
                sb.append("<div class=\"item\"><span class=\"title\">").append(esc(w.optString("company")));
                if (!w.optString("role").isBlank()) {
                    sb.append(" · ").append(esc(w.optString("role")));
                }
                sb.append("</span>");
                sb.append("<span class=\"meta\">").append(esc(w.optString("period"))).append("</span><div class=\"clear\"></div>");
                if (!w.optString("tech").isBlank()) {
                    sb.append("<div style=\"font-size:9pt;color:#555;\">技术栈：").append(esc(w.optString("tech"))).append("</div>");
                }
                JSONArray pts = w.optJSONArray("points");
                if (pts != null) {
                    sb.append("<ul>");
                    for (int j = 0; j < pts.length(); j++) {
                        sb.append("<li>").append(esc(pts.optString(j))).append("</li>");
                    }
                    sb.append("</ul>");
                }
                sb.append("</div>");
            }
        }

        sb.append("<div class=\"sec\">专业技能</div><ul>");
        JSONArray skills = json.optJSONArray("skills");
        if (skills != null) {
            for (int i = 0; i < skills.length(); i++) {
                sb.append("<li>").append(esc(skills.optString(i))).append("</li>");
            }
        }
        sb.append("</ul>");

        sb.append("<div class=\"sec\">项目经历</div>");
        JSONArray projects = json.optJSONArray("projects");
        if (projects != null) {
            for (int i = 0; i < projects.length(); i++) {
                JSONObject p = projects.optJSONObject(i);
                if (p == null) continue;
                sb.append("<div class=\"item\"><span class=\"title\">").append(esc(p.optString("name"))).append("</span>");
                sb.append("<span class=\"meta\">").append(esc(p.optString("period"))).append("</span><div class=\"clear\"></div>");
                if (!p.optString("role").isBlank()) {
                    sb.append("<div>").append(esc(p.optString("role"))).append("</div>");
                }
                if (!p.optString("tech").isBlank()) {
                    sb.append("<div style=\"font-size:9pt;color:#555;\">技术栈：").append(esc(p.optString("tech"))).append("</div>");
                }
                JSONArray pts = p.optJSONArray("points");
                if (pts != null) {
                    sb.append("<ul>");
                    for (int j = 0; j < pts.length(); j++) {
                        sb.append("<li>").append(esc(pts.optString(j))).append("</li>");
                    }
                    sb.append("</ul>");
                }
                sb.append("</div>");
            }
        }

        // 校园经历（固定保留，不依赖 AI 输出）
        JSONArray campus = json.optJSONArray("campus");
        if (campus == null || campus.length() == 0) campus = campusJson();
        if (campus.length() > 0) {
            sb.append("<div class=\"sec\">校园经历</div>");
            for (int i = 0; i < campus.length(); i++) {
                JSONObject c = campus.optJSONObject(i);
                if (c == null) continue;
                sb.append("<div class=\"item\"><span class=\"title\">").append(esc(c.optString("org")));
                if (!c.optString("role").isBlank()) sb.append(" · ").append(esc(c.optString("role")));
                sb.append("</span><span class=\"meta\">").append(esc(c.optString("period"))).append("</span><div class=\"clear\"></div>");
                JSONArray pts = c.optJSONArray("points");
                if (pts != null && pts.length() > 0) {
                    sb.append("<ul>");
                    for (int j = 0; j < pts.length(); j++) sb.append("<li>").append(esc(pts.optString(j))).append("</li>");
                    sb.append("</ul>");
                } else if (!c.optString("desc").isBlank()) {
                    sb.append("<div>").append(esc(c.optString("desc"))).append("</div>");
                }
                sb.append("</div>");
            }
        }

        JSONArray honors = json.optJSONArray("honors");
        if (honors != null && honors.length() > 0) {
            sb.append("<div class=\"sec\">荣誉与证书</div><ul>");
            for (int i = 0; i < honors.length(); i++) {
                sb.append("<li>").append(esc(honors.optString(i))).append("</li>");
            }
            sb.append("</ul>");
        }

        String summary = json.optString("summary", "");
        if (!summary.isBlank()) {
            sb.append("<div class=\"sec\">自我评价</div><div>").append(esc(summary)).append("</div>");
        }
        sb.append("</body></html>");
        return sb.toString();
    }

    private boolean renderPdf(Path htmlPath, Path pdfPath) {
        try {
            Files.createDirectories(OUT_DIR);
            String htmlUrl = htmlPath.toUri().toString();
            ProcessBuilder pb = new ProcessBuilder(CHROME, "--headless=new", "--disable-gpu", "--no-sandbox",
                    "--disable-extensions", "--user-data-dir=" + OUT_DIR.resolve("chrome-profile").toAbsolutePath(),
                    "--no-pdf-header-footer", "--no-pdf-header-footer",
                    "--print-to-pdf=" + pdfPath.toAbsolutePath(), htmlUrl);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            p.getInputStream().readAllBytes();
            boolean finished = p.waitFor(90, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0 && Files.exists(pdfPath) && Files.size(pdfPath) > 1000;
        } catch (Exception e) {
            log.error("Chrome print-to-pdf 失败: {}", e.getMessage());
            return false;
        }
    }

    private String sanitize(String s) {
        if (s == null) return "未命名";
        String t = s.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        return t.length() > 30 ? t.substring(0, 30) : t;
    }

    private String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private String nvl(String s) { return s == null ? "" : s; }

    private String trunc(String s, int n) {
        if (s == null) return "";
        return s.length() > n ? s.substring(0, n) : s;
    }

    /** 固定校园经历 JSON（字段 org/role/period/points） */
    private static JSONArray campusJson() {
        JSONArray arr = new JSONArray();
        for (String[] c : CAMPUS) {
            JSONObject o = new JSONObject();
            o.put("org", c[0]);
            o.put("role", c[1]);
            o.put("period", c[2]);
            o.put("points", new JSONArray().put(c[3]));
            arr.put(o);
        }
        return arr;
    }

    /** 荣誉固定 6 项 + AI 额外补充（去重） */
    private static JSONArray mergeHonors(JSONArray aiHonors) {
        JSONArray out = new JSONArray();
        for (String h : FIXED_HONORS) out.put(h);
        if (aiHonors != null) {
            for (int i = 0; i < aiHonors.length(); i++) {
                String t = aiHonors.optString(i, "").trim();
                if (t.isEmpty()) continue;
                boolean dup = false;
                for (int j = 0; j < out.length(); j++) {
                    String ex = out.optString(j);
                    if (ex.equals(t) || ex.contains(t) || t.contains(ex)) { dup = true; break; }
                }
                if (!dup) out.put(t);
            }
        }
        return out;
    }

    /** 列出已生成过的定制简历文件名（旧命名可能带「-定制版」后缀，用于识别并清理） */
    public static java.util.List<String> listGeneratedFileNames() {
        java.util.List<String> names = new java.util.ArrayList<>();
        try {
            if (!Files.isDirectory(OUT_DIR)) return names;
            try (java.util.stream.Stream<Path> s = Files.list(OUT_DIR)) {
                s.filter(p -> p.getFileName().toString().endsWith(".pdf"))
                 .forEach(p -> names.add(p.getFileName().toString()));
            }
        } catch (Exception ignored) {
        }
        return names;
    }
}
