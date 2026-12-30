package com.qgyun.hltgq.hltgqsite.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.qgyun.hltgq.hltgqsite.perm.entity.PermPoint;
import org.apache.ibatis.annotations.Mapper;

/**
 * 按钮权限点定义 Mapper（t_auto_hltgq_perm_point，只读）。
 */
@Mapper
public interface PermPointMapper extends BaseMapper<PermPoint> {
}
