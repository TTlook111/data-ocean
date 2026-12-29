package com.dataocean.module.audit;

import com.dataocean.common.security.IamPrincipal;
import com.dataocean.module.audit.entity.dto.AuditFailureDTO;
import com.dataocean.module.audit.service.AuditService;

import java.io.IOException;
import java.util.Map;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.dao.DataAccessException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.TransactionException;
import org.springframework.web.filter.OncePerRequestFilter;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 安全上下文建立后包裹实际请求，在原业务回滚后保存最小失败审计。
 */
@Slf4j
@RequiredArgsConstructor
public class MutationFailureFilter extends OncePerRequestFilter {

    /**
     * 只有这些实际业务资源进入管理失败审计。
     */
    private static final Map<String, String> TARGETS =
            Map.of("users", "user", "departments", "department", "roles", "role");

    /**
     * 失败审计采用自己的短事务，与被拒绝的原业务事务分开。
     */
    private final AuditService audits;

    /**
     * 只记录已认证写入失败，匿名主体不冒充系统或某个人员。
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            // 每次请求按权威账号和认证版本核验登录，结束由安全链清理身份。
            chain.doFilter(request, response);
        } finally {
            // 上层安全链稍后清理上下文，此处只能读取本次请求的可信主体。
            var authentication = SecurityContextHolder.getContext().getAuthentication();
            if (response.getStatus() >= 400
                    && !request.getMethod().equals("GET")
                    && authentication != null
                    && authentication.getPrincipal() instanceof IamPrincipal) {
                // 预览及未知路径不构成实际变更。
                var action = describe(request, response.getStatus());
                if (action != null) {
                    // 独立事务失败时保留原有 HTTP 拒绝结果。
                    try {
                        audits.failure(action);
                    } catch (DataAccessException | TransactionException error) {
                        // 原请求已拒绝，不会因失败审计存储故障放行业务。
                        log.error(
                                "失败审计无法持久化，action={}, status={}, errorType={}",
                                action.getActionCode(),
                                response.getStatus(),
                                error.getClass().getSimpleName());
                    }
                }
            }
        }
    }

    /**
     * 仅从固定路由提取动作和数字 ID，完全不读取秘密请求正文。
     */
    private AuditFailureDTO describe(HttpServletRequest request, int status) {
        String[] path = request.getRequestURI()
                .substring(request.getContextPath().length())
                .split("/", -1);
        if (path.length < 5 || !"api".equals(path[1]) || !"v1".equals(path[2]) || !"iam".equals(path[3])) {
            return null;
        }
        String resource = path[4];
        String target = TARGETS.get(resource);
        if (target == null || path.length > 5 && !path[5].matches("[1-9][0-9]{0,18}")) {
            return null;
        }
        String action = action(request.getMethod(), resource, path);
        if (action == null) {
            return null;
        }
        return new AuditFailureDTO(resource + "." + action, target, path.length > 5 ? path[5] : null, status);
    }

    /**
     * 失败和成功审计共用操作码，只接受当前人员、部门和角色控制器的变更路由。
     */
    private String action(String method, String resource, String[] path) {
        if (path.length == 5 && "POST".equals(method)) {
            return "create";
        }
        if (path.length == 6 && "DELETE".equals(method)) {
            // 受保护资源不提供直接删除，仍须记录被拒绝的删除尝试。
            return "delete";
        }
        if (path.length == 6 && "PUT".equals(method)) {
            return "edit";
        }
        if (path.length == 9
                && "POST".equals(method)
                && "departments".equals(resource)
                && "memberships".equals(path[6])
                && path[7].matches("[1-9][0-9]{0,18}")
                && "end".equals(path[8])) {
            // 成员关系结束与人员调岗是不同的管理动作。
            return "remove-member";
        }
        if (path.length != 7) {
            return null;
        }
        if ("POST".equals(method)
                && ("enable".equals(path[6]) || "disable".equals(path[6]) || "archive".equals(path[6]))) {
            return path[6];
        }
        return switch (method + " " + resource + "/" + path[6]) {
            case "PUT users/memberships" -> "transfer";
            case "PUT users/roles", "PUT users/protected-roles" -> "assign";
            case "POST users/password-reset" -> "password";
            case "POST users/recover" -> "recover";
            case "POST departments/secondary-members" -> "add-member";
            case "POST departments/member-transfers", "POST departments/child-transfers" -> "transfer-members";
            case "PUT roles/grant-limit", "PUT roles/protected-permissions" -> "protected";
            default -> null;
        };
    }
}
