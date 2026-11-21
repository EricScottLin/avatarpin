import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  MIN_DIAMETER,
  MAX_DIAMETER,
  DEFAULT_FACE_SCALE,
  clampCircle,
  avatarRectForFace,
  effectivePlacement,
  rectForPerson,
  toPixels,
  dragTo,
  pinchTo,
  rotateTo,
  resizeTo,
  sortedByZ,
  hitTest,
  nextTopZ,
  readingOrder,
  circleContains,
} from '../src/geometry.mjs';

const face = { centerX: 0.4, centerY: 0.35, width: 0.12, height: 0.16, confidence: 0.95 };

test('头像直径 = 脸宽 × 1.15（产品默认规则），圆心 = 脸中心', () => {
  const rect = avatarRectForFace(face, { scale: DEFAULT_FACE_SCALE, offsetX: 0, offsetY: 0 });
  assert.ok(Math.abs(rect.diameter - 0.12 * 1.15) < 1e-9);
  assert.equal(rect.centerX, 0.4);
  assert.equal(rect.centerY, 0.35);
});

test('侧脸（框极窄）时用脸高兜底，不会变成看不见的小点', () => {
  const rect = avatarRectForFace({ centerX: 0.5, centerY: 0.5, width: 0.02, height: 0.15 }, { scale: 1.15 });
  assert.ok(rect.diameter > 0.02 * 1.15);
  assert.ok(rect.diameter <= MAX_DIAMETER);
});

test('头像圆被钳制在画布内，且直径限制在 6%…45%', () => {
  const corner = avatarRectForFace({ centerX: 0.01, centerY: 0.99, width: 0.3, height: 0.3 }, { scale: 1 });
  assert.ok(corner.centerX >= corner.diameter / 2 - 1e-9);
  assert.ok(corner.centerY <= 1 - corner.diameter / 2 + 1e-9);
  assert.ok(corner.diameter <= MAX_DIAMETER);

  const tiny = clampCircle({ centerX: 0.5, centerY: 0.5, diameter: 0.001 });
  assert.equal(tiny.diameter, MIN_DIAMETER);

  const huge = clampCircle({ centerX: 0.5, centerY: 0.5, diameter: 5 });
  assert.equal(huge.diameter, MAX_DIAMETER);
});

test('人工修正优先于自动结果', () => {
  const person = {
    coverFace: face,
    placement: { auto: { scale: 1.15, offsetX: 0, offsetY: 0 }, manual: { scale: 1.5, offsetX: 0.05, offsetY: -0.02 } },
  };
  assert.equal(effectivePlacement(person).manual, true);
  const rect = rectForPerson(person);
  assert.ok(Math.abs(rect.diameter - 0.12 * 1.5) < 1e-6);
  assert.ok(Math.abs(rect.centerX - 0.45) < 1e-9);
});

test('拖动基于手势起点：第二次拖动不会累积跳动', () => {
  const start = { centerX: 0.5, centerY: 0.5, diameter: 0.2, rotationDeg: 0 };
  const moved = dragTo(start, 0.5, 0.5, 0.6, 0.55);
  assert.ok(Math.abs(moved.centerX - 0.6) < 1e-9);
  assert.ok(Math.abs(moved.centerY - 0.55) < 1e-9);
  // 手势中途继续移动仍相对起点，不叠加
  const moved2 = dragTo(start, 0.5, 0.5, 0.55, 0.5);
  assert.ok(Math.abs(moved2.centerX - 0.55) < 1e-9);
  // 拖出画布会被钳制，不会丢失
  const clamped = dragTo(start, 0.5, 0.5, 2, -3);
  assert.ok(clamped.centerX + clamped.diameter / 2 <= 1 + 1e-9);
  assert.ok(clamped.centerY - clamped.diameter / 2 >= -1e-9);
});

test('双指缩放只改直径，圆心不动', () => {
  const start = { centerX: 0.3, centerY: 0.6, diameter: 0.2 };
  const zoomed = pinchTo(start, 1.5);
  assert.ok(Math.abs(zoomed.diameter - 0.3) < 1e-9);
  assert.equal(zoomed.centerX, 0.3);
  assert.equal(zoomed.centerY, 0.6);
  // 圆心靠边时放大，圆会被钳制回画布内（圆心随之轻微移动），保证不越界
  const edge = pinchTo({ ...start, centerX: 0.05 }, 2);
  assert.ok(edge.centerX >= edge.diameter / 2 - 1e-9);
});

test('缩放上限 45%、下限 6%', () => {
  const start = { centerX: 0.5, centerY: 0.5, diameter: 0.2 };
  assert.equal(pinchTo(start, 100).diameter, MAX_DIAMETER);
  assert.equal(pinchTo(start, 0.01).diameter, MIN_DIAMETER);
  assert.equal(resizeTo(start, 0.3).diameter, 0.3);
});

test('旋转归一化到 -180…180', () => {
  const start = { centerX: 0.5, centerY: 0.5, diameter: 0.2, rotationDeg: 170 };
  assert.equal(rotateTo(start, 30).rotationDeg, -160);
  assert.equal(rotateTo(start, -200).rotationDeg, -30);
});

test('层级排序稳定，同 zIndex 保持数据顺序', () => {
  const items = [
    { id: 'a', zIndex: 2 },
    { id: 'b', zIndex: 0 },
    { id: 'c', zIndex: 2 },
    { id: 'd', zIndex: 1 },
  ];
  assert.deepEqual(sortedByZ(items).map((i) => i.id), ['b', 'd', 'a', 'c']);
  assert.equal(nextTopZ(items), 3);
});

test('命中检测从最上层开始', () => {
  const items = [
    { id: 'bottom', rect: { centerX: 0.5, centerY: 0.5, diameter: 0.4 }, zIndex: 0 },
    { id: 'top', rect: { centerX: 0.5, centerY: 0.5, diameter: 0.1 }, zIndex: 1 },
  ];
  assert.equal(hitTest(items, 0.5, 0.5, 1000, 1000).id, 'top');
  assert.equal(hitTest(items, 0.6, 0.5, 1000, 1000).id, 'bottom');
  assert.equal(hitTest(items, 0.99, 0.5, 1000, 1000), null);
  assert.equal(circleContains({ centerX: 0.5, centerY: 0.5, diameter: 0.2 }, 0.5, 0.5, 1000, 1000), true);
});

test('归一化 → 像素：直径按画布宽度缩放，圆保持正圆', () => {
  const p = toPixels({ centerX: 0.25, centerY: 0.5, diameter: 0.2 }, 4000, 3000);
  assert.equal(p.cx, 1000);
  assert.equal(p.cy, 1500);
  assert.equal(p.diameter, 800);
  assert.equal(p.radius, 400);
});

test('阅读顺序：先上后下、组内从左到右', () => {
  const faces = [
    { centerX: 0.8, centerY: 0.5, width: 0.1, height: 0.12 },
    { centerX: 0.2, centerY: 0.5, width: 0.1, height: 0.12 },
    { centerX: 0.5, centerY: 0.2, width: 0.1, height: 0.12 },
    { centerX: 0.35, centerY: 0.205, width: 0.1, height: 0.12 },
  ];
  const ordered = readingOrder(faces);
  assert.deepEqual(ordered.map((f) => [f.centerX, f.centerY]), [
    [0.35, 0.205],
    [0.5, 0.2],
    [0.2, 0.5],
    [0.8, 0.5],
  ]);
});

test('阅读顺序的行阈值随脸高缩放（大脸照片不会把两行并成一行）', () => {
  const faces = [
    { centerX: 0.5, centerY: 0.3, width: 0.3, height: 0.36 },
    { centerX: 0.1, centerY: 0.7, width: 0.3, height: 0.36 },
  ];
  assert.deepEqual(readingOrder(faces).map((f) => f.centerX), [0.5, 0.1]);
});
