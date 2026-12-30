package com.getjobs.application.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.getjobs.application.entity.YjsConfigEntity;
import com.getjobs.application.entity.YjsJobDataEntity;
import com.getjobs.application.mapper.YjsConfigMapper;
import com.getjobs.application.mapper.YjsJobDataMapper;
import com.getjobs.worker.yjs.YjsConfig;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** 应届生求职网（yjs）平台数据服务（配置/岗位数据） */
@Service
@Slf4j
@RequiredArgsConstructor
public class YjsService {
    private final YjsConfigMapper yjsConfigMapper;
    private final YjsJobDataMapper yjsJobDataMapper;
    private final DataSource dataSource;

    /** 城市 → 应届生 jobarea 编码 */
    public static final Map<String, String> CITY_CODES = new LinkedHashMap<>();
    /** 学历要求：显示名 → degree 编码 */
    public static final Map<String, String> DEGREE_OPTIONS = new LinkedHashMap<>();
    /** 职位类型：显示名 → jobterm 编码 */
    public static final Map<String, String> JOBTERM_OPTIONS = new LinkedHashMap<>();
    /** 工作年限：显示名 → workYear 编码 */
    public static final Map<String, String> WORK_YEAR_OPTIONS = new LinkedHashMap<>();
    /** 薪资范围：显示名 → saltype 编码 */
    public static final Map<String, String> SALARY_OPTIONS = new LinkedHashMap<>();
    /** 公司性质：显示名 → cotype 编码 */
    public static final Map<String, String> COTYPE_OPTIONS = new LinkedHashMap<>();
    /** 公司规模：显示名 → cosize 编码 */
    public static final Map<String, String> COSIZE_OPTIONS = new LinkedHashMap<>();

    private static final String CITY_DATA = "全国:000000,北京:010000,上海:020000,广州:030200,深圳:040000,武汉:180200,西安:200200,杭州:080200,南京:070200,成都:090200,重庆:060000,东莞:030800,大连:230300,沈阳:230200,苏州:070300,昆明:250200,长沙:190200,合肥:150200,宁波:080300,郑州:170200,天津:050000,青岛:120300,济南:120200,哈尔滨:220200,长春:240200,福州:110200,阿坝:092200,阿克苏:310600,阿拉尔:310900,阿拉善盟:281500,阿勒泰:311300,阿里:300800,安康:201000,安庆:150400,鞍山:230400,安顺:260500,安阳:170900,白城:241000,百色:141100,白沙:101800,白山:240900,白银:270800,保定:160400,宝鸡:200400,保山:251200,保亭:101700,包头:280400,巴彦淖尔:280900,巴音郭楞:311800,巴中:092000,北海:140500,北屯:312100,蚌埠:150600,本溪:231000,毕节:260700,滨州:121500,博尔塔拉:311900,亳州:151800,沧州:160800,常德:190700,昌都:300600,昌吉:311200,昌江:101900,常熟:070700,长治:210600,常州:070500,朝阳:231400,潮州:032000,承德:161000,澄迈:101300,郴州:190900,赤峰:280300,池州:151500,崇左:141400,楚雄:251700,滁州:150900,大理:250500,丹东:230800,儋州:100800,大庆:220500,大同:210400,大兴安岭:221400,达州:091700,德宏:251600,邓州:172000,德阳:090600,德州:121300,定安:101100,定西:271100,迪庆:252000,东方:100900,东营:121000,恩施:181800,鄂尔多斯:280800,鄂州:181000,防城港:140800,佛山:030600,抚顺:230600,阜新:231500,阜阳:150700,抚州:131100,甘南:271500,赣州:130800,甘孜:092100,广安:091300,广元:091600,贵港:141000,桂林:140300,贵阳:260200,果洛:320800,固原:290600,海北:320500,海东:320300,海口:100200,海南州:320700,海宁:081600,海西:320400,哈密:310700,邯郸:160700,汉中:200900,鹤壁:171700,河池:141200,鹤岗:221000,黑河:221200,衡水:161200,衡阳:190500,和田:311600,河源:032100,菏泽:121400,贺州:141500,红河州:251000,淮安:071900,淮北:151700,怀化:191100,淮南:151100,黄冈:181100,黄南:320600,黄山:151000,黄石:180400,呼和浩特:280200,惠州:030300,葫芦岛:230900,呼伦贝尔:281100,胡杨河:312400,湖州:080900,佳木斯:220800,吉安:130900,江门:031500,焦作:170500,嘉兴:080700,嘉峪关:270400,揭阳:032200,吉林:240300,金昌:270300,晋城:210700,景德镇:130400,荆门:180800,荆州:180700,金华:080600,济宁:120900,晋中:211000,锦州:230700,九江:130300,酒泉:270500,鸡西:220900,济源:171900,开封:170400,开平:032700,喀什地区:310400,可克达拉:312300,克拉玛依:310300,克孜勒苏柯尔克孜:311700,昆山:070600,昆玉:312000,来宾:141300,廊坊:160300,兰州:270200,乐山:090400,拉萨:300200,凉山:092300,连云港:071200,聊城:121700,辽阳:231100,辽源:240400,丽江:250600,临沧:251800,临汾:210500,临高:101400,陵水:102100,临夏:271400,临沂:120800,林芝:300400,丽水:081000,六盘水:260400,柳州:140400,陇南:271200,龙岩:111000,娄底:191200,六安:151200,漯河:171500,洛阳:170300,泸州:090500,吕梁:211200,马鞍山:150500,茂名:032300,眉山:091200,梅州:032600,绵阳:090300,牡丹江:220700,南昌:130200,南充:091100,南宁:140200,南平:110800,南通:070900,南阳:170600,那曲:300700,内江:090900,宁德:110900,怒江:251900,盘锦:231300,攀枝花:091000,平顶山:171000,平凉:271000,萍乡:130500,普洱:251100,莆田:110600,濮阳:171600,黔东南:260900,潜江:181500,黔南:261000,黔西南:260800,庆阳:271300,清远:031900,秦皇岛:160600,钦州:140900,琼海:100600,琼中:101600,齐齐哈尔:220600,七台河:221300,泉州:110400,曲靖:250300,衢州:081200,日喀则:300300,日照:121200,三门峡:171800,三明:110700,三沙:101500,三亚:100300,商洛:201100,商丘:171300,上饶:131200,山南:300500,汕头:030400,汕尾:032400,韶关:031400,绍兴:080500,邵阳:191000,神农架:181700,石河子:310800,石家庄:160200,十堰:180600,石嘴山:290500,双河:312500,双鸭山:221100,朔州:210900,四平:240600,松原:240700,绥化:220400,遂宁:091500,随州:181200,宿迁:072000,宿州:151600,塔城:311500,泰安:121100,太仓:071600,太原:210200,泰州:071800,台州:080800,唐山:160500,天门:181600,天水:270600,铁岭:231200,铁门关:312200,铜川:200500,通化:240500,通辽:280700,铜陵:150800,铜仁:260600,吐鲁番:311400,图木舒克:311100,屯昌:101200,万宁:100700,潍坊:120500,威海:120600,渭南:200700,文昌:100500,文山:251400,温州:080400,乌海:281000,芜湖:150300,五家渠:311000,乌兰察布:281200,乌鲁木齐:310200,武威:270700,无锡:070400,五指山:101000,吴忠:290300,梧州:140700,厦门:110300,湘潭:190400,湘西:191500,襄阳:180500,咸宁:181300,仙桃:181400,咸阳:200300,孝感:180900,西昌:091900,锡林郭勒盟:281400,兴安盟:281300,邢台:161100,西宁:320200,新乡:170700,新星:312600,信阳:171200,新余:130600,忻州:211100,雄安新区:160100,西双版纳:251500,宣城:151400,许昌:171100,徐州:071100,雅安:091800,延安:200600,延边:241100,盐城:071300,阳江:032800,杨凌:201200,洋浦经济开发区:100400,阳泉:210800,扬州:070800,延吉:240800,燕郊开发区:161300,烟台:120400,宜宾:090700,宜昌:180300,伊春:220300,宜春:131000,伊犁:310500,银川:290200,营口:230500,鹰潭:130700,义乌:081400,益阳:190800,永州:191300,乐东:102000,岳阳:190600,玉林:140600,榆林:200800,运城:210300,云浮:032900,玉树:320900,玉溪:250400,枣庄:121600,张家港:071400,张家界:191400,张家口:160900,张掖:270900,漳州:110500,湛江:031700,肇庆:031800,昭通:251300,镇江:071000,中山:030700,中卫:290400,周口:170800,舟山:081100,珠海:030500,驻马店:171400,株洲:190300,淄博:120700,自贡:090800,资阳:091400,遵义:260300,全国:000000,广东省:030000,江苏省:070000,浙江省:080000,四川省:090000,海南省:100000,福建省:110000,山东省:120000,江西省:130000,广西:140000,安徽省:150000,河北省:160000,河南省:170000,湖北省:180000,湖南省:190000,陕西省:200000,山西省:210000,黑龙江省:220000,辽宁省:230000,吉林省:240000,云南省:250000,贵州省:260000,甘肃省:270000,内蒙古:280000,宁夏:290000,西藏:300000,新疆:310000,青海省:320000,香港:330000,澳门:340000,台湾:350000,国外:360000";

    static {
        for (String kv : CITY_DATA.split(",")) {
            int i = kv.indexOf(':');
            if (i > 0) {
                CITY_CODES.put(kv.substring(0, i), kv.substring(i + 1));
            }
        }
        DEGREE_OPTIONS.put("全部", "");
        DEGREE_OPTIONS.put("大专", "03");
        DEGREE_OPTIONS.put("本科", "04");
        DEGREE_OPTIONS.put("硕士", "05");
        DEGREE_OPTIONS.put("博士", "06");
        JOBTERM_OPTIONS.put("全部", "");
        JOBTERM_OPTIONS.put("全职", "01");
        JOBTERM_OPTIONS.put("兼职", "02");
        JOBTERM_OPTIONS.put("实习", "03");
        WORK_YEAR_OPTIONS.put("全部", "");
        WORK_YEAR_OPTIONS.put("在校生/应届生", "01");
        WORK_YEAR_OPTIONS.put("1年", "08");
        WORK_YEAR_OPTIONS.put("无需经验", "06");
        SALARY_OPTIONS.put("全部", "");
        SALARY_OPTIONS.put("2千以下", "01");
        SALARY_OPTIONS.put("2-3千", "02");
        SALARY_OPTIONS.put("3-5千", "03");
        SALARY_OPTIONS.put("5-6千", "04");
        SALARY_OPTIONS.put("6-8千", "05");
        SALARY_OPTIONS.put("0.8-1万", "06");
        SALARY_OPTIONS.put("1-1.5万", "07");
        SALARY_OPTIONS.put("1.5-2万", "08");
        SALARY_OPTIONS.put("2万以上", "09");
        COTYPE_OPTIONS.put("全部", "");
        COTYPE_OPTIONS.put("外资（欧美）", "01");
        COTYPE_OPTIONS.put("外资（非欧美）", "02");
        COTYPE_OPTIONS.put("合资", "03");
        COTYPE_OPTIONS.put("国企", "04");
        COTYPE_OPTIONS.put("民营", "05");
        COTYPE_OPTIONS.put("外企代表处", "06");
        COTYPE_OPTIONS.put("政府机关", "07");
        COTYPE_OPTIONS.put("事业单位", "08");
        COTYPE_OPTIONS.put("非营利组织", "09");
        COTYPE_OPTIONS.put("已上市", "10");
        COTYPE_OPTIONS.put("创业公司", "11");
        COSIZE_OPTIONS.put("全部", "");
        COSIZE_OPTIONS.put("少于50人", "01");
        COSIZE_OPTIONS.put("50-150人", "02");
        COSIZE_OPTIONS.put("150-500人", "03");
        COSIZE_OPTIONS.put("500-1000人", "04");
        COSIZE_OPTIONS.put("1000-5000人", "05");
        COSIZE_OPTIONS.put("5000-10000人", "06");
        COSIZE_OPTIONS.put("10000人以上", "07");
    }

    public Map<String, String> getCityOptions() { return CITY_CODES; }
    public Map<String, String> getDegreeOptions() { return DEGREE_OPTIONS; }
    public Map<String, String> getJobtermOptions() { return JOBTERM_OPTIONS; }
    public Map<String, String> getWorkYearOptions() { return WORK_YEAR_OPTIONS; }
    public Map<String, String> getSalaryOptions() { return SALARY_OPTIONS; }
    public Map<String, String> getCotypeOptions() { return COTYPE_OPTIONS; }
    public Map<String, String> getCosizeOptions() { return COSIZE_OPTIONS; }

    /** 根据编码反查显示名（例如 04 → 本科），找不到返回空串 */
    public static String labelFor(Map<String, String> options, String code) {
        if (code == null || code.trim().isEmpty()) return "";
        String c = code.trim();
        for (Map.Entry<String, String> e : options.entrySet()) {
            if (c.equals(e.getValue())) return e.getKey();
        }
        return "";
    }

    public YjsConfigEntity getFirstConfig() {
        QueryWrapper<YjsConfigEntity> wrapper = new QueryWrapper<>();
        wrapper.last("LIMIT 1");
        return yjsConfigMapper.selectOne(wrapper);
    }

    public YjsConfig loadYjsConfig() {
        YjsConfigEntity entity = getFirstConfig();
        YjsConfig config = new YjsConfig();
        if (entity == null) {
            log.warn("yjs_config 表为空，使用默认空配置");
            config.setKeywords(new ArrayList<>());
            return config;
        }
        config.setKeywords(parseListString(entity.getKeywords()));
        String city = entity.getCity() == null ? "" : entity.getCity().trim();
        config.setCity(city.isEmpty() ? "全国" : city);
        config.setDegree(entity.getDegree() == null ? "" : entity.getDegree().trim());
        config.setJobterm(entity.getJobterm() == null ? "" : entity.getJobterm().trim());
        config.setWorkYear(entity.getWorkYear() == null ? "" : entity.getWorkYear().trim());
        config.setSalary(entity.getSalary() == null ? "" : entity.getSalary().trim());
        config.setCotype(entity.getCotype() == null ? "" : entity.getCotype().trim());
        config.setCosize(entity.getCosize() == null ? "" : entity.getCosize().trim());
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

    public YjsConfigEntity updateConfig(YjsConfigEntity config) {
        if (config == null) return null;
        if (config.getId() != null) {
            yjsConfigMapper.updateById(config);
            return yjsConfigMapper.selectById(config.getId());
        }
        return saveOrUpdateFirstSelective(config);
    }

    public YjsConfigEntity saveOrUpdateFirstSelective(YjsConfigEntity incoming) {
        YjsConfigEntity first = getFirstConfig();
        LocalDateTime now = LocalDateTime.now();
        if (first == null) {
            YjsConfigEntity toInsert = new YjsConfigEntity();
            toInsert.setKeywords(incoming.getKeywords());
            toInsert.setCity(incoming.getCity());
            toInsert.setDegree(incoming.getDegree());
            toInsert.setJobterm(incoming.getJobterm());
            toInsert.setWorkYear(incoming.getWorkYear());
            toInsert.setSalary(incoming.getSalary());
            toInsert.setCotype(incoming.getCotype());
            toInsert.setCosize(incoming.getCosize());
            toInsert.setCreatedAt(now);
            toInsert.setUpdatedAt(now);
            yjsConfigMapper.insert(toInsert);
            return getFirstConfig();
        }
        YjsConfigEntity toUpdate = new YjsConfigEntity();
        toUpdate.setId(first.getId());
        if (incoming.getKeywords() != null) toUpdate.setKeywords(incoming.getKeywords());
        if (incoming.getCity() != null) toUpdate.setCity(incoming.getCity());
        if (incoming.getDegree() != null) toUpdate.setDegree(incoming.getDegree());
        if (incoming.getJobterm() != null) toUpdate.setJobterm(incoming.getJobterm());
        if (incoming.getWorkYear() != null) toUpdate.setWorkYear(incoming.getWorkYear());
        if (incoming.getSalary() != null) toUpdate.setSalary(incoming.getSalary());
        if (incoming.getCotype() != null) toUpdate.setCotype(incoming.getCotype());
        if (incoming.getCosize() != null) toUpdate.setCosize(incoming.getCosize());
        toUpdate.setCreatedAt(first.getCreatedAt());
        toUpdate.setUpdatedAt(now);
        yjsConfigMapper.updateById(toUpdate);
        return yjsConfigMapper.selectById(first.getId());
    }

    @PostConstruct
    public void ensureYjsDataTableExists() {
        String createDataSql = "CREATE TABLE IF NOT EXISTS yjs_data (" +
                " id INTEGER PRIMARY KEY AUTOINCREMENT," +
                " job_id VARCHAR(64)," +
                " job_title VARCHAR(200)," +
                " job_link VARCHAR(500)," +
                " salary VARCHAR(100)," +
                " company_name VARCHAR(200)," +
                " delivery_status VARCHAR(20) DEFAULT '未投递'," +
                " create_time DATETIME," +
                " update_time DATETIME" +
                ")";
        String createConfigSql = "CREATE TABLE IF NOT EXISTS yjs_config (" +
                " id INTEGER PRIMARY KEY AUTOINCREMENT," +
                " keywords TEXT," +
                " city VARCHAR(200)," +
                " degree VARCHAR(20)," +
                " jobterm VARCHAR(20)," +
                " work_year VARCHAR(20)," +
                " salary VARCHAR(20)," +
                " cotype VARCHAR(20)," +
                " cosize VARCHAR(20)," +
                " created_at DATETIME," +
                " updated_at DATETIME" +
                ")";
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute(createDataSql);
            stmt.execute(createConfigSql);
            for (String alter : new String[]{
                    "ALTER TABLE yjs_config ADD COLUMN city VARCHAR(200)",
                    "ALTER TABLE yjs_config ADD COLUMN degree VARCHAR(20)",
                    "ALTER TABLE yjs_config ADD COLUMN jobterm VARCHAR(20)",
                    "ALTER TABLE yjs_config ADD COLUMN work_year VARCHAR(20)",
                    "ALTER TABLE yjs_config ADD COLUMN salary VARCHAR(20)",
                    "ALTER TABLE yjs_config ADD COLUMN cotype VARCHAR(20)",
                    "ALTER TABLE yjs_config ADD COLUMN cosize VARCHAR(20)"}) {
                try { stmt.execute(alter); } catch (Exception ignored) {}
            }
            log.info("确保 yjs_data / yjs_config 表已存在");
        } catch (Exception e) {
            log.warn("创建 yjs 表失败: {}", e.getMessage());
        }
    }

    public boolean existsByJobId(String jobId) {
        if (jobId == null || jobId.trim().isEmpty()) return false;
        QueryWrapper<YjsJobDataEntity> w = new QueryWrapper<>();
        w.eq("job_id", jobId).last("LIMIT 1");
        Long c = yjsJobDataMapper.selectCount(w);
        return c != null && c > 0;
    }

    public void insertJob(YjsJobDataEntity entity) {
        if (entity == null) return;
        LocalDateTime now = LocalDateTime.now();
        entity.setCreateTime(now);
        entity.setUpdateTime(now);
        if (entity.getDeliveryStatus() == null) entity.setDeliveryStatus("未投递");
        yjsJobDataMapper.insert(entity);
    }

    public void markDeliveredByJobId(String jobId) {
        if (jobId == null || jobId.trim().isEmpty()) return;
        YjsJobDataEntity upd = new YjsJobDataEntity();
        upd.setDeliveryStatus("已投递");
        upd.setUpdateTime(LocalDateTime.now());
        UpdateWrapper<YjsJobDataEntity> uw = new UpdateWrapper<>();
        uw.eq("job_id", jobId);
        yjsJobDataMapper.update(upd, uw);
    }

    public void markFilteredByJobId(String jobId) {
        if (jobId == null || jobId.trim().isEmpty()) return;
        YjsJobDataEntity upd = new YjsJobDataEntity();
        upd.setDeliveryStatus("已过滤");
        upd.setUpdateTime(LocalDateTime.now());
        UpdateWrapper<YjsJobDataEntity> uw = new UpdateWrapper<>();
        uw.eq("job_id", jobId);
        yjsJobDataMapper.update(upd, uw);
    }

    public String getDeliveryStatusByJobId(String jobId) {
        if (jobId == null || jobId.trim().isEmpty()) return null;
        QueryWrapper<YjsJobDataEntity> w = new QueryWrapper<>();
        w.eq("job_id", jobId).last("LIMIT 1");
        YjsJobDataEntity e = yjsJobDataMapper.selectOne(w);
        return e == null ? null : e.getDeliveryStatus();
    }

    /** 今日已投递数量（用于应届生每日投递上限判定） */
    public int countDeliveredToday() {
        try {
            QueryWrapper<YjsJobDataEntity> w = new QueryWrapper<>();
            w.eq("delivery_status", "已投递");
            w.apply("substr(update_time, 1, 10) = {0}", java.time.LocalDate.now().toString());
            Long c = yjsJobDataMapper.selectCount(w);
            return c == null ? 0 : c.intValue();
        } catch (Exception e) {
            return 0;
        }
    }

    public Map<String, Object> getStats() {
        Map<String, Object> stats = new HashMap<>();
        Long total = yjsJobDataMapper.selectCount(new QueryWrapper<>());
        Long delivered = yjsJobDataMapper.selectCount(new QueryWrapper<YjsJobDataEntity>().eq("delivery_status", "已投递"));
        Long pending = yjsJobDataMapper.selectCount(new QueryWrapper<YjsJobDataEntity>().eq("delivery_status", "未投递"));
        Long filtered = yjsJobDataMapper.selectCount(new QueryWrapper<YjsJobDataEntity>().eq("delivery_status", "已过滤"));
        stats.put("totalCount", total == null ? 0 : total);
        stats.put("deliveredCount", delivered == null ? 0 : delivered);
        stats.put("pendingCount", pending == null ? 0 : pending);
        stats.put("filteredCount", filtered == null ? 0 : filtered);
        return stats;
    }

    public List<YjsJobDataEntity> getJobList(int page, int pageSize) {
        QueryWrapper<YjsJobDataEntity> w = new QueryWrapper<>();
        w.orderByDesc("create_time");
        int offset = Math.max(0, (page - 1) * pageSize);
        w.last("LIMIT " + pageSize + " OFFSET " + offset);
        return yjsJobDataMapper.selectList(w);
    }
}
