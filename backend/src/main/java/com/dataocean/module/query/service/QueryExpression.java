package com.dataocean.module.query.service;

import com.dataocean.module.governance.service.MetricRules;
import com.dataocean.module.governance.service.SemanticCatalog.Expression;
import com.dataocean.module.query.service.QueryCorpus.Basis;
import com.dataocean.module.query.service.QueryProtocol.Condition;
import com.dataocean.module.query.service.QueryProtocol.Field;

import java.math.BigDecimal;
import java.util.List;

/**
 * 只把已确认的运算树翻译为 JDBC 片段。标识来自已核权的列，值按出现次序绑定。
 */
record QueryExpression(
        Basis basis, List<Field> fields, List<String> columns, List<Object> parameters, QueryUsage.Capture usage) {

    /**
     * 投影必须已经聚合，禁止读取额外明细。
     */
    String compile(Expression node) {
        return switch (node.operator()) {
            case "SUM" -> "SUM(" + row(node.arguments().get(0), true) + ")";
            case "COUNT" -> "COUNT(" + row(node.arguments().get(0), false) + ")";
            case "COUNT_DISTINCT" -> "COUNT(DISTINCT " + row(node.arguments().get(0), false) + ")";
            case "ROUND" -> "ROUND(" + compile(node.arguments().get(0)) + ", 2)";
            case "DIVIDE", "SUBTRACT", "MULTIPLY" -> arithmetic(node, true);
            case "NUMBER" -> number(node);
            default -> throw QueryFailure.knowledge();
        };
    }

    /**
     * 只有同层表达式可以组合，分母为零时保持空值。
     */
    private String arithmetic(Expression node, boolean aggregate) {
        var parts = node.arguments();
        var left = aggregate ? compile(parts.get(0)) : row(parts.get(0), true);
        var right = aggregate ? compile(parts.get(1)) : row(parts.get(1), true);
        return switch (node.operator()) {
            case "MULTIPLY" -> "(1.0 * " + left + " * " + right + ")";
            case "SUBTRACT" -> "(" + left + " - " + right + ")";
            case "DIVIDE" -> "(CAST(" + left + " AS DECIMAL(65,12)) / NULLIF(" + right + ", 0))";
            default -> throw QueryFailure.knowledge();
        };
    }

    /**
     * 列按同版序号寻址，禁止字面量作为标识。
     */
    private int index(Expression node) {
        if (!"COLUMN".equals(node.operator())) {
            throw QueryFailure.knowledge();
        }
        int i = Integer.parseInt(node.value());
        if (i < 0 || i >= fields.size()) {
            throw QueryFailure.knowledge();
        }
        return i;
    }

    /**
     * 数值常量也使用绑定参数。
     */
    private String number(Expression node) {
        parameters.add(new BigDecimal(node.value()));
        return "?";
    }

    /**
     * 行内操作数不能包含二次聚合。
     */
    private String row(Expression node, boolean numeric) {
        var args = node.arguments();
        return switch (node.operator()) {
            case "COLUMN" -> {
                int i = index(node);
                if (numeric
                        && !MetricRules.numeric(QueryCorpus.confirmedColumn(basis, fields.get(i))
                                .nativeType())) {
                    throw QueryFailure.knowledge();
                }
                yield columns.get(i);
            }
            case "NUMBER" -> number(node);
            case "DIVIDE", "SUBTRACT", "MULTIPLY" -> arithmetic(node, false);
            case "COALESCE" -> "COALESCE(" + row(args.get(0), numeric) + ", " + row(args.get(1), numeric) + ")";
            case "WHEN_EQUAL", "WHEN_NOT_EQUAL" -> {
                int i = index(args.get(0));
                if (!"LITERAL".equals(args.get(1).operator())) {
                    throw QueryFailure.knowledge();
                }
                var field = fields.get(i);
                usage.field(field, "FILTER");
                var parameter = QuerySql.bindFilter(
                        basis, new Condition(field, args.get(1).value()));
                parameters.add(parameter.value());
                var operator = "WHEN_EQUAL".equals(node.operator()) ? " = ?" : " <> ?";
                yield "CASE WHEN " + columns.get(i) + operator + " THEN " + row(args.get(2), numeric) + " END";
            }
            default -> throw QueryFailure.knowledge();
        };
    }

    /**
     * 去重子查询只支持同表的单列主键和已授权数值列。
     */
    String distinctRows(Expression node) {
        var args = node.arguments();
        int operand = index(args.get(0));
        int key = index(args.get(1));
        var field = fields.get(operand);
        var primary = basis.tables()
                .get(field.table())
                .entry()
                .observation()
                .structure()
                .primaryKeys();
        if (!field.table().equals(fields.get(key).table())
                || primary.size() != 1
                || !fields.get(key).column().equals(primary.get(0).field())) {
            throw QueryFailure.knowledge();
        }
        return columns.get(key) + " AS source_key, " + row(args.get(0), true) + " AS source_value";
    }
}
