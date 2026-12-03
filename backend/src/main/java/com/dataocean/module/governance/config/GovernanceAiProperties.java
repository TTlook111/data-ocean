package com.dataocean.module.governance.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Getter;
import lombok.Setter;

/**
 * Java 与 Python 的内部模型调用通道开关。
 */
@Getter
@Setter
@Component
@ConfigurationProperties("dataocean.governance-ai")
public class GovernanceAiProperties {

    /**
     * 是否启用治理模型调用。
     */
    private boolean enabled;

    /**
     * 通道停用时返回界面可以显示的原因。
     */
    public String unavailableReason() {
        return enabled ? null : "治理 AI 服务未启用";
    }
}
