// 各处头像复用同一个字素分段器，避免在页面重绘时反复创建。
const graphemes = new Intl.Segmenter(undefined, { granularity: 'grapheme' });

/**
 * 只取首个完整字素，保留组合重音和连字，资料未加载时保持空白。
 */
export function avatarInitial(displayName = '') {
  return graphemes.segment(displayName).containing(0)?.segment ?? '';
}
