package com.dataocean.module.iam.service.impl;

import com.baomidou.mybatisplus.core.metadata.OrderItem;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.dataocean.common.Ids;
import com.dataocean.common.PageQuery;
import com.dataocean.common.PageVO;
import com.dataocean.module.iam.entity.po.UserPO;
import com.dataocean.module.iam.entity.vo.UserOptionVO;
import com.dataocean.module.iam.mapper.DepartmentMapper;
import com.dataocean.module.iam.mapper.UserMapper;
import com.dataocean.module.iam.service.IdentityDirectory;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

/**
 * 身份模块统一提供人员和部门投影，持久化类型仅在本模块传播。
 */
@Service
@RequiredArgsConstructor
public class IdentityDirectoryServiceImpl implements IdentityDirectory {
    /**
     * 账号和认证状态的权威来源。
     */
    private final UserMapper users;

    /**
     * 部门状态和名称的权威来源。
     */
    private final DepartmentMapper departments;

    /**
     * 回读已知账号的基本身份和认证状态。
     */
    @Override
    public Account account(long id) {
        var row = users.selectById(id);
        return row == null
                ? null
                : new Account(
                        row.getId(),
                        row.getUsername(),
                        row.getDisplayName(),
                        row.getLifecycle(),
                        row.isMustChangePassword(),
                        row.getAuthenticationVersion(),
                        row.getVersion());
    }

    /**
     * 业务写入沿用账号行锁，权限仍由调用方在同一事务核对。
     */
    @Override
    public void lockAccount(long id) {
        users.lock(id);
    }

    /**
     * 仅检查生命周期，供联系人与审批办理分开决定其他资格。
     */
    @Override
    public boolean enabled(long id) {
        return users.exists(Wrappers.<UserPO>lambdaQuery().eq(UserPO::getId, id).eq(UserPO::getLifecycle, "ENABLED"));
    }

    /**
     * 分页返回启用用户的最小选项，保留字面匹配和原排序。
     */
    @Override
    public PageVO<UserOptionVO> contacts(String keyword, PageQuery query) {
        var filter = Wrappers.<UserPO>lambdaQuery()
                .eq(UserPO::getLifecycle, "ENABLED")
                .apply("(LOCATE({0}, username) > 0 OR LOCATE({0}, display_name) > 0)", keyword);
        var page = query.<UserPO>toFixedOrderMpPage(OrderItem.asc("display_name"), OrderItem.asc("id"));
        return PageVO.from(
                users.selectPage(
                        page,
                        filter.select(
                                UserPO::getId,
                                UserPO::getUsername,
                                UserPO::getDisplayName,
                                UserPO::getLifecycle,
                                UserPO::getVersion)),
                this::contact);
    }

    /**
     * 构造联系人选项，不披露额外资料。
     */
    private UserOptionVO contact(UserPO row) {
        return new UserOptionVO(
                Ids.text(row.getId()),
                row.getUsername(),
                row.getDisplayName(),
                row.getLifecycle(),
                row.getVersion(),
                true);
    }

    /**
     * 按当前权威记录读取部门身份和状态。
     */
    @Override
    public Department department(long id) {
        var row = departments.selectById(id);
        return row == null
                ? null
                : new Department(
                        row.getId(), row.getName(), row.getLifecycle(), row.getVersion(), row.isAccessReviewRequired());
    }

    /**
     * 访问服务完成权限、版本与配置核对后，更新部门复核状态。
     */
    @Override
    public void confirmDepartmentAccess(long id) {
        departments.confirmAccess(id);
    }
}
