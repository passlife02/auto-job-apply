package com.getjobs.worker.yupao;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 鱼泡直聘任务配置 */
@Data
public class YupaoConfig {
    private List<String> keywords = new ArrayList<>();
    private String city = "全国";
    private String cityCode = "a1c0";
    /** 薪资筛选值（s_ 路径段，如 5000_10000），空=不限 */
    private String salary = "";
}
