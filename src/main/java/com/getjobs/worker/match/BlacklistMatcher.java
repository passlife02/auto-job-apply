package com.getjobs.worker.match;

import java.util.Locale;
import java.util.Set;

/**
 * 黑名单文本匹配：公司 / 岗位 / HR 职位关键词，大小写不敏感包含匹配。
 * 供所有平台 worker 共用 Boss 页配置的黑名单（boss_blacklist 表）。
 */
public final class BlacklistMatcher {

    private BlacklistMatcher() {
    }

    /** 返回第一个命中的词；没有命中或文本为空返回 null。 */
    public static String firstHit(Set<String> terms, String text) {
        if (terms == null || terms.isEmpty() || text == null || text.isBlank()) return null;
        String lower = text.toLowerCase(Locale.ROOT);
        for (String term : terms) {
            if (term == null || term.isBlank()) continue;
            if (lower.contains(term.toLowerCase(Locale.ROOT))) {
                return term;
            }
        }
        return null;
    }
}
