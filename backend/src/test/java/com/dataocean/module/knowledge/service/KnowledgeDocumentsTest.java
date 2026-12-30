package com.dataocean.module.knowledge.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.security.IamPrincipal;
import com.dataocean.infrastructure.JsonCodec;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.datasource.service.GovernanceCatalog;
import com.dataocean.module.datasource.service.GovernanceCatalog.Source;
import com.dataocean.module.iam.service.MutationService;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.knowledge.controller.KnowledgeDocumentController;
import com.dataocean.module.knowledge.entity.dto.KnowledgeDocumentDraftDTO;
import com.dataocean.module.knowledge.entity.vo.KnowledgeDocumentVO;
import com.dataocean.module.knowledge.mapper.KnowledgeDocumentMapper;
import com.dataocean.module.knowledge.service.KnowledgeChapterProjection.Projection;
import com.dataocean.module.knowledge.service.KnowledgeReferences.Reference;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import tools.jackson.databind.json.JsonMapper;

/**
 * 编辑备注跟随草稿保存，只核对正文，检索用词不回传浏览器。
 */
@ExtendWith(MockitoExtension.class)
class KnowledgeDocumentsTest {
    /**
     * 当前可用目录。
     */
    @Mock
    private GovernanceCatalog catalog;

    /**
     * 仅替换平台持久层。
     */
    @Mock
    private KnowledgeDocumentMapper documents;

    /**
     * 原章固定的引用范围。
     */
    @Mock
    private KnowledgeReferences references;

    /**
     * 以核对回执区分可见正文和内部检索术语。
     */
    @Mock
    private KnowledgeChapterProjection projection;

    /**
     * 草稿的文档依赖。
     */
    @Mock
    private KnowledgeDocumentLinks links;

    /**
     * 现有权限和写操作依赖。
     */
    @Mock
    private PermissionService permissions;

    /**
     * 当前命令的身份版本。
     */
    @Mock
    private MutationService commands;

    /**
     * 只核实草稿保存和校对之间没有额外写入。
     */
    @Mock
    private AuditService audit;

    /**
     * 内容按持久化原格式往返。
     */
    @Spy
    private JsonCodec json = new JsonCodec(JsonMapper.builder().build());

    /**
     * 草稿保存和预览使用同一个正式入口。
     */
    @InjectMocks
    private KnowledgeDocuments service;

    /**
     * 备注或正文都可能有编辑留下的首尾空白。
     */
    private KnowledgeDocumentDraftDTO.Section section(String note) {
        var section = new KnowledgeDocumentDraftDTO.Section();
        section.setTitle(" 设备 ");
        section.setBody(" 原始说明 ");
        section.setEditorNote(note);
        return section;
    }

    /**
     * 核对使用选择的修订，且不会写草稿或将检索文本回传。
     */
    @Test
    void previewsOnlyReviewedText(@Mock Source source) {
        var refs = List.of(new Reference(0, 1, 3, 1, "TABLE", 3, 8, 5, true, "设备"));
        when(catalog.source(1, false)).thenReturn(source);
        when(references.capture(eq(source), any())).thenReturn(refs);
        when(projection.review(source, List.of(new KnowledgeDocumentVO.Section("设备", "原始说明")), refs))
                .thenReturn(List.of(new Projection("设备", "正式说明", false, "仅供内部召回")));
        var controller = new KnowledgeDocumentController(
                service, mock(KnowledgePlans.class), mock(KnowledgeDraftGenerations.class));
        var result = controller.preview("1", section("编辑备注"));
        assertThat(result.getData()).isEqualTo(new KnowledgeDocumentVO.Section("设备", "正式说明"));
        verifyNoInteractions(documents, commands, audit);
    }

    /**
     * 真实写入的文档快照保留有内容的备注，空白备注按未填保存。
     */
    @Test
    void storesNotesApartFromBody() {
        var source = new Source(1, "设备库", "ENABLED", 2L, 3L, 1, false, null, null, null, null);
        when(catalog.source(1, true)).thenReturn(source);
        var input = new KnowledgeDocumentDraftDTO();
        input.setTitle("设备说明");
        input.setSections(List.of(section(" 编辑备注 "), section("   ")));
        var actor = new IamPrincipal(7L, 8L, "editor", "编辑人");
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(actor, null));
        try {
            // 只隔离外层命令和数据库，实际规范化、创建修订和序列化照常执行。
            service.createDraft(1, UUID.randomUUID().toString(), input);
            var body = ArgumentCaptor.forClass(String.class);
            verify(documents).append(anyLong(), anyLong(), eq(1), body.capture(), eq(7L));
            var saved = json.read(body.getValue(), KnowledgeDocumentVO.Content.class);
            assertThat(saved.getSections())
                    .containsExactly(
                            new KnowledgeDocumentVO.Section("设备", "原始说明", "编辑备注"),
                            new KnowledgeDocumentVO.Section("设备", "原始说明"));
        } finally {
            // 仅本测试保留编辑人。
            SecurityContextHolder.clearContext();
        }
    }
}
