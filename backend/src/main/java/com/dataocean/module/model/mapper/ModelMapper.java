package com.dataocean.module.model.mapper;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dataocean.common.overview.OverviewPeriod.Window;
import com.dataocean.module.model.entity.po.ModelAssignmentPO;
import com.dataocean.module.model.entity.vo.ModelCallVO;
import com.dataocean.module.model.entity.vo.ModelConnectionTestVO;

import java.util.List;

import org.apache.ibatis.annotations.Param;

/**
 * 模型状态、不可变修订、节点分配和调用记录的数据访问。
 */
public interface ModelMapper {

    /**
     * 数据库内配置与独立状态的读模型。
     *
     * @param id 模型 ID
     * @param revisionId 配置修订 ID
     * @param revision 修订号
     * @param name 配置名称
     * @param protocol 接口格式
     * @param endpoint SDK 基址
     * @param modelName 配置中的模型名
     * @param timeoutSeconds 单次上限
     * @param enabled 当前启停
     * @param version 并发版本
     * @param credentialId 秘密修订 ID
     */
    record Config(
            long id,
            long revisionId,
            int revision,
            String name,
            String protocol,
            String endpoint,
            String modelName,
            int timeoutSeconds,
            boolean enabled,
            int version,
            long credentialId) {}

    /**
     * 调用期间取得的受保护凭据。
     *
     * @param keyVersion 部署密钥版本
     * @param ciphertext 认证加密后的内容
     */
    record Credential(String keyVersion, byte[] ciphertext) {}

    /**
     * 分页读取后台配置列表。
     */
    Page<Config> list(Page<Config> page, @Param("keyword") String keyword);

    /**
     * 返回节点下拉所需的模型集合，保留已停用选项供回看。
     */
    List<Config> options();

    /**
     * 加锁读取当前配置，保证编辑、停用和分配按同一模型串行校验。
     */
    Config lockModel(long id);

    /**
     * 读取当前可测试修订，外部请求不持有平台库行锁。
     */
    Config current(long id);

    /**
     * 获取任务固定的内容修订及当前模型启停。
     */
    Config revision(long id);

    /**
     * 建立模型和初始修订指针。
     */
    void insertModel(@Param("id") long id, @Param("revisionId") long revisionId);

    /**
     * 保留一次内容保存的完整、不可变修订。
     */
    void insertRevision(Config config);

    /**
     * 保存密文并绑定模型资源。
     */
    void insertCredential(
            @Param("id") long id,
            @Param("modelId") long modelId,
            @Param("keyVersion") String keyVersion,
            @Param("ciphertext") byte[] ciphertext);

    /**
     * 只按已核准的模型与凭据修订取密文。
     */
    Credential credential(@Param("id") long id, @Param("modelId") long modelId);

    /**
     * 发布新的配置修订到后续任务。
     */
    void publish(@Param("id") long id, @Param("revisionId") long revisionId);

    /**
     * 修改当前可执行性，内容修订保持历史事实。
     */
    int setEnabled(@Param("id") long id, @Param("version") int version, @Param("enabled") boolean enabled);

    /**
     * 保存实际启停状态及该次生效时刻。
     */
    void recordUse(@Param("id") long id, @Param("version") int version, @Param("enabled") boolean enabled);

    /**
     * 更新节点分配时锁定确切业务节点。
     */
    ModelAssignmentPO lockAssignment(String node);

    /**
     * 在任务接收时读取已启用模型的当前修订。
     */
    Long binding(String node);

    /**
     * 保存测试诊断，凭据或原始响应不进入记录。
     */
    void insertConnectionTest(
            @Param("id") long id, @Param("revisionId") long revisionId, @Param("failureCode") String failureCode);

    /**
     * 只在被查看的配置修订及资源下回读最近发起的测试。
     */
    ModelConnectionTestVO latestConnectionTest(@Param("modelId") long modelId, @Param("revisionId") long revisionId);

    /**
     * 按当次修订、实际模型和节点筛选回执，状态与时间范围沿用概览口径。
     */
    Page<ModelCallVO> calls(Page<ModelCallVO> page, Window window, String metric, String keyword, String nodeCode);
}
