package com.dataocean.module.datasource.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dataocean.common.exception.BizIllegalException;
import com.dataocean.common.security.IamPrincipal;
import com.dataocean.module.audit.service.AuditService;
import com.dataocean.module.datasource.entity.dto.BusinessNoteDTO;
import com.dataocean.module.datasource.entity.po.BusinessNotePO;
import com.dataocean.module.datasource.entity.po.BusinessNoteRevisionPO;
import com.dataocean.module.datasource.entity.po.DatasourcePO;
import com.dataocean.module.datasource.entity.po.NoteAttachmentPO;
import com.dataocean.module.datasource.mapper.BusinessNoteMapper;
import com.dataocean.module.datasource.mapper.BusinessNoteReadMapper;
import com.dataocean.module.datasource.mapper.BusinessNoteRevisionMapper;
import com.dataocean.module.datasource.mapper.DatasourceRecordMapper;
import com.dataocean.module.datasource.mapper.NoteAttachmentMapper;
import com.dataocean.module.datasource.service.BusinessNoteService.Attachment;
import com.dataocean.module.datasource.service.DatasourceEvents;
import com.dataocean.module.datasource.service.NoteAttachmentCleanup;
import com.dataocean.module.datasource.service.NoteAttachmentStorage;
import com.dataocean.module.iam.entity.vo.MutationVO;
import com.dataocean.module.iam.service.IdentityDirectory;
import com.dataocean.module.iam.service.MutationService;
import com.dataocean.module.iam.service.PermissionService;
import com.dataocean.module.iam.service.ReviewService;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * 核对附件原件、修订归属和失败时上传预留的事务边界。
 */
class BusinessNoteAttachmentRecoveryTest {
    /**
     * 说明主记录。
     */
    private final BusinessNoteMapper notes = mock(BusinessNoteMapper.class);

    /**
     * 独立修订记录。
     */
    private final BusinessNoteRevisionMapper revisions = mock(BusinessNoteRevisionMapper.class);

    /**
     * 保存成功的原件。
     */
    private final NoteAttachmentMapper files = mock(NoteAttachmentMapper.class);

    /**
     * 外部对象存储边界。
     */
    private final NoteAttachmentStorage storage = mock(NoteAttachmentStorage.class);

    /**
     * 预留与回收任务。
     */
    private final NoteAttachmentCleanup cleanup = mock(NoteAttachmentCleanup.class);

    /**
     * 修订与附件关系共同提交。
     */
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);

    /**
     * 按历史版本回读。
     */
    private final BusinessNoteReadMapper reads = mock(BusinessNoteReadMapper.class);

    /**
     * 来源可写性。
     */
    private final DatasourceRecordMapper sources = mock(DatasourceRecordMapper.class);

    /**
     * 防重回调。
     */
    private final MutationService mutations = mock(MutationService.class);

    /**
     * 操作审计。
     */
    private final AuditService audit = mock(AuditService.class);

    /**
     * 实质变更通知。
     */
    private final DatasourceEvents events = mock(DatasourceEvents.class);

    /**
     * 执行真实附件校验和修订保存。
     */
    private final BusinessNoteServiceImpl service = new BusinessNoteServiceImpl(
            notes,
            revisions,
            files,
            storage,
            cleanup,
            manager,
            reads,
            sources,
            mock(IdentityDirectory.class),
            mutations,
            mock(ReviewService.class),
            mock(PermissionService.class),
            audit,
            events);

    /**
     * 请求字段。
     */
    private final BusinessNoteDTO input = new BusinessNoteDTO();

    /**
     * 本次合成操作编号。
     */
    private final String command = "e40d337e-02f1-4cd6-a6aa-21f7e3b35512";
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
     * 模拟平台数据库分配主键，所有内容均保留在内存中。
     */
    @BeforeEach
    void setup() {
        login(7L);
        input.setSourceId("9");
        input.setTitle("站点说明");
        var source = new DatasourcePO();
        source.setId(9L);
        source.setLifecycle("ENABLED");
        when(sources.lock(9L)).thenReturn(source);
        when(manager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(mutations.execute(any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any()))
                .thenAnswer(call -> call.<Supplier<MutationVO>>getArgument(7).get());
        when(notes.insert(any(BusinessNotePO.class))).thenAnswer(call -> {
            call.<BusinessNotePO>getArgument(0).setId(18L);
            return 1;
        });
        when(revisions.insert(any(BusinessNoteRevisionPO.class))).thenAnswer(call -> {
            call.<BusinessNoteRevisionPO>getArgument(0).setId(51L);
            return 1;
        });
        when(files.insert(any(NoteAttachmentPO.class))).thenAnswer(call -> {
            call.<NoteAttachmentPO>getArgument(0).setId(81L);
            return 1;
        });
    }

    /**
     * 上传故障保留回收预留，只有链接原件成功后才允许清除预留。
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void keepsReservationWhileUploadIsUnconfirmed(boolean fails) {
        var raw = "现场说明".getBytes(StandardCharsets.UTF_8);
        var uploads = List.of(new Attachment("站点说明.txt", raw));
        if (fails) {
            doThrow(BizIllegalException.state("上传未完成")).when(storage).upload(any(), same(raw));
            assertThatThrownBy(() -> service.save(null, command, input, uploads))
                    .hasMessageContaining("上传未完成");
            verify(manager).rollback(any());
            verify(cleanup).reserveUploads(any());
            verify(cleanup, never()).completeUploads(any());
            verifyNoInteractions(files, audit);
            return;
        }
        var result = service.save(null, command, input, uploads);
        assertThat(result.getTargetId()).isEqualTo("18");
        var order = inOrder(cleanup, storage, reads, manager);
        order.verify(cleanup).reserveUploads(any());
        order.verify(cleanup).lockUpload(any());
        order.verify(storage)
                .upload(argThat(item -> item.getDigest().equals(NoteAttachmentStorage.sha256(raw))), same(raw));
        order.verify(reads).link(18L, 51L, 81L);
        order.verify(cleanup).completeUploads(any());
        order.verify(manager).commit(any());
    }

    /**
     * 路径、错误类型和无效文本都不能在对象存储中留下原件。
     */
    @ParameterizedTest
    @ValueSource(strings = {"../说明.txt", "路径\\说明.txt", "错误.pdf", "错误.xlsx", "空.txt", "控制字符.csv", "错误编码.md"})
    void rejectsUnsupportedOriginals(String name) {
        var content =
                switch (name) {
                    case "空.txt" -> new byte[0];
                    case "控制字符.csv" -> new byte[] {0};
                    case "错误编码.md" -> new byte[] {(byte) 0xff};
                    default -> "普通文本".getBytes(StandardCharsets.UTF_8);
                };
        assertThatThrownBy(() -> service.save(null, command, input, List.of(new Attachment(name, content))))
                .isInstanceOf(BizIllegalException.class);
        verifyNoInteractions(storage, cleanup, manager, mutations);
    }

    /**
     * 只允许复用原修订中的文件，实际正文变化才触发依赖通知。
     */
    @ParameterizedTest
    @ValueSource(strings = {"旧附件", "正文更新", "标题更新", "无变化"})
    void checksAttachmentOwnershipAndChangeScope(String mode) {
        var note = new BusinessNotePO();
        note.setId(18L);
        note.setSourceId(9L);
        note.setRevision(1);
        note.setVersion(3);
        note.setState("ACTIVE");
        var revision = new BusinessNoteRevisionPO();
        revision.setId(50L);
        revision.setTitle("站点说明");
        revision.setBody("旧正文");
        var attachment = new NoteAttachmentPO();
        attachment.setId(81L);
        when(notes.selectById(18L)).thenReturn(note);
        when(notes.selectOne(any())).thenReturn(note);
        when(revisions.selectOne(any())).thenReturn(revision);
        when(reads.attachments(50L)).thenReturn(List.of(attachment));
        when(reads.references(18L)).thenReturn(1);
        input.setExpectedVersion(3);
        input.setBody("正文更新".equals(mode) ? "已核对新正文" : "旧正文");
        input.setKeptAttachmentIds(List.of("旧附件".equals(mode) ? "80" : "81"));
        if ("标题更新".equals(mode)) input.setTitle("新标题");
        if ("旧附件".equals(mode)) {
            assertThatThrownBy(() -> service.save(18L, command, input, List.of()))
                    .hasMessageContaining("不属于当前");
            verifyNoInteractions(storage, audit, events);
            return;
        }
        var result = service.save(18L, command, input, List.of());
        boolean changed = !"无变化".equals(mode);
        assertThat(result.getVersion()).isEqualTo(changed ? 4 : 3);
        verify(reads, times(changed ? 1 : 0)).link(18L, 51L, 81L);
        verify(events, times("正文更新".equals(mode) ? 1 : 0)).businessNote(9L, 18L, 2, 4, 50L, 51L);
        verifyNoInteractions(storage);
    }
}
