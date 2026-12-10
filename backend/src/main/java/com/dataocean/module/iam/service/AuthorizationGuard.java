package com.dataocean.module.iam.service;

/**
 * 由身份模块维护的授权变更串行边界。
 */
public interface AuthorizationGuard {

    /**
     * 在调用方事务内取得共享锁，并返回锁定的安全版本。
     */
    long lockShared();

    /**
     * 取得当前安全版本供已核对操作记审计快照。
     */
    long currentVersion();
}
