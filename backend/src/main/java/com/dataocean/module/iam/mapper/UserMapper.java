package com.dataocean.module.iam.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.module.iam.entity.dto.NewUserProfileDTO;
import com.dataocean.module.iam.entity.dto.UpdateContactDTO;
import com.dataocean.module.iam.entity.dto.UpdateUserDTO;
import com.dataocean.module.iam.entity.po.UserPO;
import com.dataocean.module.iam.entity.query.PersonQuery;

import java.util.List;
import java.util.Objects;

import org.apache.ibatis.annotations.Param;

/**
 * 人员资料的持久化适配，业务状态和权限由所属服务核验。
 */
public interface UserMapper extends BaseMapper<UserPO> {

    /**
     * 在数据库中使用同一过滤范围完成排序、统计及分页。
     */
    Page<UserPO> page(
            Page<UserPO> page,
            @Param("q") PersonQuery query,
            @Param("departments") List<Long> departments,
            @Param("roleId") Long roleId);

    /**
     * 领取当前配置或业务记录的排他锁，提交前重新核验权威事实。
     */
    UserPO lock(long id);

    /**
     * 按契约的精确登录名读取人员，不进行大小写折叠。
     */
    default UserPO byUsername(String username) {
        return selectOne(Wrappers.<UserPO>lambdaQuery().eq(UserPO::getUsername, username));
    }

    /**
     * 识别仍持有原始初始化凭据的首管理员，以初始化审计确认账号来源。
     */
    UserPO pendingBootstrapAdmin();

    /**
     * 使用数据库时钟创建人员，并回填同一条插入返回的编号。
     */
    int insertCreated(UserPO row);

    /**
     * 管理员创建的人员必须在首次登录时修改初始密码。
     */
    default long create(NewUserProfileDTO data, Long actor) {
        return create(data, actor, true);
    }

    /**
     * 保存新建资料和调用方确定的待改密状态，认证版本使用表默认值。
     */
    default long create(NewUserProfileDTO data, Long actor, boolean mustChangePassword) {
        var row = new UserPO();
        row.setUsername(data.getUsername());
        row.setDisplayName(data.getDisplayName());
        row.setPhone(data.getPhone());
        row.setEmail(data.getEmail());
        row.setManagementNote(data.getManagementNote());
        row.setMustChangePassword(mustChangePassword);
        row.setCreatedBy(actor);
        insertCreated(row);
        return Objects.requireNonNull(row.getId(), "数据库未返回人员编号");
    }

    /**
     * 按当前对象版本原子更新业务资料并递增内容修订。
     */
    default int profile(long id, UpdateUserDTO data) {
        return update(Wrappers.<UserPO>lambdaUpdate()
                .eq(UserPO::getId, id)
                .eq(UserPO::getVersion, data.getExpectedVersion())
                .set(UserPO::getDisplayName, data.getDisplayName())
                .set(UserPO::getPhone, data.getPhone())
                .set(UserPO::getEmail, data.getEmail())
                .set(UserPO::getManagementNote, data.getManagementNote())
                .setIncrBy(UserPO::getVersion, 1)
                .setSql("updated_at=UTC_TIMESTAMP(3)"));
    }

    /**
     * 以当前本人身份和版本原子保存联系方式，允许显式清空。
     */
    default int contact(long id, UpdateContactDTO data) {
        return update(Wrappers.<UserPO>lambdaUpdate()
                .eq(UserPO::getId, id)
                .eq(UserPO::getVersion, data.getExpectedVersion())
                .set(UserPO::getPhone, data.getPhone())
                .set(UserPO::getEmail, data.getEmail())
                .setIncrBy(UserPO::getVersion, 1)
                .setSql("updated_at=UTC_TIMESTAMP(3)"));
    }

    /**
     * 因当前关系或内容实际变化递增聚合修订和更新时间。
     */
    default int touch(long id) {
        return update(Wrappers.<UserPO>lambdaUpdate()
                .eq(UserPO::getId, id)
                .setIncrBy(UserPO::getVersion, 1)
                .setSql("updated_at=UTC_TIMESTAMP(3)"));
    }

    /**
     * 仅在认证版本仍匹配且尚未登录时记录首次认证事实。
     */
    default int firstLogin(long id, long authenticationVersion) {
        return update(Wrappers.<UserPO>lambdaUpdate()
                .eq(UserPO::getId, id)
                .eq(UserPO::getAuthenticationVersion, authenticationVersion)
                .isNull(UserPO::getFirstLoginAt)
                .setSql("first_login_at=UTC_TIMESTAMP(3)")
                .setIncrBy(UserPO::getVersion, 1)
                .setSql("updated_at=UTC_TIMESTAMP(3)"));
    }

    /**
     * 递增认证修订并设置必要改密标记，使所有旧版本会话失效。
     */
    default int invalidate(long id, boolean mustChange) {
        return update(Wrappers.<UserPO>lambdaUpdate()
                .eq(UserPO::getId, id)
                .set(UserPO::isMustChangePassword, mustChange)
                .setIncrBy(UserPO::getAuthenticationVersion, 1)
                .setIncrBy(UserPO::getVersion, 1)
                .setSql("updated_at=UTC_TIMESTAMP(3)"));
    }

    /**
     * 在所属事务中变更对象生命周期及真实状态时间。
     */
    default int lifecycle(long id, String lifecycle, String reason, String snapshot) {
        return update(Wrappers.<UserPO>lambdaUpdate()
                .eq(UserPO::getId, id)
                .set(UserPO::getLifecycle, lifecycle)
                .set(UserPO::getStatusReason, reason)
                .set(snapshot != null, UserPO::getArchivedAffiliation, snapshot)
                .setIncrBy(UserPO::getVersion, 1)
                .setIncrBy(UserPO::getAuthenticationVersion, 1)
                .setSql("DISABLED".equals(lifecycle), "disabled_at=UTC_TIMESTAMP(3)")
                .setSql("ARCHIVED".equals(lifecycle), "archived_at=UTC_TIMESTAMP(3)")
                .setSql("updated_at=UTC_TIMESTAMP(3)"));
    }
}
