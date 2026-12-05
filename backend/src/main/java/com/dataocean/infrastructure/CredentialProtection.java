package com.dataocean.infrastructure;

import lombok.Getter;

/**
 * 平台统一的版本化凭据密文边界，调用方提供各自的资源归属。
 */
public interface CredentialProtection {

    /**
     * 取得当前写入使用的部署密钥版本。
     */
    String version();

    /**
     * 用部署密钥加密凭据，并认证资源归属。
     */
    byte[] encrypt(String value, String context, String keyVersion);

    /**
     * 核验版本和资源归属，临时解密实际调用所需的凭据。
     */
    String decrypt(byte[] envelope, String context, String keyVersion);

    /**
     * 可安全交给调度日志和失败台账的固定凭据错误分类。
     */
    enum FailureCode {
        /**
         * 当前部署没有为受保护记录配置其密钥版本。
         */
        CREDENTIAL_KEY_NOT_CONFIGURED,
        /**
         * 密钥文件不可读或内容无法用作部署密钥。
         */
        CREDENTIAL_KEY_INVALID,
        /**
         * 已保存的凭据缺少必要的密文封装。
         */
        CREDENTIAL_ENVELOPE_INVALID,
        /**
         * 加密过程无法产生经过认证的密文。
         */
        CREDENTIAL_ENCRYPT_FAILED,
        /**
         * 已保存的凭据无法通过认证并解密。
         */
        CREDENTIAL_DECRYPT_FAILED
    }

    /**
     * 保留稳定诊断供业务边界使用，避免依赖密钥路径或底层异常正文。
     */
    final class Failure extends IllegalStateException {

        /**
         * 脱离底层错误正文后仍可识别的失败类型。
         */
        @Getter
        private final FailureCode code;

        /**
         * 仅使用固定诊断作为本异常的公开消息。
         */
        public Failure(FailureCode code, Throwable cause) {
            super(code.name(), cause);
            this.code = code;
        }
    }
}
