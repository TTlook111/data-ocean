package com.dataocean.module.model.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.FieldValidationException;
import com.dataocean.infrastructure.CredentialProtection;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.model.entity.dto.ModelAssignmentDTO;
import com.dataocean.module.model.entity.dto.ModelSaveDTO;
import com.dataocean.module.model.entity.po.ModelAssignmentPO;
import com.dataocean.module.model.mapper.ModelAssignmentMapper;
import com.dataocean.module.model.mapper.ModelMapper;
import com.dataocean.module.model.mapper.ModelMapper.Config;
import com.dataocean.module.model.mapper.ModelMapper.Credential;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 验证直接保存模型分配也遵循实际业务调用入口。
 */
class ModelRegistryTest {

    /**
     * 模拟平台读取现有分配并写入确认结果。
     */
    private final ModelMapper models = mock(ModelMapper.class);

    /**
     * 核对分配写入和实际影响行数。
     */
    private final ModelAssignmentMapper assignments = mock(ModelAssignmentMapper.class);

    /**
     * 用合成密文验证凭据归属，不连接真实模型服务。
     */
    private final CredentialProtection credentials = mock(CredentialProtection.class);

    /**
     * 核对地址与密钥变更仍需凭据维护权。
     */
    private final PermissionService permissions = mock(PermissionService.class);

    /**
     * 模型管理不需要注入部署域名配置。
     */
    private final ModelRegistry registry = new ModelRegistry(models, assignments, credentials, permissions);

    /**
     * 新增、测试和任务调用均接受管理员选择的独立 HTTPS 地址。
     */
    @Test
    void usesConfiguredEndpointWithoutServerConfiguration() {
        var input = modelInput("https://workspace.example.org/compatible-mode/v1");
        input.setCredential("test-only");
        var saved = registry.save(null, input);
        assertThat(saved.getEndpoint()).isEqualTo(input.getEndpoint());

        var config = storedModel(input.getEndpoint());
        when(models.current(7L)).thenReturn(config);
        when(models.revision(8L)).thenReturn(config);
        when(models.credential(9L, 7L)).thenReturn(new Credential("v1", new byte[] {1}));
        registry.verifyActive(8L);
        assertThat(registry.connectionTestInvocation(7L, 8L).endpoint()).isEqualTo(input.getEndpoint());
        assertThat(registry.invocation(8L, 20).endpoint()).isEqualTo(input.getEndpoint());
    }

    /**
     * 只改同一服务的路径可以沿用凭据，换到不同主机必须明确提供凭据。
     */
    @Test
    void neverForwardsAnExistingCredentialToAnotherHost() {
        when(models.lockModel(7L)).thenReturn(storedModel("https://old.example.org/v1"));
        var input = modelInput("https://new.example.org/v1");
        assertThatThrownBy(() -> registry.save(7L, input))
                .isInstanceOfSatisfying(FieldValidationException.class, failure -> {
                    // 后台直接在访问凭据输入框定位错误。
                    assertThat(failure.getFields().get(0).getField()).isEqualTo("credential");
                });
        verify(models, never()).insertRevision(any());

        input.setEndpoint("https://OLD.example.org:443/v2");
        registry.save(7L, input);
        verify(models, never()).insertCredential(anyLong(), anyLong(), any(), any());
    }

    /**
     * 有凭据权限的人员可在一次提交中一起更新模型地址和访问凭据。
     */
    @Test
    void editsHostAndCredentialTogether() {
        when(models.lockModel(7L)).thenReturn(storedModel("https://old.example.org/v1"));
        var input = modelInput("https://next.example.org/v1");
        input.setCredential("new-test-only");
        when(credentials.version()).thenReturn("v2");
        var saved = registry.save(7L, input);
        verify(permissions).require("models.credential");
        verify(credentials).encrypt(eq("new-test-only"), anyString(), eq("v2"));
        assertThat(saved.getEndpoint()).isEqualTo(input.getEndpoint());
        assertThat(saved.getRevision()).isEqualTo(2);
    }

    /**
     * 地址格式和凭据分离规则在取消域名清单后继续生效。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "http://models.example.org",
                "https:///bad",
                "https://user@models.example.org",
                "https://models.example.org:8080",
                "https://models.example.org/v1?key=x",
                "https://models.example.org/#x"
            })
    void rejectsInvalidModelEndpoints(String address) {
        var input = modelInput(address);
        input.setCredential("test-only");
        assertThatThrownBy(() -> registry.save(null, input)).isInstanceOf(FieldValidationException.class);
        verify(models, never()).insertRevision(any());
    }

    /**
     * 构造保存和变更测试使用的合成模型参数。
     */
    private static ModelSaveDTO modelInput(String endpoint) {
        var input = new ModelSaveDTO();
        input.setVersion(1);
        input.setProtocol("OPENAI_CHAT_COMPLETIONS");
        input.setName("生成测试");
        input.setModelName("sample");
        input.setEndpoint(endpoint);
        input.setTimeoutSeconds(20);
        return input;
    }

    /**
     * 构造带有独立凭据版本的初始配置。
     */
    private static Config storedModel(String endpoint) {
        return new Config(7, 8, 1, "生成测试", "OPENAI_CHAT_COMPLETIONS", endpoint, "sample", 20, true, 1, 9);
    }

    /**
     * 共用 SQL 生成的追问仍不能保存独立模型分配。
     */
    @Test
    void refusesClarificationAssignment() {
        var node = "clarification";
        var choice = availableChoice(node);

        assertThatThrownBy(() -> registry.assign(node, choice))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("当前节点没有独立模型调用");
        verify(assignments, never()).assign(node, choice.getVersion(), choice.getModelId());
    }

    /**
     * 相似候选从独立节点选择向量配置，拒绝生成模型。
     */
    @Test
    void assignsOnlyEmbeddingModelsToFeedbackSimilarity() {
        var node = ModelRegistry.FEEDBACK_SIMILARITY;
        var choice = availableChoice(node);
        when(models.lockAssignment(node)).thenReturn(new ModelAssignmentPO(node, "EMBEDDING", null, 3));
        assertThatThrownBy(() -> registry.assign(node, choice))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("类型不符合");
        when(models.lockModel(7L))
                .thenReturn(new Config(
                        7,
                        8,
                        1,
                        "向量验收",
                        "OPENAI_EMBEDDINGS",
                        "https://models.example.invalid/v1",
                        "sample",
                        20,
                        true,
                        1,
                        9));

        registry.assign(node, choice);
        verify(assignments).assign(node, choice.getVersion(), choice.getModelId());
    }

    /**
     * 已接通节点继续保存能力匹配且版本一致的选择。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "intent",
                "sql-generate",
                "document-plan",
                "document-write",
                "question-suggestion",
                "history-summary"
            })
    void savesConnectedAssignment(String node) {
        var choice = availableChoice(node);

        registry.assign(node, choice);

        verify(assignments).assign(node, choice.getVersion(), choice.getModelId());
    }

    /**
     * 更新未命中已核对的节点版本时，返回并发冲突。
     */
    @Test
    void rejectsAssignmentWhenTheVersionedUpdateTouchesNoRows() {
        var node = "intent";
        var choice = availableChoice(node);
        when(assignments.assign(node, choice.getVersion(), choice.getModelId())).thenReturn(0);

        assertThatThrownBy(() -> registry.assign(node, choice)).isInstanceOf(BizIllegalException.class);
    }

    /**
     * 两种重排接口都能分配给同一节点，生成模型仍会被拒绝。
     */
    @ParameterizedTest
    @ValueSource(strings = {"COHERE_RERANK", "JSON_RERANK"})
    void assignsOnlyRerankModelsToRankingNode(String protocol) {
        var node = ModelRegistry.RAG_RERANK;
        var choice = availableChoice(node);
        when(models.lockAssignment(node)).thenReturn(new ModelAssignmentPO(node, "RERANK", null, 3));
        assertThatThrownBy(() -> registry.assign(node, choice))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("类型不符合");
        when(models.lockModel(7L))
                .thenReturn(new Config(
                        7, 8, 1, "重排验收", protocol, "https://models.example.invalid/v2", "sample", 20, true, 1, 9));
        registry.assign(node, choice);
        verify(assignments).assign(node, choice.getVersion(), choice.getModelId());
    }

    /**
     * 发布前按实际节点重锁模型；历史修订可追溯，但失效的绑定不能继续发布。
     */
    @ParameterizedTest
    @ValueSource(strings = {"当前", "缺失", "停用", "换绑", "新修订"})
    void rechecksPinnedModelAtPublication(String state) {
        String node = "rag-embedding";
        var config = new Config(
                7, 8, 1, "向量验收", "OPENAI_EMBEDDINGS", "https://models.example.invalid/v1", "embedding", 20, true, 1, 9);
        var current = new Config(
                7,
                "新修订".equals(state) ? 10 : 8,
                2,
                "向量验收",
                config.protocol(),
                config.endpoint(),
                config.modelName(),
                20,
                !"停用".equals(state),
                2,
                9);
        when(models.revision(8L)).thenReturn("缺失".equals(state) ? null : config);
        when(models.lockModel(7L)).thenReturn(current);
        when(models.lockAssignment(node))
                .thenReturn(new ModelAssignmentPO(node, "EMBEDDING", "换绑".equals(state) ? 99L : 7L, 3));
        if ("当前".equals(state)) {
            when(models.binding(node)).thenReturn(8L);
            assertThat(registry.requireBinding(node)).isEqualTo(8L);
            registry.lockCurrentBinding(node, 8L);
        } else {
            assertThatThrownBy(() -> registry.lockCurrentBinding(node, 8L))
                    .isInstanceOf(BizIllegalException.class)
                    .hasMessageContaining("配置已变化");
        }
        if ("缺失".equals(state)) {
            assertThatThrownBy(() -> registry.revisionReference(8L)).isInstanceOf(BizIllegalException.class);
        } else {
            assertThat(registry.revisionReference(8L).revisionId()).isEqualTo("8");
            assertThat(registry.revisionReference(8L).modelName()).isEqualTo("embedding");
        }
        verify(models, never()).credential(anyLong(), anyLong());
    }

    /**
     * 测试入口仅能使用保存时的同一修订，不得把后续配置作为原测试结果。
     */
    @Test
    void refusesStaleConnectionTestBeforeReadingSecret() {
        when(models.current(7L)).thenReturn(null, storedModel("https://models.example.invalid/v1"));
        assertThatThrownBy(() -> registry.connectionTestInvocation(7L, 9L)).isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> registry.connectionTestInvocation(7L, 9L)).isInstanceOf(BizIllegalException.class);
        verify(models, never()).credential(anyLong(), anyLong());
    }

    /**
     * 构造版本一致且能力匹配的选择，单独验证调用入口的限制。
     */
    private ModelAssignmentDTO availableChoice(String node) {
        var choice = new ModelAssignmentDTO();
        choice.setModelId(7L);
        choice.setVersion(3);
        when(models.lockModel(7L))
                .thenReturn(new Config(
                        7,
                        8,
                        1,
                        "验收模型",
                        "OPENAI_CHAT_COMPLETIONS",
                        "https://models.example.invalid",
                        "sample",
                        20,
                        true,
                        1,
                        9));
        when(models.lockAssignment(node)).thenReturn(new ModelAssignmentPO(node, "GENERATION", null, 3));
        when(assignments.assign(node, 3, 7L)).thenReturn(1);
        return choice;
    }
}
