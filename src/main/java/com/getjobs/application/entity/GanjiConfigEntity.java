package com.getjobs.application.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("ganji_config")
public class GanjiConfigEntity {
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 搜索关键词（逗号或括号列表） */
    private String keywords;

    /** 城市（中文名，如 郑州 / 全国） */
    private String city;

    /** 薪资筛选值（58 的 pve_5354_{salary}，如 5000_7999），空=不限 */
    private String salary;

    /** 学历筛选值（58 的 pve_5356_{edu}，如 6=本科），空=不限 */
    private String edu;

    /** 经验筛选值（58 的 pve_5357_{exp}，如 5=1-2年），空=不限 */
    private String exp;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
