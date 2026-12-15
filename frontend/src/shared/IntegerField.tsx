import { Form, InputNumber, Space, type FormItemProps } from 'antd';
import { numberControls } from './controlAccessibility';

/**
 * 整数范围交给表单校验，避免数字框在失焦或回车时截断、取整后提交。
 */
export function IntegerField({
  name,
  label,
  min,
  max,
  required = false,
  disabled,
}: {
  /** 字段在业务表单中的路径。 */
  name: FormItemProps['name'];
  /** 业务名称及计量单位。 */
  label: string;
  /** 允许的最小整数，含边界。 */
  min: number;
  /** 允许的最大整数，未配置时仅限制下界。 */
  max?: number;
  /** 是否必须填写，草稿允许保留未填字段。 */
  required?: boolean;
  /** 已生效且不可修改的配置保持只读。 */
  disabled?: boolean;
}) {
  const range = max === undefined ? `≥ ${min}` : `${min}～${max}`;
  return (
    // 在已有数值旁仍能看到取值范围，校验使用同一组边界。
    <Form.Item
      name={name}
      label={
        <Space size={6}>
          {label}
          <span className="muted">{range}</span>
        </Space>
      }
      normalize={(value: string | null) => {
        // 仅在数值能原样往返时转换，避免超限小数被浮点舍入成合法整数。
        if (value === null) return null;
        const numeric = Number(value);
        return String(numeric) === value ? numeric : value;
      }}
      rules={[
        { required, message: `请输入${label}` },
        { type: 'integer', min, max, message: `请输入 ${range} 的整数` },
      ]}
    >
      {/* 保留步进和键盘操作，数字框占满表单预留的列宽。 */}
      <InputNumber
        stringMode
        controls={numberControls}
        disabled={disabled}
        style={{ width: '100%' }}
      />
    </Form.Item>
  );
}
