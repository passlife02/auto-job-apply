package com.getjobs.application.service;

import com.getjobs.application.entity.AiEntity;
import com.getjobs.worker.boss.BossConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 平台通用的 AI 打招呼语生成服务。
 *
 * <p>规则与 Boss 的 AI 招呼语一致：使用 ai 表中的 introduce / prompt，
 * 把 prompt 中的 5 个 %s 依次替换为：个人介绍、搜索关键词、职位名称、职位描述、语气参考。
 * 非 Boss 平台只需把 prompt 里的“Boss 直聘”替换成对应平台名。
 *
 * <p>开关沿用 boss_config.enable_ai：用户在一个地方开/关 AI 招呼语。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiGreetingService {

    private final AiService aiService;
    private final BossService bossService;

    /** AI 生成结果：skipCurrentJob=true 表示 AI 返回 false，应跳过当前岗位。 */
    public record Decision(boolean skipCurrentJob, String message) {}

    /** AI 招呼语是否启用（读 boss_config.enable_ai） */
    public boolean isEnabled() {
        try {
            BossConfig cfg = bossService != null ? bossService.loadBossConfig() : null;
            return cfg != null && Boolean.TRUE.equals(cfg.getEnableAI());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 按职位描述生成打招呼语。
     *
     * @param platform 平台名称（用于替换 prompt 里的“Boss 直聘”，如“猎聘”“智联招聘”）
     * @param keyword  搜索关键词
     * @param jobName  职位名称
     * @param jd       职位描述
     */
    public Decision generate(String platform, String keyword, String jobName, String jd) {
        AiEntity aiConfig = aiService.getAiConfig();
        String introduce = (aiConfig != null && aiConfig.getIntroduce() != null) ? aiConfig.getIntroduce() : "";
        String prompt = (aiConfig != null) ? aiConfig.getPrompt() : null;

        String sayHi = "";
        try {
            BossConfig cfg = bossService != null ? bossService.loadBossConfig() : null;
            if (cfg != null && cfg.getSayHi() != null) sayHi = cfg.getSayHi();
        } catch (Exception ignored) {}

        String requestMessage;
        try {
            requestMessage = (prompt != null)
                    ? String.format(prompt, introduce, keyword, jobName, jd, sayHi)
                    : buildDefaultPrompt(platform, introduce, keyword, jobName, jd, sayHi);
        } catch (Exception e) {
            log.warn("AI prompt 格式化失败，改用默认提示词: {}", e.getMessage());
            requestMessage = buildDefaultPrompt(platform, introduce, keyword, jobName, jd, sayHi);
        }
        if (platform != null && !platform.isBlank()) {
            requestMessage = requestMessage.replace("Boss 直聘", platform);
        }

        try {
            String result = aiService.sendRequest(requestMessage);
            if (result == null) {
                return new Decision(false, null);
            }
            if (isRejectResponse(result)) {
                return new Decision(true, null);
            }
            return new Decision(false, result.trim());
        } catch (Exception e) {
            log.warn("AI请求失败（{}），改用本地规则打招呼语: {}", platform, e.getMessage());
            return new Decision(false, null);
        }
    }

    private boolean isRejectResponse(String result) {
        return result != null
                && result.trim().matches("(?i)^[*`'\"\\s]*false[*`'\"。.!！\\s]*$");
    }

    private String buildDefaultPrompt(String platform, String introduce, String keyword, String jobName, String jd, String sayHi) {
        String p = (platform == null || platform.isBlank()) ? "招聘平台" : platform;
        return "你现在在 " + p + " 上给招聘方发第一条打招呼消息。请为求职者「李华」根据这个岗位的职位描述写一段自我推荐，只输出消息正文，不要解释。\n" +
                "候选人固定身份（不得更改，也不要写学校名）：\n" +
                "- 本科在读，2028 届（2024.09-2028.06），计算机类专业；\n" +
                "- 英语六级（CET-6）已过，英语四级（CET-4）560 分；\n" +
                "- 没有正式工作经历，也没有实习经历；不得编造实习或工作经历；\n" +
                "- 真实技能基础：网络/数通（TCP/IP、VLAN、OSPF、VRRP、BGP、ACL/NAT、DHCP、WLAN、华为 VRP、HCIP-Datacom）、Python、C#、C/C++、SQL、Linux、Git；\n" +
                "- 项目经历统一称为「GitHub 仓库项目」或「GitHub 仓库工程」，写明自己负责的模块、技术栈与成果；不要出现「课程设计」「课程项目」「课程作业」「个人练手」「个人项目」「练手项目」这类字眼。\n" +
                "要求：\n" +
                "1. 逐条对照职位描述里的任职要求与岗位职责，覆盖其中八成到九成以上的能力点：JD 提到的技术、工具、业务场景只要和候选人的技能或项目对得上就写进去，不要只挑两三项写。\n" +
                "2. 用具体技术名词 + 做过什么 + 结果数据的方式写，每条都要有实际内容；数字规模保守可信（如 3 个模块、30 条用例、50 并发、2 周完成），不写“精通”“专家”“全部满足”“全部掌握”之类的话。\n" +
                "3. 学历、专业固定写计算机类本科在读，不要写 27 届或已毕业，不要改毕业时间。\n" +
                "4. 如果 JD 要求英语四级或英语能力，要写“英语六级已过（四级 560 分）”。\n" +
                "5. 写出来的技能或经历一律用肯定语气（会/掌握/做过）；不要写任何自我贬低或承认不擅长的内容（如“还在补课”“不太熟”“没做过”“愿意边做边学”）；没把握的要求直接略过不写。\n" +
                "6. 不要照抄职位描述的原句，用你自己的话把同样的内容讲出来，不要机械编号。\n" +
                "7. 长度 300~450 字，5~8 句，自然口语成一段；不要分点、不要编号、不要“首先/其次/此外”。\n" +
                "8. 不要用「看到岗位要求」「贵司」「符合要求」「学习能力强」「能较快上手」「愿意从基础做起」「期待您的回复」「希望能有机会」这类词。\n" +
                "9. 开头结尾自然变化，别总是「您好，我是…」；一周内到岗、接受出差可以自然带一句。\n" +
                "个人介绍（仅参考姓名）：" + introduce + "\n" +
                "搜索关键词：" + keyword + "\n" +
                "职位名称：" + jobName + "\n" +
                "职位描述：" + jd + "\n" +
                "语气参考（不要照抄）：" + sayHi + "\n" +
                "只输出打招呼语正文，不要加引号。";
    }
}
