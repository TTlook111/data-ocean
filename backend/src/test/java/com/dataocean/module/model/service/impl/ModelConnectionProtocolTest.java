package com.dataocean.module.model.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.model.entity.vo.ModelConnectionTestVO;
import com.dataocean.module.model.mapper.ModelMapper;
import com.dataocean.module.model.service.ModelInvocation;
import com.dataocean.module.model.service.ModelRegistry;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.match.MockRestRequestMatchers;
import org.springframework.test.web.client.response.MockRestResponseCreators;
import org.springframework.web.client.RestClient;

/**
 * 验证模型测试的机器回执、并发完成顺序和对外错误分类。
 */
class ModelConnectionProtocolTest {
    /**
     * 当前修订及调用资格。
     */
    private final ModelRegistry registry = mock(ModelRegistry.class);

    /**
     * 回执存储边界。
     */
    private final ModelMapper records = mock(ModelMapper.class);

    /**
     * 本地请求构造器。
     */
    private final RestClient.Builder builder = RestClient.builder();

    /**
     * 隔离外部模型服务。
     */
    private final MockRestServiceServer server =
            MockRestServiceServer.bindTo(builder).build();
    /**
     * 模型内部服务可以按部署配置关闭。
     */
    private final ObjectProvider<RestClient> clients = mock();

    /**
     * 连接测试走实际请求编码和响应解码。
     */
    private final ModelConnectionTestService service = new ModelConnectionTestService(registry, records, clients);

    /**
     * 核对同一修订下的模型合成请求。
     */
    @BeforeEach
    void configure() {
        when(clients.getIfAvailable()).thenReturn(builder.build());
        when(registry.connectionTestInvocation(7L, 12L))
                .thenReturn(new ModelInvocation("12", "test", "local", "sample", 15, null));
    }

    /**
     * 只接受严格布尔结果和受控失败码，拒绝隐式类型转换、重复键和矛盾结论。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"passed\":\"true\"}",
                "{\"passed\":1}",
                "{\"passed\":false,\"passed\":true}",
                "{\"passed\":true,\"detail\":\"unexpected\"}",
                "{\"passed\":true,\"failureCode\":\"MODEL_AUTH\"}",
                "{\"passed\":false,\"failureCode\":\"private\"}",
                "{\"passed\":true} {}",
                "null",
                "{"
            })
    void neverMarksMalformedResponseAsPassed(String body) {
        respond(body);
        service.test(7L, 12L);
        verify(records).insertConnectionTest(anyLong(), eq(12L), eq("MODEL_TEST_UNAVAILABLE"));
        server.verify();
    }

    /**
     * 当前请求较晚完成时记录自己的结果，详情仍显示后发请求的最新结果。
     */
    @Test
    void retainsNewerResultWhenOlderTestCompletesLate() {
        respond("{\"passed\":true,\"failureCode\":null}");
        var newer = new ModelConnectionTestVO();
        newer.setPassed(false);
        newer.setFailureCode("MODEL_RESULT_UNKNOWN");
        when(records.latestConnectionTest(7L, 12L)).thenReturn(newer);
        assertThat(service.test(7L, 12L)).isSameAs(newer);
        var order = inOrder(records);
        order.verify(records).insertConnectionTest(anyLong(), eq(12L), isNull());
        order.verify(records).latestConnectionTest(7L, 12L);
        server.verify();
    }

    /**
     * 已知失败保留分类，通道错误只保存受控原因。
     */
    @ParameterizedTest
    @ValueSource(strings = {"MODEL_QUOTA", "MODEL_RESULT_UNKNOWN", "MODEL_TEST_UNAVAILABLE"})
    void storesOnlySafeDiagnostic(String code) {
        if ("MODEL_TEST_UNAVAILABLE".equals(code)) {
            server.expect(MockRestRequestMatchers.requestTo("/internal/v1/models/connection-test"))
                    .andRespond(MockRestResponseCreators.withServerError().body("internal"));
        } else {
            respond("{\"passed\":false,\"failureCode\":\"" + code + "\"}");
        }
        service.test(7L, 12L);
        verify(records).insertConnectionTest(anyLong(), eq(12L), eq(code));
        server.verify();
    }

    /**
     * 缺少内部服务时不可解开凭据或产生虚假测试历史。
     */
    @Test
    void refusesDisabledClientBeforeLoadingCredential() {
        when(clients.getIfAvailable()).thenReturn(null);
        assertThatThrownBy(() -> service.test(7L, 12L)).isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(registry, records);
        server.verify();
    }

    /**
     * 通过固定的内部端点返回指定字节内容。
     */
    private void respond(String body) {
        server.expect(MockRestRequestMatchers.requestTo("/internal/v1/models/connection-test"))
                .andRespond(MockRestResponseCreators.withSuccess(body, MediaType.APPLICATION_JSON));
    }
}
