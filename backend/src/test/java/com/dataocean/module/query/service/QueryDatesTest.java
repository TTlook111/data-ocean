package com.dataocean.module.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 根据固定北京时间核对普通说法和确实需要澄清的日期。
 */
class QueryDatesTest {

    /**
     * 短追问的完整补充必须重述原月，不能跨年改月或包含另一个统计范围。
     */
    @Test
    void requiresOneExplicitMatchingMonthInSupplement() {
        assertThat(QueryDates.restatesMonth(null, "2026年10月运费")).isFalse();
        assertThat(QueryDates.restatesMonth("那 10 月呢？", "2026 年 10 月的运费")).isTrue();
        assertThat(QueryDates.restatesMonth("2026年10月", "2026年10月运费")).isTrue();
        assertThat(QueryDates.restatesMonth("那10月呢", "10月的运费")).isFalse();
        assertThat(QueryDates.restatesMonth("那10月呢", "2026年11月的运费")).isFalse();
        assertThat(QueryDates.restatesMonth("2025年10月", "2026年10月运费")).isFalse();
        assertThat(QueryDates.restatesMonth("那10月呢", "2026年10月与9月比较")).isFalse();
        assertThat(QueryDates.restatesMonth("那10月呢", "只看北站")).isFalse();
        assertThat(QueryDates.restatesMonth("那13月呢", "2026年13月运费")).isFalse();
        assertThat(QueryDates.restatesMonth("那0月呢", "2026年0月运费")).isFalse();
    }

    /**
     * 数值排序与实际日期范围各自生效，不把月份退化为模型猜测的起止日。
     */
    @Test
    void keepsCalendarBoundariesWhenSortingMeasures() {
        var today = LocalDate.of(2026, 12, 19);
        assertThat(QueryDates.requestedMonth("2026 年 11 月，按金额从高到低取前三", today)).isEqualTo(YearMonth.of(2026, 11));
        assertThat(QueryDates.requestedMonth("2026年11月按件数从少到多", today)).isEqualTo(YearMonth.of(2026, 11));
        assertThat(QueryDates.requestedDay("2026-11-02 从低到高排名", today)).isEqualTo(LocalDate.of(2026, 11, 2));
        assertThat(QueryDates.requestedMonth("从2026年11月到今天，金额从高到低", today)).isNull();
        assertThat(QueryDates.requestedMonth("从2026年11月到12月，按数量从多到少", today)).isNull();
    }

    /**
     * 分离调整口径和自然月，保留紧邻月份、其他范围及排除指令带来的不确定性。
     */
    @Test
    void separatesMeasureQualifierFromCalendarBoundary() {
        var today = LocalDate.of(2026, 12, 19);
        var month = YearMonth.of(2026, 11);
        var original = "2026年11月各机组扣除损耗之前的发电量";
        var qualifier = "扣除损耗之前";
        assertThat(QueryDates.requestedMonth(original, today, qualifier)).isEqualTo(month);
        assertThat(QueryDates.requestedMonth("校准之后的能耗，统计上个月", today, "校准之后")).isEqualTo(month);
        assertThat(QueryDates.requestedMonth(original, today)).isNull();
        assertThat(QueryDates.requestedMonth(original, today, "之前")).isNull();
        assertThat(QueryDates.requestedMonth(original, today, "校准之前")).isNull();
        assertThat(QueryDates.requestedMonth("示例" + original, today, qualifier)).isNull();
        assertThat(QueryDates.requestedMonth(original + "，不含北站", today, qualifier))
                .isNull();
        assertThat(QueryDates.requestedMonth("2026年11月之前的能耗", today, "月之前")).isNull();
        assertThat(QueryDates.requestedMonth("2026年11月结束之前的能耗", today, "结束之前")).isNull();
        assertThat(QueryDates.requestedMonth("2026年11月 结束之前的能耗", today, "结束之前")).isNull();
        assertThat(QueryDates.requestedMonth("校准之后 上个月", today, "校准之后")).isNull();
        assertThat(QueryDates.requestedMonth(original + "和2026年12月", today, qualifier))
                .isNull();
    }

    /**
     * 中英文的前天一致，周一作为自然周起点，两个日子不会合并。
     */
    @Test
    void resolvesUnambiguousCalendarLanguage() {
        var sunday = LocalDate.of(2026, 11, 22);
        assertThat(QueryDates.singleRelativeDay("前天的库存", sunday)).isEqualTo(LocalDate.of(2026, 11, 20));
        assertThat(QueryDates.singleRelativeDay("the day before yesterday", sunday))
                .isEqualTo(LocalDate.of(2026, 11, 20));
        assertThat(QueryDates.singleRelativeDay("这周五", sunday)).isEqualTo(LocalDate.of(2026, 11, 20));
        assertThat(QueryDates.singleRelativeDay("上周五", sunday)).isEqualTo(LocalDate.of(2026, 11, 13));
        assertThat(QueryDates.singleRelativeDay("前天到今天", sunday)).isNull();
        assertThat(QueryDates.singleRelativeDay("截至前天", sunday)).isNull();
    }

    /**
     * 完整单日只从原话取值，并服从后来补充的明确日期。
     */
    @Test
    void readsAnExactUserDateWithoutTreatingExamplesAndRangesAsSingleDays() {
        var anchor = LocalDate.of(2026, 11, 22);
        var exact = LocalDate.of(2026, 11, 19);
        assertThat(QueryDates.requestedDay("业务日改为2026-11-19，其他条件不变", anchor)).isEqualTo(exact);
        assertThat(QueryDates.requestedDay("查2026年11月19日的出库量", anchor)).isEqualTo(exact);
        assertThat(QueryDates.requestedDay("2026/11/18的库存", "2026/11/19", anchor))
                .isEqualTo(exact);
        assertThat(QueryDates.requestedDay("2026-11-18的库存", "改查昨天", anchor)).isEqualTo(anchor.minusDays(1));
        assertThat(QueryDates.requestedDay("20号的库存", "这个月", anchor)).isEqualTo(anchor.withDayOfMonth(20));
        assertThat(QueryDates.requestedDay("2026-11-19的库存", "改查20号", anchor)).isNull();
        assertThat(QueryDates.requestedDay("从2026-11-17到2026-11-19的走势", anchor)).isNull();
        assertThat(QueryDates.requestedDay("排除2026-11-19的库存", anchor)).isNull();
        assertThat(QueryDates.requestedDay("查2026-11-19之前的库存", anchor)).isNull();
        assertThat(QueryDates.requestedDay("只查SKU-2026-11-19", anchor)).isNull();
        assertThatThrownBy(() -> QueryDates.requestedDay("查2026-02-30的库存", anchor))
                .isInstanceOf(QueryFailure.class);
    }

    /**
     * 逐日统计不把已核实的起止日期当成另一项业务筛选，不能顺带丢弃日期旁的对象。
     */
    @Test
    void recognizesOnlyAnExactRestatementOfTheVerifiedWindow() {
        var range = "2026年11月9日至15日";
        var question = range + "，一号线每天的能耗分别是多少？";
        var dates = new QueryDates.DateSelection(null, QueryDates.abbreviatedDayRange(question), null);
        assertThat(dates.repeats(range)).isTrue();
        assertThat(dates.repeats("2026年11月9日到14日")).isFalse();
        assertThat(dates.repeats("排除" + range)).isFalse();
        assertThat(dates.repeats(range + "一号线")).isFalse();
        assertThat(dates.repeats(null)).isFalse();
        assertThat(new QueryDates.DateSelection(null, null, null).repeats(range))
                .isFalse();
        assertThat(QueryRequestedScope.repeatsVerifiedDate(
                        new QueryProtocol.RequestedTerm(question, range, null, "INCLUDE"), dates))
                .isTrue();
        assertThat(QueryRequestedScope.repeatsVerifiedDate(
                        new QueryProtocol.RequestedTerm(question, range, null, "EXCLUDE"), dates))
                .isFalse();
    }

    /**
     * 占比的补充时间句只复述已核实整月，指定字段、排除和其他月份仍交给范围校验。
     */
    @Test
    void distinguishesCalendarMonthFromOtherTerms() {
        var question = "当月所有任务中，延期的占几成？看2026年11月。";
        var month = QueryDates.requestedMonth(question, LocalDate.of(2026, 12, 19));
        var term = new QueryProtocol.RequestedTerm("看2026年11月", "2026年11月", null, "INCLUDE");
        assertThat(QueryDates.repeatsMonth(term, month)).isTrue();
        assertThat(QueryDates.repeatsMonth(term, month.minusMonths(1))).isFalse();
        assertThat(QueryDates.repeatsMonth(term, null)).isFalse();
        assertThat(QueryDates.repeatsMonth(null, month)).isFalse();
        assertThat(QueryDates.repeatsMonth(new QueryProtocol.RequestedTerm(null, "2026年11月", null, "INCLUDE"), month))
                .isFalse();
        assertThat(QueryDates.repeatsMonth(new QueryProtocol.RequestedTerm("区域", "东区", null, "INCLUDE"), month))
                .isFalse();
        assertThat(QueryDates.repeatsMonth(new QueryProtocol.RequestedTerm("项目", "2026年11月", null, "INCLUDE"), month))
                .isFalse();
        assertThat(QueryDates.repeatsMonth(new QueryProtocol.RequestedTerm("11月", "11月", null, "INCLUDE"), month))
                .isFalse();
        assertThat(QueryDates.repeatsMonth(new QueryProtocol.RequestedTerm("批次", "2026年11月", "批次", "INCLUDE"), month))
                .isFalse();
        assertThat(QueryDates.repeatsMonth(new QueryProtocol.RequestedTerm("排除", "2026年11月", null, "EXCLUDE"), month))
                .isFalse();
        assertThat(QueryDates.repeatsMonth(
                        new QueryProtocol.RequestedTerm("修改", null, null, "INCLUDE", "SUPPLEMENT", "REMOVE"), month))
                .isFalse();
        assertThat(QueryDates.repeatsMonth(new QueryProtocol.RequestedTerm("修改", null, null, "INCLUDE"), month))
                .isFalse();
    }

    /**
     * 省略结束日的年月时，补充业务区域也不能把区间压成起始日。
     */
    @Test
    void keepsAbbreviatedDayRangeWhenAnAnswerSuppliesOnlyTheRegion() {
        var anchor = LocalDate.of(2026, 11, 22);
        var question = "同一个区域，2026 年 11 月 17 日到 20 日的逐日净能耗呢？用折线图展示。";

        assertThat(QueryDates.requestedDay(question, anchor)).isNull();
        assertThat(QueryDates.requestedDay(question, "装配区", anchor)).isNull();
        assertThat(QueryDates.requestedDay(question, "装配区", anchor, false)).isEqualTo(LocalDate.of(2026, 11, 17));
        assertThat(QueryDates.abbreviatedDayRange(question))
                .isEqualTo(new QueryDates.DayRange(LocalDate.of(2026, 11, 17), LocalDate.of(2026, 11, 20)));
        assertThatThrownBy(() -> QueryDates.abbreviatedDayRange("查询2026年11月17日至31日的净能耗"))
                .isInstanceOf(QueryFailure.class);
        assertThat(QueryDates.abbreviatedDayRange("对比2026年11月17日到20日、21日到24日的净能耗"))
                .isNull();
        assertThat(QueryDates.abbreviatedDayRange("查2026年11月17日到20日、21日到24日的净能耗"))
                .isNull();
        assertThat(QueryDates.abbreviatedDayRange(question + "\n补充：日期改到18日")).isNull();
    }

    /**
     * 口语日号缺月时提醒，实际仓库序号不应触发日期澄清。
     */
    @Test
    void distinguishesBareDayFromWarehouseAndCalendarDate() {
        assertThat(QueryDates.needsMonth("20号还有多少原味燕麦奶？")).isTrue();
        assertThat(QueryDates.needsMonth("二十号的库存")).isTrue();
        assertThat(QueryDates.needsMonth("查11月20号的库存")).isFalse();
        assertThat(QueryDates.needsMonth("查20号仓的库存")).isFalse();
        assertThat(QueryDates.needsMonth("查 2026-11-20 日末库存")).isFalse();
        assertThat(QueryDates.singleRelativeDay("20号的库存\n补充：这个月", LocalDate.of(2026, 11, 22)))
                .isEqualTo(LocalDate.of(2026, 11, 20));
        assertThat(QueryDates.singleRelativeDay("这个月 20 号仓的库存", LocalDate.of(2026, 11, 22)))
                .isNull();
    }

    /**
     * 对象编号不触发日期澄清，也不能授权 SQL 采用编号对应的日期。
     */
    @Test
    void keepsBusinessIdentifiersSeparateFromDates() {
        var anchor = LocalDate.of(2026, 12, 6);
        assertThat(QueryDates.needsMonth("查12号设备的耗电量")).isFalse();
        assertThat(QueryDates.needsMonth("设备 12 号的耗电量")).isFalse();
        assertThat(QueryDates.requestedDay("查本月12号产线的产量", anchor)).isNull();
        assertThat(QueryDates.requestedMonth("查2026年12月12号产线的产量", anchor)).isEqualTo(YearMonth.from(anchor));
        assertThat(QueryDates.requestedDay("查本月12号的产量", anchor)).isEqualTo(anchor.withDayOfMonth(12));
        assertThat(QueryDates.needsMonth("查询12号的签收量")).isTrue();
        assertThat(QueryDates.requestedDay("查昨天12号设备的耗电量", anchor)).isEqualTo(anchor.minusDays(1));
        assertThat(new QuerySql().requestsDate("线路 12 号的签收量")).isFalse();
        assertThat(new QuerySql().requestsDate("查本月12号产线的产量")).isTrue();
        assertThat(new QuerySql().requestsDate("查12号的签收量")).isTrue();
    }

    /**
     * 整期只绑定唯一明确月份，避免把上上月和多月统计改成上个月。
     */
    @Test
    void bindsOnlyOneUnambiguousMonth() {
        var anchor = LocalDate.of(2026, 12, 6);
        var november = YearMonth.of(2026, 11);
        assertThat(QueryDates.requestedMonth("本月的产量合计", anchor)).isEqualTo(YearMonth.of(2026, 12));
        assertThat(QueryDates.requestedMonth("这个月数据合计", LocalDate.of(2027, 1, 1)))
                .isEqualTo(YearMonth.of(2027, 1));
        assertThat(QueryDates.requestedMonth("本月12日的物流签收量", anchor)).isNull();
        assertThat(QueryDates.requestedMonth("上个月净实收", anchor)).isEqualTo(november);
        assertThat(QueryDates.requestedMonth("2026年11月净实收", anchor)).isEqualTo(november);
        assertThat(QueryDates.requestedMonth("上上个月净实收", anchor)).isNull();
        assertThat(QueryDates.requestedMonth("上个月和本月的净实收", anchor)).isNull();
        assertThat(QueryDates.requestedMonth("2026年11月和12月的净实收", anchor)).isNull();
        assertThat(QueryDates.requestedMonth("SKU-2026-11 还有多少", anchor)).isNull();
    }

    /**
     * 两期结构保留用户指定的基数，重复引用的月份不会把对比重写成连续区间。
     */
    @Test
    void recognizesTwoMonthsAndTheirComparisonDirection() {
        var anchor = LocalDate.of(2026, 12, 6);
        assertThat(QueryDates.monthComparison("2026 年 10 月和 11 月的净实收分别是多少？以 10 月为基准，11 月差了多少钱，涨跌幅是多少？", anchor))
                .isEqualTo(new QueryMonthComparison(YearMonth.of(2026, 10), YearMonth.of(2026, 11)));
        assertThat(QueryDates.monthComparison("10 月比 11 月少了多少钱？", anchor))
                .isEqualTo(new QueryMonthComparison(YearMonth.of(2026, 11), YearMonth.of(2026, 10)));
        assertThat(QueryDates.monthComparison("对比 2025年12月和2026年1月的净实收，以12月为基准。", anchor))
                .isEqualTo(new QueryMonthComparison(YearMonth.of(2025, 12), YearMonth.of(2026, 1)));
        assertThat(QueryDates.monthComparison("10月和11月净实收合计", anchor)).isNull();
        assertThat(QueryDates.monthComparison("10月和11月每日净实收对比", anchor)).isNull();
    }

    /**
     * 仅指定月份的短问由同源历史确定年份，明确新业务条件的提问仍进入常规规划。
     */
    @Test
    void usesPriorBusinessYearForPureMonthFollowup() {
        var prior = new QueryProtocol.TimeSelection(
                new QueryProtocol.Field("cash", "posted_day"), "RANGE", "2025-10-01", "2025-10-31", false);
        assertThat(QueryDates.followupMonth("那11月呢？", prior)).isEqualTo(YearMonth.of(2025, 11));
        assertThat(QueryDates.followupMonth("那先只查 2026年10月，继续用刚才的口径。", prior)).isEqualTo(YearMonth.of(2026, 10));
        assertThat(QueryDates.followupMonth("那11月的退款呢？", prior)).isNull();
        assertThat(QueryDates.followupMonth("那11月呢？", null)).isNull();
        // 独立回指保留原年份，不允许从有其他要求的句子中截取换月。
        var goal = new QueryProtocol.QueryGoal(null, null, null, null, null, null, null, null, null, null, "同一个站点");
        var intent = new QueryProtocol.Intent("查询", List.of(), true, "SCOPE", "站点", null, goal);
        assertThat(QueryDates.referencedMonth("同一个站点，9 月份呢？", intent, prior)).isEqualTo(YearMonth.of(2025, 9));
        assertThat(QueryDates.referencedMonth("同一个站点，9 月份的工时呢？", intent, prior)).isNull();
        assertThat(QueryDates.referencedMonth("不查同一个站点，9 月份呢？", intent, prior)).isNull();
    }

    /**
     * 自然周追问不覆盖含明确星期或其他条件的普通问法。
     */
    @Test
    void recognizesPreviousWeekOnlyInPureFollowUp() {
        assertThat(QueryDates.previousWeekFollowup("那上周呢？")).isTrue();
        assertThat(QueryDates.previousWeekFollowup("那么上个星期的呢？")).isTrue();
        assertThat(QueryDates.previousWeekFollowup("那上周五呢？")).isFalse();
        assertThat(QueryDates.previousWeekFollowup("那上周只查二号仓")).isFalse();
        assertThat(QueryDates.previousMonday(LocalDate.of(2026, 11, 24))).isEqualTo(LocalDate.of(2026, 11, 16));
    }
}
