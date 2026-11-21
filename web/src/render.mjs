// AvatarPin 纯函数像素合成内核：与浏览器页面、Node 测试、截图脚本共用。
// 输入：{ width, height, data: Uint8ClampedArray(RGBA) } + 头像图像 + 工程数据；
// 输出：新的 RGBA 结果（绝不修改输入）。
import { rectForPerson, sortedByZ, toPixels } from './geometry.mjs';

/** 采样器抽象：给定像素坐标返回 [r,g,b,a] 0…255。 */
export function samplerFromImage(image) {
  const { width, height, data } = image;
  const pick = (x, y) => {
    if (x < 0 || y < 0 || x >= width || y >= height) return [0, 0, 0, 0];
    const i = (Math.floor(y) * width + Math.floor(x)) * 4;
    return [data[i], data[i + 1], data[i + 2], data[i + 3]];
  };
  // 头像尺寸通常远大于目标圆，直接最近邻采样即可；保证质量不糊
  return (u, v) => pick(u * (width - 1), v * (height - 1));
}

/** 居中方形裁切 + 圆形软边采样器：把任意宽高比的头像变成圆内内容。 */
function circularAvatarSampler(image) {
  const { width, height, data } = image;
  const side = Math.min(width, height);
  const ox = (width - side) / 2;
  const oy = (height - side) / 2;
  return (u, v) => {
    const x = ox + u * (side - 1);
    const y = oy + v * (side - 1);
    const i = (Math.floor(y) * width + Math.floor(x)) * 4;
    return [data[i], data[i + 1], data[i + 2], data[i + 3]];
  };
}

function parseHex(hex) {
  const m = /^#([0-9A-Fa-f]{6})$/.exec(hex || '#FFFFFF');
  const n = parseInt(m ? m[1] : 'FFFFFF', 16);
  return [(n >> 16) & 255, (n >> 8) & 255, n & 255];
}

const lerp = (a, b, t) => a + (b - a) * t;

/**
 * 把一个圆形（可旋转）贴纸合成到目标像素数组上。
 * 只在圆的包围盒内遍历；圆外像素一个字节都不动（非破坏性）。
 */
export function compositeAvatar(out, canvasSize, rect, avatarImage, style = {}) {
  const { cx, cy, radius } = toPixels(rect, canvasSize.width, canvasSize.height);
  const angle = (-(rect.rotationDeg ?? 0) * Math.PI) / 180; // 图片内容反向旋转，使整体呈现顺时针旋转
  const cos = Math.cos(angle);
  const sin = Math.sin(angle);
  const borderWidthPx = Math.max(0, (style.borderWidth ?? 0) * canvasSize.width);
  const [br, bg, bb] = parseHex(style.borderColor);
  const outer = radius + borderWidthPx;
  const x0 = Math.max(0, Math.floor(cx - outer));
  const x1 = Math.min(canvasSize.width - 1, Math.ceil(cx + outer));
  const y0 = Math.max(0, Math.floor(cy - outer));
  const y1 = Math.min(canvasSize.height - 1, Math.ceil(cy + outer));
  const sample = avatarImage ? circularAvatarSampler(avatarImage) : null;

  for (let y = y0; y <= y1; y++) {
    for (let x = x0; x <= x1; x++) {
      const dx = x + 0.5 - cx;
      const dy = y + 0.5 - cy;
      const dist = Math.hypot(dx, dy);
      if (dist > outer + 0.5) continue;
      const horiz = dx * cos - dy * sin;
      const vert = dx * sin + dy * cos;
      const horizDist = Math.hypot(horiz, vert);
      const i = (y * canvasSize.width + x) * 4;

      if (horizDist > radius + 0.5) {
        // 描边环
        const coverage = Math.min(1, outer + 0.5 - dist);
        if (coverage <= 0) continue;
        out[i] = lerp(out[i], br, Math.min(1, coverage));
        out[i + 1] = lerp(out[i + 1], bg, Math.min(1, coverage));
        out[i + 2] = lerp(out[i + 2], bb, Math.min(1, coverage));
        continue;
      }
      // 圆内：采样头像（u,v ∈ 0…1 覆盖头像的居中正方形）
      const u = (horiz / radius) * 0.5 + 0.5;
      const v = (vert / radius) * 0.5 + 0.5;
      const rgba = sample ? sample(Math.min(1, Math.max(0, u)), Math.min(1, Math.max(0, v))) : [200, 200, 200, 255];
      const alpha = (rgba[3] / 255) * Math.min(1, radius + 0.5 - horizDist);
      if (alpha <= 0) continue;
      out[i] = lerp(out[i], rgba[0], alpha);
      out[i + 1] = lerp(out[i + 1], rgba[1], alpha);
      out[i + 2] = lerp(out[i + 2], rgba[2], alpha);
    }
  }
  return out;
}

/**
 * 渲染一帧：返回新的 { width, height, data }。
 * @param {{width:number,height:number,data:Uint8ClampedArray}} source 原图（RGBA）
 * @param {object} document AvatarPinProject（schema v1）
 * @param {Map<string, {width:number,height:number,data:Uint8ClampedArray}>} avatars avatarRef → 图像
 */
export function renderFrame(source, document, avatars) {
  const width = source.width;
  const height = source.height;
  const out = new Uint8ClampedArray(source.data); // 复制：绝不原地修改源图
  const layers = [];
  for (const person of document.people ?? []) {
    // 未分配头像的人绝不自动遮盖
    if (!person.avatarRef || person.status === 'unassigned') continue;
    layers.push({ id: person.id, rect: rectForPerson(person), avatarRef: person.avatarRef, style: person.style, zIndex: person.displayOrder });
  }
  for (const sticker of document.stickers ?? []) {
    layers.push({
      id: sticker.id,
      rect: {
        centerX: sticker.centerX,
        centerY: sticker.centerY,
        diameter: sticker.diameterByCanvasWidth,
        rotationDeg: sticker.rotationDeg ?? 0,
      },
      avatarRef: sticker.avatarRef,
      style: sticker.style,
      zIndex: sticker.zIndex ?? 0,
    });
  }
  for (const layer of sortedByZ(layers)) {
    compositeAvatar(out, { width, height }, layer.rect, avatars?.get?.(layer.avatarRef) ?? avatars?.[layer.avatarRef], layer.style ?? {});
  }
  return { width, height, data: out };
}

/** 取圆形区域的平均颜色（用于测试与缩略图）。 */
export function averageColor(image, cx, cy, radius) {
  let r = 0, g = 0, b = 0, n = 0;
  for (let y = Math.floor(cy - radius); y <= cy + radius; y++) {
    for (let x = Math.floor(cx - radius); x <= cx + radius; x++) {
      if (x < 0 || y < 0 || x >= image.width || y >= image.height) continue;
      if (Math.hypot(x - cx, y - cy) > radius * 0.7) continue;
      const i = (y * image.width + x) * 4;
      r += image.data[i]; g += image.data[i + 1]; b += image.data[i + 2]; n++;
    }
  }
  return n ? [r / n, g / n, b / n] : [0, 0, 0];
}
