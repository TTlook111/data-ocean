package com.dataocean.module.knowledge.service;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.module.knowledge.mapper.KnowledgeBuildMapper;
import com.dataocean.module.knowledge.mapper.KnowledgePublicationMapper;
import com.dataocean.module.knowledge.mapper.KnowledgeReleaseCandidateMapper;
import com.dataocean.module.knowledge.service.KnowledgeVersionService.Binding;

import java.util.List;
import java.util.Objects;

import org.apache.ibatis.annotations.AutomapConstructor;
import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

/**
 * 对问数提供生效入口及固定索引证据。绑定的使用资格仍由版本服务核对。
 */
@Service
@RequiredArgsConstructor
public class KnowledgeQueryIndex {

    /**
     * 扫描同源发布的当前入口。
     */
    private final KnowledgePublicationMapper publications;

    /**
     * 取发布所固定的候选输入指纹。
     */
    private final KnowledgeReleaseCandidateMapper candidates;

    /**
     * 读取索引构建及实际持久化的片段。
     */
    private final KnowledgeBuildMapper builds;

    /**
     * 按发布编号继续回读当前入口，逐项核权的顺序由调用方保持。
     */
    public List<Binding> current(long source, Long before, int pageSize) {
        return publications
                .current(new Page<>(1, pageSize, false), source, null, "", "", before)
                .getRecords();
    }

    /**
     * 冻结绑定的已验证片段。不完整的索引返回空集合，由调用方登记技术失败。
     */
    public List<Chunk> verifiedChunks(Binding binding) {
        var build = builds.get(binding.buildId());
        var chunks = chunks(binding);
        if (build == null || chunks.isEmpty() || !Objects.equals(build.verifiedChunks(), chunks.size())) {
            // 不能把持久化缺失的片段当成完整索引提交。
            return List.of();
        }
        return chunks;
    }

    /**
     * 回读固定候选的构建指纹，候选不存在时没有可用索引身份。
     */
    public String fingerprint(Binding binding) {
        var candidate = candidates.selectById(binding.candidateId());
        return candidate == null ? null : candidate.getFingerprint();
    }

    /**
     * 回看已召回片段的固定正文和摘要，绑定须先经过当前使用控制。
     */
    public List<Chunk> chunks(Binding binding) {
        return builds.chunks(binding.buildId());
    }

    /**
     * 构建代次的不可变片段。
     *
     * @param ordinal 代次内顺序
     * @param body 已核对的正文
     * @param evidence 固定治理引用的结构化记录
     * @param digest 片段内容的验证摘要
     * @param searchText 新代次独立的向量及重排文本，旧代次为空
     */
    public record Chunk(int ordinal, String body, String evidence, String digest, String searchText) {

        /**
         * 持久层完整回读构建时的五个字段，不按新规则重建旧代次。
         */
        @AutomapConstructor
        public Chunk {}

        /**
         * 已有的正文向量代次没有独立的检索文本。
         */
        public Chunk(int ordinal, String body, String evidence, String digest) {
            this(ordinal, body, evidence, digest, null);
        }
    }
}
