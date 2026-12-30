import { fireEvent } from '@testing-library/dom';
import { InstancedMesh, type Scene } from 'three';
import { afterEach, it, expect, vi } from 'vitest';
import { startLoginSchool } from '../../../src/modules/iam/loginSchoolScene';

// 仅替换真实 GPU 的绘制端口，几何体、相机、坐标和实例矩阵均使用正式实现。
const renderer = vi.hoisted(() => ({
  render: vi.fn(),
  setPixelRatio: vi.fn(),
  setSize: vi.fn(),
  setClearColor: vi.fn(),
  dispose: vi.fn(),
}));
vi.mock('three', async (original) => ({
  ...(await original<typeof import('three')>()),
  WebGLRenderer: class {
    /** 记录实际场景及渲染状态。 */
    constructor() {
      Object.assign(this, renderer);
    }
  },
}));

/**
 * 使用可控的像素轮廓和浏览器帧队列，减少动效与常规模式共享输入。
 */
function createScene(reduced = false, empty = false) {
  const media = Object.assign(new EventTarget(), { matches: reduced });
  vi.stubGlobal('matchMedia', () => media);
  vi.stubGlobal('Path2D', class {});
  vi.stubGlobal('devicePixelRatio', 2);
  const jobs = new Map<number, FrameRequestCallback>();
  let frame = 0;
  vi.stubGlobal('requestAnimationFrame', (job: FrameRequestCallback) => {
    frame += 1;
    jobs.set(frame, job);
    return frame;
  });
  vi.stubGlobal('cancelAnimationFrame', (id: number) => jobs.delete(id));
  const disconnect = vi.fn();
  let resize: () => void = () => {};
  vi.stubGlobal(
    'ResizeObserver',
    class {
      /** 只监听当前画布的尺寸。 */
      constructor(onResize: () => void) {
        resize = onResize;
      }
      observe = vi.fn();
      disconnect = disconnect;
    },
  );
  const mask = {
    drawImage: vi.fn(),
    clearRect: vi.fn(),
    fill: vi.fn(),
    stroke: vi.fn(),
    getImageData: (_x: number, _y: number, width: number, height: number) => {
      const data = new Uint8ClampedArray(width * height * 4);
      // 轮廓为空时应回退。正常时保留透明区以便区分采样范围。
      if (!empty) data.fill(255, 0, data.length / 2);
      return { data };
    },
  };
  vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue(
    mask as unknown as CanvasRenderingContext2D,
  );
  const canvas = document.createElement('canvas');
  const target = document.createElement('button');
  Object.defineProperties(canvas, {
    clientWidth: { value: 560, configurable: true },
    clientHeight: { value: 410 },
  });
  target.setPointerCapture = vi.fn();
  vi.spyOn(target, 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 0, 560, 410));
  const ready = vi.fn(),
    formation = vi.fn();
  const stop = startLoginSchool(canvas, target, new Image(), ready, formation);
  function paint() {
    // 只执行一帧，便于观察上下文丢失和停帧的边界。
    const queued = [...jobs.values()];
    jobs.clear();
    queued.forEach((callback) => callback(performance.now() + frame * 16));
  }
  return { media, target, canvas, ready, formation, paint, resize, jobs, stop, disconnect };
}

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

it('运行中丢失上下文后停止绘制，恢复时重建当前帧，退出后停止监听', () => {
  const { canvas, target, ready, paint, jobs, stop, disconnect, resize, formation } = createScene();
  try {
    paint();
    const scene = renderer.render.mock.calls[0][0] as Scene;
    const fish = scene.children.find((node) => node instanceof InstancedMesh) as InstancedMesh;
    expect(fish.count).toBeGreaterThan(0);
    expect([...fish.instanceMatrix.array].every(Number.isFinite)).toBe(true);
    expect(renderer.setPixelRatio).toHaveBeenCalledWith(1.65);
    Object.defineProperty(canvas, 'clientWidth', { value: 320 });
    resize();
    expect(renderer.setSize).toHaveBeenLastCalledWith(320, 410, false);
    fireEvent.pointerDown(target, { pointerId: 7, clientX: 140, clientY: 180, button: 0 });
    paint();
    const lost = new Event('webglcontextlost', { cancelable: true });
    canvas.dispatchEvent(lost);
    expect(lost.defaultPrevented).toBe(true);
    expect(ready).toHaveBeenLastCalledWith(false);
    expect(jobs.size).toBe(0);
    canvas.dispatchEvent(new Event('webglcontextrestored'));
    expect(ready).toHaveBeenLastCalledWith(true);
    paint();
    expect(renderer.render).toHaveBeenCalledTimes(3);
    expect([...fish.instanceMatrix.array].every(Number.isFinite)).toBe(true);
  } finally {
    stop();
  }
  expect(jobs.size).toBe(0);
  expect(renderer.dispose).toHaveBeenCalledOnce();
  expect(disconnect).toHaveBeenCalledOnce();
  fireEvent.click(target);
  expect(formation).not.toHaveBeenCalled();
});

it('拖动及取消不切换图形，短按只切换一次，键盘可以独立操作', () => {
  const { target, formation, paint, stop } = createScene();
  try {
    const start = { button: 0, pointerId: 1, clientX: 240, clientY: 130 };
    fireEvent.pointerDown(target, start);
    fireEvent.pointerMove(target, { ...start, clientX: 292 });
    paint();
    fireEvent.pointerUp(target, start);
    fireEvent.pointerDown(target, start);
    fireEvent.pointerCancel(target, start);
    fireEvent.pointerUp(target, start);
    expect(formation).not.toHaveBeenCalled();
    fireEvent.pointerDown(target, start);
    fireEvent.pointerUp(target, start);
    fireEvent.click(target, { detail: 1 });
    expect(formation).toHaveBeenCalledExactlyOnceWith('wave');
    fireEvent.click(target, { detail: 0 });
    expect(formation).toHaveBeenLastCalledWith('anchor');
    fireEvent.keyDown(target, { code: 'Space', key: ' ' });
    fireEvent.keyDown(target, { code: 'ArrowLeft', key: 'ArrowLeft' });
    paint();
    const scene = renderer.render.mock.lastCall?.[0] as Scene;
    const vortex = scene.children.find((node) => node.type === 'Group');
    expect(vortex?.visible).toBe(true);
    expect(vortex?.position.x).toBeLessThan(0);
    fireEvent.keyUp(target, { code: 'Space' });
    paint();
    expect(vortex?.visible).toBe(false);
  } finally {
    stop();
  }
});

it('减少动态效果时不持续调度，切换系统偏好后可恢复', () => {
  const { target, paint, jobs, media, stop } = createScene(true);
  try {
    paint();
    expect(jobs.size).toBe(0);
    fireEvent.pointerMove(target, { clientX: 42, clientY: 17 });
    expect(jobs.size).toBe(0);
    fireEvent.keyDown(target, { code: 'Space' });
    paint();
    expect(jobs.size).toBe(0);
    media.matches = false;
    media.dispatchEvent(new Event('change'));
    paint();
    expect(jobs.size).toBe(1);
    fireEvent.blur(target);
  } finally {
    stop();
  }
});

it('品牌图形没有有效轮廓时不创建绘制循环', () => {
  expect(() => createScene(false, true)).toThrow('未从品牌图形取到有效的鱼群坐标');
  expect(renderer.render).not.toHaveBeenCalled();
});
