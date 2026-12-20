package com.dataocean.module.query.service;

import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.TemporalAdjusters;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 把含义唯一的日常日期说法换算为提问时区内的单个业务日。
 */
final class QueryDates {

    /**
     * 已经声明了日历日期或月份时，不用相对词覆盖该日期。
     */
    private static final Pattern CALENDAR_DATE =
            Pattern.compile("(?:[0-9]{4}[-/.][0-9]{1,2}|[0-9]{1,2}[-/][0-9]{1,2}(?![0-9])|"
                    + "[0-9一二三四五六七八九十]{1,3}\\s*月(?!奶)|[本上这下](?:个)?月)");

    /**
     * “号”可表示编号，后接名词时保留为业务对象，由当前来源解析。
     */
    private static final String DAY_END =
            "(?=\\s*(?:$|[，。！？、,;；:：.!?）)]|的|当天|当日|那天|还有|" + "有多少|是多少|至|到|之前|之后|以前|以后|以来|上午|下午|晚上|早上|凌晨))";

    /**
     * 只接受完整的日历日期，避开编码中的数字片段。
     */
    private static final Pattern FULL_DATE =
            Pattern.compile("(?<![A-Za-z0-9_./-])(?:([0-9]{4})([-/.])([0-9]{1,2})\\2([0-9]{1,2})"
                    + "|([0-9]{4})\\s*年\\s*([0-9]{1,2})\\s*月\\s*([0-9]{1,2})\\s*(?:日|号" + DAY_END + "))"
                    + "(?![A-Za-z0-9_/-]|\\.[0-9])");

    /**
     * 完整起始日期后的同月结束日，例如 11 月 17 日到 20 日。
     */
    private static final Pattern ABBREVIATED_RANGE_END =
            Pattern.compile("\\s*(?:至|到|—|–|~|～)\\s*([0-9]{1,2})\\s*(?:日|号" + DAY_END + ")");

    /**
     * 日号的左侧需要明确的语句边界或时间引导，避免把“对象 12 号”当成日期。
     */
    private static final String DAY_START =
            "(?:^|(?<=[，。！？、,;；:：.!?（(])|" + "(?<=查|查询|看|统计|截至|从|至|到|在|是|按|改为|那|月|月的))\\s*";

    /**
     * 业务日期允许的日号范围。
     */
    private static final String ARABIC_DAY = "[1-9]|[12][0-9]|3[01]";

    /**
     * 只有明确日号时，缺少月份和对话依据才需要澄清。
     */
    private static final Pattern DAY_ONLY = dayPattern(ARABIC_DAY + "|[一二三]?十[一二三四五六七八九]?|[一二三四五六七八九]");

    /**
     * 澄清答“这个月”后，用原日号绑定具体日期。
     */
    private static final Pattern THIS_MONTH = Pattern.compile("(?:这(?:个)?月|本月)");

    /**
     * 同时识别相对月和无年份的月份，避免从多个月份里只挑出可直接绑定的一个。
     */
    private static final Pattern MONTH = Pattern.compile("上上(?:个)?月|上(?:个)?月|[本这下前](?:个)?月"
            + "|(?<![A-Za-z0-9_./-])([0-9]{4})(?:\\s*年\\s*([0-9]{1,2})\\s*月|[-/]([0-9]{1,2})(?![0-9/-]))"
            + "|[0-9一二三四五六七八九十]{1,3}\\s*月(?!奶)");

    /**
     * 原问明确给出的阿拉伯数字日号。
     */
    private static final Pattern NUMBERED_DAY = dayPattern(ARABIC_DAY);

    /**
     * “日”具有明确的日期语义，“号”须满足两侧的时间语法。
     */
    private static Pattern dayPattern(String numeral) {
        return Pattern.compile("(?<![\\w-])(" + numeral + ")\\s*日|" + DAY_START + "(" + numeral + ")\\s*号" + DAY_END);
    }

    /**
     * 优先匹配较长的相对日表达，星期分支使用明确的自然周。
     */
    private static final Pattern RELATIVE_DAY =
            Pattern.compile("(?iu)大前天|前天|昨天|昨日|今天|今日|明天|明日|后天|\\b(?:the\\s+)?day before yesterday\\b|"
                    + "\\btwo days ago\\b|\\b(?:yesterday|today|tomorrow)\\b|"
                    + "(?:上|本|这)(?:周|星期)[一二三四五六日天]");

    /**
     * “截至”及“从某天到某天”表达时间边界，常见的指标排序方向不构成时间区间。
     */
    private static final Pattern PERIOD = Pattern.compile("截至|从(?!\\s*(?:高到低|低到高|多到少|少到多|大到小|小到大)).{0,32}(?:至|到)"
            + "|同比|环比|对比|比较|相比|(?i:\\b(?:since|until|through)\\b)");

    /**
     * 排除、示例和边界说明中的日期不能直接确定等值条件。
     */
    private static final Pattern NON_POINT_DATE = Pattern.compile(
            "(?i)不查|不要|排除|不含|不包括|([以之][前后])|以外|之外|示例|例如|比如" + "|\\b(?:not|except|excluding|before|after)\\b");

    /**
     * 只识别独立改变时间到上一个自然周的短追问。
     */
    private static final Pattern PREVIOUS_WEEK_FOLLOWUP =
            Pattern.compile("^\\s*(?:那(?:么)?\\s*)?上(?:周|个星期)(?:的)?(?:呢)?[？?。.!！\\s]*$");

    /**
     * 明确只改变自然周，其余语义由当前已确认口径决定。
     */
    static boolean previousWeekFollowup(String question) {
        return PREVIOUS_WEEK_FOLLOWUP.matcher(question).matches();
    }

    /**
     * 单个数字月份可带年份，重复回指不算额外的月份。
     */
    private static final String NUMBERED_MONTH = "(?<![A-Za-z0-9_./-])(?:(\\d{4})\\s*年\\s*)?([0-9]{1,2})\\s*月(?!奶)";

    /**
     * 要分别作答的月份、明显的比较提示，以及明确指定的基期。
     */
    private static final Pattern MONTH_REFERENCE =
            Pattern.compile(NUMBERED_MONTH + "|(?<![A-Za-z0-9_./-])(\\d{4})[-/]([0-9]{1,2})(?![0-9/-])");

    /**
     * 识别按日展开的要求，避免误用整月对比口径。
     */
    private static final Pattern DAILY_MONTH_BREAKDOWN = Pattern.compile("每天|每日|逐日|按天|按日");

    /**
     * 识别月份比较意图，区分多月对照与普通日期范围。
     */
    private static final Pattern MONTH_COMPARISON = Pattern.compile("分别|比较|对比|相比|相差|差额|差了|涨跌|涨幅|跌幅|多了|少了|环比|基准");

    /**
     * 提取问题中明确指定的基准月份。
     */
    private static final Pattern MONTH_BASE =
            Pattern.compile("(?:以|按)\\s*" + NUMBERED_MONTH + "\\s*(?:为|作为)?\\s*(?:基准|基期|基数)");

    /**
     * 按“甲月比乙月”的语序识别比较方向。
     */
    private static final Pattern MONTH_VERSUS =
            Pattern.compile(NUMBERED_MONTH + "\\s*(?:比|相比|相较于)\\s*" + NUMBERED_MONTH);

    /**
     * 只有明确切月、未给新指标和业务筛选的短问，才沿用整份历史口径。
     */
    private static final Pattern MONTH_FOLLOWUP = Pattern.compile("^\\s*(?:那(?:么)?\\s*)?(?:先?只(?:查|看)\\s*)?"
            + NUMBERED_MONTH + "(?:份)?\\s*(?:呢|[，,]\\s*(?:继续|仍然)?用刚才的口径)?[？?。.!！\\s]*$");

    /**
     * 从原话确认两个自然月和基准月，禁止把明确的多月比较压成一次合计。
     */
    static QueryMonthComparison monthComparison(String question, LocalDate anchor) {
        if (question == null
                || !MONTH_COMPARISON.matcher(question).find()
                || FULL_DATE.matcher(question).find()
                || NON_POINT_DATE.matcher(question).find()
                || DAILY_MONTH_BREAKDOWN.matcher(question).find()) {
            // 具体日期、排除范围及按日比较沿用原流程。
            return null;
        }
        var candidates = new LinkedHashSet<YearMonth>();
        var reference = MONTH_REFERENCE.matcher(question);
        int year = anchor.getYear();
        while (reference.find()) {
            // 未重复写年份的月份沿用问题中最近一次明确写出的年份。
            String explicitYear = reference.group(2) == null ? reference.group(3) : reference.group(1);
            if (explicitYear != null) {
                year = Integer.parseInt(explicitYear);
            }
            var month = reference.group(2) == null ? reference.group(4) : reference.group(2);
            if (explicitYear == null
                    && candidates.stream().anyMatch(prior -> prior.getMonthValue() == Integer.parseInt(month))) {
                // “以 12 月为基准”可以回指已明确写出年份的同名月份。
                continue;
            }
            candidates.add(validMonth(year, month));
        }
        if (candidates.size() < 2) {
            // 只有两个可核验的月份才能形成对比。
            return null;
        }
        if (candidates.size() > 2) {
            throw QueryFailure.invalidParameter();
        }
        var base = candidates.stream().min(YearMonth::compareTo).orElseThrow();
        var specified = MONTH_BASE.matcher(question);
        var versus = MONTH_VERSUS.matcher(question);
        if (specified.find()) {
            // 明确指认的基准优先，基准必须是本题两个统计月份之一。
            base = referenceMonth(candidates, specified.group(1), specified.group(2));
        } else if (versus.find()) {
            // “11 月比 10 月”以“比”之后的月份为基期。
            base = referenceMonth(candidates, versus.group(3), versus.group(4));
        }
        var target = new LinkedHashSet<>(candidates);
        target.remove(base);
        return new QueryMonthComparison(base, target.iterator().next());
    }

    /**
     * 只在两个候选中存在唯一的对应月份时采用文中基准。
     */
    private static YearMonth referenceMonth(Set<YearMonth> candidates, String year, String month) {
        var matching = candidates.stream()
                .filter(value -> value.getMonthValue() == Integer.parseInt(month)
                        && (year == null || value.getYear() == Integer.parseInt(year)))
                .toList();
        if (matching.size() != 1) {
            throw QueryFailure.invalidParameter();
        }
        return matching.get(0);
    }

    /**
     * 无同源核验结果时也能识别短追问，以便准确提示缺少前文。
     */
    static boolean asksOnlyMonth(String question) {
        return question != null && MONTH_FOLLOWUP.matcher(question).matches();
    }

    /**
     * 去掉理解节点已经定位的独立回指，只有剩余原话完整符合换月要求时才沿用原计划。
     */
    static YearMonth referencedMonth(
            String question, QueryProtocol.Intent intent, QueryProtocol.TimeSelection previous) {
        if (intent == null
                || intent.scopeReference() == null
                || intent.goal() == null
                || intent.conditions() == null
                || !intent.conditions().isEmpty()
                || intent.ambiguity() != null && !"SCOPE".equals(intent.ambiguity())) {
            // 其他条件、缺少成员或指标歧义必须沿用一般核对。
            return null;
        }
        var prefix = intent.goal().referenceClause();
        var text = question.strip();
        if (prefix == null
                || !prefix.endsWith(intent.scopeReference())
                || !text.startsWith(prefix)
                || intent.goal().ranked()
                || intent.goal().memberCount() != null) {
            return null;
        }
        var tail = text.substring(prefix.length()).stripLeading();
        // 不从中间截断包含否定、多个维度或其他变更的语句。
        return !tail.isEmpty() && "，,\n".indexOf(tail.charAt(0)) >= 0
                ? followupMonth(tail.substring(1), previous)
                : null;
    }

    /**
     * 仅有月份的追问，在补充中明确给出同一个完整年月时才可按补充独立理解。
     */
    static boolean restatesMonth(String question, String supplement) {
        if (supplement == null || question == null) {
            return false;
        }
        var original = MONTH_FOLLOWUP.matcher(question);
        var stated = MONTH_REFERENCE.matcher(supplement);
        if (!original.matches() || !stated.find() || stated.group(1) == null) {
            // 裸月份或其他日期表达没有确定的完整年月。
            return false;
        }
        int month = Integer.parseInt(stated.group(2));
        return month >= 1
                && month <= 12
                && month == Integer.parseInt(original.group(2))
                && (original.group(1) == null || original.group(1).equals(stated.group(1)))
                && !stated.find();
    }

    /**
     * 无年份的追问以亲历的同源月份为准，不从提问当天猜年份。
     */
    static YearMonth followupMonth(String question, QueryProtocol.TimeSelection previous) {
        if (question == null || previous == null || previous.start() == null || previous.end() == null) {
            return null;
        }
        var match = MONTH_FOLLOWUP.matcher(question);
        if (!match.matches()) {
            return null;
        }
        if (match.group(1) != null) {
            return validMonth(Integer.parseInt(match.group(1)), match.group(2));
        }
        try {
            var start = YearMonth.from(LocalDate.parse(previous.start()));
            var end = YearMonth.from(LocalDate.parse(previous.end()));
            if (start.getYear() == end.getYear()) {
                return validMonth(start.getYear(), match.group(2));
            }
            // 跨年旧范围只有明确对应到其中一端时才可沿用年份。
            return referenceMonth(Set.of(start, end), null, match.group(2));
        } catch (DateTimeException | QueryFailure invalid) {
            return null;
        }
    }

    /**
     * 错误月份不会作为范围条件进入数据库。
     */
    private static YearMonth validMonth(int year, String month) {
        try {
            return YearMonth.of(year, Integer.parseInt(month));
        } catch (DateTimeException invalid) {
            throw QueryFailure.invalidParameter();
        }
    }

    /**
     * 原请求接受日所在自然周之前的周一，周日由调用者按七日计算。
     */
    static LocalDate previousMonday(LocalDate anchor) {
        return anchor.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(1);
    }

    /**
     * 只解析用户明确指定的一个自然月，日级及多期比较仍按各自口径处理。
     */
    static YearMonth requestedMonth(String question, LocalDate anchor) {
        return requestedMonth(question, anchor, null);
    }

    /**
     * 原文中的调整前后可能修饰度量。只有意图已指出独立的口径短语时，才按其原文位置区分。
     */
    static YearMonth requestedMonth(String question, LocalDate anchor, String qualifier) {
        if (question == null
                || FULL_DATE.matcher(question).find()
                || DAY_ONLY.matcher(question).find()
                || PERIOD.matcher(question).find()) {
            // 多个统计范围及具体日不能压成整月。
            return null;
        }
        var match = MONTH.matcher(question);
        if (!match.find() || restrictsMonth(question, qualifier, match.start(), match.end())) {
            return null;
        }
        String reference = match.group();
        String year = match.group(1);
        String month = match.group(2) != null ? match.group(2) : match.group(3);
        if (match.find()) {
            // 多个候选月份交给比较或其他日期流程，不挑选其中一个。
            return null;
        }
        if (year == null) {
            // 相对月份只依据原请求业务日；没有年份的裸月份仍按既有流程处理。
            return relativeMonth(reference, anchor);
        }
        try {
            return YearMonth.of(Integer.parseInt(year), Integer.parseInt(month));
        } catch (DateTimeException invalid) {
            throw QueryFailure.invalidParameter();
        }
    }

    /**
     * 只豁免一个与月份分离且逐字命中的度量方向词。排除、示例和第二处边界仍保持原有限制。
     */
    private static boolean restrictsMonth(String question, String qualifier, int monthStart, int monthEnd) {
        var modifier = NON_POINT_DATE.matcher(question);
        if (!modifier.find()) {
            return false;
        }
        if (qualifier == null
                || modifier.group(1) == null
                || qualifier.length() <= modifier.group().length()) {
            // 仅凭“之前”二字不能证明它修饰度量。
            return true;
        }
        var start = modifier.end() - qualifier.length();
        if (!question.startsWith(qualifier, start)) {
            return true;
        }
        boolean separate = start > monthEnd
                        && !question.substring(monthEnd, start).isBlank()
                || modifier.end() < monthStart
                        && !question.substring(modifier.end(), monthStart).isBlank();
        return !separate || modifier.find();
    }

    /**
     * 月份词条只有完整复述已确认年月时才能移交日期绑定，不能含附带范围或维度名称。
     */
    static boolean repeatsMonth(QueryProtocol.RequestedTerm term, YearMonth month) {
        if (month == null
                || term == null
                || term.phrase() == null
                || term.field() != null
                || term.action() != null
                || !"INCLUDE".equals(term.mode())
                || term.value() == null) {
            return false;
        }
        var match = MONTH.matcher(term.value());
        return match.matches()
                && match.group(1) != null
                && term.phrase().contains(term.value())
                && month.equals(requestedMonth(term.value(), month.atDay(1)));
    }

    /**
     * 本月和上月按请求接受时的业务日期展开，运行期间跨月也不重新计算。
     */
    private static YearMonth relativeMonth(String reference, LocalDate anchor) {
        var base = YearMonth.from(anchor);
        if (THIS_MONTH.matcher(reference).matches()) {
            return base;
        }
        return "上月".equals(reference) || "上个月".equals(reference) ? base.minusMonths(1) : null;
    }

    /**
     * 仅含日号，没有判断月份的用户表达。
     */
    static boolean needsMonth(String question) {
        return DAY_ONLY.matcher(question).find()
                && !CALENDAR_DATE.matcher(question).find();
    }

    /**
     * 通用规划负责其余日期表达，短路径只使用可以唯一确定的日期。
     */
    static boolean mentionsSpecificDate(String question) {
        return CALENDAR_DATE.matcher(question).find()
                || DAY_ONLY.matcher(question).find();
    }

    /**
     * 从请求原话解析能独立确定的单日，补充中的时间选择优先。
     */
    static LocalDate requestedDay(String question, String supplement, LocalDate anchor) {
        return requestedDay(question, supplement, anchor, true);
    }

    /**
     * 恢复旧冻结轮次时保留原单日识别结果和模型输入。
     */
    static LocalDate requestedDay(String question, String supplement, LocalDate anchor, boolean recognizeAbbreviated) {
        if (supplement == null) {
            // 首次请求仅使用用户原话。
            return requestedDay(question, anchor, recognizeAbbreviated);
        }
        var supplied = requestedDay(supplement, anchor, recognizeAbbreviated);
        if (supplied != null
                || !THIS_MONTH.matcher(supplement).find()
                        && (mentionsSpecificDate(supplement)
                                || RELATIVE_DAY.matcher(supplement).find())) {
            // 已补充独立的日期表达，不能再回退到原来的日期。
            return supplied;
        }
        return requestedDay(question + "\n补充：" + supplement, anchor, recognizeAbbreviated);
    }

    /**
     * 只确认完整、唯一的日历日或既有可计算的相对日期。
     */
    static LocalDate requestedDay(String question, LocalDate anchor) {
        return requestedDay(question, anchor, true);
    }

    /**
     * 同一日期解析过程按冻结规则决定是否识别省略结束年月的区间。
     */
    private static LocalDate requestedDay(String question, LocalDate anchor, boolean recognizeAbbreviated) {
        var exact = FULL_DATE.matcher(question);
        if (!exact.find()) {
            // 保留相对日及补充月份的既有处理。
            return singleRelativeDay(question, anchor);
        }
        boolean numeric = exact.group(1) != null;
        int year = Integer.parseInt(exact.group(numeric ? 1 : 5));
        int month = Integer.parseInt(exact.group(numeric ? 3 : 6));
        int day = Integer.parseInt(exact.group(numeric ? 4 : 7));
        if (recognizeAbbreviated
                        && ABBREVIATED_RANGE_END
                                .matcher(question)
                                .region(exact.end(), question.length())
                                .lookingAt()
                || exact.find()
                || PERIOD.matcher(question).find()
                || NON_POINT_DATE.matcher(question).find()
                || RELATIVE_DAY.matcher(question).find()) {
            // 多个日期或区间继续由语义复核处理，不能声明是已确认的单日。
            return null;
        }
        try {
            // 由日历校验实际年月日，防止错误日期变成数据库隐式转换。
            return LocalDate.of(year, month, day);
        } catch (DateTimeException invalid) {
            throw QueryFailure.knowledge();
        }
    }

    /**
     * 只在原话给出完整起始日和同月结束日时绑定区间，两端均校验日历有效性。
     */
    static DayRange abbreviatedDayRange(String question) {
        var exact = FULL_DATE.matcher(question);
        if (!exact.find()
                || NON_POINT_DATE.matcher(question).find()
                || RELATIVE_DAY.matcher(question).find()
                || MONTH_COMPARISON.matcher(question).results().anyMatch(match -> !"分别".equals(match.group()))) {
            // 比较、示例、排除及相对日期混用仍交给常规语义核对。
            return null;
        }
        var endDay = ABBREVIATED_RANGE_END.matcher(question).region(exact.end(), question.length());
        if (!endDay.lookingAt()) {
            // 两侧都有完整日期时沿用常规区间处理。
            return null;
        }
        boolean numeric = exact.group(1) != null;
        int year = Integer.parseInt(exact.group(numeric ? 1 : 5));
        int month = Integer.parseInt(exact.group(numeric ? 3 : 6));
        int day = Integer.parseInt(exact.group(numeric ? 4 : 7));
        if (DAY_ONLY.matcher(question).region(0, exact.start()).find()
                || DAY_ONLY.matcher(question)
                        .region(endDay.end(), question.length())
                        .find()
                || exact.find()) {
            // 比较的其他日期或补充的新日期都不能被截掉。
            return null;
        }
        try {
            var start = LocalDate.of(year, month, day);
            var end = start.withDayOfMonth(Integer.parseInt(endDay.group(1)));
            if (end.isBefore(start)) {
                // 倒序日期不能自行跨月或调换起止时间。
                throw QueryFailure.invalidParameter();
            }
            return new DayRange(start, end);
        } catch (DateTimeException invalid) {
            // 无效的日历日期沿用现有参数错误处理。
            throw QueryFailure.invalidParameter();
        }
    }

    /**
     * 原话确认的闭区间，起始日和结束日都计入统计。
     *
     * @param start 区间起始业务日
     * @param end 区间结束业务日
     */
    record DayRange(LocalDate start, LocalDate end) {}

    /**
     * 本轮独立核验的日期输入，主候选和其他候选共用同一结果。
     *
     * @param day 原话指定的单日
     * @param range 原话指定且可唯一绑定的区间
     * @param month 按原话和意图角色共同核实的自然月
     * @param calendar 版本三的冻结日历证据
     * @param reference 本轮已授权的回指决定
     */
    record DateSelection(
            LocalDate day, DayRange range, YearMonth month, QueryCalendar calendar, QueryHistory reference) {
        /**
         * 旧输入仍然由原有解析路径生成。
         */
        DateSelection(LocalDate day, DayRange range, YearMonth month) {
            this(day, range, month, null, null);
        }

        /**
         * 新协议使用同一份已核实的展开粒度。
         */
        boolean daily(String question) {
            return calendar == null ? QuerySql.requestsDailyBreakdown(question) : calendar.daily();
        }

        /**
         * 只移除完全复述已核日历范围的词条。额外对象、排除词和其他日期仍要单独核验。
         */
        boolean repeats(String value) {
            if (day != null) {
                return day.toString().equals(value);
            }
            if (range == null || value == null) {
                return false;
            }
            var first = FULL_DATE.matcher(value);
            return first.lookingAt()
                    && ABBREVIATED_RANGE_END
                            .matcher(value)
                            .region(first.end(), value.length())
                            .matches()
                    && range.equals(abbreviatedDayRange(value));
        }
    }

    /**
     * 对同时提及多个时间的比较、范围或混写日期交给完整的意图核对。
     */
    static LocalDate singleRelativeDay(String question, LocalDate anchor) {
        if (PERIOD.matcher(question).find()) {
            // 仍需单独理解范围及比较。
            return null;
        }
        var dayNumber = NUMBERED_DAY.matcher(question);
        if (THIS_MONTH.matcher(question).find()
                && !CALENDAR_DATE
                        .matcher(THIS_MONTH.matcher(question).replaceAll(""))
                        .find()
                && dayNumber.find()) {
            int day = Integer.parseInt(dayNumber.group(1) == null ? dayNumber.group(2) : dayNumber.group(1));
            if (!dayNumber.find() && day <= anchor.lengthOfMonth()) {
                // 保留提问时的年月，只替换用户给出的日号。
                return anchor.withDayOfMonth(day);
            }
        }
        var match = RELATIVE_DAY.matcher(question);
        if (CALENDAR_DATE.matcher(question).find() || DAY_ONLY.matcher(question).find() || !match.find()) {
            // 无日期或已有具体日期时不加入新的时间条件。
            return null;
        }
        String relative = match.group().toLowerCase(Locale.ROOT);
        if (match.find()) {
            // 多个时间表达不压缩成单日。
            return null;
        }
        return switch (relative) {
            case "大前天" -> anchor.minusDays(3);
            case "前天", "day before yesterday", "the day before yesterday", "two days ago" -> anchor.minusDays(2);
            case "昨天", "昨日", "yesterday" -> anchor.minusDays(1);
            case "今天", "今日", "today" -> anchor;
            case "明天", "明日", "tomorrow" -> anchor.plusDays(1);
            case "后天" -> anchor.plusDays(2);
            default -> {
                // 周一是本自然周起点，周日保留第七天。
                int index = "一二三四五六日天".indexOf(relative.charAt(relative.length() - 1));
                LocalDate monday = anchor.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
                yield monday.plusDays(Math.min(index, 6) - (relative.startsWith("上") ? 7 : 0));
            }
        };
    }

    /**
     * 日历计算只依赖请求中已经固定的日期。
     */
    private QueryDates() {}
}
