package com.dataocean.module.datasource.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.dataocean.module.datasource.entity.po.CredentialChangePO;

import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 提供 CredentialChangePO 对应单表的持久化操作。
 */
public interface CredentialChangeRecordMapper extends BaseMapper<CredentialChangePO> {

    /**
     * 保存待停止的替换请求和固定核对依据，接收时刻使用数据库时钟。
     */
    int accept(@Param("change") CredentialChangePO change, @Param("evidence") String evidence);

    /**
     * 记录仍在等待停止的替换操作结论和数据库时刻。
     */
    default int finish(String id, String state, Long revision, String code, String message) {
        return update(Wrappers.<CredentialChangePO>lambdaUpdate()
                .eq(CredentialChangePO::getId, id)
                .eq(CredentialChangePO::getState, "PENDING_STOP")
                .set(CredentialChangePO::getState, state)
                .set(CredentialChangePO::getAppliedConnectionRevisionId, revision)
                .set(CredentialChangePO::getFailureCode, code)
                .set(CredentialChangePO::getFailureMessage, message)
                .setSql("stop_confirmed_at=UTC_TIMESTAMP(3),completed_at=UTC_TIMESTAMP(3)"));
    }

    /**
     * 仅调度当前来源已无在途采集的凭据替换。
     */
    List<CredentialChangePO> ready();
}
