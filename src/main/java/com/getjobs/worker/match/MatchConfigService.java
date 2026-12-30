package com.getjobs.worker.match;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 加载 job-match.json（本地岗位匹配规则 + 打招呼语模板）。
 *
 * <p>加载顺序：
 * 1) 项目根目录下 `job-match.json`（改了文件自动生效，按 mtime+size 判断热更新）
 * 2) 都不存在时用 classpath 内置的 `job-match.json`
 *
 * <p>文件缺失或解析失败时返回“未启用”的规则，行为退回到改造前，不会把岗位全过滤掉。
 */
@Slf4j
@Component
public class MatchConfigService {

    private final ObjectMapper mapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final Path userFile = Paths.get(System.getProperty("user.dir"), "job-match.json");

    private volatile MatchRules cached;
    private volatile long cachedMtime = Long.MIN_VALUE;
    private volatile long cachedSize = Long.MIN_VALUE;

    public MatchRules getRules() {
        try {
            if (Files.isRegularFile(userFile)) {
                long mtime = Files.getLastModifiedTime(userFile).toMillis();
                long size = Files.size(userFile);
                if (cached == null || mtime != cachedMtime || size != cachedSize) {
                    MatchRules rules = mapper.readValue(Files.readAllBytes(userFile), MatchRules.class);
                    cached = rules;
                    cachedMtime = mtime;
                    cachedSize = size;
                    log.info("已加载岗位匹配规则: {}（方向词 {} 条 / 排除词 {} 条 / 技能词 {} 条 / 亮点 {} 个）",
                            userFile,
                            rules.getTitleInclude().size(),
                            rules.getTitleExclude().size(),
                            rules.getSkillKeywords().size(),
                            rules.getGreeting() != null ? rules.getGreeting().getHighlights().size() : 0);
                }
                return cached;
            }

            if (cached == null) {
                ClassPathResource resource = new ClassPathResource("job-match.json");
                if (resource.exists()) {
                    try (InputStream in = resource.getInputStream()) {
                        cached = mapper.readValue(in, MatchRules.class);
                        log.info("已加载内置岗位匹配规则 job-match.json");
                    }
                } else {
                    cached = disabledRules();
                    log.warn("未找到 job-match.json（项目根目录或 classpath），岗位匹配过滤与本地打招呼语已禁用");
                }
            }
            return cached;
        } catch (Exception e) {
            log.warn("加载岗位匹配规则失败，本次不做本地匹配：{}", e.getMessage());
            if (cached != null) return cached;
            return disabledRules();
        }
    }

    private static MatchRules disabledRules() {
        MatchRules rules = new MatchRules();
        rules.setEnabled(false);
        return rules;
    }
}
