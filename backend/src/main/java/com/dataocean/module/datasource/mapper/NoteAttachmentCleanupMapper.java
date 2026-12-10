package com.dataocean.module.datasource.mapper;

import org.apache.ibatis.annotations.Param;

/**
 * 持久化尚未提交的上传和需要补做的 OSS 删除。
 */
public interface NoteAttachmentCleanupMapper {

    /**
     * 在上传前提交预留，给网络请求一个有界的回收宽限期。
     */
    void reserveUpload(@Param("bucket") String bucket, @Param("key") String objectKey);

    /**
     * 锁定本次上传的预留，禁止网络写入与回收同一对象并发。
     */
    String lockUpload(@Param("bucket") String bucket, @Param("key") String objectKey);

    /**
     * 永久删除资料时将其原件逐一登记为待清理对象。
     */
    void queueNote(long note);

    /**
     * 领取当前 Bucket 中已到期且未被其他事务占用的对象。
     */
    String next(String bucket);

    /**
     * 成功上传的业务事务或成功清理的任务移除各自的待处理记录。
     */
    void complete(@Param("bucket") String bucket, @Param("key") String objectKey);

    /**
     * 清理失败时保留任务并延后再次尝试，避免阻塞其他对象。
     */
    void retry(@Param("bucket") String bucket, @Param("key") String objectKey);
}
