package com.dataocean.module.datasource.source;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * 两类数据库适配器共享的内部结构事实。
 */
public interface SourceMetadata {

    /**
     * 已枚举的对象。目录身份和字段均使用数据库返回原值。
     *
     * @param catalog 数据库名称
     * @param schema PostgreSQL Schema，MySQL 时为空字符串
     * @param name 对象名称
     * @param type 由实际源库结构识别的对象类型
     * @param comment 数据库声明的对象注释
     * @param identity 库可提供的对象标识，缺少时保留空值
     * @param parent 分区父对象的路径，其他对象为空
     */
    record ObjectRef(
            String catalog, String schema, String name, String type, String comment, String identity, String parent) {}

    /**
     * 一个字段的来源结构，不包含业务解释。
     *
     * @param name 源库字段名
     * @param type 包含必要参数的源库类型
     * @param nullable 字段是否允许空值
     * @param defaultValue 数据库默认表达式
     * @param generated 由数据库生成时为真
     * @param comment 来源注释
     * @param ordinal 字段顺序，从 1 开始
     */
    record Field(
            String name,
            String type,
            boolean nullable,
            String defaultValue,
            boolean generated,
            String comment,
            int ordinal) {}

    /**
     * 数据库声明的键或索引成员，同名记录按顺序组成复合键。
     *
     * @param name 键或索引名称，驱动可能未提供
     * @param field 字段名，表达式索引允许为空
     * @param ordinal 成员在键内的顺序
     * @param referencedObject 外键目标路径，其他键为空
     * @param referencedField 外键目标字段
     * @param unique 唯一索引或主键为真
     */
    record Key(
            String name, String field, int ordinal, String referencedObject, String referencedField, boolean unique) {

        /**
         * 在单个对象的同类约束中按来源分组。未命名外键不能混入其他目标的字段。
         * 保留采集顺序以便受限目录稳定选取候选，组内依照键成员序号排序。
         */
        public static List<List<Key>> groups(List<Key> keys) {
            var grouped = new LinkedHashMap<Constraint, List<Key>>();
            for (Key key : keys) {
                // 只有匿名键需要额外区分目标，具名复合键始终整组交给调用方核验。
                String target = key.name() == null || key.name().isBlank() ? key.referencedObject() : null;
                grouped.computeIfAbsent(new Constraint(key.name(), target), ignored -> new ArrayList<>())
                        .add(key);
            }
            var result = new ArrayList<List<Key>>();
            for (var entry : grouped.entrySet()) {
                // 仅当同一目标的匿名外键全部只有第一位成员时，才能确定它们是独立的单列约束。
                var members = entry.getValue();
                if (entry.getKey().anonymousTarget() != null
                        && members.stream().allMatch(member -> member.ordinal() == 1)) {
                    // 每条约束单独保留序号一，避免写入同一约束时冲突或误伤另一条依赖。
                    members.forEach(member -> result.add(List.of(member)));
                } else {
                    // 具名约束和复合键只按原始序号排序，不能按列名或遍历顺序猜测成员归属。
                    result.add(members.stream()
                            .sorted(Comparator.comparingInt(Key::ordinal))
                            .toList());
                }
            }
            return List.copyOf(result);
        }

        /**
         * 约束身份只在本次结构观察内有效。
         *
         * @param name 驱动返回的原始名称
         * @param anonymousTarget 未命名外键对应的目标对象
         */
        private record Constraint(String name, String anonymousTarget) {}
    }

    /**
     * 完成某对象必要属性读取后得到的候选结构。
     *
     * @param object 对象标识和注释
     * @param fields 字段清单
     * @param primaryKeys 主键成员
     * @param foreignKeys 外键成员
     * @param indexes 适用的物理索引成员
     * @param indexLimitation 驱动明确不支持时的原因。通常省略，保持原结构摘要不变
     */
    record Structure(
            ObjectRef object,
            List<Field> fields,
            List<Key> primaryKeys,
            List<Key> foreignKeys,
            List<Key> indexes,
            @JsonInclude(JsonInclude.Include.NON_NULL) String indexLimitation) {

        /**
         * 正常读取和普通视图不带驱动异常。
         */
        public Structure(
                ObjectRef object, List<Field> fields, List<Key> primaryKeys, List<Key> foreignKeys, List<Key> indexes) {
            this(object, fields, primaryKeys, foreignKeys, indexes, null);
        }

        /**
         * 物理索引不适用、适配器缺少能力与读到空集合是不同的采集事实。
         */
        public String indexStatus() {
            if ("VIEW".equals(object.type())) {
                return "NOT_APPLICABLE";
            }
            if (indexLimitation != null) {
                return "UNSUPPORTED";
            }
            return indexes.isEmpty() ? "READ_EMPTY" : "READ_VALUE";
        }
    }

    /**
     * 可用于观察原会话的身份。会话号复用时还须比对随机标记和启动时刻。
     *
     * @param instance 来源实例身份
     * @param sessionId 源端会话编号
     * @param started 会话启动时刻，MySQL 通过连接属性比对
     * @param marker 每次连接生成的随机标记
     */
    record Session(String instance, long sessionId, String started, String marker) {}
}
