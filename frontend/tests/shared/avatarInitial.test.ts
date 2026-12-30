import { expect, it } from 'vitest';
import { avatarInitial } from '../../src/shared/avatarInitial';

/**
 * 头像只取第一个完整的可见字符，组合附标、扩展汉字和连字均不能拆开。
 */
it.each([
  ['李明', '李'],
  ['𠮷明', '𠮷'],
  ['E\u0301mile', 'E\u0301'],
  ['किरण', 'कि'],
  ['👩‍💻测试', '👩‍💻'],
  ['', ''],
  [undefined, ''],
])('姓名 %s 的头像首字为 %s', (name, expected) => {
  expect(avatarInitial(name)).toBe(expected);
});
