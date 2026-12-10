package com.dataocean.module.iam.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.dataocean.module.iam.entity.po.PermissionPO;

import java.util.Collection;
import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 系统功能的持久化适配，业务状态和权限由所属服务核验。
 */
public interface PermissionMapper extends BaseMapper<PermissionPO> {

    /**
     * 读取所属业务范围的完整当前记录，供服务在可信边界内核对。
     */
    default List<PermissionPO> all() {
        return selectList(
                Wrappers.<PermissionPO>lambdaQuery().orderByAsc(PermissionPO::getSortOrder, PermissionPO::getCode));
    }

    /**
     * 读取正常角色中当前启用的功能使用代码。
     */
    List<String> used(long user);

    /**
     * 按同一管理动作合并角色明确授予集合，不能用使用权代替。
     */
    List<String> grantable(@Param("user") long user, @Param("operation") String operation);

    /**
     * 检查人员保留的当前角色是否涉及受保护能力，包含停用角色。
     */
    int protectedUser(long user);

    /**
     * 检查角色完整使用及授予集合是否包含受保护能力。
     */
    int protectedRole(long role);

    /**
     * 一次查出指定的非空角色范围内所有受保护角色的编号。
     */
    List<Long> protectedRoles(@Param("ids") Collection<Long> ids);

    /**
     * 依据当前账号、使用权、页面权和授予依据计算实际可用恢复途径。
     */
    List<Long> recoveryCandidates();
}
