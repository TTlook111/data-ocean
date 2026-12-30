package com.dataocean.common.exception;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataocean.common.ErrorVO.FieldErrorVO;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 通过真实 MVC 参数绑定与异常解析器核对错误状态及对外披露。
 */
class GlobalExceptionBoundaryTest {

    /**
     * 保留绑定和错误转换机制，隔离外部存储。
     */
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new BoundaryController())
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    /**
     * 漏传必要参数与类型错误都应返回可纠正的请求错误。
     */
    @ParameterizedTest
    @ValueSource(strings = {"/state", "/state?revision=wrong"})
    void missingOrInvalidParameterIsNotServerFailure(String uri) throws Exception {
        check(MockMvcRequestBuilders.get(uri), 400, ErrorCode.VALIDATION_FAILED);
    }

    /**
     * 不支持的方法和内容格式保留各自的 HTTP 语义。
     */
    @Test
    void rejectsWrongMethodAndMediaType() throws Exception {
        check(MockMvcRequestBuilders.delete("/state"), 405, ErrorCode.VALIDATION_FAILED);
        check(
                MockMvcRequestBuilders.post("/state")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("private-value"),
                415,
                ErrorCode.VALIDATION_FAILED);
    }

    /**
     * 事务无法建立与数据库读写故障均表示暂不可用，不能伪装成空结果。
     */
    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void reportsUnavailableStorageWithoutLeakingDiagnostics(int failure) throws Exception {
        check(MockMvcRequestBuilders.get("/state?revision=" + failure), 503, ErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    /**
     * 驱动没有返回约束说明时仍然是冲突，已知约束保留可操作的业务码。
     */
    @ParameterizedTest
    @CsvSource({"3,STATE_CONFLICT", "4,IAM_LOGIN_NAME_EXISTS", "5,IAM_ROLE_NAME_EXISTS", "6,IAM_DEPARTMENT_CODE_EXISTS"
    })
    void reportsDuplicateWithoutEchoingItsValue(int failure, ErrorCode code) throws Exception {
        check(MockMvcRequestBuilders.get("/state?revision=" + failure), 409, code);
    }

    /**
     * 未知异常不回显诊断内容，字段校验则应返回用户可以定位的错误。
     */
    @Test
    void distinguishesInternalFailureFromFieldError() throws Exception {
        check(MockMvcRequestBuilders.get("/state?revision=7"), 500, ErrorCode.INTERNAL_ERROR);
        var response = mvc.perform(MockMvcRequestBuilders.get("/state?revision=8"))
                .andReturn()
                .getResponse();
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString())
                .contains("fieldErrors", "contact")
                .doesNotContain("private-value");
    }

    /**
     * 比较 HTTP 状态和业务码，同时排除底层诊断与请求原文。
     */
    private void check(MockHttpServletRequestBuilder request, int status, ErrorCode code) throws Exception {
        var response = mvc.perform(request).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(status);
        assertThat(response.getContentAsString())
                .contains("\"code\":" + code.getCode())
                .doesNotContain("private-value");
    }

    /**
     * 用固定故障代替数据库驱动，不建立真实连接。
     */
    @RestController
    static class BoundaryController {
        /**
         * 入参绑定成功后在业务边界发出指定的存储异常。
         */
        @GetMapping("/state")
        String state(@RequestParam("revision") int revision) {
            throw switch (revision) {
                case 1 -> new CannotCreateTransactionException("private-value");
                case 2 -> new DataAccessResourceFailureException("private-value");
                case 3 -> new DuplicateKeyException(null);
                case 4 -> new DuplicateKeyException("private-value uk_user_username");
                case 5 -> new DuplicateKeyException("private-value uk_role_name_key");
                case 7 -> new IllegalStateException("internal-diagnostic");
                case 8 -> new FieldValidationException(
                        List.of(new FieldErrorVO("contact", "VALIDATION_FAILED", "请核对联系人")));
                default -> new DuplicateKeyException("private-value uk_department_code");
            };
        }

        /**
         * 仅接收 JSON，其他格式由框架在调用之前拒绝。
         */
        @PostMapping(path = "/state", consumes = MediaType.APPLICATION_JSON_VALUE)
        void save() {
            throw new AssertionError("格式错误不应执行业务");
        }
    }
}
