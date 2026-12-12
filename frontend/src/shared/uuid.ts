/**
 * 核对外部链接和本地回执中 UUID 的字面格式。资源归属和访问权限由服务端核验。
 */
export function isUuid(value: unknown): value is string {
  return typeof value === 'string' && /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(value);
}
