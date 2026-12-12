/**
 * 阅读器按节点纵向定位面板，这里补充水平方向的避让，保持当前操作对象可见。
 */
(function alignNodeDetails() {
  const canvas = document.querySelector('.diagram-container');
  const svg = canvas.querySelector('svg');
  const panel = document.getElementById('focus-chip');

  /**
   * 以缩放后的节点和画布为准。只有左侧不足以放下详情时才切换到右侧。
   */
  function positionPanel() {
    const selected = svg.querySelector('[data-focus-selected]');
    if (!selected || panel.hidden) {
      // 结束节点聚焦时，其他工具仍按阅读器的默认位置展示。
      panel.removeAttribute('data-align-right');
      return;
    }
    const stage = canvas.getBoundingClientRect();
    const node = selected.getBoundingClientRect();
    const left = node.left - stage.left;
    panel.toggleAttribute('data-align-right', left < panel.offsetWidth + 24 && left < stage.right - node.right);
  }

  // 同步鼠标、键盘与逐步阅读引发的切换；动画结束后再以最终位置校正。
  const observer = new MutationObserver(positionPanel);
  observer.observe(svg, { attributeFilter: ['data-focus-active', 'data-view-scale'] });
  observer.observe(panel, { attributeFilter: ['hidden'] });
  svg.addEventListener('transitionend', positionPanel);
  window.addEventListener('resize', positionPanel);
  positionPanel();
})();
