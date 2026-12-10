package com.dataocean.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.dataocean.module.feedback.service.impl.FeedbackSimilarityServiceImpl;
import com.dataocean.module.governance.service.impl.GovernanceGenerationDispatch;
import com.dataocean.module.knowledge.service.KnowledgeDraftGenerations;
import com.dataocean.module.knowledge.service.KnowledgePlans;
import com.dataocean.module.knowledge.service.KnowledgeTestSuggestions;
import com.dataocean.module.knowledge.service.impl.KnowledgeBuildDispatch;
import com.dataocean.module.knowledge.service.impl.KnowledgeIndexReadback;
import com.dataocean.module.knowledge.service.impl.KnowledgeValidationDispatch;
import com.dataocean.module.model.service.impl.ModelConnectionTestService;

import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;

/**
 * 在多个同类型 Bean 存在时验证内部客户端的实际注入结果。
 */
class PythonClientInjectionTest {

    /**
     * 覆盖全部使用 Lombok 生成限定构造参数的服务和派发器。
     */
    static Stream<Arguments> consumers() {
        return Stream.of(
                Arguments.of(FeedbackSimilarityServiceImpl.class, "clients", "modelTestPythonClient"),
                Arguments.of(GovernanceGenerationDispatch.class, "worker", "governancePythonClient"),
                Arguments.of(KnowledgeDraftGenerations.class, "worker", "knowledgePlanPythonClient"),
                Arguments.of(KnowledgePlans.class, "worker", "knowledgePlanPythonClient"),
                Arguments.of(KnowledgeTestSuggestions.class, "worker", "knowledgePlanPythonClient"),
                Arguments.of(KnowledgeBuildDispatch.class, "worker", "governancePythonClient"),
                Arguments.of(KnowledgeIndexReadback.class, "worker", "governancePythonClient"),
                Arguments.of(KnowledgeValidationDispatch.class, "worker", "governancePythonClient"),
                Arguments.of(ModelConnectionTestService.class, "clients", "modelTestPythonClient"));
    }

    /**
     * Spring 解析原来的指定客户端，延迟查找的提供器也只能解析同一个实例。
     */
    @ParameterizedTest(name = "{0} 选择 {2}")
    @MethodSource("consumers")
    void injectsTheDesignatedClient(Class<?> consumer, String field, String clientBean) {
        // 每次只装配受测 Bean，三个客户端同时注册并使用可区分的实例。
        try (var context = new AnnotationConfigApplicationContext()) {
            TestPropertyValues.of("dataocean.governance-ai.enabled=true").applyTo(context);
            context.registerBean("governancePythonClient", RestClient.class, () -> mock(RestClient.class));
            context.registerBean("modelTestPythonClient", RestClient.class, () -> mock(RestClient.class));
            context.registerBean("knowledgePlanPythonClient", RestClient.class, () -> mock(RestClient.class));

            // 其它协作者使用测试替身，无需启动数据源或调度器。
            for (Class<?> dependency : consumer.getConstructors()[0].getParameterTypes()) {
                // 客户端的直接注入和延迟解析均由 Spring 完成。
                if (dependency != RestClient.class && dependency != ObjectProvider.class) {
                    context.getBeanFactory().registerResolvableDependency(dependency, mock(dependency));
                }
            }

            context.register(consumer);
            context.refresh();

            Object injected = ReflectionTestUtils.getField(context.getBean(consumer), field);
            Object resolved = injected instanceof ObjectProvider<?> provider ? provider.getIfAvailable() : injected;
            assertThat(resolved).isSameAs(context.getBean(clientBean, RestClient.class));
        }
    }
}
