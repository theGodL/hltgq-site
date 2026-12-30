package com.qgyun.hltgq.hltgqsite.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 当前登录人归属查询（只读）：部门编码 / 角色编码。
 * <p>供数据范围判定（如麻塘湖部门/角色）使用；口径与 h5 消息规则同一套平台关系表：
 * 部门 = t_apaas_uc_user_org_rel.biz_id(用户) → t_apaas_uc_org.code；
 * 角色 = t_apaas_auth_role_assign_rel(field_id=USER, rel_id=用户) → t_apaas_auth_role.code，
 * 并剔除 BLACK_LIST 排除的关联。
 */
@Mapper
public interface UserScopeMapper {

    /** 当前登录人所属部门编码集合（corp_code 限定 hltgq） */
    @Select("SELECT DISTINCT o.code " +
            "FROM \"qixiao-apaas\".\"t_apaas_uc_user_org_rel\" rel " +
            "JOIN \"qixiao-apaas\".\"t_apaas_uc_org\" o ON rel.rel_id = o.id AND o.corp_code = 'hltgq' " +
            "WHERE rel.corp_code = 'hltgq' AND rel.biz_id = #{userId}")
    List<String> selectDeptCodesByUserId(@Param("userId") String userId);

    /** 当前登录人角色编码集合（仅直接指派 USER，剔除 BLACK_LIST 排除关系） */
    @Select("SELECT DISTINCT r.code " +
            "FROM \"qixiao-apaas\".\"t_apaas_auth_role_assign_rel\" rel " +
            "JOIN \"qixiao-apaas\".\"t_apaas_auth_role\" r ON rel.biz_id = r.id AND r.corp_code = 'hltgq' " +
            "WHERE rel.corp_code = 'hltgq' AND rel.field_id = 'USER' AND rel.rel_id = #{userId} " +
            "AND NOT EXISTS (" +
            "  SELECT 1 FROM \"qixiao-apaas\".\"t_apaas_auth_role_assign_rel\" bl " +
            "  WHERE bl.corp_code = 'hltgq' AND bl.field_id = 'BLACK_LIST' " +
            "    AND bl.rel_id = #{userId} AND bl.biz_id = r.id" +
            ")")
    List<String> selectRoleCodesByUserId(@Param("userId") String userId);

    /** 当前登录人角色行（id + 编码 + 名称，供按钮权限点 / 页面授权汇总），剔除 BLACK_LIST */
    @Select("SELECT r.id AS \"roleId\", r.code AS \"roleCode\", r.name AS \"roleName\" " +
            "FROM \"qixiao-apaas\".\"t_apaas_auth_role_assign_rel\" rel " +
            "JOIN \"qixiao-apaas\".\"t_apaas_auth_role\" r ON rel.biz_id = r.id AND r.corp_code = 'hltgq' " +
            "WHERE rel.corp_code = 'hltgq' AND rel.field_id = 'USER' AND rel.rel_id = #{userId} " +
            "AND NOT EXISTS (" +
            "  SELECT 1 FROM \"qixiao-apaas\".\"t_apaas_auth_role_assign_rel\" bl " +
            "  WHERE bl.corp_code = 'hltgq' AND bl.field_id = 'BLACK_LIST' " +
            "    AND bl.rel_id = #{userId} AND bl.biz_id = r.id" +
            ")")
    List<UserRoleRow> selectUserRoleRows(@Param("userId") String userId);

    /** 用户角色行 VO */
    class UserRoleRow {
        private String roleId;
        private String roleCode;
        private String roleName;

        public String getRoleId() { return roleId; }
        public String getRoleCode() { return roleCode; }
        public String getRoleName() { return roleName; }
    }

    /** 按菜单 url 检索平台菜单 id（页面访问权判定用；config_json 含 url 字段即命中）
     *  ⚠️ KingbaseES 下绑定参数参与 || 拼接会被按布尔解释（恒真/静默失效），必须用 concat() */
    @Select("SELECT m.\"id\" FROM \"qixiao-apaas\".\"t_apaas_sys_menu\" m " +
            "WHERE m.\"corp_code\" = 'hltgq' AND m.\"type\" = '#LINK#' AND m.\"use_status\" = '#ENABLED#' " +
            "AND m.\"config_json\" LIKE concat('%', #{url}, '%')")
    List<String> selectMenuIdsByUrlLike(@Param("url") String url);
}
