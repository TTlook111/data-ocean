package com.dataocean.module.datasource.service.impl;

import com.baomidou.mybatisplus.core.metadata.OrderItem;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.dataocean.common.PageQuery;
import com.dataocean.common.PageVO;
import com.dataocean.common.TextSearch;
import com.dataocean.module.datasource.entity.po.DatasourcePO;
import com.dataocean.module.datasource.mapper.DatasourceRecordMapper;
import com.dataocean.module.datasource.service.DatasourceDirectory;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

/**
 * 来源标识与生命周期由数据源模块读取，跨模块不暴露连接或配置指针。
 */
@Service
@RequiredArgsConstructor
public class DatasourceDirectoryServiceImpl implements DatasourceDirectory {
    /**
     * 平台保存的数据源主记录。
     */
    private final DatasourceRecordMapper records;

    /**
     * 回读来源状态并裁剪为目录摘要。
     */
    @Override
    public SourceSummary source(long id) {
        var row = records.selectById(id);
        return row == null ? null : summary(row);
    }

    /**
     * 搜索范围仅为启用的来源名称，维持稳定的名称及编号排序。
     */
    @Override
    public PageVO<SourceSummary> enabledSources(String keyword, PageQuery query) {
        var filter = Wrappers.<DatasourcePO>lambdaQuery()
                .eq(DatasourcePO::getLifecycle, "ENABLED")
                .select(DatasourcePO::getId, DatasourcePO::getName, DatasourcePO::getLifecycle);
        for (String term : TextSearch.terms(keyword)) {
            // 沿用来源选项的字面包含搜索，保留所有关键词条件。
            filter.apply("LOWER(name) LIKE {0} ESCAPE '!'", term);
        }
        return PageVO.from(
                records.selectPage(query.toFixedOrderMpPage(OrderItem.asc("name"), OrderItem.asc("id")), filter),
                this::summary);
    }

    /**
     * 只保留授权办理和界面展示所需的字段。
     */
    private SourceSummary summary(DatasourcePO row) {
        return new SourceSummary(row.getId(), row.getName(), row.getLifecycle());
    }
}
