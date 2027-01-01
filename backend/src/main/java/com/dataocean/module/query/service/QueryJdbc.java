package com.dataocean.module.query.service;

import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.datasource.service.QuerySourceConnections;
import com.dataocean.module.datasource.source.SourceJdbc;
import com.dataocean.module.datasource.source.SourceJdbc.TextPair;
import com.dataocean.module.datasource.source.SourceMetadata.Session;
import com.dataocean.module.governance.service.DefinitionReview;
import com.dataocean.module.governance.service.MetricRules;
import com.dataocean.module.query.entity.vo.QueryDataVO;
import com.dataocean.module.query.service.QueryProtocol.Field;
import com.dataocean.module.query.service.QueryProtocol.Plan;
import com.dataocean.module.query.service.QuerySql.Compiled;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

import jakarta.annotation.PreDestroy;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

/**
 * 复用来源连接和只读账号保护，负责绑定参数、限制资源和实际执行。
 */
@Service
@RequiredArgsConstructor
class QueryJdbc {

    /**
     * 正式源端查询的时限上限，也用于区分正常运行和超时待核实的执行。
     */
    static final int MAX_QUERY_SECONDS = 30;

    /**
     * 一轮查询可以完整保存和披露的最大结果行数。
     */
    static final int MAX_RESULT_ROWS = 2000;

    /**
     * 已核对的真实连接及其查询限制。
     */
    private final QuerySourceConnections connections;
    /**
     * 采集与问数共用的只读检查和会话核验。
     */
    private final SourceJdbc jdbc;

    /**
     * 编译前取得已发布关联的确定性回执。
     */
    private final DefinitionReview review;

    /**
     * 按真实源执行编号保留本机 JDBC 句柄，供核实及取消。
     */
    private final ConcurrentHashMap<String, PreparedStatement> inFlight = new ConcurrentHashMap<>();

    /**
     * 已读完的结果等待平台台账恢复期间，保留原连接供接管者确认仍有结果可写。
     */
    private final ConcurrentHashMap<String, PendingCapture> pending = new ConcurrentHashMap<>();

    /**
     * 从已授权目录和固定运算编译读语句。
     */
    Compiled compile(QueryCorpus.Basis basis, Plan plan) {
        var source = basis.source();
        var database = connections.database(source.id(), source.configurationId());
        return new QuerySql(review).compile(basis, plan, "MYSQL".equals(database.type()), database.name());
    }

    /**
     * 一次只读等值核实，限定两个有明确出处的参数，独立于正式结果取数。
     */
    QueryModels.Presence presence(QueryCorpus.Basis basis, QueryModels.MemberQuery request, Runnable verify) {
        var source = basis.source();
        var column = request.condition().field();
        var database = connections.database(source.id(), source.configurationId());
        boolean directory = "DIRECTORY".equals(request.lookupMode());
        var sql = new QuerySql(review)
                .memberStatement(basis, column, "MYSQL".equals(database.type()), database.name(), directory);
        verify.run();
        try {
            var opened = connections.open(source.id(), source.configurationId(), 3, "do-query-membership");
            try (var connection = opened.connection()) {
                if (!jdbc.readOnlySafety(connection, opened.target())) {
                    throw QueryFailure.denied();
                }
                try (var statement = connection.prepareStatement(sql)) {
                    statement.setQueryTimeout(
                            Math.max(1, Math.min(3, opened.target().queryTimeoutSeconds())));
                    statement.setMaxRows(1);
                    statement.setString(1, request.condition().value());
                    statement.setString(2, request.candidate());
                    if (directory) {
                        // 第二行检测沿用完全相同的候选，不允许增加其他名称。
                        statement.setString(3, request.condition().value());
                        statement.setString(4, request.candidate());
                    }
                    verify.run();
                    try (var result = statement.executeQuery()) {
                        if (!result.next()) {
                            throw QueryFailure.technical();
                        }
                        boolean alternate = !request.exact() && result.getBoolean(2);
                        Boolean duplicate = directory ? result.getBoolean(3) || result.getBoolean(4) : null;
                        return new QueryModels.Presence(result.getBoolean(1), alternate, duplicate);
                    }
                }
            }
        } catch (SQLException error) {
            // 取证失败不能按候选不存在处理。
            throw QueryFailure.technical();
        } finally {
            verify.run();
        }
    }

    /**
     * 根据真实源列比较输入参数，使用同一只读连接和单次超时。
     */
    Map<TextPair, Boolean> compareText(QueryCorpus.Basis basis, Field field, List<TextPair> pairs, int remaining) {
        var source = basis.source();
        var object = basis.tables()
                .get(field.table())
                .entry()
                .observation()
                .structure()
                .object();
        try {
            var opened = connections.open(source.id(), source.configurationId(), remaining, "do-query-compare");
            var target = opened.target();
            try (var connection = opened.connection()) {
                if (!jdbc.readOnlySafety(connection, target)) {
                    // 目录和参数比较同样必须确认源端账号可只读。
                    throw QueryFailure.denied();
                }
                return jdbc.compareText(
                        connection, target.type(), object, field.column(), pairs, target.queryTimeoutSeconds());
            }
        } catch (SQLException unavailable) {
            // 无法校验当前源的实际规则时，不能武断排除或采用候选。
            throw QueryFailure.technical();
        }
    }

    /**
     * 执行已登记的原 SQL，资源关闭前捕获完整结果。
     */
    void execute(
            Source source,
            String execution,
            Compiled compiled,
            Consumer<Session> permit,
            Predicate<QueryDataVO> capture)
            throws SQLException {
        execute(source, execution, compiled, MAX_QUERY_SECONDS, permit, capture);
    }

    /**
     * 发布验算额外遵守本轮剩余预算，连接保护、绑定参数和限量读取与正式问数共用。
     */
    void execute(
            Source source,
            String execution,
            Compiled compiled,
            int budgetSeconds,
            Consumer<Session> permit,
            Predicate<QueryDataVO> capture)
            throws SQLException {
        if (budgetSeconds < 1) {
            throw new SQLException("QUERY_BUDGET_EXHAUSTED");
        }
        String marker = "do-query-" + execution;
        var opened = connections.open(
                source.id(), source.configurationId(), Math.min(budgetSeconds, MAX_QUERY_SECONDS), marker);
        var target = opened.target();
        var connection = opened.connection();
        boolean retained = false;
        Throwable failure = null;
        try (var statement = connection.prepareStatement(compiled.sql())) {
            if (!jdbc.readOnlySafety(connection, target)) {
                // 动态账号安全检查失败时不派发模型生成的当前业务请求。
                throw QueryFailure.denied();
            }
            var session = jdbc.session(connection, target, marker);
            statement.setQueryTimeout(target.queryTimeoutSeconds());
            statement.setMaxRows(MAX_RESULT_ROWS + 1);
            for (int i = 0; i < compiled.parameters().size(); i++) {
                // 始终绑定已编译且受控的输入。
                statement.setObject(i + 1, compiled.parameters().get(i));
            }
            inFlight.put(execution, statement);
            try {
                // 源身份和执行号共同登记成功之后才发送业务 SQL。
                permit.accept(session);
                QueryDataVO data;
                try (var result = statement.executeQuery()) {
                    // 先完整且限量地读取业务结果，后续只重试持久化。
                    data = read(result, compiled);
                    if (!capture.test(data)) {
                        // 平台库暂不可确认时，保持这条连接和原结果供下一次回写。
                        pending.put(execution, new PendingCapture(connection, () -> capture.test(data)));
                        retained = true;
                    }
                }
            } finally {
                // 只读语句退出后不再尝试取消已完成的业务 SQL。
                inFlight.remove(execution, statement);
            }
        } catch (SQLException | RuntimeException | Error problem) {
            // 保留实际执行失败，连接关闭异常仅作为附带诊断。
            failure = problem;
            throw problem;
        } finally {
            if (!retained) {
                // 尚待落库的连接由后续回写负责关闭。
                try {
                    connection.close();
                } catch (SQLException closeFailure) {
                    if (failure == null) {
                        // 只有关闭本身失败时通知调用方确认已捕获结果。
                        throw closeFailure;
                    }
                    failure.addSuppressed(closeFailure);
                }
            }
        }
    }

    /**
     * 独立调度补写内存里已有的结果，完成后交还来源连接。
     */
    @Scheduled(fixedDelay = 600, scheduler = "queryScheduler")
    void retryCaptures() {
        pending.forEach((execution, capture) -> {
            if (capture.persist().getAsBoolean() && pending.remove(execution, capture)) {
                // 持久化完成后，原连接不再承担会话核实。
                closeRetained(capture);
            }
        });
    }

    /**
     * 应用退出时释放尚在等待补写的来源连接，由接管者核实实际结果。
     */
    @PreDestroy
    void releasePendingCaptures() {
        pending.forEach((execution, capture) -> {
            if (pending.remove(execution, capture)) {
                // 仅释放由当前进程持有的原执行会话。
                closeRetained(capture);
            }
        });
    }

    /**
     * 已完成补写或原进程退出后，源连接的关闭不影响平台台账。
     */
    private void closeRetained(PendingCapture capture) {
        try {
            capture.connection().close();
        } catch (SQLException ignored) {
            // 独立的源会话核实仍以数据库实况为准。
        }
    }

    /**
     * 从原配置的独立只读连接核实会话身份，连接变化或观察失败交给轮次继续等待。
     */
    boolean isStopped(long source, long configuration, Session session) throws SQLException {
        var opened = connections.open(source, configuration, 5, "do-query-check");
        try (var observer = opened.connection()) {
            // 复用采集探针的同实例、同账号及会话标识约束。
            return jdbc.isStopped(observer, opened.target(), session);
        }
    }

    /**
     * 读取已派发语句的限量结果和实际单位，供原执行捕获。
     */
    private QueryDataVO read(ResultSet result, Compiled compiled) throws SQLException {
        var rows = new ArrayList<List<String>>();
        String displayUnit = compiled.unit();
        String measuredUnit = null;
        while (result.next()) {
            if (rows.size() == MAX_RESULT_ROWS) {
                return new QueryDataVO(
                        compiled.columns(), rows, true, displayUnit, compiled.scope(), null, compiled.series());
            }
            var values = new ArrayList<String>();
            for (int col = 1; col <= compiled.columns().size(); col++) {
                var value = result.getString(col);
                if (value != null && value.length() > 200) {
                    // 不存储超出此工作台支持范围的单元大对象。
                    throw QueryFailure.resource();
                }
                values.add(value);
            }
            rows.add(values);
            if (compiled.verifiesUnit() && values.get(values.size() - 1) != null) {
                var current = unit(result, compiled.columns().size());
                if (current != null) {
                    // 空计数行可以保留零，同一序列的实际参与行须使用同一个单位。
                    if (measuredUnit != null && !measuredUnit.equals(current)) {
                        throw QueryFailure.knowledge();
                    }
                    measuredUnit = current;
                    displayUnit = current;
                }
            }
        }
        return new QueryDataVO(compiled.columns(), rows, false, displayUnit, compiled.scope(), null, compiled.series());
    }

    /**
     * 核对原执行是否仍持有本机 JDBC 句柄。
     */
    boolean isInFlight(String execution) {
        return inFlight.containsKey(execution) || pending.containsKey(execution);
    }

    /**
     * 核验参与行的单位完整性和一致性。没有参与行时保留无单位的计数结果。
     */
    private String unit(ResultSet rows, int resultColumns) throws SQLException {
        if (!rows.getBoolean(resultColumns + 3)) {
            // 有参与行缺少单位，即使其余行单位一致也不能交付。
            throw QueryFailure.knowledge();
        }
        var value = rows.getString(resultColumns + 1);
        if (value != null && (!rows.getBoolean(resultColumns + 2) || !MetricRules.validUnit(value))) {
            // 数据库按精确值检测混用，交付格式与治理固定单位统一。
            throw QueryFailure.knowledge();
        }
        return value;
    }

    /**
     * 发出对原 JDBC 语句的取消，最终状态仍需核实。
     */
    void cancel(String execution) {
        var statement = inFlight.get(execution);
        if (statement != null) {
            try {
                statement.cancel();
            } catch (SQLException unavailable) {
                // 原执行读取或超时负责核实最终状态，不记伪停止。
            }
        }
    }
    /**
     * 原读取已完成，补写成功或轮次已收尾时释放连接。
     *
     * @param connection 原执行会话，向接管者保留待捕获结果的来源身份
     * @param persist 仅尝试原执行编号的台账写入及回读
     */
    private record PendingCapture(Connection connection, BooleanSupplier persist) {}
}
