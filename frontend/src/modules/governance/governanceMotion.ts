/**
 * 以轻微的进场或局部强调衔接治理步骤，动画不会延后实际状态与焦点。
 */
export function playGovernanceCue(element: HTMLElement | null, cue: 'arrival' | 'highlight') {
  if (!element?.animate || window.matchMedia('(prefers-reduced-motion: reduce)').matches) return;
  for (const animation of element.getAnimations()) {
    // 连续处理时只替换属于当前条目的提示，保留组件已有交互效果。
    if (animation.id === 'governance-cue') animation.cancel();
  }
  const arrival = cue === 'arrival';
  const animation = element.animate(
    arrival
      ? [
          { opacity: 0.48, transform: 'translateY(4px)' },
          { opacity: 1, transform: 'translateY(0)' },
        ]
      : [{ boxShadow: '0 0 0 4px var(--do-selected)' }, { boxShadow: '0 0 0 4px transparent' }],
    { duration: arrival ? 210 : 340, easing: 'ease-out' },
  );
  animation.id = 'governance-cue';
}
