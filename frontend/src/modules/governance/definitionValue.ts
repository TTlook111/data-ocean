import type { Definition } from './types';

/**
 * 每个字段的标签用于编辑、引用定位和模型建议差异。
 */
export type Field = {
  /**
   * 服务端声明的内容字段。
   */
  key: keyof Definition;
  /**
   * 通俗业务标签。
   */
  label: string;
  /**
   * 适合单行编辑的短内容。
   */
  short?: boolean;
};

/**
 * 同一组内容共用标题及阅读顺序。
 */
interface FieldGroup {
  /** 当前业务分组名称。 */
  title: string;
  /** 按录入顺序排列的内容定义。 */
  fields: Field[];
  /** 当前分组是否承载字段编码表。 */
  withMappings?: boolean;
}

/**
 * 表说明按用途、范围和使用约束组织，保持原字段顺序。
 */
export const tableGroups: FieldGroup[] = [
  {
    title: '业务定义',
    fields: [
      { key: 'businessName', label: '业务名称', short: true },
      { key: 'purpose', label: '业务用途' },
      { key: 'rowGrain', label: '一行代表什么' },
      { key: 'rowIdentity', label: '记录识别与去重' },
    ],
  },
  {
    title: '范围与更新',
    fields: [
      { key: 'dataScope', label: '数据范围与排除' },
      { key: 'timeSemantics', label: '业务时间' },
      { key: 'updatePolicy', label: '更新时间与保留' },
    ],
  },
  {
    title: '使用与质量',
    fields: [
      { key: 'usageNotes', label: '使用注意事项' },
      { key: 'qualityNotes', label: '已知质量问题' },
    ],
  },
];

/**
 * 字段定义按业务含义、取值、使用规则组织。
 */
export const columnGroups: FieldGroup[] = [
  {
    title: '字段定义',
    fields: [
      { key: 'fieldRole', label: '字段角色' },
      { key: 'businessName', label: '业务名称', short: true },
      { key: 'queryAliases', label: '字段别名（换行或分号分隔）' },
      { key: 'meaning', label: '业务含义' },
    ],
  },
  {
    title: '取值与格式',
    withMappings: true,
    fields: [
      { key: 'valueDescription', label: '取值说明' },
      { key: 'unitRequirement', label: '单位要求', short: true },
      { key: 'unit', label: '单位', short: true },
      { key: 'format', label: '格式', short: true },
      { key: 'nullMeaning', label: '空值含义' },
      { key: 'emptyMeaning', label: '空字符串含义' },
      { key: 'zeroMeaning', label: '零值含义' },
    ],
  },
  {
    title: '使用规则',
    fields: [
      { key: 'timeSemantics', label: '业务时间' },
      { key: 'timeZoneMode', label: '时区方式' },
      { key: 'businessTimeZone', label: '业务时区', short: true },
      { key: 'usageRule', label: '使用口径' },
      { key: 'usageNotes', label: '使用注意事项' },
      { key: 'sensitivityNotes', label: '敏感性与限制' },
    ],
  },
];

/**
 * 历史回看沿用编辑器的中文内容标签。编码表在编辑器中单独渲染。
 */
const labels = new Map<string, string>(
  [...tableGroups, ...columnGroups].flatMap((group) =>
    group.fields.map((field) => [field.key, field.label] as const),
  ),
);
labels.set('valueMappings', '编码与含义');

/**
 * 历史展示去掉仅用于填写的操作提示，未知字段仍保留原标识。
 */
export function definitionLabel(key: string) {
  return key === 'queryAliases' ? '字段别名' : (labels.get(key) ?? key);
}

/** 编辑器、建议和历史共用字段声明的显示名称，避免把内部枚举当作业务原文。 */
export const definitionOptions = {
  /** 人工选择的字段用途。 */
  fieldRole: [
    { value: 'IDENTIFIER', label: '标识' },
    { value: 'CATEGORY', label: '类别或状态' },
    { value: 'MEASURE', label: '度量' },
    { value: 'TIME', label: '业务日期或时刻' },
    { value: 'TEXT', label: '普通文本' },
  ],
  /** 时间字段的时区处理方式。 */
  timeZoneMode: [
    { value: 'LOCAL', label: '无时区' },
    { value: 'ZONED', label: '指定时区' },
  ],
  /** 计量单位约束。 */
  unitRequirement: [
    { value: 'REQUIRED', label: '必填' },
    { value: 'OPTIONAL', label: '选填' },
  ],
};

/**
 * 历史与建议保持原始编码和别名。普通业务文本不做枚举替换。
 */
export function definitionValue(key: string, value: Definition[keyof Definition]) {
  if (Array.isArray(value)) {
    // 前导零及同一成员的别名均属于固定修订。
    return (
      value
        .map(({ code, meaning, queryAliases }) =>
          [code, meaning, queryAliases].filter(Boolean).join(' · '),
        )
        .join('\n') || '—'
    );
  }
  if (key === 'fieldRole' || key === 'timeZoneMode' || key === 'unitRequirement') {
    return definitionOptions[key].find((option) => option.value === value)?.label ?? '—';
  }
  return value || '—';
}
