package com.dataocean.module.knowledge.service;

import com.dataocean.common.Ids;
import com.dataocean.common.PageQuery;
import com.dataocean.common.PageVO;
import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.exception.ErrorCode;
import com.dataocean.infrastructure.Fingerprints;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.knowledge.entity.po.KnowledgeReleaseCandidatePO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeReleasePreflightVO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeTestVO;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper.Document;
import com.dataocean.module.knowledge.mapper.KnowledgeReleaseCandidateMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeTestMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeTestMapper.ReviewedTest;
import com.dataocean.module.model.service.ModelRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import cn.hutool.crypto.digest.DigestUtil;
import lombok.RequiredArgsConstructor;

/**
 * 检查首个事项进入构建所需的确切文档、题目和模型配置。
 */
@Service
@RequiredArgsConstructor
public class KnowledgeReleasePreflight {

    /**
     * 当前成功目录只读快照。
     */
    private final GovernanceCatalog catalog;

    /**
     * 文档指针及冻结依赖。
     */
    private final KnowledgeDocumentMapper documents;

    /**
     * 已审核标准题以原修订绑定文档。
     */
    private final KnowledgeTestMapper tests;

    /**
     * 按当前权威治理版本重新核对。
     */
    private final KnowledgeReferences references;

    /**
     * 向量节点来自系统配置。
     */
    private final ModelRegistry models;

    /**
     * 读取类型化题目覆盖点。
     */
    private final JsonCodec json;

    /**
     * 当前单文档范围的实际生效绑定。
     */
    private final KnowledgeReleaseCandidateMapper candidates;

    /**
     * 生成与密钥轮换无关的预检输入摘要。
     */
    private final Fingerprints fingerprints;

    /**
     * 仅提供当前源的已确认文档选项。
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PageVO<KnowledgeTestVO.DocumentOption> options(long source, String keyword, PageQuery page) {
        catalog.source(source, false);
        String search = keyword == null ? "" : keyword.strip();
        return PageVO.from(documents.releaseOptions(page.toFixedOrderMpPage(), source, search), option -> {
            // 使用确认时的标题，草稿改名不会改变发布选择。
            return new KnowledgeTestVO.DocumentOption(
                    Long.toString(option.documentId()), option.title(), Ids.text(option.revisionId()));
        });
    }

    /**
     * 读取已保存事实，列出缺题、依据变化与模型分配问题。
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public KnowledgeReleasePreflightVO inspect(long source, long id) {
        var origin = catalog.source(source, false);
        var document = document(source, id);
        var result = check(origin, document);
        String title = document.title();
        Integer revisionNumber = null;
        if (result.documentRevision() != null) {
            // 直达选项即使不在下拉当前页，也显示其确认名称。
            var revision = documents.revision(id, result.documentRevision());
            revisionNumber = revision.revision();
            title = json.read(revision.content(), KnowledgeDocumentVO.Content.class)
                    .getTitle();
        }
        var scope = candidates.scope(source, id);
        Long baseBinding = scope == null ? null : scope.activeBindingId();
        return new KnowledgeReleasePreflightVO(
                Long.toString(id),
                title,
                Ids.text(result.documentRevision()),
                revisionNumber,
                Ids.text(baseBinding),
                baseBinding == null ? null : candidates.bindingRevision(source, baseBinding),
                result.documentReady(),
                result.testRevisions().size(),
                Ids.text(result.embeddingRevision()),
                result.inputFingerprint(),
                result.issues());
    }

    /**
     * 在业务事务内定位同源文档，读取和创建均使用相同的资源边界。
     */
    public Document document(long source, long id) {
        var doc = documents.get(source, id);
        if (doc == null) {
            // 用同源条件解析文档，越界编号不得进入发布准备。
            throw BizIllegalException.missing();
        }
        return doc;
    }

    /**
     * 检查文档本身能否作为发布范围，题单与模型另在构建前核对。
     */
    public List<String> documentIssues(Source origin, Document doc) {
        return documentIssues(origin, doc, new ArrayList<>());
    }

    /**
     * 覆盖检查复用刚核验的同一份引用，避免二次读取与变更串版。
     */
    private List<String> documentIssues(Source origin, Document doc, List<KnowledgeReferences.Reference> verified) {
        var issues = new ArrayList<String>();
        boolean sourceReady =
                "ENABLED".equals(origin.lifecycle()) && !origin.scopePending() && origin.snapshotId() != null;
        if (!sourceReady) {
            // 停用或待核对的来源无法提供当前文档依据。
            issues.add("当前数据源未启用或没有适用的成功目录");
        }
        if (doc.confirmedRevisionId() == null) {
            // 只接受已确认的正文版本。
            issues.add("请先确认可用于发布的文档修订");
        } else if (sourceReady) {
            try {
                // 依据来自当前目录和文档的固定治理引用。
                var captured = documents.references(doc.confirmedRevisionId());
                references.verify(origin, captured);
                verified.addAll(captured);
            } catch (BizIllegalException rejected) {
                // 治理细节由具备相应权限的页面提供。
                issues.add("当前治理依据需要重新核对");
            }
        }
        return issues;
    }

    /**
     * 在读快照或来源事务锁内收集同一确认对应的全部构建输入。
     */
    public Inspection check(Source origin, Document doc) {
        // 文档依据与题单问题分别展示，保存任务只看前者。
        var verified = new ArrayList<KnowledgeReferences.Reference>();
        var issues = documentIssues(origin, doc, verified);
        boolean documentReady = issues.isEmpty();
        var reviewed = doc.confirmedRevisionId() == null
                ? List.<ReviewedTest>of()
                : tests.reviewed(origin.id(), doc.id(), doc.confirmedRevisionId());
        var testRevisions = doc.confirmedRevisionId() == null ? List.<Long>of() : relatedTests(reviewed, issues);
        if (documentReady && doc.confirmedRevisionId() != null) {
            // 正文引用的每个指标都必须由该修订自己的能力题核对。
            var questions = reviewed.stream()
                    .map(row -> json.read(row.content(), KnowledgeTestVO.Content.class))
                    .toList();
            var required = verified.stream()
                    .filter(ref -> "METRIC".equals(ref.kind()))
                    .map(ref -> Long.toString(ref.targetId()))
                    .distinct()
                    .toList();
            for (var id : required) {
                // 比较稳定目标，不能凭题干表述或使用相似公式的另一道题替代。
                if (questions.stream()
                        .noneMatch(question -> "CAPABILITY".equals(question.getCoverage())
                                && ("METRIC".equals(question.getMode())
                                                && question.getMetricRule() != null
                                                && id.equals(
                                                        question.getMetricRule().getMetricId())
                                        || "NUMERIC".equals(question.getMode())
                                                && question.getCountRule() != null
                                                && id.equals(
                                                        question.getCountRule().getMetricId())))) {
                    issues.add("指标 " + id + " 缺少已审核的对应能力题");
                }
            }
            if (!required.isEmpty()
                    && questions.stream()
                            .noneMatch(question -> "EXPLANATION".equals(question.getMode())
                                    && "BOUNDARY".equals(question.getCoverage())
                                    && question.getExpectedAction() != null
                                    && !"KNOWLEDGE_DELIVERED".equals(question.getExpectedAction()))) {
                issues.add("缺少预期澄清、拒答或知识不足且不得执行 SQL 的边界题");
            }
        }
        Long embedding = null;
        try {
            // 只核对当前配置选择，模型调用和取用由后续构建任务执行。
            long revision = models.requireBinding("rag-embedding");
            models.verifyActive(revision);
            embedding = revision;
        } catch (BizIllegalException rejected) {
            // 模型问题留在构建预检中，准备任务仍可保存。
            issues.add("知识检索向量化节点未分配可用模型");
        }
        String inputFingerprint = null;
        if (issues.isEmpty()) {
            // 对确认、题单、模型和基础绑定生成摘要，构建事务会重算并核对。
            var scope = candidates.scope(origin.id(), doc.id());
            var basis = new Basis(
                    origin.id(),
                    doc.id(),
                    doc.confirmedRevisionId(),
                    testRevisions,
                    embedding,
                    scope == null ? null : scope.activeBindingId(),
                    scope == null ? 0 : scope.bindingEpoch());
            inputFingerprint = DigestUtil.sha256Hex(fingerprints.canonical(basis, false));
        }
        return new Inspection(
                doc.confirmedRevisionId(),
                testRevisions,
                embedding,
                List.copyOf(issues),
                documentReady,
                inputFingerprint);
    }

    /**
     * 记录本次查验看到的确切输入，写入候选前不重新读取可变题单。
     */
    public record Inspection(
            Long documentRevision,
            List<Long> testRevisions,
            Long embeddingRevision,
            List<String> issues,
            boolean documentReady,
            String inputFingerprint) {}

    /**
     * 恢复验证沿用已审核题覆盖要求，明确针对正式绑定的确切正文。
     */
    public List<Long> requireRelatedTests(long source, long document, long revision) {
        return requireCoverage(tests.reviewed(source, document, revision));
    }

    /**
     * 回退只接受目标文档修订的完整审核题单，且必须与原候选及真实逐题运行完全一致。
     */
    public void requireRollbackTests(long source, long document, long revision, List<Long> frozen, List<Long> passed) {
        var applicable = requireCoverage(tests.rollbackReviewed(source, document, revision));
        if (!applicable.equals(frozen) || !applicable.equals(passed)) {
            // 任一新增、替换或缺失题目都不能靠其他版本的通过成绩补足。
            throw new BizIllegalException(ErrorCode.DEPENDENCY_STALE, "直接上一版的相关已审核题单已变化");
        }
    }

    /**
     * 普通验证和回退共用题目覆盖要求，只区分各自允许取用的审核记录。
     */
    private List<Long> requireCoverage(List<ReviewedTest> reviewed) {
        var issues = new ArrayList<String>();
        var ids = relatedTests(reviewed, issues);
        if (!issues.isEmpty()) {
            // 缺少任一类关键题都不得放行。
            throw new BizIllegalException(ErrorCode.KNOWLEDGE_NOT_READY, String.join("；", issues));
        }
        return ids;
    }

    /**
     * 核对关键能力与使用边界，并按修订编号生成稳定的题单。
     */
    private List<Long> relatedTests(List<ReviewedTest> reviewed, List<String> issues) {
        var content = reviewed.stream()
                .map(test -> json.read(test.content(), KnowledgeTestVO.Content.class))
                .toList();
        if (content.stream()
                .noneMatch(test -> ("NUMERIC".equals(test.getMode()) || "METRIC".equals(test.getMode()))
                        && "CAPABILITY".equals(test.getCoverage()))) {
            issues.add("缺少已审核的关键能力数值题");
        }
        if (content.stream()
                .noneMatch(test -> "EXPLANATION".equals(test.getMode()) && "BOUNDARY".equals(test.getCoverage()))) {
            issues.add("缺少已审核的使用边界说明题");
        }
        return reviewed.stream().map(ReviewedTest::revisionId).sorted().toList();
    }

    /**
     * 固定可提交的全部依赖。首次登记范围不改变同一基础绑定。
     */
    private record Basis(
            long source,
            long document,
            long documentRevision,
            List<Long> testRevisions,
            long embeddingRevision,
            Long baseBindingId,
            long baseBindingEpoch) {}

    /**
     * 构建及验证均核对当前采用的候选，以原不可变修订为准。
     */
    public void verifyFrozen(Source source, long document, KnowledgeReleaseCandidatePO candidate, List<Long> tests) {
        var check = check(source, document(source.id(), document));
        if (!Objects.equals(candidate.getDocumentRevisionId(), check.documentRevision())) {
            // 修订变化后需要明确调整发布目标。
            throw new BizIllegalException(ErrorCode.DEPENDENCY_STALE, "文档确认修订已变化，请调整发布范围");
        }
        var scope = candidates.scope(source.id(), document);
        if (!check.issues().isEmpty()
                || !Objects.equals(candidate.getEmbeddingRevisionId(), check.embeddingRevision())
                || !Objects.equals(candidate.getBaseBindingId(), scope.activeBindingId())
                || candidate.getBaseBindingEpoch() != scope.bindingEpoch()
                || !tests.equals(check.testRevisions())) {
            // 旧构建结果不能转移到不同的数据或题单依据。
            throw new BizIllegalException(
                    ErrorCode.DEPENDENCY_STALE,
                    check.issues().isEmpty() ? "候选依据已变化，请重新核对并创建任务" : String.join("；", check.issues()));
        }
    }
}
