import { act, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { CurrentScene } from '../../src/app/CurrentScene';

// 画布只负责可选交互，模拟浏览器帧时钟和像素读取，保留实际的坐标与运动计算。
function setup(signal: boolean, maskAvailable = true) {
  const clock = new Map<number, FrameRequestCallback>();
  let frame = 0;
  vi.stubGlobal('requestAnimationFrame', (draw: FrameRequestCallback) => {
    frame += 1;
    clock.set(frame, draw);
    return frame;
  });
  vi.stubGlobal('cancelAnimationFrame', (id: number) => clock.delete(id));
  const media = Object.assign(new EventTarget(), { matches: false });
  vi.stubGlobal('matchMedia', () => media);
  vi.stubGlobal('devicePixelRatio', 3);
  const size = { width: 120, height: 90, maskAvailable };
  vi.spyOn(HTMLCanvasElement.prototype, 'clientWidth', 'get').mockImplementation(() => size.width);
  vi.spyOn(HTMLCanvasElement.prototype, 'clientHeight', 'get').mockImplementation(
    () => size.height,
  );
  const disconnect = vi.fn();
  let resize: () => void = () => {};
  vi.stubGlobal(
    'ResizeObserver',
    class {
      /** 改变容器尺寸与组件卸载各自独立。 */
      constructor(handle: () => void) {
        resize = handle;
      }
      observe = vi.fn();
      disconnect = disconnect;
    },
  );
  const draw = {
    setTransform: vi.fn(),
    beginPath: vi.fn(),
    clearRect: vi.fn(),
    stroke: vi.fn(),
    arc: vi.fn(),
    moveTo: vi.fn(),
    quadraticCurveTo: vi.fn(),
  };
  const mask = {
    ...draw,
    bezierCurveTo: vi.fn(),
    measureText: () => ({ actualBoundingBoxAscent: 10, actualBoundingBoxDescent: 2 }),
    fillText: vi.fn(),
    // 两种状态页使用相同的受控轮廓，防止字体与操作系统影响数值断言。
    getImageData: (_x: number, _y: number, w: number, h: number) => ({
      data: new Uint8ClampedArray(w * h * 4).fill(255),
    }),
  };
  let created = false;
  vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockImplementation(() => {
    const context = created ? (size.maskAvailable ? mask : null) : draw;
    created = true;
    return context as unknown as CanvasRenderingContext2D | null;
  });
  const view = render(<CurrentScene signal={signal} />);
  const canvas = screen.getByRole('region', { name: signal ? '信号波形水面' : '404 鱼群水面' });
  const capture = vi.fn();
  Object.defineProperty(canvas, 'setPointerCapture', { value: capture });
  function paint() {
    // 每一帧只执行本轮已经排好的任务，避免把后续帧当成本次重绘。
    const queue = [...clock.values()];
    clock.clear();
    act(() => queue.forEach((draw) => draw(frame * 16.7)));
  }
  return { draw, mask, canvas, clock, media, paint, resize, size, disconnect, capture, view };
}

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

it.each([true, false])('状态图按窗口和像素密度重绘，键盘退出后不留水流，异常页 %s', (signal) => {
  const { canvas, clock, paint, draw, size, resize, view, disconnect, mask, media } = setup(signal);
  expect(canvas).toHaveAttribute('data-ready', 'true');
  expect(canvas).toHaveAttribute('width', '240');
  expect(canvas.tabIndex).toBe(0);
  expect(signal ? mask.bezierCurveTo : mask.fillText).toHaveBeenCalled();
  fireEvent.keyDown(canvas, { key: ' ', code: 'Space' });
  fireEvent.keyDown(canvas, { key: 'ArrowRight' });
  paint();
  expect(draw.arc.mock.calls[0][0]).toBe(84);
  expect(draw.quadraticCurveTo.mock.calls.flat().every(Number.isFinite)).toBe(true);
  draw.arc.mockClear();
  fireEvent.keyUp(canvas, { key: ' ', code: 'Space' });
  paint();
  expect(draw.arc).not.toHaveBeenCalled();
  size.width = 180;
  resize();
  expect(canvas).toHaveAttribute('width', '360');
  media.matches = true;
  media.dispatchEvent(new Event('change'));
  paint();
  expect(clock.size).toBe(0);
  view.unmount();
  media.dispatchEvent(new Event('change'));
  expect(disconnect).toHaveBeenCalledOnce();
  expect(clock.size).toBe(0);
});

it('拖动被取消后清除交互状态并取消未执行的动画帧', () => {
  const { canvas, paint, draw, clock, capture, view } = setup(false);
  fireEvent.pointerDown(canvas, { pointerId: 4, clientX: 20, clientY: 10, buttons: 1, button: 0 });
  paint();
  expect(capture).toHaveBeenCalledWith(4);
  expect(draw.arc).toHaveBeenCalledTimes(2);
  fireEvent.pointerCancel(canvas, { pointerId: 4 });
  draw.arc.mockClear();
  fireEvent.pointerMove(canvas, { clientX: 45, clientY: 34, buttons: 0 });
  paint();
  expect(draw.arc).not.toHaveBeenCalled();
  expect(clock.size).toBe(1);
  view.unmount();
  expect(clock.size).toBe(0);
});

it('辅助画布不可用时保留状态字形，不启用无效焦点和动画', () => {
  const { canvas, clock, size, resize, paint } = setup(false, false);
  expect(canvas).not.toHaveAttribute('data-ready');
  expect(canvas.tabIndex).toBe(-1);
  expect(screen.getByText('404')).toBeInTheDocument();
  fireEvent.pointerMove(canvas, { clientX: 12, clientY: 5, buttons: 1 });
  expect(clock.size).toBe(0);
  // 浏览器允许重新分配后恢复，后续再次失败时也不留下旧读数。
  size.maskAvailable = true;
  resize();
  paint();
  expect(canvas.tabIndex).toBe(0);
  expect(clock.size).toBe(1);
  size.maskAvailable = false;
  resize();
  expect(canvas.tabIndex).toBe(-1);
  expect(clock.size).toBe(0);
});
