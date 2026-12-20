package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.access.entity.vo.OutputRuleVO;
import com.dataocean.module.access.service.OutputRuleSupport;
import com.dataocean.module.datasource.service.GovernanceCatalog.Column;
import com.dataocean.module.datasource.service.GovernanceCatalog.Entry;
import com.dataocean.module.governance.entity.vo.GovernanceFactVO;
import com.dataocean.module.governance.entity.vo.GovernanceTargetVO;
import com.dataocean.module.query.entity.vo.QueryColumnVO;
import com.dataocean.module.query.entity.vo.QueryDataVO;
import com.dataocean.module.query.service.QueryProtocol.Field;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.json.JsonMapper;

/**
 * 问数首条链路的确定性输出限制与版本回查不依赖模型判断。
 */
class QueryOutputTest {

    /**
     * 实际编译使用的业务输出规则。
     */
    private final QueryOutput output = new QueryOutput();

    /**
     * 单元格 JSON 按应用现有类型化解析方式读取。
     */
    private final JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 配置预览与问数沿用同一正文语义，确认过的标点和换行不改变判定。
     */
    @ParameterizedTest
    @ValueSource(strings = {"不得返回商品采购成本或采购单价", " 不得返回商品采购成本\n或采购单价．。 "})
    void executesTheContentRecognizedInRulePreview(String content) {
        assertThat(OutputRuleSupport.queryExecutable(content)).isTrue();
        assertThatCode(() -> output.checkSupported(List.of(rule(1, content)))).doesNotThrowAnyException();
    }

    /**
     * 按真实字段编号阻断投影，字段名和解释改写后权限仍然一致。
     */
    @Test
    void deniesAnArbitraryProtectedFieldByCatalogIdentity() {
        var protectedField = new Field("factory", "num1");
        var publicField = new Field("factory", "num2");
        var entry = new Entry(
                4,
                1,
                false,
                null,
                List.of(
                        new Column(121, 130, "num1", "decimal", false, "", 1),
                        new Column(122, 131, "num2", "decimal", false, "", 2)));
        var rules = List.of(rule(1, "不得返回字段：121"));
        var basis = new QueryCorpus.Basis(
                null,
                null,
                0,
                "",
                Map.of("factory", new QueryCorpus.Table(entry, Map.of())),
                Map.of(),
                Map.of(),
                Map.of(protectedField, "保密读数", publicField, "公开读数"));

        assertThat(OutputRuleSupport.queryExecutable("不得返回字段：9223372036854775808"))
                .isFalse();
        assertThatThrownBy(() -> output.checkProjection(rules, basis, List.of(protectedField, publicField)))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("PERMISSION_DENIED");
        assertThatCode(() -> output.checkProjection(rules, basis, List.of(publicField)))
                .doesNotThrowAnyException();
    }

    /**
     * 电话限制按完整正文识别，普通销售口径和日期仍可交付。
     */
    @Test
    void appliesTheCustomerPhoneRuleWithoutAddingAnotherRestriction() {
        var rules = List.of(rule(1, " 不得返回客户联系电话。 "));
        assertThat(OutputRuleSupport.queryExecutable(rules.get(0).getContent())).isTrue();
        assertThat(output.requestPolicies(rules)).containsExactly("CUSTOMER_PHONE");
        assertThat(OutputRuleSupport.queryExecutable("不得返回客户联系电话，但可下载")).isFalse();
    }

    /**
     * 无电话列名的结果也要核验实际值和 JSON 键值的语义。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "+1 (202) 555-0142",
                "售后联络：＋１（２０２）５５５－０１６８",
                "联系人回拨：139 0000 0123",
                "客户联系电话为 555-0106",
                "{\"customerPhone\":\"555-0106\"}",
                "[{\"buyer_contact\":{\"telephone\":{\"local\":\"555-0106\"}}}]",
            })
    void deniesCustomerPhoneValuesInsideUnrelatedColumns(String value) {
        var data = new QueryDataVO();
        data.setRows(List.of(List.of(value)));
        var rules = List.of(rule(1, "不得返回客户联系电话"));
        assertThatThrownBy(() -> output.checkResult(rules, data, json)).isInstanceOf(BizIllegalException.class);
        assertThatCode(() -> output.checkResult(List.of(rule(2, OutputRuleSupport.PROCUREMENT)), data, json))
                .doesNotThrowAnyException();
    }

    /**
     * 即使列名和当前标签都不含电话，真实源注释也能拦截相应投影。
     */
    @Test
    void blocksPhoneProjectionByConfirmedSourceMetadata() {
        var field = new Field("support", "service_reference");
        var label = "服务参考号";
        var column = new Column(12, 12, field.column(), "varchar", false, "客户联系电话", 1);
        var table =
                new QueryCorpus.Table(new Entry(10, 1, false, null, List.of(column)), Map.of(field.column(), label));
        var basis = new QueryCorpus.Basis(
                null, null, 0, "", Map.of(field.table(), table), Map.of(), Map.of(), Map.of(field, label));
        var rules = List.of(rule(1, OutputRuleSupport.CUSTOMER_PHONE));

        assertThatThrownBy(() -> output.checkProjection(rules, basis, List.of(field)))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("PERMISSION_DENIED");
        assertThatCode(() -> output.checkProjection(rules, basis, List.of())).doesNotThrowAnyException();
    }

    /**
     * 文字澄清与导出共用的结果元数据都按号码和实际电话标签复核。
     */
    @Test
    void filtersTextAndResultMetadataWithoutBlockingBusinessDates() {
        var rules = List.of(rule(1, OutputRuleSupport.CUSTOMER_PHONE));
        var data = new QueryDataVO();
        data.setRows(List.of(List.of("2026-11-20", "195.00")));
        data.setColumns(List.of(new QueryColumnVO("date", "业务日期"), new QueryColumnVO("value", "净销售额")));
        data.setUnit("元");
        data.setScope("2026-11-20 至 2026-11-21");
        assertThatCode(() -> output.checkResult(rules, data, json)).doesNotThrowAnyException();

        // 受限值不能通过图表或 CSV 使用的范围和列名释放。
        data.setScope("售后联系方式 +1 (202) 555-0142");
        assertThatThrownBy(() -> output.checkResult(rules, data, json)).isInstanceOf(BizIllegalException.class);
        data.setScope(null);
        data.setColumns(List.of(new QueryColumnVO("text", "客户联系电话")));
        assertThatThrownBy(() -> output.checkResult(rules, data, json)).isInstanceOf(BizIllegalException.class);

        assertThat(output.readableClarification(rules, "是指联系电话 555-0106 吗？")).isEqualTo("请补充想查询的业务范围。");
        assertThat(output.readableClarification(rules, "是查 11 月 20 日还是 21 日？")).isEqualTo("是查 11 月 20 日还是 21 日？");
    }

    /**
     * 一条不能执行的限制就阻断适用的整组规则，不能只采用已认识的部分。
     */
    @Test
    void deniesUnknownContentAlongsideAnExecutableRule() {
        String unknown = "不得返回商品采购成本或采购单价，但允许导出";
        assertThat(OutputRuleSupport.queryExecutable(unknown)).isFalse();
        assertThatThrownBy(
                        () -> output.requestPolicies(List.of(rule(1, OutputRuleSupport.PROCUREMENT), rule(2, unknown))))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("PERMISSION_DENIED");
    }

    /**
     * 采购值不能交付，作为业务过滤条件时仍核对实际投影。
     */
    @Test
    void usesActualOutputLineage() {
        var rules = List.of(rule(1, "不得返回商品采购成本或采购单价"));
        assertThat(output.requestPolicies(rules)).containsExactly("PROCUREMENT");
        var cost = new Field("sku", "cost_amount");
        var quantity = new Field("inventory", "remaining");
        var basis = new QueryCorpus.Basis(
                null, null, 0, "", Map.of(), Map.of(), Map.of(), Map.of(cost, "商品进货成本", quantity, "可售数量"));
        assertThatThrownBy(() -> output.checkProjection(rules, basis, List.of(cost)))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("PERMISSION_DENIED");
        assertThatCode(() -> output.checkProjection(rules, basis, List.of(quantity)))
                .doesNotThrowAnyException();
    }

    /**
     * 同一规则的新修订会使之前的结果交付签名失效。
     */
    @Test
    void refusesUnknownRulesAndChangesSignatureOnRevision() {
        var old = rule(1, "不得返回商品采购成本或采购单价");
        var replacement = rule(2, old.getContent());
        assertThat(output.signature(List.of(old))).isNotEqualTo(output.signature(List.of(replacement)));
        assertThatThrownBy(() -> output.checkSupported(List.of(rule(3, "仅交付归并并脱敏的数据"))))
                .isInstanceOf(QueryFailure.class)
                .hasMessage("PERMISSION_DENIED");
    }

    /**
     * 采购金额出现在普通文本列时仍执行限制，未配置规则的来源可正常返回。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "商品采购单价为 12.00 元",
                "采购成本：１２．５元",
                "进价十二元",
                "Purchase unit price = USD 12",
                "{\"采购单价\":12.00,\"币种\":\"CNY\"}",
                "[{\"purchaseUnitPrice\":{\"amount\":\"12.00\"}}]",
                "{\"采购单价\":{\"年份\":2026,\"amount\":12.00}}",
                "{\"采购单价\":{\"year\":{\"amount\":12.00}}}",
                "{\"采购单价\":{\"year\":\"人民币 2026\"}}",
                "{\"采购单价\":{\"date\":20261199}}",
                "{\"采购单价\":[{\"year\":2026,\"value\":12.00}]}"
            })
    void blocksExplicitProcurementValuesInTextCells(String text) {
        var data = new QueryDataVO();
        data.setRows(List.of(List.of(text)));
        var rules = List.of(rule(1, "不得返回商品采购成本或采购单价"));

        assertThatThrownBy(() -> output.checkResult(rules, data, json)).isInstanceOf(BizIllegalException.class);
        assertThatCode(() -> output.checkResult(List.of(), data, json)).doesNotThrowAnyException();
    }

    /**
     * 普通名称及日期保留原值，即使位于采购业务说明中也不视为金额。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "Cost Center A",
                "[审批中",
                "{普通文本",
                "采购价格2026年版本，仅登记审批进度。",
                "采购单价：2026-11-26 生效",
                "{\"cost_center\":12,\"采购价格版本\":2026}",
                "{\"采购单价\":null}",
                "{\"采购单价\":{\"year\":2026,\"生效日期\":20261126}}",
                "[{\"purchaseUnitPrice\":[{\"businessYear\":\"2026\",\"effectiveDate\":\"2026-11-26\"}]}]"
            })
    void allowsDatesAndOrdinaryJsonValues(String text) {
        var data = new QueryDataVO();
        data.setRows(List.of(List.of(text)));
        var rules = List.of(rule(1, "不得返回商品采购成本或采购单价"));

        assertThatCode(() -> output.checkResult(rules, data, json)).doesNotThrowAnyException();
    }

    /**
     * 模拟当前服务给出的实际规则修订。
     */
    private OutputRuleVO rule(int version, String content) {
        return new OutputRuleVO("1", "采购限制", content, version, Instant.EPOCH);
    }

    /**
     * 投影的受保护身份可能只出现在确认名称、原列或含义中，每一种都必须阻止交付。
     */
    @ParameterizedTest
    @ValueSource(strings = {"physical", "label", "fact", "businessName", "meaning", "public", "unknown"})
    void verifiesAllContactMetadata(String key) {
        var field = new Field("device", "physical".equals(key) ? "customerPhone" : "ref");
        var column = new Column(8, 10, field.column(), "varchar", false, "", 1);
        var entry = new Entry(1, 1, false, null, List.of(column));
        var fact = new GovernanceFactVO(
                new GovernanceTargetVO("1", "COLUMN", "8"),
                "8",
                1,
                "10",
                "fact".equals(key) ? "客户联系电话" : "设备标识",
                json.mapper().createObjectNode().put(key, "客户联系电话"),
                List.of());
        var basis = new QueryCorpus.Basis(
                null,
                null,
                0,
                "",
                Map.of("device", new QueryCorpus.Table(entry, Map.of())),
                Map.of(),
                Map.of("COLUMN:8", fact),
                Map.of(field, "label".equals(key) ? "客户联系电话" : "标识"));
        var rules = List.of(rule(1, OutputRuleSupport.CUSTOMER_PHONE));
        if ("public".equals(key)) {
            assertThatCode(() -> output.checkProjection(rules, basis, List.of(field)))
                    .doesNotThrowAnyException();
        } else if ("unknown".equals(key)) {
            var other = new Field("device", "not_in_catalog");
            assertThatThrownBy(() -> output.checkProjection(List.of(rule(2, "不得返回字段：8")), basis, List.of(other)))
                    .hasMessage("PERMISSION_DENIED");
        } else {
            assertThatThrownBy(() -> output.checkProjection(rules, basis, List.of(field)))
                    .hasMessage("PERMISSION_DENIED");
        }
    }

    /**
     * 受保护内容不得经表头、单位或转义后的嵌套 JSON 泄露，空联系方式不构成真实号码。
     */
    @Test
    void inspectsFullResultBeforeReturningIt() {
        var rules = List.of(rule(1, OutputRuleSupport.CUSTOMER_PHONE));
        var data = new QueryDataVO();
        String phone = "+1 (202) 555-0142";
        assertThatCode(() -> output.checkResult(rules, data, json)).doesNotThrowAnyException();
        assertThatThrownBy(() -> output.checkResult(List.of(rule(2, "未知规则")), data, json))
                .isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> output.checkDisclosure(rules, phone)).isInstanceOf(QueryFailure.class);
        data.setUnit(phone);
        assertThatThrownBy(() -> output.checkResult(rules, data, json)).isInstanceOf(BizIllegalException.class);
        data.setUnit(null);
        for (var field : List.of(
                new QueryColumnVO("customerPhone", "标识"),
                new QueryColumnVO(phone, "标识"),
                new QueryColumnVO("field", phone))) {
            data.setColumns(List.of(field));
            assertThatThrownBy(() -> output.checkResult(rules, data, json)).isInstanceOf(BizIllegalException.class);
        }
        data.setColumns(null);
        data.setRows(List.of(List.of("[true,1,{\"customerPhone\":null},[\"设备\"]]")));
        assertThatCode(() -> output.checkResult(rules, data, json)).doesNotThrowAnyException();
        data.setRows(List.of(List.of(
                "[\"安全\",[\"\\u0031\\u0033\\u0039\\u0030\\u0030\\u0030\\u0030\\u0030\\u0031\\u0032\\u0033\"]]")));
        assertThatThrownBy(() -> output.checkResult(rules, data, json)).isInstanceOf(BizIllegalException.class);
    }
}
