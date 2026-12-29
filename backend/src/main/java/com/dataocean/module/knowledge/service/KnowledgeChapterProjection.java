package com.dataocean.module.knowledge.service;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO.Section;
import com.dataocean.module.knowledge.service.KnowledgeDraftGenerationWire.Basis;
import com.dataocean.module.knowledge.service.KnowledgeReferences.Reference;

import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import tools.jackson.core.JacksonException;

import lombok.RequiredArgsConstructor;

/**
 * 对固定文档与同版治理修订发起一次内部核对。正文是否一致只使用 Python 决定。
 */
@Component
@RequiredArgsConstructor
public class KnowledgeChapterProjection {

    /**
     * 正文与依赖的版本、来源及禁止状态沿用发布检查。
     */
    private final KnowledgeReferences references;

    /**
     * 沿用机器身份，关闭内部服务时不降级为只校验引用。
     */
    @Qualifier("governancePythonClient")
    private final ObjectProvider<RestClient> worker;

    /**
     * @param original 去掉编辑备注的待核章节
     * @param facts 仅属于该节的确切主动依据和依赖
     */
    record Chapter(Section original, List<Basis> facts) {}

    /**
     * @param title 确认依据生成的章节名
     * @param body 不含编辑备注的正式正文
     * @param consistent 原章能否按本次依据确认
     * @param searchText 同节授权事实派生的召回文本，不向浏览器披露
     */
    public record Projection(String title, String body, Boolean consistent, String searchText) {}

    /**
     * 人工确认与候选构建都必须重新核实完整章节，不沿用浏览器预览的结论。
     */
    public List<Projection> review(Source source, List<Section> sections, List<Reference> refs) {
        var verified = references.readVerified(source, refs);
        var jobs = new ArrayList<Chapter>();
        for (int index = 0; index < sections.size(); index++) {
            // 依赖按原章节隔离，不能从邻节借用同名目标。
            var selected = new ArrayList<Basis>();
            for (var ref : refs) {
                if (ref.sectionIndex() == index) {
                    // 使用同一次授权读取的确切确认修订。
                    selected.add(new Basis(selected.size() + 1, ref.selected(), verified.get(ref)));
                }
            }
            if (selected.stream().noneMatch(Basis::selected)) {
                throw BizIllegalException.invalid("请为第 " + (index + 1) + " 节选择已确认治理依据");
            }
            var section = sections.get(index);
            jobs.add(new Chapter(new Section(section.getTitle(), section.getBody()), selected));
        }
        var client = worker.getIfAvailable();
        if (client == null) {
            throw BizIllegalException.state("章节核对服务未启用");
        }
        try {
            // 只传同版事实，不传模型凭据或人工备注。
            var bytes = client.post()
                    .uri("/internal/v1/knowledge/chapter-review")
                    .body(jobs)
                    .retrieve()
                    .body(byte[].class);
            var reply = bytes == null ? null : JsonCodec.readRequired(bytes, Projection[].class);
            if (reply == null || reply.length != jobs.size()) {
                throw BizIllegalException.state("章节核对结果数量不符");
            }
            for (var row : reply) {
                // JSON 解码已校验所有必填字段，这里只保留集合元素和正文边界检查。
                if (row == null
                        || row.title().isBlank()
                        || row.title().length() > 100
                        || row.body().isBlank()
                        || row.body().length() > 6000
                        || row.searchText().isBlank()
                        || row.searchText().length() > 8192) {
                    throw BizIllegalException.state("章节核对结果不完整");
                }
            }
            return List.of(reply);
        } catch (HttpClientErrorException invalid) {
            if (invalid.getStatusCode().value() == 422) {
                throw BizIllegalException.invalid("请核对治理依据、单位和筛选条件，过长的章节可拆分后再试");
            }
            throw BizIllegalException.state("章节核对暂不可用");
        } catch (RestClientException | JacksonException unavailable) {
            // 失败不得回显请求原文或继续确认。
            throw BizIllegalException.state("章节核对暂不可用");
        }
    }

    /**
     * 精确指出需要处理的原章节，不修改任何手工稿。
     */
    public List<Projection> requireConsistent(Source source, List<Section> sections, List<Reference> refs) {
        var results = review(source, sections, refs);
        for (int index = 0; index < results.size(); index++) {
            // 第一个不一致位置供编辑页直接定位。
            if (!results.get(index).consistent()) {
                throw BizIllegalException.invalid("第 " + (index + 1) + " 节与治理依据不一致，请在编辑页核对正文；新业务口径须先回治理确认");
            }
        }
        return results;
    }
}
