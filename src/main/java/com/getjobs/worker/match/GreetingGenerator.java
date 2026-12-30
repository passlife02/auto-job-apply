package com.getjobs.worker.match;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 按 JD 用本地模板拼一段打招呼语，不依赖任何 API。
 *
 * <p>流程：
 * 1) 从 JD 里抽“岗位要求”短语（含要求关键词 + 要求动词的句子）→ {requirements}；
 * 抽不到时退回 requirementKeywords 关键词列表
 * 2) 用 capabilities（能力应答库）回应岗位要求：命中 keywords 的按命中数量排序取前
 * maxCapabilities 个 → {capabilities}；capabilities 为空或没命中时退回 highlights
 * 3) 一个都没命中时用 noHighlightTemplate
 */
public final class GreetingGenerator {

    /** 匹配“1、”“2.”“（3）”这类编号并断句，但不碰 2024.06 / 1.5 年这类数字。 */
    private static final Pattern NUMBERED = Pattern.compile("(?<!\\d)(\\d{1,2})\\s*[、.．)）]\\s*(?!\\d)");
    /** 段落标题。 */
    private static final Pattern SECTION = Pattern.compile(
            "(职位描述|岗位描述|职位详情|工作职责|岗位职责|职位职责|工作内容|任职要求|任职资格|岗位要求|职位要求|公司介绍|福利待遇|薪资福利|我们提供)[:：]?");
    private static final Pattern SENTENCE_SPLIT = Pattern.compile("[。！？!?；;\\n]+");
    private static final Pattern LEADING_MARKER = Pattern.compile("^\\s*(\\d{1,2})?\\s*[、.．)）]?\\s*");
    private static final Pattern LEADING_SYMBOL = Pattern.compile("^[•·\\-*①-⑩]+\\s*", Pattern.MULTILINE);

    private GreetingGenerator() {
    }

    public static String generate(MatchRules.Greeting g, String jobName, String jd) {
        if (g == null || !g.isEnabled()) return null;

        String title = jobName == null ? "" : jobName;
        String desc = jd == null ? "" : jd;
        String text = (title + "\n" + desc).toLowerCase(Locale.ROOT);

        // 1) 岗位要求：优先从 JD 抽要求短语，抽不到再退回关键词
        List<String> phrases = extractJdPhrases(desc, g);
        String reqText;
        if (!phrases.isEmpty()) {
            reqText = "「" + String.join("」「", phrases) + "」";
        } else {
            List<String> reqs = new ArrayList<>();
            int maxReq = Math.max(1, g.getMaxRequirements());
            for (String kw : g.getRequirementKeywords()) {
                if (kw == null || kw.isBlank()) continue;
                if (text.contains(kw.toLowerCase(Locale.ROOT))) {
                    reqs.add(kw);
                }
                if (reqs.size() >= maxReq) break;
            }
            reqText = reqs.isEmpty() ? "相关技术栈" : String.join("、", reqs);
        }

        // 2) 能力应答：优先用 capabilities 逐条回应岗位要求
        List<String> parts = new ArrayList<>();
        List<ScoredCapability> scoredCaps = new ArrayList<>();
        for (MatchRules.Greeting.Capability c : g.getCapabilities()) {
            if (c == null || c.getText() == null || c.getText().isBlank()) continue;
            int hits = countHits(c.getKeywords(), text);
            if (hits > 0) scoredCaps.add(new ScoredCapability(c, hits));
        }
        scoredCaps.sort(Comparator.comparingInt(ScoredCapability::hits).reversed());
        int maxCap = Math.max(1, g.getMaxCapabilities());
        for (int i = 0; i < scoredCaps.size() && i < maxCap; i++) {
            parts.add(scoredCaps.get(i).capability().getText().trim());
        }

        // 2.5) 没有能力应答命中时，退回旧的经验亮点（兼容旧规则）
        if (parts.isEmpty()) {
            List<Scored> scored = new ArrayList<>();
            for (MatchRules.Greeting.Highlight h : g.getHighlights()) {
                if (h == null || h.getText() == null || h.getText().isBlank()) continue;
                int hits = countHits(h.getKeywords(), text);
                if (hits > 0) scored.add(new Scored(h, hits));
            }
            scored.sort(Comparator.comparingInt(Scored::hits).reversed());

            int maxHl = Math.max(1, g.getMaxHighlights());
            for (int i = 0; i < scored.size() && i < maxHl; i++) {
                parts.add(scored.get(i).highlight().getText().trim());
            }
        }

        // 3) 填充模板
        String hlText = String.join("；", parts);
        String template = parts.isEmpty() ? g.getNoHighlightTemplate() : g.getTemplate();
        if (template == null || template.isBlank()) return null;

        String out = template
                .replace("{selfIntro}", nullToEmpty(g.getSelfIntro()))
                .replace("{requirements}", reqText)
                .replace("{capabilities}", hlText)
                .replace("{highlights}", hlText)
                .replace("{availability}", nullToEmpty(g.getAvailability()));
        // 到岗信息为空时避免出现“，，”这类空槽
        out = out.replaceAll("[，,]{2,}", "，").trim();
        return out.isBlank() ? null : out;
    }

    /** 统计 keywords 在 text 中命中的词数（大小写不敏感）。 */
    private static int countHits(List<String> keywords, String text) {
        if (keywords == null) return 0;
        int hits = 0;
        for (String kw : keywords) {
            if (kw == null || kw.isBlank()) continue;
            if (text.contains(kw.toLowerCase(Locale.ROOT))) hits++;
        }
        return hits;
    }

    /** 从 JD 里抽取最贴合求职方向的“要求短语”。 */
    private static List<String> extractJdPhrases(String desc, MatchRules.Greeting g) {
        List<String> result = new ArrayList<>();
        if (!g.isUseJdRequirements() || g.getMaxJdPhrases() <= 0 || desc == null || desc.isBlank()) {
            return result;
        }
        String normalized = desc.replace('\u3000', ' ').replace("\r\n", "\n").replace('\r', '\n');
        // 把“1、 2. （3）”这类编号断句（避免把 2024.06 / 1.5 年误判）
        normalized = NUMBERED.matcher(normalized).replaceAll(Matcher.quoteReplacement("\n"));
        // 去掉“职位描述/工作职责”等段落标题
        normalized = SECTION.matcher(normalized).replaceAll(Matcher.quoteReplacement("\n"));
        // 去掉项目符号
        normalized = LEADING_SYMBOL.matcher(normalized).replaceAll("");

        String[] sentences = SENTENCE_SPLIT.split(normalized);
        int maxChars = Math.max(10, g.getMaxJdPhraseChars());
        int maxPhrases = g.getMaxJdPhrases();

        List<ScoredPhrase> candidates = new ArrayList<>();
        for (int i = 0; i < sentences.length; i++) {
            String raw = sentences[i].trim();
            if (raw.isEmpty()) continue;
            raw = LEADING_MARKER.matcher(raw).replaceFirst("").trim();
            if (raw.length() < 4) continue;
            String lower = raw.toLowerCase(Locale.ROOT);
            int kwHits = 0;
            for (String kw : g.getRequirementKeywords()) {
                if (kw == null || kw.isBlank()) continue;
                if (lower.contains(kw.toLowerCase(Locale.ROOT))) kwHits++;
            }
            if (kwHits == 0) continue;
            int verbHits = 0;
            for (String verb : g.getRequirementVerbs()) {
                if (verb == null || verb.isBlank()) continue;
                if (lower.contains(verb.toLowerCase(Locale.ROOT))) verbHits++;
            }
            candidates.add(new ScoredPhrase(clip(raw, maxChars), kwHits * 3 + verbHits, i));
        }
        candidates.sort(Comparator.<ScoredPhrase>comparingInt(p -> -p.score)
                .thenComparingInt(ScoredPhrase::order));

        Set<String> seen = new LinkedHashSet<>();
        for (ScoredPhrase c : candidates) {
            if (result.size() >= maxPhrases) break;
            if (!seen.add(c.text)) continue;
            boolean dup = false;
            for (String existing : result) {
                if (existing.contains(c.text) || c.text.contains(existing)) {
                    dup = true;
                    break;
                }
            }
            if (!dup) result.add(c.text);
        }
        return result;
    }

    private static String clip(String s, int maxChars) {
        String t = s.replaceAll("\\s+", " ").trim();
        if (t.length() <= maxChars) return t;
        String cut = t.substring(0, maxChars);
        int idx = Math.max(cut.lastIndexOf('，'),
                Math.max(cut.lastIndexOf(','), Math.max(cut.lastIndexOf('、'), cut.lastIndexOf(' '))));
        if (idx >= Math.max(6, maxChars / 2)) {
            cut = cut.substring(0, idx);
        }
        return cut.trim() + "…";
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private record Scored(MatchRules.Greeting.Highlight highlight, int hits) {
    }

    private record ScoredCapability(MatchRules.Greeting.Capability capability, int hits) {
    }

    private record ScoredPhrase(String text, int score, int order) {
    }
}
