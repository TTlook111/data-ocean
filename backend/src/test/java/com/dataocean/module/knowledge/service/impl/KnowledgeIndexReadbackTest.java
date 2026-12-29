package com.dataocean.module.knowledge.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.knowledge.mapper.KnowledgeBuildMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeBuildMapper.Build;
import com.dataocean.module.knowledge.service.KnowledgeQueryIndex.Chunk;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.json.JsonMapper;

/**
 * 发布及回退前按真实 HTTP 协议核实完整代次，服务不可用或回执含混时不能放行。
 */
class KnowledgeIndexReadbackTest {

    /**
     * 固定代次含一个已确认片段。
     */
    private final Build build =
            new Build("build", 8, "collection_a", 1, 2, 3, 4, "SUCCEEDED", null, null, null, null, 384, 1);

    /**
     * 核实名义构建与存储快照使用的同版片段。
     */
    private final KnowledgeBuildMapper builds = mock(KnowledgeBuildMapper.class);

    /**
     * 不用真实外部连接，在客户端序列化之后回送指定存储响应。
     */
    private KnowledgeIndexReadback client(String reply, HttpStatus status) {
        var provider = new DefaultListableBeanFactory();
        var json = new JsonCodec(JsonMapper.builder().build());
        var endpoint = RestClient.builder()
                .baseUrl("http://127.0.0.1")
                .requestInterceptor((request, bytes, execution) -> {
                    // 核对出站身份及实际片段，不把人工编辑内容当成索引数据。
                    assertThat(request.getURI().getPath()).isEqualTo("/internal/v1/knowledge-index/readback");
                    var snapshot = json.mapper().readTree(bytes);
                    assertThat(snapshot.path("candidate").asString()).isEqualTo("8");
                    assertThat(snapshot.path("revision").asString()).isEqualTo("9");
                    assertThat(snapshot.path("embedding").asString()).isEqualTo("10");
                    assertThat(snapshot.at("/fragments/0/digest").asString()).isEqualTo("digest");
                    assertThat(snapshot.at("/fragments/0/body").asString()).isEqualTo("场站说明");
                    var response = new MockClientHttpResponse(reply.getBytes(StandardCharsets.UTF_8), status);
                    response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                    return response;
                })
                .build();
        provider.registerSingleton("client", endpoint);
        return new KnowledgeIndexReadback(provider.getBeanProvider(RestClient.class), builds, json);
    }

    /**
     * 已有产物不等于当前有权访问的片段清单仍完整。
     */
    @Test
    void requiresCompleteLocalManifestAndMatchingReadback() {
        var service = client(
                """
                {"collection":"collection_a","fingerprint":"f","verified":1}
                """,
                HttpStatus.OK);
        var row = new Chunk(0, "场站说明", "[]", "digest");
        when(builds.chunks("build"))
                .thenReturn(List.of())
                .thenReturn(List.of(row, row))
                .thenReturn(List.of(row));
        assertThatThrownBy(() -> service.verify(build, 9, 10, "f")).isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> service.verify(build, 9, 10, "f")).isInstanceOf(BizIllegalException.class);
        assertThat(service.verify(build, 9, 10, "f")).isOne();
    }

    /**
     * 不同代次、非整数、重复及多余字段均不能证明实际核验完成。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "null",
                "{}",
                "{\"collection\":\"old\",\"fingerprint\":\"f\",\"verified\":1}",
                "{\"collection\":\"collection_a\",\"fingerprint\":\"prior\",\"verified\":1}",
                "{\"collection\":\"collection_a\",\"fingerprint\":\"f\",\"verified\":0}",
                "{\"collection\":\"collection_a\",\"fingerprint\":\"f\",\"verified\":\"1\"}",
                "{\"collection\":\"collection_a\",\"fingerprint\":\"f\",\"verified\":1.8}",
                "{\"collection\":\"collection_a\",\"fingerprint\":\"f\",\"verified\":0,\"verified\":1}",
                "{\"collection\":\"collection_a\",\"fingerprint\":\"f\",\"verified\":1,\"unverified\":2}",
                "{\"collection\":\"collection_a\",\"fingerprint\":\"f\",\"verified\":1} {}"
            })
    void rejectsAmbiguousProof(String reply) {
        when(builds.chunks("build")).thenReturn(List.of(new Chunk(0, "场站说明", "[]", "digest")));
        assertThatThrownBy(() -> client(reply, HttpStatus.OK).verify(build, 9, 10, "f"))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("暂未核实");
    }

    /**
     * 未启用和远端失败都不回显内部故障资料。
     */
    @Test
    void unavailableServiceCannotConfirmAnything() {
        var provider = new DefaultListableBeanFactory();
        var offline =
                new KnowledgeIndexReadback(provider.getBeanProvider(RestClient.class), builds, mock(JsonCodec.class));
        assertThatThrownBy(() -> offline.verify(build, 9, 10, "f")).isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(builds);
        when(builds.chunks("build")).thenReturn(List.of(new Chunk(0, "场站说明", "[]", "digest")));
        assertThatThrownBy(() -> client("internal details", HttpStatus.SERVICE_UNAVAILABLE)
                        .verify(build, 9, 10, "f"))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageNotContaining("internal details");
    }
}
