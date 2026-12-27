package com.dataocean.module.datasource.service.impl;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.datasource.entity.dto.RuntimePolicyDTO;
import com.dataocean.module.datasource.entity.dto.SourceConfigurationDTO;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 检查来源启用与后续编辑对采集范围的共同约束。
 */
class DatasourceScopeTest {

    /**
     * 草稿还没有探测到 Schema 时可留空，正式范围必须保留至少一项。
     */
    @Test
    void permitsAnEmptyPostgresSelectionOnlyBeforeActivation() {
        var config = new SourceConfigurationDTO();
        config.setDatabaseType("POSTGRESQL");
        var limits = new RuntimePolicyDTO();
        assertThatCode(() -> DatasourceServiceImpl.validateLimits(config, limits, false))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> DatasourceServiceImpl.validateLimits(config, limits, true))
                .isInstanceOf(BizIllegalException.class);
        config.setSchemas(List.of("research"));
        assertThatCode(() -> DatasourceServiceImpl.validateLimits(config, limits, true))
                .doesNotThrowAnyException();
    }

    /**
     * MySQL 沿用数据库本身的范围，不引入额外的 Schema 选择。
     */
    @Test
    void keepsMysqlLimitedToTheConfiguredDatabase() {
        var config = new SourceConfigurationDTO();
        config.setDatabaseType("MYSQL");
        var limits = new RuntimePolicyDTO();
        assertThatCode(() -> DatasourceServiceImpl.validateLimits(config, limits, true))
                .doesNotThrowAnyException();
        config.setSchemas(List.of("other"));
        assertThatThrownBy(() -> DatasourceServiceImpl.validateLimits(config, limits, true))
                .isInstanceOf(BizIllegalException.class);
    }
}
