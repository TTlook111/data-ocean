package com.dataocean.module.iam.service;

import com.dataocean.common.PageQuery;
import com.dataocean.common.PageVO;
import com.dataocean.module.iam.entity.vo.UserOptionVO;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 为已经核对业务权限的其他模块提供人员与部门事实。
 */
public interface IdentityDirectory {

    /**
     * 读取当前账号的最小身份和认证状态。账号不存在时返回空。
     */
    Account account(long id);

    /**
     * 在调用方事务内锁定账号，保持其与授权变更之间的锁顺序。
     */
    void lockAccount(long id);

    /**
     * 判断账号是否处于启用的生命周期。
     */
    boolean enabled(long id);

    /**
     * 按姓名和登录名搜索可选的启用联系人。
     */
    PageVO<UserOptionVO> contacts(String keyword, PageQuery query);

    /**
     * 读取部门最小事实，保留历史部门状态供有权调用方判断。
     */
    Department department(long id);

    /**
     * 统计部门尚未结束的直属成员关系。
     */
    long activeMemberCount(long id);

    /**
     * 在访问配置的事务中确认复核并递增部门版本。
     */
    void confirmDepartmentAccess(long id, int expectedVersion);

    /**
     * 跨模块办理所需的账号事实，供业务角色核验和人员展示。
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    class Account {
        /**
         * 内部稳定账号编号。
         */
        private Long id;

        /**
         * 与人员显示姓名区分的稳定登录名。
         */
        private String username;

        /**
         * 当前人员名称。
         */
        private String displayName;

        /**
         * 账号当前的启用、停用或归档状态。
         */
        private String lifecycle;

        /**
         * 尚须完成必要改密时，相关业务入口可据此继续检查。
         */
        private boolean mustChangePassword;

        /**
         * 认证状态的权威修订。
         */
        private long authenticationVersion;

        /**
         * 人员资料聚合的当前版本。
         */
        private int version;
    }

    /**
     * 跨模块配置只需部门名称及其当前生命周期。
     *
     * @param id 稳定部门编号
     * @param name 当前部门名称
     * @param lifecycle 当前生命周期
     * @param version 部门资料和配置使用的并发版本
     * @param accessReviewRequired 恢复后是否还须复核访问配置
     */
    record Department(long id, String name, String lifecycle, int version, boolean accessReviewRequired) {}
}
