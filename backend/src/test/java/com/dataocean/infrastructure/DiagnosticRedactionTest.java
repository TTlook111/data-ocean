package com.dataocean.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataocean.infrastructure.persistence.OutboxPO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeBatchPublishDTO;
import com.dataocean.module.knowledge.entity.vo.KnowledgePublicationBatchVO;
import com.dataocean.module.knowledge.entity.vo.KnowledgePublicationVO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeWithdrawalVO;
import com.dataocean.module.knowledge.mapper.KnowledgeBuildMapper.Build;
import com.dataocean.module.knowledge.mapper.KnowledgeValidationMapper.Run;
import com.dataocean.module.model.entity.dto.ModelSaveDTO;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import tools.jackson.databind.json.JsonMapper;

/**
 * 验证调试字符串与正常 JSON 传输各自使用所需字段。
 */
class DiagnosticRedactionTest {

    /**
     * 用于区分字段是否意外进入诊断输出的合成凭据。
     */
    private static final String CREDENTIAL = "synthetic-credential-value";

    /**
     * 三种发布及撤下预览都把核对凭据交给调用端。
     */
    static Stream<Object> previews() {
        return Stream.of(
                new KnowledgePublicationVO.Preview("文档", 1, 2, "candidate", "build", "run", 3, CREDENTIAL),
                new KnowledgePublicationBatchVO.Preview(List.of(), CREDENTIAL),
                new KnowledgeWithdrawalVO.Preview(List.of(), CREDENTIAL));
    }

    /**
     * 普通对象的诊断输出省略令牌，而业务访问器仍可读取它。
     */
    @Test
    void omitsCredentialsFromLombokStrings() {
        var outbox = new OutboxPO();
        outbox.setLeaseToken(CREDENTIAL);

        var publish = new KnowledgeBatchPublishDTO();
        publish.setReviewToken(CREDENTIAL);

        var model = new ModelSaveDTO();
        model.setProtocol("OPENAI_CHAT_COMPLETIONS");
        model.setVersion(2);
        model.setCredential(CREDENTIAL);

        assertThat(outbox.getLeaseToken()).isEqualTo(CREDENTIAL);
        assertThat(outbox.toString()).doesNotContain(CREDENTIAL);
        assertThat(publish.getReviewToken()).isEqualTo(CREDENTIAL);
        assertThat(publish.toString()).doesNotContain(CREDENTIAL);
        assertThat(model.toString())
                .contains("protocol=OPENAI_CHAT_COMPLETIONS", "version=2")
                .doesNotContain(CREDENTIAL);
    }

    /**
     * 工作记录的诊断输出保留执行标识和状态，并省略派发凭据。
     */
    @Test
    void omitsAttemptCredentialsFromWorkerRecords() {
        var build = new Build("build", 1L, "collection", 2L, 3L, 4L, 5L, "RUNNING", null, CREDENTIAL, null, null, 6, 7);
        var run = new Run("run", 1L, "build", 2L, 3L, "VALIDATE", 4L, "RUNNING", CREDENTIAL, null, null, null, 5L, 6L);

        assertThat(build.dispatchToken()).isEqualTo(CREDENTIAL);
        assertThat(run.dispatchToken()).isEqualTo(CREDENTIAL);
        assertThat(build.toString()).contains("id=build", "state=RUNNING").doesNotContain(CREDENTIAL);
        assertThat(run.toString()).contains("id=run", "state=RUNNING").doesNotContain(CREDENTIAL);
    }

    /**
     * 核对凭据通过既有响应字段传输，诊断字符串只保留安全信息。
     */
    @ParameterizedTest
    @MethodSource("previews")
    void leavesPreviewJsonContractIntact(Object preview) {
        var json = JsonMapper.builder().build();

        assertThat(preview.toString()).doesNotContain(CREDENTIAL);
        assertThat(json.valueToTree(preview).path("reviewToken").asString()).isEqualTo(CREDENTIAL);
    }
}
