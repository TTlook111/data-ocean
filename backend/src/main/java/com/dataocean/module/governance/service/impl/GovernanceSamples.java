package com.dataocean.module.governance.service.impl;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.module.access.service.OutputRuleSupport;
import com.dataocean.module.datasource.service.GovernanceSourceRows;
import com.dataocean.module.governance.mapper.GovernanceSampleMapper;
import com.dataocean.module.governance.service.impl.GovernanceGenerationTasks.SampleContext;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 治理建议按实际缺口短时读取当前表的字段值，只持久化执行证据与消耗。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class GovernanceSamples {

    /**
     * 当前任务及来源资格。
     */
    private final GovernanceGenerationTasks tasks;

    /**
     * 固定查询和实际只读连接。
     */
    private final GovernanceSourceRows rows;

    /**
     * 读取前先持久化尝试，失败不归还额度。
     */
    private final GovernanceSampleMapper attempts;

    /**
     * 将额度登记和业务源网络调用分开，避免持锁等待源端。
     */
    private final TransactionTemplate transactions;

    /**
     * 在已保存的该任务范围内取少量样本，重复轮次不会重读。
     */
    public Sample read(String requestId, int runVersion, int round, String reason, String field) {
        String request = UUID.fromString(requestId).toString();
        if (round < 1 || round > 3 || !Set.of("MEANING", "VALUE_FORMAT").contains(reason)) {
            // 模型只能从当前目标结构选择字段，不能指定 SQL、返回量或诊断内容。
            throw BizIllegalException.invalid("读取轮次或用途无效");
        }
        Reservation reservation;
        try {
            // 先落实申请和预算，响应丢失时原轮次也不会重复读取。
            reservation = transactions.execute(status -> {
                // 将本轮实际读取字段和预算一起登记。
                return reserve(request, runVersion, round, reason, field);
            });
        } catch (BizIllegalException denied) {
            // 不披露受限字段值或源授权详情。
            return new Sample("RESTRICTED", List.of(), 0);
        }
        if (reservation == null) {
            // 已运行或超出预算的轮次不会重复访问业务库。
            return new Sample("LIMITED", List.of(), 0);
        }
        int remaining = reservation.context().rowLimits().size() - round;
        List<String> values;
        try {
            // 源访问在平台事务之外，仅执行已生成的限定查询。
            values = rows.read(
                    reservation.context().source(), reservation.sql(), reservation.limit(), reservation.offset());
        } catch (SQLException failure) {
            // 源库异常只记录类型，驱动消息可能包含连接或字段内容。
            attempts.finish(request, round, "FAILED", 0);
            log.warn(
                    "治理辅助读取失败，requestId={}，round={}，errorType={}",
                    request,
                    round,
                    failure.getClass().getSimpleName());
            return new Sample("FAILED", List.of(), remaining);
        } catch (BizIllegalException denied) {
            // 当前权限或来源已变动，停止发出读取内容。
            attempts.finish(request, round, "DISCARDED", 0);
            return new Sample("RESTRICTED", List.of(), 0);
        }
        var context = reservation.context();
        if (!complete(request, runVersion, round, context, values.size())) {
            // 撤权后的实际源库返回量仍计入任务预算。
            attempts.finish(request, round, "DISCARDED", values.size());
            return new Sample("RESTRICTED", List.of(), 0);
        }
        if (context.restrictProcurement()) {
            // 即使字段可读，也遮盖值中明确标识的采购成本。
            values = values.stream()
                    .map(value -> value != null && OutputRuleSupport.procurementValue(value) ? "[已遮盖]" : value)
                    .toList();
        }
        return new Sample("SUCCEEDED", values, remaining);
    }

    /**
     * 在交付前再次核对读到的确切字段、源配置与输出规则。
     */
    private boolean complete(String request, int runVersion, int round, SampleContext expected, int returnedRows) {
        try {
            // 样本交付资格和终态回执在同一个事务内确认。
            return Boolean.TRUE.equals(transactions.execute(status -> {
                // 新的规则或来源不能继承旧规则下已读的数据。
                var current = tasks.sampleContext(
                        request, runVersion, expected.field().name());
                return current.field().equals(expected.field())
                        && current.restrictProcurement() == expected.restrictProcurement()
                        && current.source()
                                .configurationId()
                                .equals(expected.source().configurationId())
                        && attempts.finish(request, round, "SUCCEEDED", returnedRows) == 1;
            }));
        } catch (BizIllegalException denied) {
            // 读后发生业务撤权时，由调用处登记丢弃记录和实际行数。
            return false;
        }
    }

    /**
     * 源锁和任务锁保证重复或并行执行不会耗用同一额度。
     */
    private Reservation reserve(String request, int runVersion, int round, String reason, String field) {
        var context = tasks.sampleContext(request, runVersion, field);
        var previous = attempts.attempts(request);
        if (round > context.rowLimits().size()
                || round != previous.size() + 1
                || previous.stream()
                        .anyMatch(attempt -> Set.of("RUNNING", "DISCARDED").contains(attempt.status()))) {
            // 已占用、执行不明或受限的轮次不可用新的调用绕开。
            return null;
        }
        var sql = rows.statement(
                context.source(), context.object(), context.field().name());
        var limit = context.rowLimits().get(round - 1);
        // 切换到另一个字段时从首行取样，重复读取同一字段才翻到后续行。
        int offset = previous.stream()
                .filter(attempt -> attempt.fieldId() == context.field().columnId())
                .mapToInt(GovernanceSampleMapper.Attempt::returnedRows)
                .sum();
        attempts.reserve(request, round, context.field().columnId(), reason, sql);
        return new Reservation(context, sql, limit, offset);
    }

    /**
     * @param context 取用时的当前源和字段身份
     * @param sql 服务器生成的查询，参数按数值绑定
     * @param limit 本轮最多读取量
     * @param offset 前几轮实际返回量
     */
    private record Reservation(SampleContext context, String sql, int limit, int offset) {}

    /**
     * @param status 受控的执行或停止原因
     * @param values 仅供当次工作者使用的遮盖后短值
     * @param remaining 剩余最大尝试次数
     */
    public record Sample(String status, List<String> values, int remaining) {}
}
