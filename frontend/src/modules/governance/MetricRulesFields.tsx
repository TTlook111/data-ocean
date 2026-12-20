import { Button, Form, Input, Select, Space } from 'antd';
import { selectSearchIcon } from '../../shared/controlAccessibility';
import type { DependencyField } from './GovernanceDependencyDialog';

/**
 * 已提取或待治理确认的指标执行口径。
 */
export type MetricRules = {
  /** 每个指标的统计粒度。 */
  grain?: string | null;
  /** 缺省规则与明确禁止分组必须分开。 */
  dimensionFieldIds?: string[] | null;
  /**
   * 是否必须绑定已确认的业务日期列。
   */
  dateMode?: 'NONE' | 'BUSINESS_DAY' | null;
  /**
   * 业务日期的稳定字段编号。
   */
  dateFieldId?: string | null;
  /**
   * 固定筛选的真实列身份和源库取值，空数组表示已核对无条件。
   */
  fixedFilters?:
    | {
        /** 固定过滤所依据的字段。 */
        fieldId?: string;
        /** 该字段必须匹配的业务值。 */
        value?: string;
      }[]
    | null;
  /**
   * 执行时需要从用户条件确定单一值的源字段。
   */
  requiredFilterFieldIds?: string[] | null;
  /**
   * 计量单位取固定值或按实际来源列校验。
   */
  unitMode?: 'NONE' | 'FIXED' | 'COLUMN' | null;
  /**
   * 已声明的固定单位或币种。
   */
  unit?: string | null;
  /**
   * 币种或计量单位的文本列。
   */
  unitFieldId?: string | null;
};

/**
 * 显式区分未核对筛选、确认无筛选、以及已配置的固定字段值。
 */
export type FixedFilterMode = 'NONE' | 'FIELDS';

/**
 * 指标随现有候选表单提交，不另建办理步骤。
 */
export function MetricRulesFields({
  dependencies,
  disabled,
}: {
  /** 当前指标允许使用的治理依赖。 */
  dependencies: DependencyField[];
  /** 回看定义时是否锁定编辑控件。 */
  disabled: boolean;
}) {
  const dateMode = Form.useWatch(['metricRules', 'dateMode']);
  const unitMode = Form.useWatch(['metricRules', 'unitMode']);
  const filterMode = Form.useWatch('fixedFilterMode');
  const dimensionMode = Form.useWatch('dimensionMode');
  const options = dependencies.map((field) => ({
    value: field.target.targetId,
    label: field.label,
  }));
  return (
    <section aria-label="指标执行口径">
      {/* 维度范围只可从已选择的治理依赖中指定。 */}
      <Form.Item label="统计粒度" name={['metricRules', 'grain']}>
        <Input maxLength={240} />
      </Form.Item>
      <Form.Item label="分组范围" name="dimensionMode">
        <Select
          options={[
            { value: 'DEFAULT', label: '按已确认的关联与粒度校验' },
            { value: 'NONE', label: '仅整体汇总' },
            { value: 'FIELDS', label: '仅指定维度' },
          ]}
        />
      </Form.Item>
      {dimensionMode === 'FIELDS' && (
        <Form.Item
          label="可分组字段"
          name={['metricRules', 'dimensionFieldIds']}
          rules={[{ required: true, type: 'array', min: 1, message: '请选择至少一个维度' }]}
        >
          <Select
            mode="multiple"
            maxCount={30}
            showSearch={{ searchIcon: selectSearchIcon }}
            options={options}
          />
        </Form.Item>
      )}
      {/* 仅当指标需要按日查询时，才选择对应的稳定依赖列。 */}
      <Form.Item label="业务日期" name={['metricRules', 'dateMode']}>
        <Select
          options={[
            { value: 'NONE', label: '不需要默认业务日期' },
            { value: 'BUSINESS_DAY', label: '按业务日期查询' },
          ]}
        />
      </Form.Item>
      {dateMode === 'BUSINESS_DAY' && (
        <Form.Item label="业务日期字段" name={['metricRules', 'dateFieldId']}>
          <Select options={options} />
        </Form.Item>
      )}

      {/* 明确核对有无固定筛选，避免把未提取的条件当成可忽略。 */}
      <Form.Item label="固定筛选" name="fixedFilterMode">
        <Select
          options={[
            { value: 'NONE', label: '无固定筛选' },
            { value: 'FIELDS', label: '配置固定筛选' },
          ]}
        />
      </Form.Item>
      {filterMode === 'FIELDS' && (
        <Form.List name={['metricRules', 'fixedFilters']}>
          {(fields, { add, remove }) => (
            <>
              {/* 逐行核对源字段及真实等值取值。 */}
              {fields.map(({ key, name }) => (
                <Space key={key} align="baseline" wrap>
                  <Form.Item label={`筛选字段 ${name + 1}`} name={[name, 'fieldId']}>
                    <Select options={options} style={{ minWidth: 180 }} />
                  </Form.Item>
                  <Form.Item label={`必须等于 ${name + 1}`} name={[name, 'value']}>
                    <Input maxLength={120} />
                  </Form.Item>
                  {/* 与本行字段和值共用序号，删除前一行后同步更新。 */}
                  <Button
                    aria-label={`移除筛选条件 ${name + 1}`}
                    disabled={disabled}
                    onClick={() => remove(name)}
                  >
                    移除
                  </Button>
                </Space>
              ))}
              <Form.Item>
                <Button disabled={disabled || fields.length >= 8} onClick={() => add()}>
                  添加条件
                </Button>
              </Form.Item>
            </>
          )}
        </Form.List>
      )}

      {/* 必须明确取值的字段由实际问数提供，不预设业务值。 */}
      <Form.Item label="必须指定单值的筛选字段" name={['metricRules', 'requiredFilterFieldIds']}>
        <Select mode="multiple" showSearch={{ searchIcon: selectSearchIcon }} options={options} />
      </Form.Item>

      {/* 固定单位与逐行同币种校验是不同的确认选项。 */}
      <Form.Item label="单位或币种" name={['metricRules', 'unitMode']}>
        <Select
          options={[
            { value: 'NONE', label: '无单位' },
            { value: 'FIXED', label: '固定单位或币种' },
            { value: 'COLUMN', label: '按源列核对一致性' },
          ]}
        />
      </Form.Item>
      {unitMode === 'FIXED' && (
        <Form.Item label="统一单位" name={['metricRules', 'unit']}>
          <Input maxLength={32} />
        </Form.Item>
      )}
      {unitMode === 'COLUMN' && (
        <Form.Item label="单位或币种字段" name={['metricRules', 'unitFieldId']}>
          <Select options={options} />
        </Form.Item>
      )}
    </section>
  );
}
