package com.getjobs.application.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.getjobs.application.entity.GanjiConfigEntity;
import com.getjobs.application.entity.GanjiJobDataEntity;
import com.getjobs.application.mapper.GanjiConfigMapper;
import com.getjobs.application.mapper.GanjiJobDataMapper;
import com.getjobs.worker.ganji.GanjiConfig;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** 赶集招聘平台数据服务（配置/岗位数据） */
@Service
@Slf4j
@RequiredArgsConstructor
public class GanjiService {
    private final GanjiConfigMapper ganjiConfigMapper;
    private final GanjiJobDataMapper ganjiJobDataMapper;
    private final DataSource dataSource;

    /** 城市中文名 → 58同城城市域名前缀（58 无全国站，全国默认按 IP 城市开封） */
    public static final Map<String, String> CITY_CODES = new LinkedHashMap<>();
    /** 薪资选项：显示名 → 58 pve_5354_{value} 后段 */
    public static final Map<String, String> SALARY_OPTIONS = new LinkedHashMap<>();
    /** 学历选项：显示名 → 58 pve_5356_{value} 后段 */
    public static final Map<String, String> EDU_OPTIONS = new LinkedHashMap<>();
    /** 经验选项：显示名 → 58 pve_5357_{value} 后段 */
    public static final Map<String, String> EXP_OPTIONS = new LinkedHashMap<>();
    static {
        CITY_CODES.put("全国", "kaifeng");
        CITY_CODES.put("开封", "kaifeng");
        CITY_CODES.put("郑州", "zz");
        CITY_CODES.put("北京", "bj");
        CITY_CODES.put("上海", "sh");
        CITY_CODES.put("广州", "gz");
        CITY_CODES.put("深圳", "sz");
        CITY_CODES.put("天津", "tj");
        CITY_CODES.put("重庆", "cq");
        CITY_CODES.put("杭州", "hz");
        CITY_CODES.put("成都", "cd");
        CITY_CODES.put("武汉", "wh");
        CITY_CODES.put("西安", "xa");
        CITY_CODES.put("南京", "nj");
        CITY_CODES.put("苏州", "su");
        CITY_CODES.put("长沙", "cs");
        CITY_CODES.put("青岛", "qd");
        CITY_CODES.put("沈阳", "sy");
        CITY_CODES.put("大连", "dl");
        CITY_CODES.put("哈尔滨", "hrb");
        CITY_CODES.put("长春", "cc");
        CITY_CODES.put("济南", "jn");
        CITY_CODES.put("合肥", "hf");
        CITY_CODES.put("南昌", "nc");
        CITY_CODES.put("福州", "fz");
        CITY_CODES.put("厦门", "xm");
        CITY_CODES.put("昆明", "km");
        CITY_CODES.put("贵阳", "gy");
        CITY_CODES.put("石家庄", "sjz");
        CITY_CODES.put("太原", "ty");
        CITY_CODES.put("南宁", "nn");
        CITY_CODES.put("兰州", "lz");
        CITY_CODES.put("无锡", "wx");
        CITY_CODES.put("宁波", "nb");
        CITY_CODES.put("东莞", "dg");
        CITY_CODES.put("佛山", "fs");
        CITY_CODES.put("珠海", "zh");
        CITY_CODES.put("温州", "wz");
        CITY_CODES.put("常州", "cz");
        SALARY_OPTIONS.put("不限", "");
        SALARY_OPTIONS.put("1000元以下", "0_999");
        SALARY_OPTIONS.put("1000-2000元", "1000_1999");
        SALARY_OPTIONS.put("2000-3000元", "2000_2999");
        SALARY_OPTIONS.put("3000-5000元", "3000_4999");
        SALARY_OPTIONS.put("5000-8000元", "5000_7999");
        SALARY_OPTIONS.put("8000-12000元", "8000_11999");
        SALARY_OPTIONS.put("12000-20000元", "12000_19999");
        SALARY_OPTIONS.put("20000-25000元", "20000_24999");
        SALARY_OPTIONS.put("25000元以上", "25000_999999");
        EDU_OPTIONS.put("不限", "");
        EDU_OPTIONS.put("高中", "2");
        EDU_OPTIONS.put("技校", "3");
        EDU_OPTIONS.put("中专", "4");
        EDU_OPTIONS.put("大专", "5");
        EDU_OPTIONS.put("本科", "6");
        EDU_OPTIONS.put("硕士", "7");
        EDU_OPTIONS.put("博士", "8");
        EXP_OPTIONS.put("不限", "");
        EXP_OPTIONS.put("1年以下", "4");
        EXP_OPTIONS.put("1-2年", "5");
        EXP_OPTIONS.put("3-5年", "6");
        EXP_OPTIONS.put("6-7年", "7");
        EXP_OPTIONS.put("8-10年", "8");
        EXP_OPTIONS.put("10年以上", "9");
    }

    public GanjiConfigEntity getFirstConfig() {
        QueryWrapper<GanjiConfigEntity> wrapper = new QueryWrapper<>();
        wrapper.last("LIMIT 1");
        return ganjiConfigMapper.selectOne(wrapper);
    }

    public GanjiConfig loadGanjiConfig() {
        GanjiConfigEntity entity = getFirstConfig();
        GanjiConfig config = new GanjiConfig();
        if (entity == null) {
            log.warn("ganji_config 表为空，使用默认空配置");
            config.setKeywords(new ArrayList<>());
            config.setCity("全国");
            config.setCityCode("kaifeng");
            return config;
        }
        config.setKeywords(parseListString(entity.getKeywords()));
        String city = entity.getCity() == null ? "" : entity.getCity().trim();
        if (city.isEmpty() || "不限".equals(city)) city = "全国";
        config.setCity(city);
        String code = CITY_CODES.get(city);
        if (code == null) {
            log.warn("赶集配置中的城市 {} 未在 CITY_CODES 中找到，回退为全国", city);
            code = "kaifeng";
        }
        config.setCityCode(code);
        config.setSalary(entity.getSalary() == null ? "" : entity.getSalary().trim());
        config.setEdu(entity.getEdu() == null ? "" : entity.getEdu().trim());
        config.setExp(entity.getExp() == null ? "" : entity.getExp().trim());
        return config;
    }

    public List<String> parseListString(String raw) {
        if (raw == null || raw.trim().isEmpty()) return new ArrayList<>();
        String s = raw.trim().replace('，', ',');
        if (s.startsWith("[") && s.endsWith("]")) s = s.substring(1, s.length() - 1);
        if (s.trim().isEmpty()) return new ArrayList<>();
        return java.util.Arrays.stream(s.split(","))
                .map(String::trim)
                .map(this::stripWrapperQuotes)
                .filter(str -> !str.isEmpty())
                .collect(Collectors.toList());
    }

    private String stripWrapperQuotes(String value) {
        if (value == null || value.length() < 2) return value;
        char first = value.charAt(0);
        char last = value.charAt(value.length() - 1);
        if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
            return value.substring(1, value.length() - 1).trim();
        }
        return value;
    }

    public GanjiConfigEntity updateConfig(GanjiConfigEntity config) {
        if (config == null) return null;
        if (config.getId() != null) {
            ganjiConfigMapper.updateById(config);
            return ganjiConfigMapper.selectById(config.getId());
        }
        return saveOrUpdateFirstSelective(config);
    }

    public GanjiConfigEntity saveOrUpdateFirstSelective(GanjiConfigEntity incoming) {
        GanjiConfigEntity first = getFirstConfig();
        LocalDateTime now = LocalDateTime.now();
        if (first == null) {
            GanjiConfigEntity toInsert = new GanjiConfigEntity();
            toInsert.setKeywords(incoming.getKeywords());
            toInsert.setCity(incoming.getCity());
            toInsert.setSalary(incoming.getSalary());
            toInsert.setEdu(incoming.getEdu());
            toInsert.setExp(incoming.getExp());
            toInsert.setCreatedAt(now);
            toInsert.setUpdatedAt(now);
            ganjiConfigMapper.insert(toInsert);
            return getFirstConfig();
        }
        GanjiConfigEntity toUpdate = new GanjiConfigEntity();
        toUpdate.setId(first.getId());
        if (incoming.getKeywords() != null) toUpdate.setKeywords(incoming.getKeywords());
        if (incoming.getCity() != null) toUpdate.setCity(incoming.getCity());
        if (incoming.getSalary() != null) toUpdate.setSalary(incoming.getSalary());
        if (incoming.getEdu() != null) toUpdate.setEdu(incoming.getEdu());
        if (incoming.getExp() != null) toUpdate.setExp(incoming.getExp());
        toUpdate.setCreatedAt(first.getCreatedAt());
        toUpdate.setUpdatedAt(now);
        ganjiConfigMapper.updateById(toUpdate);
        return ganjiConfigMapper.selectById(first.getId());
    }

    public Map<String, String> getCityOptions() {
        return new LinkedHashMap<>(CITY_CODES);
    }

    public Map<String, String> getSalaryOptions() {
        return new LinkedHashMap<>(SALARY_OPTIONS);
    }

    public Map<String, String> getEduOptions() {
        return new LinkedHashMap<>(EDU_OPTIONS);
    }

    public Map<String, String> getExpOptions() {
        return new LinkedHashMap<>(EXP_OPTIONS);
    }

    // ==================== 数据表初始化与数据操作 ====================

    @PostConstruct
    public void ensureGanjiDataTableExists() {
        String createDataSql = "CREATE TABLE IF NOT EXISTS ganji_data (" +
                " id INTEGER PRIMARY KEY AUTOINCREMENT," +
                " job_id VARCHAR(64)," +
                " job_title VARCHAR(200)," +
                " job_link VARCHAR(300)," +
                " salary VARCHAR(100)," +
                " company_name VARCHAR(200)," +
                " delivery_status VARCHAR(20) DEFAULT '未投递'," +
                " create_time DATETIME," +
                " update_time DATETIME" +
                ")";
        String createConfigSql = "CREATE TABLE IF NOT EXISTS ganji_config (" +
                " id INTEGER PRIMARY KEY AUTOINCREMENT," +
                " keywords TEXT," +
                " city VARCHAR(64) DEFAULT '全国'," +
                " salary VARCHAR(64)," +
                " edu VARCHAR(16)," +
                " exp VARCHAR(16)," +
                " created_at DATETIME," +
                " updated_at DATETIME" +
                ")";
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute(createDataSql);
            stmt.execute(createConfigSql);
            try { stmt.execute("ALTER TABLE ganji_config ADD COLUMN salary VARCHAR(64)"); } catch (Exception ignored) {}
            try { stmt.execute("ALTER TABLE ganji_config ADD COLUMN edu VARCHAR(16)"); } catch (Exception ignored) {}
            try { stmt.execute("ALTER TABLE ganji_config ADD COLUMN exp VARCHAR(16)"); } catch (Exception ignored) {}
            log.info("确保 ganji_data / ganji_config 表已存在");
        } catch (Exception e) {
            log.warn("创建 ganji 表失败: {}", e.getMessage());
        }
    }

    public boolean existsByJobId(String jobId) {
        if (jobId == null || jobId.trim().isEmpty()) return false;
        QueryWrapper<GanjiJobDataEntity> w = new QueryWrapper<>();
        w.eq("job_id", jobId).last("LIMIT 1");
        return ganjiJobDataMapper.selectCount(w) != null && ganjiJobDataMapper.selectCount(w) > 0;
    }

    public boolean existsByTitleAndCompany(String jobTitle, String companyName) {
        if (jobTitle == null || companyName == null) return false;
        QueryWrapper<GanjiJobDataEntity> w = new QueryWrapper<>();
        w.eq("job_title", jobTitle).eq("company_name", companyName).last("LIMIT 1");
        Long c = ganjiJobDataMapper.selectCount(w);
        return c != null && c > 0;
    }

    public void insertJob(GanjiJobDataEntity entity) {
        if (entity == null) return;
        LocalDateTime now = LocalDateTime.now();
        entity.setCreateTime(now);
        entity.setUpdateTime(now);
        if (entity.getDeliveryStatus() == null) entity.setDeliveryStatus("未投递");
        ganjiJobDataMapper.insert(entity);
    }

    public void markDeliveredByJobId(String jobId) {
        if (jobId == null || jobId.trim().isEmpty()) return;
        GanjiJobDataEntity upd = new GanjiJobDataEntity();
        upd.setDeliveryStatus("已投递");
        upd.setUpdateTime(LocalDateTime.now());
        com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<GanjiJobDataEntity> uw =
                new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<>();
        uw.eq("job_id", jobId);
        ganjiJobDataMapper.update(upd, uw);
    }

    public void markFilteredByJobId(String jobId) {
        if (jobId == null || jobId.trim().isEmpty()) return;
        GanjiJobDataEntity upd = new GanjiJobDataEntity();
        upd.setDeliveryStatus("已过滤");
        upd.setUpdateTime(LocalDateTime.now());
        com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<GanjiJobDataEntity> uw =
                new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<>();
        uw.eq("job_id", jobId);
        ganjiJobDataMapper.update(upd, uw);
    }

    public String getDeliveryStatusByJobId(String jobId) {
        if (jobId == null || jobId.trim().isEmpty()) return null;
        QueryWrapper<GanjiJobDataEntity> w = new QueryWrapper<>();
        w.eq("job_id", jobId).last("LIMIT 1");
        GanjiJobDataEntity e = ganjiJobDataMapper.selectOne(w);
        return e == null ? null : e.getDeliveryStatus();
    }

    public Map<String, Object> getStats() {
        Map<String, Object> stats = new java.util.HashMap<>();
        Long total = ganjiJobDataMapper.selectCount(new QueryWrapper<>());
        Long delivered = ganjiJobDataMapper.selectCount(new QueryWrapper<GanjiJobDataEntity>().eq("delivery_status", "已投递"));
        Long pending = ganjiJobDataMapper.selectCount(new QueryWrapper<GanjiJobDataEntity>().eq("delivery_status", "未投递"));
        Long filtered = ganjiJobDataMapper.selectCount(new QueryWrapper<GanjiJobDataEntity>().eq("delivery_status", "已过滤"));
        stats.put("totalCount", total == null ? 0 : total);
        stats.put("deliveredCount", delivered == null ? 0 : delivered);
        stats.put("pendingCount", pending == null ? 0 : pending);
        stats.put("filteredCount", filtered == null ? 0 : filtered);
        return stats;
    }

    public List<GanjiJobDataEntity> getJobList(int page, int pageSize) {
        QueryWrapper<GanjiJobDataEntity> w = new QueryWrapper<>();
        w.orderByDesc("create_time");
        int offset = Math.max(0, (page - 1) * pageSize);
        w.last("LIMIT " + pageSize + " OFFSET " + offset);
        return ganjiJobDataMapper.selectList(w);
    }
}
