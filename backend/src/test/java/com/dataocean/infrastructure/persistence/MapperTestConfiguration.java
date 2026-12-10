package com.dataocean.infrastructure.persistence;

import com.baomidou.mybatisplus.core.MybatisConfiguration;

import java.io.IOException;

import org.apache.ibatis.builder.BuilderException;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/**
 * 为手动注册 Mapper 的测试加载对应的正式 XML。
 */
public final class MapperTestConfiguration extends MybatisConfiguration {

    /**
     * 标记正式 XML 已开始装配，供 XML 自动绑定 Mapper 时避免重入。
     */
    private boolean xmlLoaded;

    /**
     * 创建用于核对映射或 SQL 的配置。
     */
    public MapperTestConfiguration() {
        super();
    }

    /**
     * 用测试提供的真实连接配置初始化会话。
     */
    public MapperTestConfiguration(Environment environment) {
        super(environment);
    }

    /**
     * 加载正式资源及跨 Mapper 片段，再补充没有 XML 的接口。
     */
    @Override
    public <T> void addMapper(Class<T> type) {
        if (!xmlLoaded) {
            // 第一次注册时装配全部正式资源，使跨命名空间的片段也可解析。
            xmlLoaded = true;
            loadXml();
        }
        if (!hasMapper(type)) {
            // 未绑定 XML 的 Mapper 仍注册通用持久层操作。
            super.addMapper(type);
        }
    }

    /**
     * 使用与 Spring Boot starter 默认配置相同的资源目录。
     */
    private void loadXml() {
        var resolver = new PathMatchingResourcePatternResolver();
        try {
            for (var resource : resolver.getResources("classpath*:/mapper/**/*.xml")) {
                // 每个文档以真实位置注册以便定位解析错误。
                try (var input = resource.getInputStream()) {
                    new XMLMapperBuilder(input, this, resource.getDescription(), getSqlFragments()).parse();
                }
            }
        } catch (IOException exception) {
            throw new BuilderException("读取测试使用的正式 Mapper 资源失败", exception);
        }
    }
}
