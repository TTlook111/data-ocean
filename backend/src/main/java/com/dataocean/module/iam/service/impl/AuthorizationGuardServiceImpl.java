package com.dataocean.module.iam.service.impl;

import com.dataocean.module.iam.mapper.GuardMapper;
import com.dataocean.module.iam.service.AuthorizationGuard;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

/**
 * 授权锁及安全版本以 IAM 权威记录为准，外部业务模块仅持有版本事实。
 */
@Service
@RequiredArgsConstructor
public class AuthorizationGuardServiceImpl implements AuthorizationGuard {

    /**
     * 身份数据库中的全局配置锁与版本。
     */
    private final GuardMapper guard;

    /**
     * 沿用行共享锁，使同一事务内的业务资格核对不会交叉读取新旧权限。
     */
    @Override
    public long lockShared() {
        return guard.shared().getSecurityVersion();
    }

    /**
     * 读取审计记录需要的当前安全版本。
     */
    @Override
    public long currentVersion() {
        return guard.selectById(1).getSecurityVersion();
    }
}
