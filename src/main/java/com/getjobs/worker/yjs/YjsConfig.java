package com.getjobs.worker.yjs;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 应届生求职网任务配置 */
@Data
public class YjsConfig {
    private List<String> keywords = new ArrayList<>();
    /** 城市名（见 YjsService.CITY_CODES） */
    private String city = "";
    /** 学历要求代码：03 大专 / 04 本科 / 05 硕士 / 06 博士 */
    private String degree = "";
    /** 职位类型代码：01 全职 / 02 兼职 / 03 实习 */
    private String jobterm = "";
    /** 工作年限代码：01 在校生/应届生 / 06 无需经验 / 08 1年 */
    private String workYear = "";
    /** 薪资范围代码：01~09 */
    private String salary = "";
    /** 公司性质代码：01~11 */
    private String cotype = "";
    /** 公司规模代码：01~07 */
    private String cosize = "";
}
