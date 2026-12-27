package com.dataocean.module.governance.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataocean.module.datasource.source.SourceMetadata.Key;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 核实结构变化只传播到真实受影响的外键列，避免按文本拆分物理标识。
 */
class GovernanceImpactsTest {

    /**
     * 两列各自引用同一目标的单列主键。驱动省略名称时，两条约束的成员序号都从一开始。
     */
    @Test
    void keepsIndependentUnnamedKeysToTheSameTargetSeparate() {
        var origin = new Key(null, "origin_id", 1, "nodes", "id", false);
        var destination = new Key(null, "destination_id", 1, "nodes", "id", false);
        var before = List.of(origin, destination);

        // 按两条物理约束保存才能避免成员序号冲突。移除一条不影响另一端。
        assertThat(Key.groups(before)).containsExactly(List.of(origin), List.of(destination));
        assertThat(GovernanceImpacts.changedForeignFields(before, List.of(destination)))
                .containsExactly("origin_id");
    }

    /**
     * 两条映射用竖线拼接时文本相同，但真实字段和引用目标均已更换。
     */
    @Test
    void distinguishesQuotedNamesWithoutDelimiterCollisions() {
        var before = new Key(null, "a|b", 1, "c", "id", false);
        var after = new Key(null, "a", 1, "b|c", "id", false);
        var unchanged = new Key(null, "region", 1, "zones", "code", false);

        assertThat(GovernanceImpacts.changedForeignFields(List.of(before, unchanged), List.of(after, unchanged)))
                .containsExactlyInAnyOrder("a|b", "a");
    }

    /**
     * 改名或等价排序保留原依赖，复合键中一个目标变化时需要核对全部成员。
     */
    @Test
    void projectsAllMembersOnlyWhenTheMappingChanges() {
        var before = List.of(
                new Key("old", "area", 1, "sites", "region", false), new Key("old", "site", 2, "sites", "id", false));
        var renamed = List.of(
                new Key("new", "site", 1, "sites", "id", false), new Key("new", "area", 2, "sites", "region", false));
        var changed = List.of(renamed.get(0), new Key("new", "area", 2, "sites", "zone", false));

        assertThat(GovernanceImpacts.changedForeignFields(before, renamed)).isEmpty();
        assertThat(GovernanceImpacts.changedForeignFields(before, changed)).containsExactlyInAnyOrder("area", "site");
        assertThat(GovernanceImpacts.changedForeignFields(before, List.of())).containsExactlyInAnyOrder("area", "site");
    }
}
