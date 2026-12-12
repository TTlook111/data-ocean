package com.dataocean.module.model.entity.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import lombok.Data;
import lombok.ToString;

/**
 * 保存模型内容。同一服务主机可留空凭据以沿用当前凭据修订。
 */
@Data
@ToString(onlyExplicitlyIncluded = true, doNotUseGetters = true)
public class ModelSaveDTO {

    /**
     * 管理人员看到的配置名称。
     */
    @NotBlank
    @Size(max = 100)
    private String name;

    /**
     * 接口格式决定模型能力和调用方式。
     */
    @NotBlank
    @Pattern(regexp = "OPENAI_CHAT_COMPLETIONS|ANTHROPIC_MESSAGES|OPENAI_EMBEDDINGS|COHERE_RERANK|JSON_RERANK")
    @ToString.Include
    private String protocol;

    /**
     * 模型的 HTTPS 服务地址，通用 JSON 重排填写完整的 POST 接口地址。
     */
    @NotBlank
    @Size(max = 500)
    private String endpoint;

    /**
     * 提供方接受的模型名称。
     */
    @NotBlank
    @Size(max = 120)
    private String modelName;

    /**
     * 单次调用超时上限，单位秒。
     */
    @NotNull
    @Min(1)
    @Max(120)
    private Integer timeoutSeconds;

    /**
     * 新增、更换服务主机或轮换凭据时提供的秘密。
     */
    @Size(max = 2048)
    private String credential;

    /**
     * 编辑时预期的模型版本。
     */
    @ToString.Include
    private Integer version;
}
