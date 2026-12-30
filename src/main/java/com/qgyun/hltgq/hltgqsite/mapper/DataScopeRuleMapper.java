package com.qgyun.hltgq.hltgqsite.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.qgyun.hltgq.hltgqsite.perm.entity.DataScopeRule;
import org.apache.ibatis.annotations.Mapper;

/**
 * 部门 / 角色数据范围规则 Mapper（t_auto_hltgq_data_scope_rule，只读）。
 */
@Mapper
public interface DataScopeRuleMapper extends BaseMapper<DataScopeRule> {
}
