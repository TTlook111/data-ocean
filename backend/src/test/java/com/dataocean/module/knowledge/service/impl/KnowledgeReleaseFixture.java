package com.dataocean.module.knowledge.service.impl;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.infrastructure.persistence.OutboxMapper;
import com.dataocean.module.access.entity.vo.AccessScopeVO;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.iam.entity.vo.ImpactPreviewVO;
import com.dataocean.module.iam.entity.vo.MutationVO;
import com.dataocean.module.iam.service.AuthorizationGuard;
import com.dataocean.module.iam.service.MutationService;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.iam.service.ReviewService;
import com.dataocean.module.knowledge.entity.po.KnowledgeReleaseCandidatePO;
import com.dataocean.module.knowledge.mapper.KnowledgeBuildMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeBuildMapper.Build;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentDependencyMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper.Revision;
import com.dataocean.module.knowledge.mapper.KnowledgePublicationBatchMapper;
import com.dataocean.module.knowledge.mapper.KnowledgePublicationMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeReleaseCandidateMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeReleaseCandidateMapper.Scope;
import com.dataocean.module.knowledge.mapper.KnowledgeReleaseTaskMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeReleaseTaskMapper.Task;
import com.dataocean.module.knowledge.mapper.KnowledgeWithdrawalMapper;
import com.dataocean.module.knowledge.service.KnowledgeDocumentLinks;
import com.dataocean.module.knowledge.service.KnowledgeIndexProperties;
import com.dataocean.module.knowledge.service.KnowledgeReferences;
import com.dataocean.module.knowledge.service.KnowledgeVersionService.Binding;
import com.dataocean.module.model.service.ModelRegistry;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import tools.jackson.databind.json.JsonMapper;

/**
 * 用同一套文档、构建与授权快照串联发布、回退和使用控制，隔离数据库和外部服务。
 */
abstract class KnowledgeReleaseFixture {

    /**
     * 来源及发布锁。
     */
    final GovernanceCatalog catalog = mock(GovernanceCatalog.class);

    /**
     * 发布准备任务。
     */
    final KnowledgeReleaseTaskMapper tasks = mock(KnowledgeReleaseTaskMapper.class);

    /**
     * 构建代次与候选指针。
     */
    final KnowledgeBuildMapper builds = mock(KnowledgeBuildMapper.class);

    /**
     * 按文档保存的当前绑定及代数。
     */
    final KnowledgeReleaseCandidateMapper candidates = mock(KnowledgeReleaseCandidateMapper.class);

    /**
     * 冻结文档修订。
     */
    final KnowledgeDocumentMapper documents = mock(KnowledgeDocumentMapper.class);

    /**
     * 生效记录。
     */
    final KnowledgePublicationMapper bindings = mock(KnowledgePublicationMapper.class);

    /**
     * 批次和回退记录。
     */
    final KnowledgePublicationBatchMapper batches = mock(KnowledgePublicationBatchMapper.class);

    /**
     * 已声明的文档依赖与发布时的真实绑定。
     */
    final KnowledgeDocumentDependencyMapper dependencies = mock(KnowledgeDocumentDependencyMapper.class);

    /**
     * 已撤下的绑定。
     */
    final KnowledgeWithdrawalMapper withdrawals = mock(KnowledgeWithdrawalMapper.class);

    /**
     * 使用实际依赖查找和循环检测。
     */
    final KnowledgeDocumentLinks links = new KnowledgeDocumentLinks(documents, bindings, dependencies, withdrawals);

    /**
     * 发布之外的现行使用限制。
     */
    final KnowledgeVersionUse versionUse = mock(KnowledgeVersionUse.class);

    /**
     * 完成核实后才向来源同步处理状态。
     */
    final KnowledgeWithdrawalProgress progress = mock(KnowledgeWithdrawalProgress.class);

    /**
     * 逐题核验由独立测试覆盖。
     */
    final KnowledgeValidations validations = mock(KnowledgeValidations.class);

    /**
     * 存储回读另有独立的 HTTP 协议验证。
     */
    final KnowledgeIndexReadback indexes = mock(KnowledgeIndexReadback.class);

    /**
     * 记录预检与提交核实的范围。
     */
    final ReviewService reviews = mock(ReviewService.class);

    /**
     * 仅隔离命令持久化，实际执行写入回调。
     */
    final MutationService commands = mock(MutationService.class);

    /**
     * 提交后复核原身份。
     */
    final AuthorizationGuard guard = mock(AuthorizationGuard.class);

    /**
     * 运行时权限。
     */
    final PermissionService permissions = mock(PermissionService.class);

    /**
     * 当前数据源授权范围。
     */
    final AccessScopeService access = mock(AccessScopeService.class);

    /**
     * 实际生效的索引配置。
     */
    final KnowledgeIndexProperties settings = new KnowledgeIndexProperties();

    /**
     * 确认修订和禁止条件。
     */
    final KnowledgeReferences references = mock(KnowledgeReferences.class);

    /**
     * 向量模型的实际生效版本。
     */
    final ModelRegistry models = mock(ModelRegistry.class);

    /**
     * 记录成功切换的审计边界。
     */
    final AuditService audit = mock(AuditService.class);

    /**
     * 观察提交事件的对象和代次。
     */
    final OutboxMapper outbox = mock(OutboxMapper.class);

    /**
     * 按正式协议读写回执。
     */
    final JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 当前源的配置修订为 2，成功目录为 3。
     */
    final Source source = new Source(1, "检修记录", "ENABLED", 2L, 3L, 1, false, null, null, null, null);

    /**
     * 每个场景使用独立的写入身份。
     */
    final String command = UUID.randomUUID().toString();

    /**
     * 同一场景内所有代次使用同一个 UTC 时刻。
     */
    final LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

    /**
     * 以实际服务核对单篇文档的发布条件。
     */
    final KnowledgePublications publications = new KnowledgePublications(
            catalog,
            tasks,
            builds,
            candidates,
            bindings,
            batches,
            versionUse,
            links,
            progress,
            validations,
            indexes,
            reviews,
            commands,
            guard,
            permissions,
            access,
            settings,
            documents,
            references,
            models,
            audit,
            outbox,
            json);

    /**
     * 批次成员沿用单篇的真实检查和切换逻辑。
     */
    final KnowledgePublicationBatches group = new KnowledgePublicationBatches(
            catalog,
            publications,
            links,
            batches,
            bindings,
            documents,
            models,
            versionUse,
            reviews,
            commands,
            guard,
            audit,
            progress);

    /**
     * 基线允许发布，失败场景再独立撤销一项条件。
     */
    @BeforeEach
    void authorizePublisher() {
        var actor = new IamPrincipal(7L, 8L, "publisher", "知识管理员");
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(actor, null));
        when(permissions.has("releases.publish")).thenReturn(true);
        when(permissions.has("releases.view")).thenReturn(true);
        when(permissions.has("knowledge.view")).thenReturn(true);
        when(access.findSource(7, 1)).thenReturn(Optional.of(new AccessScopeVO(null, List.of(), List.of())));
        when(catalog.source(1, false)).thenReturn(source);
        when(catalog.source(1, true)).thenReturn(source);
        var preview = new ImpactPreviewVO();
        preview.setReviewToken("reviewed");
        when(reviews.preview(anyString(), anyString(), any(), any(), anyList(), anyList(), anyList()))
                .thenReturn(preview);
        when(commands.execute(anyString(), eq(command), anyString(), any(), any(), eq(false), eq(false), any()))
                .thenAnswer(call -> {
                    // 身份、版本、复核和写入顺序仍由正式服务判断。
                    return call.<Supplier<MutationVO>>getArgument(7).get();
                });
    }

    /**
     * 不把当前发布身份留给下一个测试。
     */
    @AfterEach
    void clearPublisher() {
        SecurityContextHolder.clearContext();
    }

    /**
     * 稳定身份跟随文档，修订、候选、构建和运行跟随绑定。
     */
    Binding binding(long id, long document, Long previous, Long active, boolean verified) {
        var binding = new Binding(
                id,
                document + 100,
                1,
                id + 200,
                id + 300,
                document,
                id + 400,
                2,
                "文档" + document,
                "build-" + id,
                "run-" + id,
                9,
                previous,
                active,
                "index_" + id,
                7,
                now,
                verified ? now : null,
                5);
        when(bindings.get(1, id)).thenReturn(binding);
        if (Long.valueOf(id).equals(active)) {
            // 回退后仍可读取原版本，但只有当前指针应命中活动查询。
            when(bindings.activeForDocument(1, document)).thenReturn(binding);
        }
        return binding;
    }

    /**
     * 取回正式绑定对应的原始成功构建，不允许跨候选替换。
     */
    KnowledgeReleaseCandidatePO candidate(Binding binding) {
        var candidate = new KnowledgeReleaseCandidatePO();
        candidate.setId(binding.candidateId());
        candidate.setScopeId(binding.scopeId());
        candidate.setTaskId(binding.taskId());
        candidate.setDocumentId(binding.documentId());
        candidate.setDocumentRevisionId(binding.documentRevisionId());
        candidate.setBaseBindingId(binding.previousBindingId());
        candidate.setBaseBindingEpoch(binding.bindingEpoch());
        candidate.setCurrentBuildId(binding.buildId());
        candidate.setCurrentValidationId(binding.validationId());
        candidate.setEmbeddingRevisionId(binding.embeddingRevisionId());
        candidate.setFingerprint("proof-" + binding.id());
        candidate.setTitle(binding.title());
        var build = new Build(
                binding.buildId(),
                binding.candidateId(),
                binding.collectionName(),
                1,
                binding.documentId(),
                7,
                8,
                "SUCCEEDED",
                null,
                null,
                now,
                now,
                384,
                2);
        when(builds.get(binding.buildId())).thenReturn(build);
        when(builds.candidate(1, binding.candidateId())).thenReturn(candidate);
        when(indexes.verify(
                        build, binding.documentRevisionId(), binding.embeddingRevisionId(), candidate.getFingerprint()))
                .thenReturn(2);
        return candidate;
    }

    /**
     * 版本四的准备任务已冻结题单和当前发布基础。
     */
    Task task(Binding binding, String state) {
        candidate(binding);
        var row = new Task(
                binding.taskId(),
                binding.documentId(),
                binding.documentRevisionId(),
                binding.candidateId(),
                binding.previousBindingId(),
                binding.title(),
                "proof-" + binding.id(),
                binding.buildId(),
                state,
                3,
                4,
                now);
        when(tasks.get(1, binding.taskId())).thenReturn(row);
        when(candidates.scope(1, binding.documentId()))
                .thenReturn(new Scope(binding.scopeId(), binding.previousBindingId(), binding.bindingEpoch()));
        when(documents.revision(binding.documentId(), binding.documentRevisionId()))
                .thenReturn(new Revision(binding.documentRevisionId(), binding.documentId(), 2, "{}", 7, now));
        return row;
    }
}
