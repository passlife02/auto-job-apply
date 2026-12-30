package com.getjobs.application.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.getjobs.application.entity.YupaoConfigEntity;
import com.getjobs.application.entity.YupaoJobDataEntity;
import com.getjobs.application.mapper.YupaoConfigMapper;
import com.getjobs.application.mapper.YupaoJobDataMapper;
import com.getjobs.worker.yupao.YupaoConfig;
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

/** 鱼泡直聘平台数据服务（配置/岗位数据） */
@Service
@Slf4j
@RequiredArgsConstructor
public class YupaoService {
    private final YupaoConfigMapper yupaoConfigMapper;
    private final YupaoJobDataMapper yupaoJobDataMapper;
    private final DataSource dataSource;

    /** 城市中文名 → 鱼泡城市代码（来自 job-hunter yupao_apply.py） */
    public static final Map<String, String> CITY_CODES = new LinkedHashMap<>();
    /** 薪资选项：显示名 → URL 值（s_{value} 路径段） */
    public static final Map<String, String> SALARY_OPTIONS = new LinkedHashMap<>();
    static {
        CITY_CODES.put("全国", "a1c0");
        CITY_CODES.put("北京", "a2c0");
        CITY_CODES.put("上海", "a25c0");
        CITY_CODES.put("天津", "a27c0");
        CITY_CODES.put("重庆", "a32c0");
        CITY_CODES.put("合肥", "a3401c0");
        CITY_CODES.put("福州", "a53c0");
        CITY_CODES.put("厦门", "a60c0");
        CITY_CODES.put("兰州", "a62c0");
        CITY_CODES.put("广州", "a76c0");
        CITY_CODES.put("深圳", "a77c0");
        CITY_CODES.put("东莞", "a79c0");
        CITY_CODES.put("佛山", "a80c0");
        CITY_CODES.put("惠州", "a82c0");
        CITY_CODES.put("珠海", "a96c0");
        CITY_CODES.put("南宁", "a97c0");
        CITY_CODES.put("贵阳", "a111c0");
        CITY_CODES.put("海口", "a120c0");
        CITY_CODES.put("三亚", "a121c0");
        CITY_CODES.put("石家庄", "a138c0");
        CITY_CODES.put("郑州", "a149c0");
        CITY_CODES.put("洛阳", "a150c0");
        CITY_CODES.put("哈尔滨", "a167c0");
        CITY_CODES.put("武汉", "a180c0");
        CITY_CODES.put("长沙", "a197c0");
        CITY_CODES.put("长春", "a211c0");
        CITY_CODES.put("南京", "a220c0");
        CITY_CODES.put("苏州", "a221c0");
        CITY_CODES.put("无锡", "a222c0");
        CITY_CODES.put("常州", "a223c0");
        CITY_CODES.put("南通", "a226c0");
        CITY_CODES.put("扬州", "a231c0");
        CITY_CODES.put("南昌", "a233c0");
        CITY_CODES.put("沈阳", "a244c0");
        CITY_CODES.put("大连", "a245c0");
        CITY_CODES.put("呼和浩特", "a258c0");
        CITY_CODES.put("济南", "a283c0");
        CITY_CODES.put("青岛", "a284c0");
        CITY_CODES.put("烟台", "a297c0");
        CITY_CODES.put("太原", "a300c0");
        CITY_CODES.put("西安", "a311c0");
        CITY_CODES.put("成都", "a322c0");
        CITY_CODES.put("绵阳", "a323c0");
        CITY_CODES.put("拉萨", "a344c0");
        CITY_CODES.put("乌鲁木齐", "a351c0");
        CITY_CODES.put("昆明", "a367c0");
        CITY_CODES.put("杭州", "a383c0");
        CITY_CODES.put("宁波", "a388c0");
        CITY_CODES.put("温州", "a391c0");
        SALARY_OPTIONS.put("不限", "");
        SALARY_OPTIONS.put("3千以下", "0_3000");
        SALARY_OPTIONS.put("3千-5千", "3000_5000");
        SALARY_OPTIONS.put("5千-1万", "5000_10000");
        SALARY_OPTIONS.put("1万-2万", "10000_20000");
        SALARY_OPTIONS.put("2万-3万", "20000_30000");
        SALARY_OPTIONS.put("3万-4万", "30000_40000");
        SALARY_OPTIONS.put("4万-5万", "40000_50000");
        SALARY_OPTIONS.put("5万以上", "50000_1");
    }

    public YupaoConfigEntity getFirstConfig() {
        QueryWrapper<YupaoConfigEntity> wrapper = new QueryWrapper<>();
        wrapper.last("LIMIT 1");
        return yupaoConfigMapper.selectOne(wrapper);
    }

    public YupaoConfig loadYupaoConfig() {
        YupaoConfigEntity entity = getFirstConfig();
        YupaoConfig config = new YupaoConfig();
        if (entity == null) {
            log.warn("yupao_config 表为空，使用默认空配置");
            config.setKeywords(new ArrayList<>());
            config.setCity("全国");
            config.setCityCode("a1c0");
            return config;
        }
        config.setKeywords(parseListString(entity.getKeywords()));
        String city = entity.getCity() == null ? "" : entity.getCity().trim();
        if (city.isEmpty() || "不限".equals(city)) city = "全国";
        config.setCity(city);
        String code = CITY_CODES.get(city);
        if (code == null) {
            log.warn("鱼泡配置中的城市 {} 未在 CITY_CODES 中找到，回退为全国", city);
            code = "a1c0";
        }
        config.setCityCode(code);
        config.setSalary(entity.getSalary() == null ? "" : entity.getSalary().trim());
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

    public YupaoConfigEntity updateConfig(YupaoConfigEntity config) {
        if (config == null) return null;
        if (config.getId() != null) {
            yupaoConfigMapper.updateById(config);
            return yupaoConfigMapper.selectById(config.getId());
        }
        return saveOrUpdateFirstSelective(config);
    }

    public YupaoConfigEntity saveOrUpdateFirstSelective(YupaoConfigEntity incoming) {
        YupaoConfigEntity first = getFirstConfig();
        LocalDateTime now = LocalDateTime.now();
        if (first == null) {
            YupaoConfigEntity toInsert = new YupaoConfigEntity();
            toInsert.setKeywords(incoming.getKeywords());
            toInsert.setCity(incoming.getCity());
            toInsert.setSalary(incoming.getSalary());
            toInsert.setCreatedAt(now);
            toInsert.setUpdatedAt(now);
            yupaoConfigMapper.insert(toInsert);
            return getFirstConfig();
        }
        YupaoConfigEntity toUpdate = new YupaoConfigEntity();
        toUpdate.setId(first.getId());
        if (incoming.getKeywords() != null) toUpdate.setKeywords(incoming.getKeywords());
        if (incoming.getCity() != null) toUpdate.setCity(incoming.getCity());
        if (incoming.getSalary() != null) toUpdate.setSalary(incoming.getSalary());
        toUpdate.setCreatedAt(first.getCreatedAt());
        toUpdate.setUpdatedAt(now);
        yupaoConfigMapper.updateById(toUpdate);
        return yupaoConfigMapper.selectById(first.getId());
    }

    public Map<String, String> getCityOptions() {
        return new LinkedHashMap<>(CITY_CODES);
    }

    public Map<String, String> getSalaryOptions() {
        return new LinkedHashMap<>(SALARY_OPTIONS);
    }

    // ==================== 数据表初始化与数据操作 ====================

    @PostConstruct
    public void ensureYupaoDataTableExists() {
        String createDataSql = "CREATE TABLE IF NOT EXISTS yupao_data (" +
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
        String createConfigSql = "CREATE TABLE IF NOT EXISTS yupao_config (" +
                " id INTEGER PRIMARY KEY AUTOINCREMENT," +
                " keywords TEXT," +
                " city VARCHAR(64) DEFAULT '全国'," +
                " salary VARCHAR(64)," +
                " created_at DATETIME," +
                " updated_at DATETIME" +
                ")";
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute(createDataSql);
            stmt.execute(createConfigSql);
            try { stmt.execute("ALTER TABLE yupao_config ADD COLUMN salary VARCHAR(64)"); } catch (Exception ignored) {}
            log.info("确保 yupao_data / yupao_config 表已存在");
        } catch (Exception e) {
            log.warn("创建 yupao 表失败: {}", e.getMessage());
        }
    }

    public boolean existsByJobId(String jobId) {
        if (jobId == null || jobId.trim().isEmpty()) return false;
        QueryWrapper<YupaoJobDataEntity> w = new QueryWrapper<>();
        w.eq("job_id", jobId).last("LIMIT 1");
        return yupaoJobDataMapper.selectCount(w) != null && yupaoJobDataMapper.selectCount(w) > 0;
    }

    public boolean existsByTitleAndCompany(String jobTitle, String companyName) {
        if (jobTitle == null || companyName == null) return false;
        QueryWrapper<YupaoJobDataEntity> w = new QueryWrapper<>();
        w.eq("job_title", jobTitle).eq("company_name", companyName).last("LIMIT 1");
        Long c = yupaoJobDataMapper.selectCount(w);
        return c != null && c > 0;
    }

    public void insertJob(YupaoJobDataEntity entity) {
        if (entity == null) return;
        LocalDateTime now = LocalDateTime.now();
        entity.setCreateTime(now);
        entity.setUpdateTime(now);
        if (entity.getDeliveryStatus() == null) entity.setDeliveryStatus("未投递");
        yupaoJobDataMapper.insert(entity);
    }

    public void markDeliveredByJobId(String jobId) {
        if (jobId == null || jobId.trim().isEmpty()) return;
        YupaoJobDataEntity upd = new YupaoJobDataEntity();
        upd.setDeliveryStatus("已投递");
        upd.setUpdateTime(LocalDateTime.now());
        com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<YupaoJobDataEntity> uw =
                new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<>();
        uw.eq("job_id", jobId);
        yupaoJobDataMapper.update(upd, uw);
    }

    public void markFilteredByJobId(String jobId) {
        if (jobId == null || jobId.trim().isEmpty()) return;
        YupaoJobDataEntity upd = new YupaoJobDataEntity();
        upd.setDeliveryStatus("已过滤");
        upd.setUpdateTime(LocalDateTime.now());
        com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<YupaoJobDataEntity> uw =
                new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<>();
        uw.eq("job_id", jobId);
        yupaoJobDataMapper.update(upd, uw);
    }

    public String getDeliveryStatusByJobId(String jobId) {
        if (jobId == null || jobId.trim().isEmpty()) return null;
        QueryWrapper<YupaoJobDataEntity> w = new QueryWrapper<>();
        w.eq("job_id", jobId).last("LIMIT 1");
        YupaoJobDataEntity e = yupaoJobDataMapper.selectOne(w);
        return e == null ? null : e.getDeliveryStatus();
    }

    public Map<String, Object> getStats() {
        Map<String, Object> stats = new java.util.HashMap<>();
        Long total = yupaoJobDataMapper.selectCount(new QueryWrapper<>());
        Long delivered = yupaoJobDataMapper.selectCount(new QueryWrapper<YupaoJobDataEntity>().eq("delivery_status", "已投递"));
        Long pending = yupaoJobDataMapper.selectCount(new QueryWrapper<YupaoJobDataEntity>().eq("delivery_status", "未投递"));
        Long filtered = yupaoJobDataMapper.selectCount(new QueryWrapper<YupaoJobDataEntity>().eq("delivery_status", "已过滤"));
        stats.put("totalCount", total == null ? 0 : total);
        stats.put("deliveredCount", delivered == null ? 0 : delivered);
        stats.put("pendingCount", pending == null ? 0 : pending);
        stats.put("filteredCount", filtered == null ? 0 : filtered);
        return stats;
    }

    public List<YupaoJobDataEntity> getJobList(int page, int pageSize) {
        QueryWrapper<YupaoJobDataEntity> w = new QueryWrapper<>();
        w.orderByDesc("create_time");
        int offset = Math.max(0, (page - 1) * pageSize);
        w.last("LIMIT " + pageSize + " OFFSET " + offset);
        return yupaoJobDataMapper.selectList(w);
    }
}
