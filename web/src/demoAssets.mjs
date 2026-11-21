// 演示素材生成器：不联网、不含任何真实人物照片。
// 生成一张“合照”：渐变天空背景 + 台面 + 若干风格化人像（椭圆脸、发型、眼睛、微笑），
// 同时给出这些人像的“人脸框”作为检测结果（与真实检测器输出同一归一化格式），
// 以及若干“头像候选”（彩色圆形人像），用于演示为每个人分配头像后的效果。
//
// 所有生成都是确定性的（固定种子的伪随机），因此截图与测试可复现。

/** 32 位确定性伪随机（mulberry32）。 */
export function rng(seed) {
  let a = seed >>> 0;
  return () => {
    a |= 0;
    a = (a + 0x6d2b79f5) | 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

const mix = (u, v) => Math.min(1, Math.max(0, u));

/** 多边形填充（只用基础像素运算，Node 与浏览器行为一致）。 */
function fillPolygon(target, points, color) {
  const xs = points.map((p) => p[0]);
  const ys = points.map((p) => p[1]);
  const x0 = Math.max(0, Math.floor(Math.min(...xs)));
  const x1 = Math.min(target.width - 1, Math.ceil(Math.max(...xs)));
  const y0 = Math.max(0, Math.floor(Math.min(...ys)));
  const y1 = Math.min(target.height - 1, Math.ceil(Math.max(...ys)));
  for (let y = y0; y <= y1; y++) {
    for (let x = x0; x <= x1; x++) {
      let inside = false;
      for (let i = 0, j = points.length - 1; i < points.length; j = i++) {
        const [xi, yi] = points[i];
        const [xj, yj] = points[j];
        if (yi > y + 0.5 !== yj > y + 0.5 && x + 0.5 < ((xj - xi) * (y + 0.5 - yi)) / (yj - yi) + xi) inside = !inside;
      }
      if (!inside) continue;
      const k = (y * target.width + x) * 4;
      target.data[k] = color[0];
      target.data[k + 1] = color[1];
      target.data[k + 2] = color[2];
      target.data[k + 3] = 255;
    }
  }
}

function ellipse(target, cx, cy, rx, ry, color, { soft = false } = {}) {
  const x0 = Math.max(0, Math.floor(cx - rx));
  const x1 = Math.min(target.width - 1, Math.ceil(cx + rx));
  const y0 = Math.max(0, Math.floor(cy - ry));
  const y1 = Math.min(target.height - 1, Math.ceil(cy + ry));
  for (let y = y0; y <= y1; y++) {
    for (let x = x0; x <= x1; x++) {
      const dx = (x + 0.5 - cx) / rx;
      const dy = (y + 0.5 - cy) / ry;
      const d = dx * dx + dy * dy;
      if (d > 1) continue;
      const alpha = soft ? Math.min(1, (1 - d) * 6) : 1;
      const k = (y * target.width + x) * 4;
      target.data[k] = target.data[k] * (1 - alpha) + color[0] * alpha;
      target.data[k + 1] = target.data[k + 1] * (1 - alpha) + color[1] * alpha;
      target.data[k + 2] = target.data[k + 2] * (1 - alpha) + color[2] * alpha;
      target.data[k + 3] = 255;
    }
  }
}

const SKIN = [[246, 206, 176], [232, 184, 150], [206, 152, 116], [166, 116, 84], [120, 82, 58]];
const HAIR = [[42, 34, 30], [70, 46, 32], [120, 80, 40], [30, 30, 34], [90, 60, 40]];
const SHIRT = [[70, 110, 180], [180, 80, 90], [80, 160, 120], [150, 120, 200], [220, 160, 60]];

/**
 * 生成演示合照。
 * @returns {{width:number,height:number,data:Uint8ClampedArray,faces:Array<{centerX,centerY,width,height,confidence}>}}
 */
export function makeGroupPhoto({ width = 900, height = 675, seed = 7 } = {}) {
  const random = rng(seed);
  const image = { width, height, data: new Uint8ClampedArray(width * height * 4) };
  // 背景：上浅下深的蓝灰渐变
  for (let y = 0; y < height; y++) {
    const t = y / height;
    for (let x = 0; x < width; x++) {
      const k = (y * width + x) * 4;
      const vignette = 1 - 0.25 * Math.hypot(x / width - 0.5, y / height - 0.5);
      image.data[k] = (120 - 40 * t) * vignette + 20;
      image.data[k + 1] = (150 - 30 * t) * vignette + 25;
      image.data[k + 2] = (178 + 10 * t) * vignette + 30;
      image.data[k + 3] = 255;
    }
  }
  // 远处树影
  for (let i = 0; i < 7; i++) {
    const bx = width * (0.08 + i * 0.14) + random() * 20;
    ellipse(image, bx, height * 0.42, 18 + random() * 10, 70 + random() * 40, [70, 96, 84], { soft: true });
  }
  // 台面
  fillPolygon(image, [[0, height * 0.72], [width, height * 0.66], [width, height], [0, height]], [96, 84, 78]);

  // 4 个风格化人像：两排（后排 2 人、前排 2 人）
  const layouts = [
    { cx: 0.36, headY: 0.34, scale: 0.85 },
    { cx: 0.64, headY: 0.33, scale: 0.85 },
    { cx: 0.26, headY: 0.52, scale: 1.0 },
    { cx: 0.58, headY: 0.54, scale: 1.05 },
    { cx: 0.84, headY: 0.56, scale: 0.95 },
  ];
  const faces = [];
  layouts.forEach((layout, index) => {
    const skin = SKIN[index % SKIN.length];
    const hair = HAIR[(index + 2) % HAIR.length];
    const shirt = SHIRT[index % SHIRT.length];
    const faceW = width * 0.115 * layout.scale;
    const headCx = width * layout.cx;
    const headCy = height * layout.headY;
    const rx = faceW / 2;
    const ry = (faceW / 2) * 1.3;
    // 身体（肩膀）
    ellipse(image, headCx, headCy + ry * 2.6, rx * 2.3, ry * 1.5, shirt, { soft: true });
    // 头发
    ellipse(image, headCx, headCy - ry * 0.28, rx * 1.18, ry * 0.95, hair);
    // 脖子
    ellipse(image, headCx, headCy + ry * 0.95, rx * 0.42, ry * 0.42, skin.map((c) => Math.max(0, c - 18)));
    // 脸
    ellipse(image, headCx, headCy, rx, ry, skin);
    // 眼睛
    ellipse(image, headCx - rx * 0.36, headCy - ry * 0.12, rx * 0.12, ry * 0.09, [40, 34, 30]);
    ellipse(image, headCx + rx * 0.36, headCy - ry * 0.12, rx * 0.12, ry * 0.09, [40, 34, 30]);
    // 微笑
    for (let t = -1; t <= 1; t += 0.02) {
      ellipse(image, headCx + t * rx * 0.3, headCy + ry * 0.34 + Math.abs(t) * ry * 0.05, 1.6, 1.2, [150, 70, 70]);
    }
    faces.push({
      centerX: headCx / width,
      centerY: (headCy - ry * 0.05) / height,
      width: faceW / width,
      height: (faceW * 1.3) / height,
      confidence: 0.9 + random() * 0.09,
    });
  });
  return { ...image, faces };
}

/** 生成“头像候选”：彩色背景上的风格化头像（真实产品里来自用户相册）。 */
export function makeAvatar(seed, size = 256) {
  const random = rng(seed);
  const image = { width: size, height: size, data: new Uint8ClampedArray(size * size * 4) };
  const bgA = [random() * 200 + 30, random() * 160 + 60, random() * 200 + 40];
  const bgB = [random() * 120 + 60, random() * 120 + 60, random() * 120 + 60];
  for (let y = 0; y < size; y++) {
    for (let x = 0; x < size; x++) {
      const t = (x + y) / (2 * size);
      const k = (y * size + x) * 4;
      image.data[k] = bgA[0] * (1 - t) + bgB[0] * t;
      image.data[k + 1] = bgA[1] * (1 - t) + bgB[1] * t;
      image.data[k + 2] = bgA[2] * (1 - t) + bgB[2] * t;
      image.data[k + 3] = 255;
    }
  }
  const skin = SKIN[Math.floor(random() * SKIN.length)];
  const hair = HAIR[Math.floor(random() * HAIR.length)];
  const shirt = SHIRT[Math.floor(random() * SHIRT.length)];
  const cx = size / 2;
  const cy = size * 0.54;
  const r = size * 0.24;
  ellipse(image, cx, cy + r * 2.4, r * 1.9, r * 1.5, shirt, { soft: true });
  ellipse(image, cx, cy - r * 0.25, r * 1.22, r * 1.0, hair);
  ellipse(image, cx, cy, r, r * 1.22, skin);
  ellipse(image, cx - r * 0.35, cy - r * 0.1, r * 0.1, r * 0.08, [40, 34, 30]);
  ellipse(image, cx + r * 0.35, cy - r * 0.1, r * 0.1, r * 0.08, [40, 34, 30]);
  for (let t = -1; t <= 1; t += 0.05) ellipse(image, cx + t * r * 0.3, cy + r * 0.36 + Math.abs(t) * r * 0.05, 1.4, 1.1, [150, 70, 70]);
  return image;
}

/** 圆形头像裁剪用于演示的 avatarRef（可读的稳定名字，便于回归测试）。 */
export function demoAvatarSet(count = 6) {
  const set = new Map();
  for (let i = 1; i <= count; i++) set.set(`local-avatar-demo${i}`, makeAvatar(1000 + i * 37));
  return set;
}

export { mix as clamp01 };
