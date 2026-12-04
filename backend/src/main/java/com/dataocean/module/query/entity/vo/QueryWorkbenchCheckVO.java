package com.dataocean.module.query.entity.vo;

import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * 同次读取的来源资格与当前窗口的可读版本，响应不含问题、数据、说明或 SQL。
 */
@Data
@AllArgsConstructor
public class QueryWorkbenchCheckVO {

    /**
     * 本人当前可访问来源及新问题的提交资格。
     */
    private List<QueryWorkbenchSourceVO> sources;

    /**
     * 只列出本次请求中仍可读取的本人同源轮次。
     */
    private List<Turn> turns;

    /**
     * 可见快照的变更标识及必须立即收回的展示边界。
     */
    @Data
    @AllArgsConstructor
    public static class Turn {

        /**
         * 原轮次编号。
         */
        private String id;

        /**
         * 与详情同时生成的版本，用于判断是否需要重读正文。
         */
        private String readVersion;

        /**
         * 已交付的结果仍在保留期内。
         */
        private boolean liveResult;

        /**
         * 当前账号仍可查看本轮已核验结果的 SQL。
         */
        private boolean sqlVisible;
    }
}
