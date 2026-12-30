package com.getjobs.application.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 应届生求职网（yjs）配置 */
@Data
@TableName("yjs_config")
public class YjsConfigEntity {
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 搜索关键词（逗号或括号列表） */
    private String keywords;

    /** 城市（中文名） */
    private String city;

    /** 学历要求代码 */
    private String degree;

    /** 职位类型代码 */
    private String jobterm;

    /** 工作年限代码 */
    private String workYear;

    /** 薪资范围代码 */
    private String salary;

    /** 公司性质代码 */
    private String cotype;

    /** 公司规模代码 */
    private String cosize;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
