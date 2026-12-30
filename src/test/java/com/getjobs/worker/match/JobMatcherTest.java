package com.getjobs.worker.match;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.*;

class JobMatcherTest {

    private static MatchRules defaultRules() throws Exception {
        try (InputStream in = JobMatcherTest.class.getResourceAsStream("/job-match.json")) {
            assertNotNull(in, "classpath 里应存在 job-match.json");
            return new ObjectMapper().readValue(in, MatchRules.class);
        }
    }

    @Test
    void rejectsOffDirectionJobsByTitle() throws Exception {
        MatchRules rules = defaultRules();
        assertFalse(JobMatcher.evaluate(rules, "天猫运营助理", "负责店铺日常运营、活动报名").pass());
        assertFalse(JobMatcher.evaluate(rules, "醒市砖块管培生", "轮岗培养，服从调配").pass());
        assertFalse(JobMatcher.evaluate(rules, "销售代表", "负责客户开发与维护，完成业绩指标").pass());
        assertFalse(JobMatcher.evaluate(rules, "电商运营", "熟悉平台规则，负责店铺销量").pass());
    }

    @Test
    void rejectsUnrelatedTechnicalJob() throws Exception {
        MatchRules rules = defaultRules();
        JobMatcher.Result r = JobMatcher.evaluate(rules, "CNC/线切割技术岗", "负责机床操作与设备维护，看懂机加工图纸");
        assertFalse(r.pass());
        assertTrue(r.score() < rules.getMinScore());
    }

    @Test
    void acceptsUnityGameDevWithSkillHits() throws Exception {
        MatchRules rules = defaultRules();
        JobMatcher.Result r = JobMatcher.evaluate(rules,
                "Unity 游戏客户端开发（校招）",
                "负责 Unity 客户端开发，要求熟悉 C#、uGUI、Physics2D，有 2D 项目经验优先");
        assertTrue(r.pass(), r.reason());
        assertTrue(r.matchedSkills().contains("Unity"));
        assertTrue(r.matchedSkills().contains("C#"));
    }

    @Test
    void acceptsNetworkOps() throws Exception {
        MatchRules rules = defaultRules();
        JobMatcher.Result r = JobMatcher.evaluate(rules,
                "网络运维工程师",
                "负责园区网维护，熟悉 OSPF、BGP、VLAN、TCP/IP，有 Linux 基础");
        assertTrue(r.pass(), r.reason());
    }

    @Test
    void greetingMentionsJobRequirementsAndOwnProjects() throws Exception {
        MatchRules rules = defaultRules();
        String g1 = GreetingGenerator.generate(rules.getGreeting(),
                "Unity 客户端开发",
                "要求熟悉 Unity、C#、uGUI，有 2D 游戏项目经验");
        assertNotNull(g1);
        assertTrue(g1.contains("Unity"), g1);
        assertTrue(g1.contains("C#"), g1);
        assertTrue(g1.contains("一周内可以到岗"), g1);
        assertTrue(g1.contains("俯视角射击游戏"), g1);

        String g2 = GreetingGenerator.generate(rules.getGreeting(),
                "网络运维工程师",
                "熟悉 OSPF、BGP、VLAN、Linux，有数通认证优先");
        assertNotNull(g2);
        assertTrue(g2.contains("eNSP") || g2.contains("HCIP"), g2);
    }

    @Test
    void disabledRulesAreNotUsable() {
        MatchRules rules = new MatchRules();
        rules.setEnabled(false);
        assertFalse(rules.usable());
    }

    @Test
    void acceptsComputerAndElectricalDirections() throws Exception {
        MatchRules rules = defaultRules();
        // 计算机类 / 电气类方向都应放行
        assertTrue(JobMatcher.evaluate(rules,
                "嵌入式软件研发工程师", "负责嵌入式系统开发，熟悉 C 语言").pass());
        assertTrue(JobMatcher.evaluate(rules,
                "Java开发工程师", "负责后端服务开发，熟悉 MySQL").pass());
        assertTrue(JobMatcher.evaluate(rules,
                "电气工程师", "负责电气原理图设计、PLC 调试与配电柜接线").pass());
        assertTrue(JobMatcher.evaluate(rules,
                "自动化工程师", "负责自动化设备调试与 PLC 程序编写").pass());
        // 非计算机/电气方向仍应被拦下
        assertFalse(JobMatcher.evaluate(rules,
                "土木工程师", "负责施工现场管理与图纸审核").pass());
        assertFalse(JobMatcher.evaluate(rules,
                "机械工程师", "负责机械结构设计与加工工艺").pass());
    }

    @Test
    void requiresMinimumSkillHits() throws Exception {
        MatchRules rules = defaultRules();
        rules.setMinSkillHits(1);
        JobMatcher.Result r = JobMatcher.evaluate(rules,
                "运维工程师", "负责办公室日常行政事务，协助处理文档");
        assertFalse(r.pass(), r.reason());
    }

    @Test
    void greetingUsesJobDescriptionPhrase() throws Exception {
        MatchRules rules = defaultRules();
        String jd = "岗位职责：1. 负责公司办公网络、服务器、终端设备及业务系统的日常运维与监控，及时排查处理网络故障；"
                + "2. 负责网络设备（交换机、路由器、防火墙）的配置调试；"
                + "任职要求：熟悉 OSPF、BGP、VLAN，持 HCIP 认证优先。";
        String g = GreetingGenerator.generate(rules.getGreeting(), "网络安全/网络运维工程师", jd);
        assertNotNull(g);
        assertTrue(g.contains("「") && g.contains("」"), g);
        assertTrue(g.contains("网络") || g.contains("运维"), g);
        assertTrue(g.contains("一周内可以到岗"), g);
    }

    @Test
    void rejectsByCompanyDegreeAndDescription() throws Exception {
        MatchRules rules = defaultRules();
        JobMatcher.Result r1 = JobMatcher.evaluate(rules, "运维工程师",
                "负责网络运维", "某某人力资源服务有限公司", "本科");
        assertFalse(r1.pass(), r1.reason());
        assertTrue(r1.reason().contains("公司名命中排除词"), r1.reason());

        JobMatcher.Result r2 = JobMatcher.evaluate(rules, "运维工程师",
                "负责网络运维", "某某科技有限公司", "大专");
        assertFalse(r2.pass(), r2.reason());
        assertTrue(r2.reason().contains("学历要求"), r2.reason());

        JobMatcher.Result r3 = JobMatcher.evaluate(rules, "运维工程师",
                "负责网络运维，需两班倒", "某某科技有限公司", "本科");
        assertFalse(r3.pass(), r3.reason());
        assertTrue(r3.reason().contains("岗位内容命中排除词"), r3.reason());

        JobMatcher.Result r4 = JobMatcher.evaluate(rules, "运维工程师",
                "负责网络运维", "某某科技有限公司", "本科");
        assertTrue(r4.pass(), r4.reason());
    }

    @Test
    void greetingRespondsWithCapabilitiesToJobRequirements() throws Exception {
        MatchRules rules = defaultRules();
        String jd = "岗位职责：负责公司办公网络、服务器、终端设备及业务系统的日常运维与监控，及时排查处理网络故障；"
                + "负责网络设备（交换机、路由器、防火墙）的配置调试与故障排查；熟悉 OSPF、BGP、VLAN。";
        String g = GreetingGenerator.generate(rules.getGreeting(), "网络运维工程师", jd);
        assertNotNull(g);
        assertTrue(g.contains("网络协议") || g.contains("交换机") || g.contains("HCIP"), g);
        assertTrue(g.contains("配置调试") || g.contains("故障排查"), g);
        // 默认规则应命中能力应答（而非旧 highlight 的"网络规划与运维"文案）
        assertTrue(g.contains("HCIP-Datacom") || g.contains("eNSP"), g);
    }

    @Test
    void rejectsHighExperienceRequirements() throws Exception {
        MatchRules rules = defaultRules();
        // 经验字段要求 3-5 年 → 拒绝
        JobMatcher.Result r1 = JobMatcher.evaluate(rules, "运维工程师",
                "负责网络运维", "某某科技有限公司", "本科", "8-12千", "3-5年");
        assertFalse(r1.pass(), r1.reason());
        assertTrue(r1.reason().contains("经验要求过高"), r1.reason());

        // 1-3 年 / 经验不限 / 在校生 → 放行
        assertTrue(JobMatcher.evaluate(rules, "运维工程师",
                "负责网络运维", "某某科技有限公司", "本科", "8-12千", "1-3年").pass());
        assertTrue(JobMatcher.evaluate(rules, "运维工程师",
                "负责网络运维", "某某科技有限公司", "本科", "8-12千", "经验不限").pass());
        assertTrue(JobMatcher.evaluate(rules, "运维工程师",
                "负责网络运维", "某某科技有限公司", "本科", "8-12千", "在校生/应届生").pass());

        // 经验字段缺失时，JD 里写「3年以上相关工作经验」→ 拒绝
        String jd = "岗位职责：负责网络运维。任职要求：本科，3年以上相关工作经验。";
        JobMatcher.Result r2 = JobMatcher.evaluate(rules, "运维工程师", jd,
                "某某科技有限公司", "本科", "8-12千", "");
        assertFalse(r2.pass(), r2.reason());
        assertTrue(r2.reason().contains("经验要求过高"), r2.reason());

        // JD 里「1年以上」不误杀
        assertTrue(JobMatcher.evaluate(rules, "运维工程师",
                "任职要求：本科，1年以上相关工作经验，熟悉 OSPF、VLAN、Linux。", "某某科技有限公司", "本科", "8-12千", "").pass());
    }

    @Test
    void rejectsJobsBelowMonthlySalaryThreshold() throws Exception {
        MatchRules rules = defaultRules();
        // 日薪岗位：下限达到 150 元/天即放行；低于 150 元/天拒绝
        JobMatcher.Result dailyOk = JobMatcher.evaluate(rules, "Unity 游戏客户端开发",
                "负责 Unity 客户端开发，熟悉 C#、uGUI", "某某科技有限公司", "本科", "150-200元/天");
        assertTrue(dailyOk.pass(), dailyOk.reason());

        JobMatcher.Result dailyLow = JobMatcher.evaluate(rules, "Unity 游戏客户端开发",
                "负责 Unity 客户端开发，熟悉 C#、uGUI", "某某科技有限公司", "本科", "100-150元/天");
        assertFalse(dailyLow.pass(), dailyLow.reason());
        assertTrue(dailyLow.reason().contains("下限低于门槛"), dailyLow.reason());

        // 下限必须高于 5000：下限 = 5000 也拒绝
        JobMatcher.Result boundary = JobMatcher.evaluate(rules, "Unity 游戏客户端开发",
                "负责 Unity 客户端开发，熟悉 C#、uGUI", "某某科技有限公司", "本科", "3-5千");
        assertFalse(boundary.pass(), boundary.reason());
        assertTrue(boundary.reason().contains("下限未高于门槛"), boundary.reason());

        JobMatcher.Result lowMid = JobMatcher.evaluate(rules, "Unity 游戏客户端开发",
                "负责 Unity 客户端开发，熟悉 C#、uGUI", "某某科技有限公司", "本科", "4-6千");
        assertFalse(lowMid.pass(), lowMid.reason());

        JobMatcher.Result ok = JobMatcher.evaluate(rules, "Unity 游戏客户端开发",
                "负责 Unity 客户端开发，熟悉 C#、uGUI", "某某科技有限公司", "本科", "6-8千");
        assertTrue(ok.pass(), ok.reason());

        JobMatcher.Result unknown = JobMatcher.evaluate(rules, "Unity 游戏客户端开发",
                "负责 Unity 客户端开发，熟悉 C#、uGUI", "某某科技有限公司", "本科", "面议");
        assertTrue(unknown.pass(), unknown.reason());
    }
}
