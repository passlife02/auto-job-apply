package com.getjobs.worker.match;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 本地岗位匹配规则（来自 job-match.json，可热更新，不需要重启程序）。
 *
 * <p>选岗：标题方向词 + 技能词打分，低于 minScore 的岗位不投递。
 * <p>打招呼语：抽取岗位要求/工作职责，再用 capabilities 里的「能力应答」逐条回应；
 * capabilities 没配置或没命中时退回 highlights。
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class MatchRules {

    /** 总开关。false 时本地匹配与本地打招呼语都不生效，行为与改造前一致。 */
    private boolean enabled = true;

    /** 低于这个分数就不投递。 */
    private int minScore = 40;

    /** 标题命中任一方向词给的分。 */
    private int titleScore = 40;

    /** JD/标题每命中一个技能词给的分。 */
    private int skillScore = 8;

    /** 技能词得分上限（避免 JD 里频繁出现“网络”“Linux”把任何岗位都抬过线）。 */
    private int maxSkillScore = 40;

    /** 发布时间超过多少天视为过期直接跳过（0=不过滤；目前仅对有发布时间的平台生效）。 */
    private int maxJobAgeDays = 0;

    /** 月薪门槛（元/月）：岗位薪资区间下限未高于此值（下限 <= 此值）的直接跳过；0=不启用。面议/无法解析的放行。 */
    private int minMonthlySalary = 0;

    /** 日薪门槛（元/天）：按「元/天」计价的岗位（多为实习）看日薪下限，低于此值的直接跳过；0=不启用。 */
    private int minDailySalary = 0;

    /** 标题必须命中其一的方向词，例如“开发”“Unity”“运维”。 */
    private List<String> titleInclude = new ArrayList<>();

    /** 标题命中任一即直接拒绝的词，例如“运营”“管培生”“销售”。 */
    private List<String> titleExclude = new ArrayList<>();

    /** 公司名命中任一即直接拒绝的词（如“人力资源”“劳务”）。 */
    private List<String> companyExclude = new ArrayList<>();

    /** 学历要求命中任一即直接拒绝的词（如“大专”“中专”）。 */
    private List<String> degreeExclude = new ArrayList<>();

    /** 标题或 JD 命中任一即直接拒绝的词（如“两班倒”“押金”）。 */
    private List<String> descExclude = new ArrayList<>();

    /** 标题必须命中其一的方向词（强约束，例如“Unity”“运维”“网络”）；为空则不启用。 */
    private List<String> titleStrong = new ArrayList<>();

    /** 标题+JD 至少命中几个技能词；0 表示不约束。用来拦住“标题对、内容完全不对口”的岗位。 */
    private int minSkillHits = 0;

    /** 技能/关键词（大小写不敏感），命中数量计入得分。 */
    private List<String> skillKeywords = new ArrayList<>();

    /** 按招聘要求生成打招呼语的配置。 */
    private Greeting greeting = new Greeting();

    /** 规则是否完整可用；缺词表时视为未启用，避免把所有岗位都过滤掉。 */
    public boolean usable() {
        return enabled && !titleInclude.isEmpty() && !skillKeywords.isEmpty();
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Greeting {

        /** 本地打招呼语开关。 */
        private boolean enabled = true;

        /** 自我介绍开头，例如“我是李华，示例大学网络工程专业 2028 届本科生”。 */
        private String selfIntro = "";

        /** 到岗信息，例如“可实习 6 个月以上，2027 年 1 月可到岗”。 */
        private String availability = "";

        /** 最多写几个匹配到的亮点。 */
        private int maxHighlights = 2;

        /** 最多回应几条能力应答。 */
        private int maxCapabilities = 2;

        /** 最多列举几个岗位要求关键词。 */
        private int maxRequirements = 3;

        /** 是否从职位描述里抽取要求短语（比关键词更对口）。 */
        private boolean useJdRequirements = true;

        /** 最多从职位描述里抽几条要求短语。 */
        private int maxJdPhrases = 1;

        /** 每条职位描述短语的最大字符数。 */
        private int maxJdPhraseChars = 50;

        /** 判定“要求句”的动词；与 requirementKeywords 命中一起筛选候选短语。 */
        private List<String> requirementVerbs = new ArrayList<>();

        /** 用来提炼“岗位要求”的关键词列表（按出现顺序取前 N 个）。 */
        private List<String> requirementKeywords = new ArrayList<>();

        /** 你的经历片段：命中 keywords 中的词就把它写进打招呼语。 */
        private List<Highlight> highlights = new ArrayList<>();

        /** 能力应答库：命中 keywords 后把它写进打招呼语，用来逐条回应岗位要求。 */
        private List<Capability> capabilities = new ArrayList<>();

        /** 亮点/能力模板，占位符：{selfIntro} {requirements} {capabilities} {highlights} {availability} */
        private String template = "您好，{selfIntro}。看到岗位要求{requirements}，我{highlights}，{availability}，期待有机会进一步沟通，谢谢！";

        /** 一个亮点都没命中时用的模板。 */
        private String noHighlightTemplate = "您好，{selfIntro}。看到岗位要求{requirements}，我的项目和技能方向和岗位比较匹配，{availability}，期待有机会进一步沟通，谢谢！";

        @Data
        @JsonIgnoreProperties(ignoreUnknown = true)
        public static class Highlight {
            /** 展示用名称，仅供你自己识别规则用。 */
            private String name;
            /** 命中哪些词就算这条经历相关。 */
            private List<String> keywords = new ArrayList<>();
            /** 写进打招呼语的文字（动词开头，会拼在“我”后面）。 */
            private String text;
        }

        @Data
        @JsonIgnoreProperties(ignoreUnknown = true)
        public static class Capability {
            /** 展示用名称，仅供你自己识别规则用。 */
            private String name;
            /** 命中哪些词就算要回应这条能力。 */
            private List<String> keywords = new ArrayList<>();
            /** 写进打招呼语的文字（“熟悉/能/做过”开头，会拼在“我”后面）。 */
            private String text;
        }
    }
}
