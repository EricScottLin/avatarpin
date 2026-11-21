// AvatarPin 几何内核（三端共用同一套规则）。
// 所有几何量相对“已应用方向后的显示画布”归一化：x/y/diameter 均以画布为基准，取值 0…1。

/** 头像直径的合法范围（画布宽度比例），与 contracts schema 一致。 */
export const MIN_DIAMETER = 0.06;
export const MAX_DIAMETER = 0.45;
/** 默认头像直径 = 脸框宽度 × 该系数（产品决定）。 */
export const DEFAULT_FACE_SCALE = 1.15;
export const DEFAULT_BORDER_WIDTH = 0.004;
export const DEFAULT_BORDER_COLOR = '#FFFFFF';

const clamp = (v, lo, hi) => Math.min(hi, Math.max(lo, v));

/** 归一化正方形矩形：保证 0 ≤ rect ≤ 1（按比例回缩，不改变圆心）。 */
export function clampCircle(rect) {
  const d = clamp(rect.diameter, MIN_DIAMETER, MAX_DIAMETER);
  const r = d / 2;
  return {
    centerX: clamp(rect.centerX, r, 1 - r),
    centerY: clamp(rect.centerY, r, 1 - r),
    diameter: d,
  };
}

/**
 * 由封面人脸框 + 放置参数计算头像圆。
 * @param {{centerX:number,centerY:number,width:number,height:number,rotationDeg?:number}} face 归一化人脸框
 * @param {{scale:number,offsetX:number,offsetY:number,lockedDiameter?:number|null,rotationDeg?:number}} placement
 * @returns {{centerX:number,centerY:number,diameter:number,rotationDeg:number}}
 */
export function avatarRectForFace(face, placement = {}) {
  const scale = placement.scale ?? DEFAULT_FACE_SCALE;
  // 圆直径以脸宽为主；脸框极窄（侧脸）时用高度兜底，保证可见
  const base = Math.max(face.width, face.height * 0.72);
  let diameter = placement.lockedDiameter ?? base * scale;
  const rect = {
    centerX: face.centerX + (placement.offsetX ?? 0),
    centerY: face.centerY + (placement.offsetY ?? 0),
    diameter,
    rotationDeg: placement.rotationDeg ?? face.rotationDeg ?? 0,
  };
  return clampCircle(rect);
}

/** 有效放置参数：人工修正优先于自动结果。 */
export function effectivePlacement(person) {
  const auto = person.placement?.auto ?? { scale: DEFAULT_FACE_SCALE, offsetX: 0, offsetY: 0 };
  const manual = person.placement?.manual;
  if (manual) {
    return { ...auto, ...manual, manual: true };
  }
  return { ...auto, manual: false };
}

/** 人物槽位 → 头像圆（自动定位 + 人工修正）。 */
export function rectForPerson(person) {
  return avatarRectForFace(person.coverFace, effectivePlacement(person));
}

/** 归一化 → 像素坐标。 */
export function toPixels(rect, width, height) {
  const d = rect.diameter * width;
  return {
    cx: rect.centerX * width,
    cy: rect.centerY * height,
    // 直径按宽度归一化，落到像素后宽度与高度取同一值（保持圆）
    diameter: d,
    radius: d / 2,
    rotationDeg: rect.rotationDeg ?? 0,
  };
}

/** 圆是否覆盖某归一化点（用于命中检测）。 */
export function circleContains(rect, x, y, width, height) {
  const p = toPixels(rect, width, height);
  const dx = x * width - p.cx;
  const dy = y * height - p.cy;
  return dx * dx + dy * dy <= p.radius * p.radius;
}

/**
 * 拖动：基于“手势起点 + translation”更新，避免拖动跳动（修复原型的 P1 问题）。
 * @param {{centerX:number,centerY:number,diameter:number}} start 手势开始时的头像圆
 * @param {number} startX 手势起点的归一化 x
 * @param {number} startY 手势起点的归一化 y
 * @param {number} currentX 当前指针归一化 x
 * @param {number} currentY 当前指针归一化 y
 */
export function dragTo(start, startX, startY, currentX, currentY) {
  return clampCircle({
    ...start,
    centerX: start.centerX + (currentX - startX),
    centerY: start.centerY + (currentY - startY),
  });
}

/**
 * 双指缩放：以捏合中心为锚点缩放直径，圆心不动（与原生端一致）。
 * @param {{centerX:number,centerY:number,diameter:number}} start
 * @param {number} factor 当前距离 / 手势开始距离
 */
export function pinchTo(start, factor) {
  return clampCircle({ ...start, diameter: start.diameter * factor });
}

/** 旋转增量（角度制，顺时针），保持圆心与直径不变。 */
export function rotateTo(start, deltaDeg) {
  const rotationDeg = ((((start.rotationDeg ?? 0) + deltaDeg) % 360) + 540) % 360 - 180;
  return { ...start, rotationDeg };
}

/** 由单独直径输入（滑块/滚轮）设置大小。 */
export function resizeTo(start, diameter) {
  return clampCircle({ ...start, diameter });
}

/** zIndex 稳定排序：zIndex 小的在下；相同 zIndex 保持数据顺序（先出现的在下）。 */
export function sortedByZ(items) {
  return items
    .map((item, index) => ({ item, index }))
    .sort((a, b) => (a.item.zIndex ?? 0) - (b.item.zIndex ?? 0) || a.index - b.index)
    .map(({ item }) => item);
}

/** 命中检测：从最上层开始，返回第一个命中的元素。 */
export function hitTest(items, x, y, width, height) {
  const ordered = sortedByZ(items).reverse();
  return ordered.find((item) => circleContains(item.rect, x, y, width, height)) ?? null;
}

/** 置顶：返回新的 zIndex（现有最大值 + 1）。 */
export function nextTopZ(items) {
  return items.reduce((max, it) => Math.max(max, it.zIndex ?? 0), -1) + 1;
}

/**
 * 人脸阅读顺序：从上到下分组（行高阈值 = 中位脸高 × 0.6），组内从左到右。
 * 两端实现必须与此一致（iOS/Kotlin 单测锁定相同输入输出）。
 */
export function readingOrder(faces) {
  if (faces.length === 0) return [];
  const heights = faces.map((f) => f.height).sort((a, b) => a - b);
  const median = heights[Math.floor(heights.length / 2)];
  const rowThreshold = median * 0.6;
  const byTop = faces
    .map((face, index) => ({ face, index }))
    .sort((a, b) => a.face.centerY - b.face.centerY || a.face.centerX - b.face.centerX);
  const rows = [];
  for (const entry of byTop) {
    const row = rows[rows.length - 1];
    if (row && Math.abs(entry.face.centerY - row.anchorY) <= rowThreshold) {
      row.items.push(entry);
    } else {
      rows.push({ anchorY: entry.face.centerY, items: [entry] });
    }
  }
  const out = [];
  for (const row of rows) {
    row.items.sort((a, b) => a.face.centerX - b.face.centerX);
    for (const entry of row.items) out.push(entry.face);
  }
  return out;
}
