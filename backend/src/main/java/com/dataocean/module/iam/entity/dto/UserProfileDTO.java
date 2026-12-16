package com.dataocean.module.iam.entity.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import org.hibernate.validator.constraints.CodePointLength;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 新增、修改及影响预览共用的非秘密人员资料，不含登录名、角色和提交凭据。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class UserProfileDTO implements UserProposalDTO {

    /**
     * 选填联系号码允许首尾空白。大陆号码可带 +86，其他国际号码包含区号共 8 至 15 位数字。
     */
    static final String PHONE_PATTERN = "\\s*+(?:(?:\\+86)?1[3-9][0-9]{9}|\\+(?!86)[1-9][0-9]{7,14})?\\s*";

    /**
     * 人员核对、提交和本人维护使用同一字段提示。
     */
    static final String PHONE_MESSAGE = "请输入正确的手机号";

    /**
     * 人员当前显示姓名，不作为登录或授权依据。
     */
    @NotBlank
    @CodePointLength(max = 80)
    private String displayName;

    /**
     * 本次完整提交的主部门及兼任选择。
     */
    @NotNull
    @Valid
    private MembershipSelectionDTO membership;

    /**
     * 本人联系手机号，不作为独立登录或认证方式。
     */
    @Pattern(regexp = PHONE_PATTERN, message = PHONE_MESSAGE)
    private String phone;

    /**
     * 人员本人可维护的联系邮箱，不作为登录身份。
     */
    @Email
    @CodePointLength(max = 254)
    private String email;

    /**
     * 管理人员维护的备注，与本人联系方式区分。
     */
    @CodePointLength(max = 300)
    private String managementNote;
}
