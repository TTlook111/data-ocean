package com.dataocean.module.knowledge.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.Fingerprints;
import com.dataocean.module.governance.config.GovernanceAiProperties;
import com.dataocean.module.iam.service.ServiceActorPermission;
import com.dataocean.module.knowledge.entity.dto.KnowledgeReleaseBuildDTO;
import com.dataocean.module.knowledge.entity.dto.KnowledgeReleaseCancelDTO;
import com.dataocean.module.knowledge.entity.po.KnowledgeReleaseCandidatePO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Content;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Section;
import com.dataocean.module.knowledge.mapper.KnowledgeBuildMapper.Build;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper.Document;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper.Revision;
import com.dataocean.module.knowledge.mapper.KnowledgeReleaseCandidateMapper.Scope;
import com.dataocean.module.knowledge.mapper.KnowledgeReleaseTaskMapper.Task;
import com.dataocean.module.knowledge.service.KnowledgeBuildWire.Receipt;
import com.dataocean.module.knowledge.service.KnowledgeBuildWire.Status;
import com.dataocean.module.knowledge.service.KnowledgeBuildWire.Verified;
import com.dataocean.module.knowledge.service.KnowledgeChapterProjection;
import com.dataocean.module.knowledge.service.KnowledgeChapterProjection.Projection;
import com.dataocean.module.knowledge.service.KnowledgeQueryIndex.Chunk;
import com.dataocean.module.knowledge.service.KnowledgeReferences.Reference;
import com.dataocean.module.knowledge.service.KnowledgeReleasePreflight;
import com.dataocean.module.knowledge.service.KnowledgeReleasePreflight.Inspection;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;

/**
 * 从准备任务冻结到真实队列回执。验证构建输入、独占派发、超时及旧代次隔离。
 */
class KnowledgeBuildTest extends KnowledgeReleaseFixture {

    /**
     * 发布前核验与正文核对分别返回已确认业务输入。
     */
    private final KnowledgeReleasePreflight preflight = mock(KnowledgeReleasePreflight.class);

    /**
     * 只代替 Python 的同版核对决定。
     */
    private final KnowledgeChapterProjection projection = mock(KnowledgeChapterProjection.class);

    /**
     * 生成候选及片段的受控摘要。
     */
    private final Fingerprints fingerprints = mock(Fingerprints.class);

    /**
     * 异步派发仍需以原发起人核权。
     */
    private final ServiceActorPermission actors = mock(ServiceActorPermission.class);

    /**
     * 测试保留真实启用条件。
     */
    private final GovernanceAiProperties transport = mock(GovernanceAiProperties.class);

    /**
     * 实际构建服务串联预检、分片、派发及结果入库。
     */
    private final KnowledgeBuilds service = new KnowledgeBuilds(
            builds,
            documents,
            candidates,
            tasks,
            catalog,
            preflight,
            models,
            transport,
            settings,
            projection,
            permissions,
            actors,
            commands,
            audit,
            json,
            fingerprints,
            validations,
            progress);

    /**
     * 保存修订中的人工批注不能进入业务正文，检索别名单独传递。
     */
    private final Content body =
            new Content("归档", "核对编号", "不含作废记录", List.of("编号", "按年检索"), List.of(new Section("卷号", "馆内唯一", "内部修订说明")));

    /**
     * 服务端已核实的原内容和发布范围。
     */
    @BeforeEach
    void currentDocument() {
        when(transport.isEnabled()).thenReturn(true);
        when(documents.revision(10, 441)).thenReturn(new Revision(441, 10, 2, json.write(body), 7, now));
        when(actors.asActor(eq(7L), eq(8L), any(), eq("releases.view"), eq("releases.build")))
                .thenAnswer(call -> {
                    // 仅复用测试身份，仍执行发起人范围内的实际版本复核。
                    return call.<Supplier<KnowledgeReleaseCandidatePO>>getArgument(2)
                            .get();
                });
    }

    /**
     * 尚未构建的任务需要通过当前修订、题单及模型三项核对。
     */
    private KnowledgeReleaseBuildDTO prepare() {
        var task = new Task(241, 10, 441, null, null, "归档", null, null, "PREPARED", null, 4, now);
        var document = new Document(10, 1, "归档", 441, 441L, 7L, now, 2);
        when(tasks.get(1, 241)).thenReturn(task);
        when(preflight.document(1, 10)).thenReturn(document);
        when(preflight.check(source, document))
                .thenReturn(new Inspection(441L, List.of(31L, 32L), 9L, List.of(), true, "fixed"));
        when(candidates.scope(1, 10)).thenReturn(new Scope(110, 40L, 5));
        var input = new KnowledgeReleaseBuildDTO();
        input.setExpectedVersion(4);
        input.setFingerprint("fixed");
        return input;
    }

    /**
     * 预检与实际冻结一致，片段持久化后再由独占工作者按相同代次领取。
     */
    @Test
    void freezesApprovedInputsAndIssuesOnlyOneModelPermit() {
        var input = prepare();
        var detail = service.detail(1, 241);
        assertThat(detail.getReviewedTests()).isEqualTo(2);
        assertThat(detail.getInputFingerprint()).isEqualTo(input.getFingerprint());
        var refs = List.of(new Reference(0, 1, 2, 1, "COLUMN", 3, 4, 5, true, "卷号"));
        when(documents.references(441)).thenReturn(refs);
        when(projection.requireConsistent(source, body.getSections(), refs))
                .thenReturn(List.of(new Projection("卷号", "馆内唯一", true, "案卷号")));
        when(fingerprints.canonical(any(), eq(false))).thenReturn("candidate", "fragment");
        when(tasks.attach(eq(241L), anyLong())).thenReturn(1);
        when(builds.begin(anyLong(), anyString(), eq(1))).thenReturn(1);
        var result = service.start(1, 241, command, input);
        var id = result.getTargetId();
        var captured = ArgumentCaptor.forClass(KnowledgeReleaseCandidatePO.class);
        verify(candidates).insert(captured.capture());
        var frozen = captured.getValue();
        assertThat(frozen.getBaseBindingEpoch()).isEqualTo(5);
        assertThat(frozen.getBaseBindingId()).isEqualTo(40L);
        assertThat(frozen.getEmbeddingRevisionId()).isEqualTo(9L);
        verify(candidates).attachTest(frozen.getId(), 31);
        verify(candidates).attachTest(frozen.getId(), 32);
        var chunks = ArgumentCaptor.forClass(Chunk.class);
        verify(builds).addChunk(eq(id), chunks.capture());
        var chunk = chunks.getValue();
        assertThat(chunk.body()).contains("不含作废记录", "卷号", "馆内唯一").doesNotContain("内部修订说明", "案卷号");
        assertThat(chunk.searchText()).isEqualTo("案卷号");

        // 模拟已提交任务进入工作队列，领取后不能用同一代次再取一次模型。
        frozen.setStatus("BUILDING");
        frozen.setCurrentBuildId(id);
        var running = new Build(
                id,
                frozen.getId(),
                settings.collection(id),
                1,
                10,
                7,
                8,
                "RUNNING",
                null,
                "lease",
                null,
                now,
                null,
                null);
        when(builds.get(id)).thenReturn(running);
        when(builds.candidate(1, frozen.getId())).thenReturn(frozen);
        when(builds.testRevisions(frozen.getId())).thenReturn(List.of(31L, 32L));
        when(builds.chunks(id)).thenReturn(List.of(chunk));
        when(builds.claimModel(id)).thenReturn(1, 0);
        var issued = service.claimInput(id, 1);
        assertThat(issued.fragments().get(0).searchText()).isEqualTo("案卷号");
        assertThat(issued.fragments().get(0).evidence().get(0).factRevisionId()).isEqualTo("4");
        assertThat(issued.additionalQuestions()).containsExactly("按年检索");
        assertThat(issued.toString()).doesNotContain("案卷号", "馆内唯一");
        service.recheck(id, 1);
        assertThatThrownBy(() -> service.claimInput(id, 1)).isInstanceOf(BizIllegalException.class);
        verify(models).invocation(eq(9L), anyInt());
    }

    /**
     * 旧页面、条件变化以及配置不可用时都不能创建新构建。
     */
    @ParameterizedTest
    @ValueSource(strings = {"version", "fingerprint", "service", "document", "unreviewed"})
    void rejectsStalePreparation(String change) {
        var input = prepare();
        switch (change) {
            case "version" -> input.setExpectedVersion(3);
            case "fingerprint" -> input.setFingerprint("old");
            case "service" -> when(transport.isEnabled()).thenReturn(false);
            case "document" -> when(preflight.document(1, 10))
                    .thenReturn(new Document(10, 1, "归档", 442, 442L, 7L, now, 3));
            case "unreviewed" -> when(preflight.check(eq(source), any()))
                    .thenReturn(new Inspection(441L, List.of(), 9L, List.of("缺少审核题"), true, null));
        }
        assertThatThrownBy(() -> service.start(1, 241, command, input)).isInstanceOf(BizIllegalException.class);
        verify(builds, never()).insert(anyString(), anyLong(), anyString(), anyLong(), anyLong());
        verifyNoInteractions(audit);
    }

    /**
     * 在途构建有唯一租约和确切的章节顺序。
     */
    private Build running() {
        var frozen = candidate(binding(41, 10, null, null, false));
        frozen.setStatus("BUILDING");
        var task = new Build("build-41", 341, "index_41", 1, 10, 7, 8, "RUNNING", null, "lease", null, now, null, null);
        when(builds.get(task.id())).thenReturn(task);
        when(builds.chunks(task.id()))
                .thenReturn(List.of(new Chunk(0, "A", "[]", "first"), new Chunk(1, "B", "[]", "second")));
        return task;
    }

    /**
     * 回执不仅核对命中数量，也要逐片核验摘要、去重及有效序号。
     */
    @ParameterizedTest
    @ValueSource(strings = {"wrongIndex", "stale", "reversed", "duplicate", "missing", "unknown", "empty", "dimension"})
    void neverValidatesIncompleteOrMisboundOutput(String change) {
        var task = running();
        var first = new Verified(0, "first");
        var second = new Verified(1, "second");
        var proof =
                switch (change) {
                    case "reversed" -> List.of(second, first);
                    case "missing" -> List.of(first);
                    default -> List.of(first, second);
                };
        List<Integer> hits =
                switch (change) {
                    case "duplicate" -> List.of(1, 1);
                    case "unknown" -> List.of(2);
                    case "empty" -> List.of();
                    default -> List.of(1);
                };
        var receipt = new Receipt(
                "wrongIndex".equals(change) ? "other" : "index_41",
                "stale".equals(change) ? "old" : "proof-41",
                "dimension".equals(change) ? 0 : 384,
                proof,
                hits);
        service.apply(task, new Status(1, "SUCCEEDED", null, receipt));
        verify(builds).finish(task.id(), "lease", "FAILED", "INDEX_READBACK_MISMATCH", null, null, null);
        verifyNoInteractions(validations);
    }

    /**
     * 未完成或异常回执只推迟本次任务，不能重新创建尝试或推进发布。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "{}",
                "{\"runVersion\":1}",
                "{\"runVersion\":1,\"state\":\"RUNNING\"}",
                "{\"runVersion\":2,\"state\":\"SUCCEEDED\"}",
                "{\"runVersion\":1,\"state\":\"FAILED\",\"state\":\"SUCCEEDED\"}",
                "{\"runVersion\":\"1\",\"state\":\"FAILED\"}"
            })
    void defersUnknownQueueReceipt(String reply) {
        var task = running();
        when(builds.next()).thenReturn(task.id());
        var client = RestClient.builder()
                .baseUrl("http://127.0.0.1")
                .requestInterceptor((request, bytes, execution) -> {
                    // 原任务编号是唯一派发身份，不实际连接外部队列。
                    assertThat(request.getURI().getPath()).endsWith("/tasks/knowledge/build-41/1");
                    var response = new MockClientHttpResponse(reply.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
                    response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                    return response;
                })
                .build();
        new KnowledgeBuildDispatch(client, service).tick();
        verify(builds).postpone("build-41", "lease");
        verifyNoInteractions(validations);
    }

    /**
     * 只有首个成功写回的完整回执能推进验证，迟到重复回执不能二次受理。
     */
    @Test
    void onlyStartsValidationForTheWinningLease() {
        var task = running();
        var receipt = new Receipt(
                "index_41",
                "proof-41",
                384,
                List.of(new Verified(0, "first"), new Verified(1, "second")),
                List.of(1, 0));
        when(builds.finish(task.id(), "lease", "SUCCEEDED", null, 384, 2, "[1,0]"))
                .thenReturn(1, 0);
        when(builds.end(341, task.id(), "READY_FOR_VALIDATION")).thenReturn(1);
        var complete = new Status(1, "SUCCEEDED", null, receipt);
        service.apply(task, complete);
        service.apply(task, complete);
        verify(validations).afterBuild(source, task);
        verify(builds).end(341, task.id(), "READY_FOR_VALIDATION");
    }

    /**
     * 取消须绑定原版本并停止其验证，已取消代次不接受迟到成功。
     */
    @Test
    void cancelsOnlyTheFrozenAttempt() {
        var original = running();
        task(binding(41, 10, null, null, false), "BUILDING");
        var input = new KnowledgeReleaseCancelDTO();
        input.setExpectedVersion(4);
        input.setReason("重选文档");
        input.setFingerprint("other");
        assertThatThrownBy(() -> service.cancel(1, 241, command, input)).isInstanceOf(BizIllegalException.class);
        input.setFingerprint("proof-41");
        when(builds.cancel(341, 3)).thenReturn(1);
        assertThat(service.cancel(1, 241, command, input).getVersion()).isEqualTo(5);
        verify(builds).cancelAttempt("build-41");
        verify(validations).cancelCurrent(1, 341);
        verify(progress).refresh(1);
        var canceled =
                new Build("build-41", 341, "index_41", 1, 10, 7, 8, "CANCELED", null, "lease", null, now, null, null);
        when(builds.get(original.id())).thenReturn(canceled);
        service.apply(original, new Status(1, "SUCCEEDED", null, null));
        verify(builds, never()).finish(anyString(), anyString(), anyString(), any(), any(), any(), any());
    }
}
