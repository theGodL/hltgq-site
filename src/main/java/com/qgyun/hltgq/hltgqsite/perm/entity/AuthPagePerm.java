package com.qgyun.hltgq.hltgqsite.perm.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 平台页面权限（t_apaas_auth_page，site 侧只读）。
 */
@Data
@TableName("\"qixiao-apaas\".\"t_apaas_auth_page\"")
public class AuthPagePerm {

    @TableId("\"id\"")
    private String id;

    @TableField("\"corp_code\"")
    private String corpCode;

    /** 页面 / 菜单 id */
    @TableField("\"page_id\"")
    private String pageId;

    @TableField("\"app_id\"")
    private String appId;

    @TableField("\"role_id\"")
    private String roleId;

    /** 权限 JSON（allow / comps） */
    @TableField("\"config_json\"")
    private String configJson;

    @TableField("\"created_at\"")
    private LocalDateTime createdAt;

    @TableField("\"updated_at\"")
    private LocalDateTime updatedAt;

    @TableField("\"updated_by\"")
    private String updatedBy;
}
