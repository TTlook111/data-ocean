package com.dataocean.common.result;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 复用项目基础代码的统一返回，HTTP 状态与具体业务错误码分别表达。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class Result<T> {

    /**
     * 成功时为 200，失败时保留具体的业务错误码。
     */
    private int code;

    /**
     * 允许向调用者披露的业务结果说明。
     */
    private String message;

    /**
     * 本次返回的明确类型业务数据。
     */
    private T data;

    /**
     * 创建带明确泛型数据的统一成功返回。
     */
    public static <T> Result<T> success(T data) {
        return new Result<>(200, "success", data);
    }

    /**
     * 无字段明细时，只返回业务错误码和可公开的错误说明。
     */
    public static <T> Result<T> fail(int code, String message) {
        return new Result<>(code, message, null);
    }
}
