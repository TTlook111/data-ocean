package com.dataocean.module.knowledge.entity.query;

import com.dataocean.common.PageQuery;
import com.dataocean.common.TextSearch;

import java.util.List;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 同一数据源下的标准题单筛选，文档范围与题目审核状态相互独立。
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class KnowledgeTestQuery extends PageQuery {

    /**
     * 匹配当前题干的关键词，长度不超过题目本身的上限。
     */
    @Size(max = 300)
    private String keyword;

    /**
     * 精确限定题目所属的文档，不限定文档修订。
     */
    private String documentId;

    /**
     * 跨页定位时限定单道题目，仍需同时符合原文档、关键词与状态条件。
     */
    private String testId;

    /**
     * 当前题目相对于文档确认修订的状态，未指定时查询全部。
     */
    @Pattern(regexp = "DRAFT|REVIEWED|REVIEW")
    private String state;

    /**
     * 先将全角空格转为分词边界，再按公共规则转义通配符。
     */
    public List<String> getKeywordTerms() {
        return TextSearch.terms(keyword == null ? null : keyword.replace('\u3000', ' '));
    }
}
