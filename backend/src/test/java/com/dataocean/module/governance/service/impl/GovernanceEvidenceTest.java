package com.dataocean.module.governance.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.infrastructure.SecretKeyProvider;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.datasource.service.GovernanceNotes;
import com.dataocean.module.datasource.service.GovernanceNotes.File;
import com.dataocean.module.datasource.service.GovernanceNotes.Note;
import com.dataocean.module.governance.entity.dto.EvidenceLocationDTO;
import com.dataocean.module.governance.entity.dto.GovernanceDraftInputDTO;
import com.dataocean.module.governance.entity.dto.GovernanceManualEvidenceDTO;
import com.dataocean.module.governance.entity.dto.GovernanceStructureRefDTO;
import com.dataocean.module.governance.mapper.GovernanceEvidenceMapper;
import com.dataocean.module.governance.service.DefinitionReview;
import com.dataocean.module.governance.service.GovernanceGenerationWire.Evidence;
import com.dataocean.module.iam.service.PermissionService;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import tools.jackson.databind.json.JsonMapper;

/**
 * 从同源引用、确认到权限收回，按真实位置验证依据可靠性和最小披露。
 */
class GovernanceEvidenceTest {

    /**
     * 实际资料归属和当前修订。
     */
    final GovernanceNotes notes = mock(GovernanceNotes.class);

    /**
     * 确切结构与当前未核实的目录变更。
     */
    final GovernanceCatalog catalog = mock(GovernanceCatalog.class);

    /**
     * 只替换存储入口。
     */
    final GovernanceEvidenceMapper rows = mock(GovernanceEvidenceMapper.class);

    /**
     * 分别核对目录和资料查看权限。
     */
    final PermissionService permissions = mock(PermissionService.class);

    /**
     * 隔离受控位置标识，不读本机密钥。
     */
    final SecretKeyProvider secrets = mock(SecretKeyProvider.class);

    /**
     * 真实证据位置编解码。
     */
    final JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 列标识、主键和修订与生成任务使用同一组目录样例。
     */
    private final GovernanceEntries.Context column = GovernanceGenerationTasksTest.columnContext(null);

    /**
     * 当前来源只允许引用其可用资料。
     */
    private final Source source = new Source(1, "场站", "ENABLED", 9L, 2L, 1, false, null, null, null, null);

    /**
     * 包含占用两个 UTF-16 单元的字符和一个附件。
     */
    private final Note original = new Note(20, 21, 1, "采集规定", "📌按日取值", List.of(new File(30, "说明.csv", "digest", 8)));

    /**
     * 使用真实内容路径、原文定位与版本校验。
     */
    private final GovernanceEvidence evidence = new GovernanceEvidence(
            notes,
            catalog,
            rows,
            permissions,
            new GovernanceEntries(catalog, null, null),
            new GovernanceContent(json, mock(DefinitionReview.class)),
            json,
            secrets);

    /**
     * 已获准的资料与原目录均存在。
     */
    @BeforeEach
    void setup() {
        var actor = new IamPrincipal(7L, 8L, "reviewer", "审核人");
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(actor, null));
        when(secrets.hmac(anyString())).thenReturn(new byte[] {1});
        when(notes.revision(1, 20, 21)).thenReturn(original);
        when(notes.current(1, 20)).thenReturn(original);
        when(catalog.current(source, 3)).thenReturn(column.entry());
    }

    /**
     * 防止撤权场景继承原身份。
     */
    @AfterEach
    void release() {
        SecurityContextHolder.clearContext();
    }

    /**
     * 人工选择的资料定位。
     */
    private GovernanceManualEvidenceDTO note() {
        var input = new GovernanceManualEvidenceDTO();
        input.setContentPath("meaning");
        input.setNoteId("20");
        input.setRevisionId("21");
        input.setLocation(new EvidenceLocationDTO("BODY", 2, 6));
        return input;
    }

    /**
     * 资料回看需要当前账号的原文资格，原文仍存在时才可确认并绑定到新修订。
     */
    @Test
    void requiresRealTextAndRedactsIdentifiersAfterRevocation() {
        var draft = new GovernanceDraftInputDTO();
        draft.setManualEvidence(List.of(note()));
        var selected = evidence.prepare(source, column, draft, List.of());
        var ref = selected.get(0);
        assertThat(evidence.view(ref).isRedacted()).isTrue();
        assertThat(evidence.view(ref).getNoteId()).isNull();
        when(permissions.has("business-notes.view")).thenReturn(true);
        var view = evidence.view(ref);
        assertThat(view.getRevisionId()).isEqualTo("21");
        assertThat(view.getLocation()).isEqualTo(note().getLocation());
        when(notes.current(1, 20)).thenReturn(new Note(20, 22, 2, "新标题", "规定：按日取值", List.of()));
        evidence.confirm(source, selected);
        evidence.record(1, 91, selected);
        verify(notes).reference(1, original, "GOV_ITEM_REVISION", "91");
        verify(rows).insert(ref);
        assertThat(ref.getItemRevisionId()).isEqualTo(91);
        assertThat(ref.getCreatedBy()).isEqualTo(7);
        when(notes.current(1, 20)).thenReturn(new Note(20, 23, 3, "新标题", "按月取值", List.of()));
        assertThatThrownBy(() -> evidence.confirm(source, selected))
                .isInstanceOf(BizIllegalException.class)
                .hasMessageContaining("依据已变化");
        assertThat(evidence.applies(ref, original, null)).isFalse();
    }

    /**
     * 节选必须是完整的 Unicode 字符，不能保留半个补充平面字符作为有效依据。
     */
    @ParameterizedTest
    @CsvSource({"0,1", "1,2", "-1,2", "3,3", "4,3", "2,7"})
    void rejectsBrokenUtf16Ranges(int start, int end) {
        var citation = new Evidence("meaning", "20", null, start, end, "BODY");
        assertThatThrownBy(() -> evidence.model(1, original, citation)).isInstanceOf(BizIllegalException.class);
    }

    /**
     * 同内容文件换名仍能追溯，换内容或使用逆序行号时必须拒绝。
     */
    @Test
    void validatesAttachmentIdentityAndOrder() {
        var input = note();
        input.setAttachmentId("30");
        input.setLocation(new EvidenceLocationDTO("CSV_LINES:1-4", null, null));
        var draft = new GovernanceDraftInputDTO();
        draft.setManualEvidence(List.of(input));
        var ref = evidence.prepare(source, column, draft, List.of()).get(0);
        assertThat(evidence.applies(
                        ref, original, new Note(20, 22, 2, "改名", "", List.of(new File(31, "记录.csv", "digest", 8)))))
                .isTrue();
        assertThat(evidence.applies(
                        ref, original, new Note(20, 22, 2, "内容改变", "", List.of(new File(30, "说明.csv", "other", 8)))))
                .isFalse();
        assertThatThrownBy(() ->
                        evidence.model(1, original, new Evidence("meaning", "20", "31", null, null, "ATTACHMENT")))
                .isInstanceOf(BizIllegalException.class);
        input.setLocation(new EvidenceLocationDTO("CSV_LINES:8-2", null, null));
        assertThatThrownBy(() -> evidence.prepare(source, column, draft, List.of()))
                .isInstanceOf(BizIllegalException.class);
    }

    /**
     * 主动选取的结构引用必须支持审核者实际查看，权限撤销后不可确认。
     */
    @Test
    void requiresPermissionForExplicitStructureEvidence() {
        var field = new GovernanceStructureRefDTO();
        field.setObjectId("3");
        field.setColumnId("5");
        field.setContentPath("meaning");
        var draft = new GovernanceDraftInputDTO();
        draft.setStructureRefs(List.of(field));
        var refs = evidence.prepare(source, column, draft, List.of());
        var ref = refs.get(0);
        assertThat(ref.getColumnRevisionId()).isEqualTo(6L);
        assertThat(ref.getObjectRevisionId()).isEqualTo(4L);
        assertThat(evidence.view(ref).isRedacted()).isTrue();
        when(permissions.has("catalog.view")).thenReturn(true);
        assertThat(evidence.view(ref).getStructure().getSnapshotId()).isEqualTo("2");
        evidence.confirm(source, refs);
        when(catalog.pending(1, 3)).thenReturn(1, 0);
        assertThatThrownBy(() -> evidence.confirm(source, refs)).isInstanceOf(BizIllegalException.class);
        doThrow(BizIllegalException.denied()).when(permissions).require("catalog.view");
        assertThatThrownBy(() -> evidence.confirm(source, refs)).isInstanceOf(BizIllegalException.class);
        assertThatThrownBy(() -> evidence.prepare(source, column, draft, List.of()))
                .isInstanceOf(BizIllegalException.class);
    }

    /**
     * 缺省列表代表沿用，显式清空才解除原引用。人工说明不能伪装成资料修订。
     */
    @Test
    void distinguishesOmittedAndEmptyReferences() {
        var draft = new GovernanceDraftInputDTO();
        var input = new GovernanceManualEvidenceDTO();
        input.setContentPath("meaning");
        input.setManualBasis("  设备台账  ");
        draft.setManualEvidence(List.of(input));
        var refs = evidence.prepare(source, column, draft, List.of());
        assertThat(evidence.view(refs.get(0)).getManualBasis()).isEqualTo("设备台账");
        draft.setManualEvidence(null);
        assertThat(evidence.prepare(source, column, draft, refs)).isEqualTo(refs);
        draft.setManualEvidence(List.of());
        assertThat(evidence.prepare(source, column, draft, refs)).isEmpty();
        draft.setManualEvidence(List.of(input, input));
        assertThatThrownBy(() -> evidence.prepare(source, column, draft, refs)).hasMessageContaining("重复引用");
        input.setRevisionId("21");
        assertThatThrownBy(() -> evidence.prepare(source, column, draft, refs)).hasMessageContaining("分别填写");
    }
}
