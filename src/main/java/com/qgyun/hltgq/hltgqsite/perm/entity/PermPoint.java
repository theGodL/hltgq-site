package com.qgyun.hltgq.hltgqsite.perm.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 按钮权限点定义（t_auto_hltgq_perm_point，site 侧只读；定义维护在 hltgq-system 权限管理页）。
 */
@Data
@TableName("\"qixiao-apaas\".\"t_auto_hltgq_perm_point\"")
public class PermPoint {

    @TableId(value = "\"id\"", type = IdType.ASSIGN_UUID)
    private String id;

    @TableField("\"corp_code\"")
    private String corpCode;

    /** 权限点编码（模块:动作，如 rain:adjust） */
    @TableField("\"point_code\"")
    private String pointCode;

    /** 权限点名称 */
    @TableField("\"name\"")
    private String name;

    /** 所属页面 URL */
    @TableField("\"page_url\"")
    private String pageUrl;

    @TableField("\"remark\"")
    private String remark;

    /** 是否启用：1=启用 0=停用 */
    @TableField("\"enabled\"")
    private Integer enabled;

    @TableField("\"sort_no\"")
    private Integer sortNo;

    @TableField("\"created_at\"")
    private LocalDateTime createdAt;

    @TableField("\"created_by\"")
    private String createdBy;

    @TableField("\"updated_at\"")
    private LocalDateTime updatedAt;

    @TableField("\"updated_by\"")
    private String updatedBy;
}
