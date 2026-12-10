package com.dataocean.module.model.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.CredentialProtection;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.model.entity.dto.ModelAssignmentDTO;
import com.dataocean.module.model.entity.po.ModelAssignmentPO;
import com.dataocean.module.model.mapper.ModelAssignmentMapper;
import com.dataocean.module.model.mapper.ModelMapper;
import com.dataocean.module.model.mapper.ModelMapper.Config;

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
     * 仅经正式分配入口验证，凭据不参与测试。
     */
    private final ModelRegistry registry =
            new ModelRegistry(models, assignments, mock(CredentialProtection.class), mock(PermissionService.class));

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
