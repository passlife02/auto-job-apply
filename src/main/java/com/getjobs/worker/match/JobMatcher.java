package com.getjobs.worker.match;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.regex.Pattern;

/**
 * 本地岗位匹配打分：纯规则、不依赖任何 API。
 *
 * <p>评分 = 标题命中方向词（titleScore，只加一次）
 * + 命中的技能词数量 × skillScore（封顶 maxSkillScore）。
 *
 * <p>标题命中 titleExclude 中的词直接拒绝——这类错误（运营/管培生/销售）比“分数不够”更致命。
 */
public final class JobMatcher {

    private JobMatcher() {
    }

    /** 匹配结果。reason 用于日志，方便你调规则时看为什么被过滤。 */
    public record Result(boolean pass, int score, String reason, List<String> matchedSkills) {
    }

    public static Result evaluate(MatchRules rules, String jobName, String jd) {
        return evaluate(rules, jobName, jd, null, null);
    }

    public static Result evaluate(MatchRules rules, String jobName, String jd, String companyName, String degree) {
        return evaluate(rules, jobName, jd, companyName, degree, null);
    }

    public static Result evaluate(MatchRules rules, String jobName, String jd, String companyName, String degree, String salaryText) {
        return evaluate(rules, jobName, jd, companyName, degree, salaryText, null);
    }

    /** 含平台经验要求文本（如「3-5年」「5年以上」）的完整评估。 */
    public static Result evaluate(MatchRules rules, String jobName, String jd, String companyName, String degree, String salaryText, String experienceText) {
        if (rules == null) {
            return new Result(true, 0, "未配置规则", List.of());
        }
        String title = jobName == null ? "" : jobName;
        String desc = jd == null ? "" : jd;
        String company = companyName == null ? "" : companyName;
        String degreeText = degree == null ? "" : degree;
        String titleLower = title.toLowerCase(Locale.ROOT);
        String allLower = (title + "\n" + desc).toLowerCase(Locale.ROOT);
        String companyLower = company.toLowerCase(Locale.ROOT);

        // 0) 公司名命中排除词 → 硬拒绝（如人力资源/劳务/外包/中介）
        if (rules.getCompanyExclude() != null) {
            for (String term : rules.getCompanyExclude()) {
                if (term == null || term.isBlank()) continue;
                if (companyLower.contains(term.toLowerCase(Locale.ROOT))) {
                    return new Result(false, 0, "公司名命中排除词「" + term + "」", List.of());
                }
            }
        }

        // 0.5) 学历要求命中排除词 → 硬拒绝（如大专/中专/学历不限）
        if (rules.getDegreeExclude() != null) {
            for (String term : rules.getDegreeExclude()) {
                if (term == null || term.isBlank()) continue;
                if (degreeText.contains(term)) {
                    return new Result(false, 0, "学历要求「" + degreeText + "」命中排除词「" + term + "」", List.of());
                }
            }
        }

        // 0.6) 经验要求过高 → 硬拒绝（按 1 年左右经验投递，拒绝 2 年及以上经验要求的岗位）
        String expHit = findHighExperienceRequirement(experienceText, title, desc);
        if (expHit != null) {
            return new Result(false, 0, "经验要求过高「" + expHit + "」", List.of());
        }

        // 0.8) 标题或 JD 命中排除词 → 硬拒绝（如两班倒/押金）
        if (rules.getDescExclude() != null) {
            for (String term : rules.getDescExclude()) {
                if (term == null || term.isBlank()) continue;
                if (allLower.contains(term.toLowerCase(Locale.ROOT))) {
                    return new Result(false, 0, "岗位内容命中排除词「" + term + "」", List.of());
                }
            }
        }

        // 0.9) 薪资门槛：
        //   - 按「元/天」计价（多为实习日薪）且配置了 minDailySalary 时，看日薪下限是否达到门槛；
        //   - 其余按「元/月」计价看月薪下限是否高于 minMonthlySalary（面议/无法解析时放行）。
        if (salaryText != null && !salaryText.isBlank()) {
            Integer[] dailyRange = SalaryUtils.parseDailyRange(salaryText);
            if (dailyRange != null && rules.getMinDailySalary() > 0) {
                if (dailyRange[0] < rules.getMinDailySalary()) {
                    return new Result(false, 0,
                            "日薪「" + salaryText + "」约 " + dailyRange[0] + "-" + dailyRange[1] + " 元/天，下限低于门槛 "
                                    + rules.getMinDailySalary() + " 元/天",
                            List.of());
                }
            } else if (rules.getMinMonthlySalary() > 0) {
                Integer[] range = SalaryUtils.parseMonthlyRange(salaryText);
                if (range != null && range[0] <= rules.getMinMonthlySalary()) {
                    return new Result(false, 0,
                            "薪资「" + salaryText + "」约 " + range[0] + "-" + range[1] + " 元/月，下限未高于门槛 "
                                    + rules.getMinMonthlySalary() + " 元/月",
                            List.of());
                }
            }
        }

        // 1) 标题命中排除词 → 硬拒绝
        for (String term : rules.getTitleExclude()) {
            if (term == null || term.isBlank()) continue;
            if (titleLower.contains(term.toLowerCase(Locale.ROOT))) {
                return new Result(false, 0, "标题命中排除词「" + term + "」", List.of());
            }
        }

        // 1.5) 标题必须命中强方向词之一（配置了才有这条约束）
        String strongHit = null;
        if (rules.getTitleStrong() != null && !rules.getTitleStrong().isEmpty()) {
            for (String term : rules.getTitleStrong()) {
                if (term == null || term.isBlank()) continue;
                if (titleLower.contains(term.toLowerCase(Locale.ROOT))) {
                    strongHit = term;
                    break;
                }
            }
            if (strongHit == null) {
                return new Result(false, 0, "标题未命中强方向词", List.of());
            }
        }

        // 2) 标题命中方向词
        List<String> titleHits = new ArrayList<>();
        for (String term : rules.getTitleInclude()) {
            if (term == null || term.isBlank()) continue;
            if (titleLower.contains(term.toLowerCase(Locale.ROOT))) {
                titleHits.add(term);
            }
        }
        // 命中强方向词但没落在普通方向词表里时，也按标题方向命中计分
        if (titleHits.isEmpty() && strongHit != null) {
            titleHits.add(strongHit);
        }

        // 3) 技能词（标题 + JD）
        Set<String> skillHits = new LinkedHashSet<>();
        Set<String> skillDescHits = new LinkedHashSet<>();
        String descLower = desc.toLowerCase(Locale.ROOT);
        for (String term : rules.getSkillKeywords()) {
            if (term == null || term.isBlank()) continue;
            String lower = term.toLowerCase(Locale.ROOT);
            if (allLower.contains(term.toLowerCase(Locale.ROOT))) {
                skillHits.add(term);
            }
            if (descLower.contains(lower)) {
                skillDescHits.add(term);
            }
        }

        // 4) 至少命中 minSkillHits 个技能词（只按 JD 命中数算），避免“标题沾边、内容不对口”的岗位混进来。
        //    卡片级预过滤不传 JD（desc 为空），此时不做技能数校验，只靠标题/公司/学历/薪资等硬规则。
        int minSkillHits = Math.max(0, rules.getMinSkillHits());
        if (minSkillHits > 0 && !desc.isBlank() && skillDescHits.size() < minSkillHits) {
            return new Result(false, titleHits.isEmpty() ? 0 : rules.getTitleScore(),
                    "技能命中不足（" + skillDescHits.size() + "/" + minSkillHits + "）", new ArrayList<>(skillHits));
        }

        int score = (titleHits.isEmpty() ? 0 : rules.getTitleScore())
                + Math.min(skillHits.size() * rules.getSkillScore(), rules.getMaxSkillScore());
        boolean pass = score >= rules.getMinScore();

        StringBuilder reason = new StringBuilder();
        reason.append(titleHits.isEmpty() ? "标题未命中方向词" : "标题命中" + titleHits);
        if (!skillHits.isEmpty()) {
            reason.append("，技能命中").append(skillHits);
        }
        reason.append("，得分").append(score).append("/").append(rules.getMinScore());

        return new Result(pass, score, reason.toString(), new ArrayList<>(skillHits));
    }

    private static final Pattern HTML_TAG = Pattern.compile("<[^>]+>");

    /** 年数数字：阿拉伯数字或中文数字。 */
    private static final Pattern EXP_YEARS = Pattern.compile(
            "(\\d{1,2}|[一二两三四五六七八九十]{1,3})\\s*(?:[-~—–至到]\\s*(\\d{1,2}|[一二两三四五六七八九十]{1,3})\\s*)?年");

    /**
     * 找出「经验要求过高」（最低年限 >= 2 年）的匹配文本；找不到返回 null。
     * 先看平台给出的经验字段，再看标题/JD 中的「N年…经验」描述。
     */
    public static String findHighExperienceRequirement(String experienceText, String title, String desc) {
        String exp = experienceText == null ? "" : experienceText.trim();
        if (!exp.isEmpty()) {
            String e = exp.replaceAll("\\s+", "");
            // 「在校生/应届生/应届毕业生/不限/经验不限/无经验」等不需要年数，直接放行
            java.util.regex.Matcher m = EXP_YEARS.matcher(e);
            if (m.find()) {
                Integer min = parseCnYears(m.group(1));
                if (min != null && min >= 2) {
                    return exp;
                }
            }
        }
        String text = (title == null ? "" : title) + "\n" + (desc == null ? "" : desc);
        if (text.isBlank()) return null;
        java.util.regex.Matcher m = EXP_YEARS.matcher(text);
        while (m.find()) {
            Integer min = parseCnYears(m.group(1));
            if (min == null || min < 2) continue;
            String before = text.substring(Math.max(0, m.start() - 8), m.start());
            String after = text.substring(m.end(), Math.min(text.length(), m.end() + 16));
            String window = before + after;
            if (window.contains("经验") || window.contains("经历") || window.contains("从业") || window.contains("工作年限")) {
                return m.group();
            }
        }
        return null;
    }

    private static Integer parseCnYears(String s) {
        if (s == null || s.isEmpty()) return null;
        s = s.trim();
        if (s.matches("\\d+")) {
            try { return Integer.parseInt(s); } catch (Exception e) { return null; }
        }
        final String digits = "一二三四五六七八九";
        int tenIdx = s.indexOf('十');
        try {
            if (tenIdx >= 0) {
                int tens = tenIdx > 0 ? digits.indexOf(s.charAt(tenIdx - 1)) + 1 : 1;
                int ones = tenIdx + 1 < s.length() ? digits.indexOf(s.charAt(tenIdx + 1)) + 1 : 0;
                if (tens <= 0) tens = 1;
                if (ones < 0) ones = 0;
                return tens * 10 + ones;
            }
            if (s.length() == 1) {
                int d = digits.indexOf(s.charAt(0));
                if (d >= 0) return d + 1;
                if (s.charAt(0) == '两') return 2;
            }
        } catch (Exception ignored) {}
        return null;
    }

    /** 把 JD 的 HTML 片段转成纯文本（简单去标签 + 去转义）。 */
    public static String stripHtml(String html) {
        if (html == null || html.isEmpty()) return "";
        String text = HTML_TAG.matcher(html).replaceAll(" ");
        text = text.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'");
        return text.replaceAll("\\s+", " ").trim();
    }

    /** 判断岗位是否过期：依据发布时间字符串，无法解析或未设置阈值时返回 false。 */
    public static boolean isTooOld(MatchRules rules, String publishTime) {
        if (rules == null || rules.getMaxJobAgeDays() <= 0) return false;
        LocalDateTime time = parsePublishTime(publishTime);
        if (time == null) return false;
        return time.isBefore(LocalDateTime.now().minusDays(rules.getMaxJobAgeDays()));
    }

    private static LocalDateTime parsePublishTime(String s) {
        if (s == null) return null;
        String v = s.trim();
        if (v.isEmpty()) return null;
        try {
            if (v.matches("\\d{14}")) return LocalDateTime.parse(v, DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
            if (v.matches("\\d{12}")) return LocalDateTime.parse(v, DateTimeFormatter.ofPattern("yyyyMMddHHmm"));
            if (v.matches("\\d{8}")) return LocalDate.parse(v, DateTimeFormatter.ofPattern("yyyyMMdd")).atStartOfDay();
            if (v.matches("\\d{13}")) return LocalDateTime.ofInstant(Instant.ofEpochMilli(Long.parseLong(v)), ZoneId.systemDefault());
            String n = v.replace('/', '-');
            if (n.length() == 10) return LocalDate.parse(n).atStartOfDay();
            return LocalDateTime.parse(n.length() > 19 ? n.substring(0, 19) : n, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        } catch (Exception e) {
            return null;
        }
    }
}
