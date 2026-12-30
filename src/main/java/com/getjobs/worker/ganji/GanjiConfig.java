package com.getjobs.worker.ganji;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 赶集招聘任务配置 */
@Data
public class GanjiConfig {
    private List<String> keywords = new ArrayList<>();
    private String city = "全国";
    private String cityCode = "a1c0";
    /** 58 薪资筛选值（pve_5354_ 后段，如 5000_7999），空=不限 */
    private String salary = "";
    /** 58 学历筛选值（pve_5356_ 后段，如 6=本科），空=不限 */
    private String edu = "";
    /** 58 经验筛选值（pve_5357_ 后段，如 5=1-2年），空=不限 */
    private String exp = "";
}
