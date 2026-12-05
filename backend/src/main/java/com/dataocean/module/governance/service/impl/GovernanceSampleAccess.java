package com.dataocean.module.governance.service.impl;

import com.dataocean.module.access.entity.vo.AccessScopeVO;
import com.dataocean.module.access.service.AccessScopeService;
import com.dataocean.module.access.service.OutputRuleSupport;
import com.dataocean.module.datasource.mapper.GovernanceCatalogMapper.Column;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.governance.mapper.GovernanceControlMapper;
import com.dataocean.module.governance.mapper.GovernanceSampleMapper.Attempt;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/**
 * 治理样本及其建议沿用实时数据源授权和条目使用控制。
 */
@Component
@RequiredArgsConstructor
class GovernanceSampleAccess {

    /**
     * 补充识别显式凭据、联系资料及身份字段；实际返回值仍须经过只读层遮盖。
     */
    private static final Pattern SENSITIVE = Pattern.compile("(?i)密码|口令|密钥|令牌|身份证|证件号|手机号|电话号码|个人邮箱|银行卡|姓名|收货地址|住址|"
            + "\\b(?:password|passwd|secret|token|phone|mobile|e[ _-]?mail|"
            + "(?:api|private)[ _-]?key|(?:identity|id)[ _-]?(?:card|number)|"
            + "bank[ _-]?(?:account|card)|(?:customer|employee|recipient|home)[ _-](?:name|address))\\b");

    /**
     * 只有金额通用名且没有来源注释时，无法判断它是否属于受限采购金额。
     */
    private static final Pattern UNSPECIFIED_AMOUNT =
            Pattern.compile("(?i)(?:unit[ _-]?)?(?:price|cost|amount)|单价|价格|成本|金额");

    /**
     * 权威人员数据源授权及适用输出规则。
     */
    private final AccessScopeService access;

    /**
     * 已禁止使用的表和字段。
     */
    private final GovernanceControlMapper controls;

    /**
     * 回看已有样本时核对当下的实际结构。
     */
    private final GovernanceCatalog catalog;

    /**
     * 读取业务行需要数据源授权；无法执行当次输出限制时只使用结构和说明。
     */
    Optional<AccessScopeVO> readableScope(long user, long source) {
        return access.findSource(user, source).filter(scope -> scope.getRules().stream()
                // 采样继续使用原有的采购遮盖能力，问数支持的规则不自动开放样本。
                .allMatch(rule -> OutputRuleSupport.matches(rule.getContent(), OutputRuleSupport.PROCUREMENT)));
    }

    /**
     * 当前目录字段还须通过使用控制及敏感名称识别。
     */
    boolean allowsField(long source, long object, Column column, boolean restrictProcurement) {
        String label = (column.name() + " " + Objects.toString(column.sourceComment(), ""))
                .replaceAll("([a-z0-9])([A-Z])", "$1 $2")
                .replace('_', ' ');
        boolean restrictedAmount = restrictProcurement
                && (OutputRuleSupport.procurementValue(label)
                        || UNSPECIFIED_AMOUNT.matcher(column.name()).matches()
                                && Objects.toString(column.sourceComment(), "").isBlank());
        return !SENSITIVE.matcher(label).find()
                && !restrictedAmount
                && !controls.blocked(source, object, "COLUMN", column.columnId());
    }

    /**
     * 样本进入建议后，回看或继续生成均复核当前使用资格。
     */
    boolean allowsResult(long user, long source, long object, List<Attempt> rounds) {
        var fields = rounds.stream()
                .filter(Attempt::delivered)
                .map(Attempt::fieldId)
                .distinct()
                .toList();
        if (fields.isEmpty()) {
            // 未交付样本的普通建议沿用其原来的可见范围。
            return true;
        }
        var scope = readableScope(user, source);
        if (scope.isEmpty()) {
            // 授权撤回或规则无法执行时，先停止回看含样本依据的建议。
            return false;
        }
        boolean restrictProcurement = !scope.get().getRules().isEmpty();
        var entry = catalog.current(catalog.source(source, false), object);
        return entry != null
                && fields.stream().allMatch(field -> {
                    // 按实际采样字段复核现行目录和限制。
                    var column = entry.column(field);
                    return column != null && allowsField(source, object, column, restrictProcurement);
                });
    }
}
