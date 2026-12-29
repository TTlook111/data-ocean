package com.dataocean.module.access.service.impl;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.access.entity.dto.RequestActionDTO;
import com.dataocean.module.access.entity.po.AccessRequestItemPO;
import com.dataocean.module.access.entity.po.AccessRequestPO;
import com.dataocean.module.access.entity.po.OutputRulePO;
import com.dataocean.module.access.entity.po.ResponsibilityPO;
import com.dataocean.module.access.mapper.AccessGrantMapper;
import com.dataocean.module.access.mapper.AccessReadMapper;
import com.dataocean.module.access.mapper.AccessRequestItemMapper;
import com.dataocean.module.access.mapper.AccessRequestMapper;
import com.dataocean.module.access.mapper.OutputRuleMapper;
import com.dataocean.module.access.mapper.ResponsibilityMapper;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.datasource.service.DatasourceDirectory;
import com.dataocean.module.iam.entity.vo.MutationVO;
import com.dataocean.module.iam.service.IdentityDirectory;
import com.dataocean.module.iam.service.MutationService;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.iam.service.ReviewService;

import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import tools.jackson.databind.json.JsonMapper;

/**
 * 访问申请的双来源、替代审批和真实序列化测试环境。
 */
abstract class AccessRequestFixture {
    /**
     * 申请主记录。
     */
    final AccessRequestMapper requests = mock(AccessRequestMapper.class);

    /**
     * 分源办理项。
     */
    final AccessRequestItemMapper items = mock(AccessRequestItemMapper.class);

    /**
     * 个人访问来源。
     */
    final AccessGrantMapper grants = mock(AccessGrantMapper.class);

    /**
     * 办理轨迹和权限事实。
     */
    final AccessReadMapper reads = mock(AccessReadMapper.class);

    /**
     * 当前操作资格。
     */
    final PermissionService permissions = mock(PermissionService.class);

    /**
     * 命令事务边界。
     */
    final MutationService mutations = mock(MutationService.class);

    /**
     * 核对签名。
     */
    final ReviewService reviews = mock(ReviewService.class);

    /**
     * 实际变更审计。
     */
    final AuditService audits = mock(AuditService.class);

    /**
     * 生效时的输出限制。
     */
    final OutputRuleMapper rules = mock(OutputRuleMapper.class);

    /**
     * 审批人配置。
     */
    final ResponsibilityMapper responsibilities = mock(ResponsibilityMapper.class);

    /**
     * 来源可用性。
     */
    final DatasourceDirectory sources = mock(DatasourceDirectory.class);

    /**
     * 申请人和审批人有效性。
     */
    final IdentityDirectory users = mock(IdentityDirectory.class);

    /**
     * 实际快照序列化。
     */
    final JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 执行实际的资格选择、规则核实与快照还原。
     */
    final AccessFacts facts =
            new AccessFacts(rules, responsibilities, items, sources, users, reads, audits, mutations, json);

    /**
     * 申请处理服务。
     */
    final AccessRequestServiceImpl service =
            new AccessRequestServiceImpl(requests, items, grants, reads, facts, mutations, permissions, reviews, json);

    /**
     * 正在办理的申请。
     */
    final AccessRequestPO request = new AccessRequestPO();

    /**
     * 第一个来源。
     */
    final AccessRequestItemPO first = item(11L, 101L);

    /**
     * 第二个来源。
     */
    final AccessRequestItemPO second = item(12L, 102L);

    /**
     * 有效的合成命令编号。
     */
    final String command = "e40d337e-02f1-4cd6-a6aa-21f7e3b35512";
    /**
     * 以指定平台用户执行，方法结束后清理线程上下文。
     */
    void login(long id) {
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken(
                        new IamPrincipal(id, 1L, "user" + id, "办理人"), null, List.of()));
    }

    /**
     * 避免身份泄漏到其他用例。
     */
    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    /**
     * 申请人同时是主审批人，实际处理只能交由替代负责人。
     */
    @BeforeEach
    void prepare() {
        login(3L);
        when(permissions.has("access-requests.review")).thenReturn(true);
        when(mutations.execute(any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any()))
                .thenAnswer(call -> call.<Supplier<MutationVO>>getArgument(7).get());
        request.setId(7L);
        request.setApplicantId(2L);
        request.setJoint(true);
        request.setVersion(4);
        request.setSubmittedAt(LocalDateTime.of(2026, 1, 1, 1, 0));
        request.setPurpose("原申请");
        request.setDataNeeded("基础资料");
        request.setSupplement("原补充");
        when(requests.selectById(7L)).thenReturn(request);
        when(items.selectList(any())).thenReturn(List.of(first, second));
        when(items.selectById(11L)).thenReturn(first);
        when(items.selectById(12L)).thenReturn(second);
        when(reads.eligible(3L)).thenReturn(true);
        when(users.account(anyLong()))
                .thenAnswer(call ->
                        new IdentityDirectory.Account(call.getArgument(0), "tester", "测试", "ENABLED", false, 1, 1));
        when(sources.source(anyLong()))
                .thenAnswer(call -> new DatasourceDirectory.SourceSummary(
                        call.getArgument(0), "来源" + call.getArgument(0), "ENABLED"));
        var rule = new OutputRulePO();
        rule.setId(5L);
        rule.setName("限制");
        rule.setContent("按当前限制输出");
        rule.setVersion(1);
        when(rules.selectByIds(List.of(5L))).thenReturn(List.of(rule));
        when(reads.itemRules(anyLong())).thenReturn(List.of(5L));
    }

    /**
     * 为每个来源保留独立的办理人配置。
     */
    private AccessRequestItemPO item(long id, long source) {
        var row = new AccessRequestItemPO();
        row.setId(id);
        row.setRequestId(7L);
        row.setState("PENDING");
        row.setSourceId(source);
        var config = new ResponsibilityPO();
        config.setSourceId(source);
        config.setPrimaryUserId(2L);
        config.setAlternateUserId(3L);
        when(responsibilities.selectById(source)).thenReturn(config);
        return row;
    }

    /**
     * 以当前整单修订发起经过核对的处理请求。
     */
    RequestActionDTO action(String action, long id) {
        var input = new RequestActionDTO();
        input.setExpectedVersion(request.getVersion());
        input.setItemId(Long.toString(id));
        input.setAction(action);
        input.setRuleIds(List.of("5"));
        input.setReason("处理说明");
        input.setReviewToken("review");
        return input;
    }
}
