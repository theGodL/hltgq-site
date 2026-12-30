package com.qgyun.hltgq.hltgqsite.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.qgyun.hltgq.hltgqsite.perm.entity.AuthPagePerm;
import org.apache.ibatis.annotations.Mapper;

/**
 * 平台页面权限 Mapper（t_apaas_auth_page，只读）。
 */
@Mapper
public interface AuthPagePermMapper extends BaseMapper<AuthPagePerm> {
}
