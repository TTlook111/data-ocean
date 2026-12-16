package com.dataocean.module.iam.entity.dto;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import jakarta.validation.Validation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 手机号在创建、修改、本人维护和核对阶段遵循同一输入约束。
 */
class ContactPhoneTest {

    /**
     * 可清空联系方式，国内号码和带区号的号码均可使用。
     */
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"  ", " 13800138000 ", "+8613800138000", " +14155552671 ", "+12345678", "+123456789012345"})
    void acceptsOptionalPhone(String phone) {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            // 正式创建和修改分别继承同一资料校验，个人联系方式独立提交。
            var validator = factory.getValidator();
            assertThat(validator.validateValue(CreateUserDTO.class, "phone", phone))
                    .isEmpty();
            assertThat(validator.validateValue(UpdateUserDTO.class, "phone", phone))
                    .isEmpty();
            assertThat(validator.validateValue(UpdateContactDTO.class, "phone", phone))
                    .isEmpty();
        }
    }

    /**
     * 缺位、非法号段、字母、内部分隔符和异常区号不能越过正式写入边界。
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "123",
                "12345678901",
                "abcdefghijk",
                "138 00138000",
                "+8612345678901",
                "+861380013800",
                "+0123456789",
                "+1234567",
                "+1234567890123456"
            })
    void rejectsInvalidPhone(String phone) {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            // 对外只返回统一字段提示，不包含用户输入。
            var validator = factory.getValidator();
            for (var type : List.of(CreateUserDTO.class, UpdateUserDTO.class, UpdateContactDTO.class)) {
                // 测试真实 DTO 上的字段约束。
                var errors = validator.validateValue(type, "phone", phone);
                assertThat(errors).hasSize(1);
                assertThat(errors.iterator().next().getMessage()).isEqualTo("请输入正确的手机号");
            }
        }
    }

    /**
     * 邮箱有效时，创建和修改的影响预览仍会单独拒绝无效手机号。
     */
    @Test
    void validatesNestedProposalBeforeReview() {
        var proposal = new NewUserProfileDTO();
        proposal.setUsername("review-user");
        proposal.setDisplayName("验收人员");
        proposal.setMembership(new MembershipSelectionDTO("1", List.of()));
        proposal.setRoles(List.of());
        proposal.setEmail("demo@example.org");
        proposal.setPhone("123");

        try (var factory = Validation.buildDefaultValidatorFactory()) {
            // 两种预览的字段路径均须能定位回表单中的手机号。
            var validator = factory.getValidator();
            for (Object request :
                    List.of(new CreatePreviewDTO<>(proposal), new UserImpactPreviewDTO("UPDATE", 1, proposal))) {
                // 无关字段均有效，错误只落在嵌套手机号。
                var errors = validator.validate(request);
                assertThat(errors).hasSize(1);
                assertThat(errors.iterator().next().getPropertyPath().toString())
                        .isEqualTo("proposal.phone");
            }
        }
    }
}
