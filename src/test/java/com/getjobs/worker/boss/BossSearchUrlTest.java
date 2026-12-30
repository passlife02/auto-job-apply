package com.getjobs.worker.boss;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BossSearchUrlTest {

    private BossConfig baseConfig() {
        BossConfig c = new BossConfig();
        c.setCityCode(List.of("100010000"));
        c.setJobType("1902");
        c.setSalary(List.of("404"));
        c.setExperience(List.of("108", "102"));
        return c;
    }

    @Test
    void salaryUsesSingleValue() {
        BossConfig c = baseConfig();
        c.setSalary(List.of("404", "405", "406"));
        String url = Boss.buildSearchUrl(c, "100010000");
        assertTrue(url.contains("salary=404"));
        assertFalse(url.contains("salary=404,405,406"));
    }

    @Test
    void unlimitedValuesDoNotDiscardWholeFilter() {
        BossConfig c = baseConfig();
        c.setExperience(List.of("0", "108", "102"));
        c.setIndustry(List.of("0"));
        String url = Boss.buildSearchUrl(c, "100010000");
        assertTrue(url.contains("experience=108,102"));
        assertFalse(url.contains("industry="));
    }

    @Test
    void cityUnlimitedMapsToNational() {
        BossConfig c = baseConfig();
        String url = Boss.buildSearchUrl(c, "不限");
        assertTrue(url.contains("city=100010000"));
    }
}
