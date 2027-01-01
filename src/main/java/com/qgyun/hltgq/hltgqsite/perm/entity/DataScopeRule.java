package com.qgyun.hltgq.hltgqsite.perm.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 部门 / 角色数据范围规则（t_auto_hltgq_data_scope_rule，site 侧只读；维护在 hltgq-system 权限管理页）。
 */
@Data
@TableName("\"qixiao-apaas\".\"t_auto_hltgq_data_scope_rule\"")
public class DataScopeRule {

    @TableId(value = "\"id\"", type = IdType.ASSIGN_UUID)
    private String id;

    @TableField("\"corp_code\"")
    private String corpCode;

    /** 主体类型：ORG=部门 / ROLE=角色 */
    @TableField("\"subject_type\"")
    private String subjectType;

    /** 部门 / 角色 id（展示冗余） */
    @TableField("\"subject_id\"")
    private String subjectId;

    /** 部门编码 / 角色编码（匹配键） */
    @TableField("\"subject_code\"")
    private String subjectCode;

    /** 数据范围：all / mth / hlt / custom（custom 时 config_json 存站点集合） */
    @TableField("\"scope_code\"")
    private String scopeCode;

    /** 自定义配置（scope_code=custom 时：{"stationIds":["档案主键",...]}） */
    @TableField("\"config_json\"")
    private String configJson;

    /** 是否启用：1=启用 0=停用 */
    @TableField("\"enabled\"")
    private Integer enabled;

    @TableField("\"remark\"")
    private String remark;

    @TableField("\"created_at\"")
    private LocalDateTime createdAt;

    @TableField("\"created_by\"")
    private String createdBy;

    @TableField("\"updated_at\"")
    private LocalDateTime updatedAt;

    @TableField("\"updated_by\"")
    private String updatedBy;
}
