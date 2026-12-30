package com.dataocean.module.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.dataocean.common.security.IamPrincipal;
import com.dataocean.module.audit.entity.dto.AuditFailureDTO;
import com.dataocean.module.audit.service.AuditService;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * 验证失败审计只保存真实变更动作，并在审计事务不可用时保留原响应。
 */
class MutationFailureRouteTest {
    /**
     * 独立失败审计。
     */
    private final AuditService audits = mock(AuditService.class);

    /**
     * 按真实请求方法和路径提取失败操作。
     */
    private final MutationFailureFilter filter = new MutationFailureFilter(audits);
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
     * 按当前路由核对实际操作码，失败和成功记录应使用相同的筛选条件。
     */
    @ParameterizedTest
    @CsvSource({
        "PUT,users/12/roles,users.assign,user",
        "PUT,users/12/protected-roles,users.assign,user",
        "PUT,users/12/memberships,users.transfer,user",
        "POST,users/12/recover,users.recover,user",
        "POST,users/12/password-reset,users.password,user",
        "POST,departments/12/memberships/8/end,departments.remove-member,department",
        "POST,departments/12/member-transfers,departments.transfer-members,department",
        "PUT,roles/12/grant-limit,roles.protected,role",
        "PUT,roles/12/protected-permissions,roles.protected,role",
        "DELETE,users/12,users.delete,user",
        "POST,roles/12/archive,roles.archive,role"
    })
    void keepsCanonicalMutationOperation(String method, String route, String action, String target) throws Exception {
        login(7L);
        assertThat(rejected(method, route)).isEqualTo(403);
        verify(audits).failure(new AuditFailureDTO(action, target, "12", 403));
    }

    /**
     * 预览、未知路径和不匹配的方法不应伪造修改或把任意路径写入审计。
     */
    @ParameterizedTest
    @CsvSource({
        "POST,users/impact-preview",
        "POST,users/12/recovery-preview",
        "PUT,roles/12/unrecognized",
        "POST,users/12/roles",
        "POST,users/12/disable/extra",
        "POST,audit-records",
        "POST,departments/12/memberships/bad/end"
    })
    void skipsNonMutationRequests(String method, String route) throws Exception {
        login(7L);
        rejected(method, route);
        verifyNoInteractions(audits);
    }

    /**
     * 审计库无法开启独立事务时仍保留原请求的拒绝结果。
     */
    @Test
    void retainsRejectionWhenAuditTransactionCannotStart() throws Exception {
        login(7L);
        doThrow(new CannotCreateTransactionException("offline")).when(audits).failure(any());
        assertThat(rejected("POST", "users")).isEqualTo(403);
        verify(audits).failure(new AuditFailureDTO("users.create", "user", null, 403));
    }

    /**
     * 模拟业务拒绝响应，覆盖上下文仍可读的过滤阶段。
     */
    private int rejected(String method, String route) throws Exception {
        var request = new MockHttpServletRequest(method, "/api/v1/iam/" + route);
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (input, output) -> response.sendError(403));
        return response.getStatus();
    }
}
