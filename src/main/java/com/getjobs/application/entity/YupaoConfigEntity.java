package com.getjobs.application.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("yupao_config")
public class YupaoConfigEntity {
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 搜索关键词（逗号或括号列表） */
    private String keywords;

    /** 城市（中文名，如 郑州 / 全国） */
    private String city;

    /** 薪资筛选值（鱼泡 filterConfig 的 value，如 5000_10000），空=不限 */
    private String salary;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
