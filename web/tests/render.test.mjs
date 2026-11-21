import { test } from 'node:test';
import assert from 'node:assert/strict';
import { compositeAvatar, renderFrame, averageColor, samplerFromImage } from '../src/render.mjs';

/** 造一张纯色 RGBA 图。 */
function solid(width, height, [r, g, b, a = 255]) {
  const data = new Uint8ClampedArray(width * height * 4);
  for (let i = 0; i < data.length; i += 4) {
    data[i] = r;
    data[i + 1] = g;
    data[i + 2] = b;
    data[i + 3] = a;
  }
  return { width, height, data };
}

const canvas = { width: 200, height: 150 };

test('圆形裁切：圆内被替换为头像颜色，圆外一个像素都不变', () => {
  const out = new Uint8ClampedArray(solid(200, 150, [0, 0, 0]).data);
  compositeAvatar(out, canvas, { centerX: 0.5, centerY: 0.5, diameter: 0.2, rotationDeg: 0 }, solid(64, 64, [255, 0, 0]), {});

  const idx = (x, y) => (y * 200 + x) * 4;
  // 圆心：替换为红色
  assert.deepEqual([...out.slice(idx(100, 75), idx(100, 75) + 3)], [255, 0, 0]);
  // 圆外（半径 20px：直径 0.2*200=40 → 半径 20），(100, 40) 距离 35 → 保持黑色
  assert.deepEqual([...out.slice(idx(100, 40), idx(100, 40) + 3)], [0, 0, 0]);
  // 角落保持黑色
  assert.deepEqual([...out.slice(0, 3)], [0, 0, 0]);
});

test('圆形边界处的颜色过渡被覆盖，不出现黑色锯齿', () => {
  const out = new Uint8ClampedArray(solid(200, 150, [0, 0, 0]).data);
  compositeAvatar(out, canvas, { centerX: 0.5, centerY: 0.5, diameter: 0.2 }, solid(64, 64, [0, 255, 0]), {});
  const [r, g] = averageColor({ width: 200, height: 150, data: out }, 100, 75, 14);
  assert.ok(g > 240, `圆内应为绿色，实际 g=${g}`);
  assert.ok(r < 10, `圆内不应残留黑色，实际 r=${r}`);
});

test('描边：白色外环宽度符合 borderWidth（相对画布宽度）', () => {
  const out = new Uint8ClampedArray(solid(200, 150, [0, 0, 0]).data);
  const diameter = 0.2; // 40px
  const borderWidth = 0.02; // 4px
  compositeAvatar(out, canvas, { centerX: 0.5, centerY: 0.5, diameter }, solid(64, 64, [255, 0, 0]), {
    borderWidth,
    borderColor: '#FFFFFF',
  });
  const idx = (x, y) => (y * 200 + x) * 4;
  // 半径 20；描边带在 20…24 之间：(100+22, 75) 应为白色描边
  assert.equal(out[idx(122, 75)], 255);
  assert.equal(out[idx(122, 75) + 1], 255);
  // (100+26, 75) 在描边外，保持黑色
  assert.equal(out[idx(126, 75)], 0);
});

test('旋转：方形头像旋转 90° 后方向改变（角点采样）', () => {
  // 左半红、右半蓝的方形头像
  const img = solid(64, 64, [255, 0, 0]);
  for (let y = 0; y < 64; y++) for (let x = 32; x < 64; x++) {
    const i = (y * 64 + x) * 4;
    img.data[i] = 0;
    img.data[i + 2] = 255;
  }
  const make = (rot) => {
    const out = new Uint8ClampedArray(solid(200, 150, [0, 0, 0]).data);
    compositeAvatar(out, canvas, { centerX: 0.5, centerY: 0.5, diameter: 0.4, rotationDeg: rot }, img, {});
    return out;
  };
  const idx = (x, y) => (y * 200 + x) * 4;
  const upright = make(0);
  // 圆内偏左 (100-20, 75) 为红，偏右 (100+20, 75) 为蓝
  assert.ok(upright[idx(80, 75)] > 200 && upright[idx(80, 75) + 2] < 50);
  assert.ok(upright[idx(120, 75) + 2] > 200 && upright[idx(120, 75)] < 50);
  const rotated = make(90);
  // 顺时针旋转 90°：原来的左侧红色转到上方
  assert.ok(rotated[idx(100, 75 - 20)] > 200 && rotated[idx(100, 75 - 20) + 2] < 60);
});

test('旋转 0° 与 360° 完全一致（角度归一化）', () => {
  const img = solid(16, 16, [12, 200, 34]);
  const a = new Uint8ClampedArray(solid(200, 150, [5, 5, 5]).data);
  const b = new Uint8ClampedArray(solid(200, 150, [5, 5, 5]).data);
  compositeAvatar(a, canvas, { centerX: 0.5, centerY: 0.5, diameter: 0.2, rotationDeg: 0 }, img, {});
  compositeAvatar(b, canvas, { centerX: 0.5, centerY: 0.5, diameter: 0.2, rotationDeg: 360 }, img, {});
  assert.deepEqual([...a], [...b]);
});

test('非方形头像居中裁切，不拉伸变形', () => {
  // 400x100 的横向图：中间 100px 是红色，其余是绿色；裁切后应全红
  const img = solid(400, 100, [0, 255, 0]);
  for (let y = 0; y < 100; y++) for (let x = 150; x < 250; x++) {
    const i = (y * 400 + x) * 4;
    img.data[i] = 255;
    img.data[i + 1] = 0;
  }
  const out = new Uint8ClampedArray(solid(200, 150, [0, 0, 0]).data);
  compositeAvatar(out, canvas, { centerX: 0.5, centerY: 0.5, diameter: 0.2 }, img, {});
  assert.ok(averageColor({ width: 200, height: 150, data: out }, 100, 75, 10)[0] > 240);
});

test('renderFrame 不修改源图（非破坏性导出）', () => {
  const source = solid(200, 150, [10, 20, 30]);
  const snapshot = new Uint8ClampedArray(source.data);
  const project = {
    schemaVersion: 1,
    canvas: { orientation: 'up', width: 200, height: 150 },
    source: { kind: 'photo', isMotionPhoto: false },
    people: [
      {
        id: '11111111-2222-4333-8444-555555555555',
        displayOrder: 0,
        coverFace: { centerX: 0.5, centerY: 0.5, width: 0.2, height: 0.2, confidence: 0.9 },
        avatarRef: 'local-avatar-a',
        placement: { auto: { scale: 1.15, offsetX: 0, offsetY: 0 }, manual: null },
        track: null,
        status: 'ready',
      },
    ],
    stickers: [],
  };
  const result = renderFrame(source, project, { 'local-avatar-a': solid(32, 32, [255, 255, 255]) });
  assert.deepEqual([...source.data], [...snapshot], '源图必须保持原样');
  assert.notEqual(result.data, source.data);
  assert.ok(averageColor(result, 100, 75, 10)[0] > 240, '头像应已合成到画布');
});

test('未分配头像 / status=unassigned 的人绝不被自动遮盖', () => {
  const source = solid(200, 150, [10, 20, 30]);
  const base = {
    schemaVersion: 1,
    canvas: { orientation: 'up', width: 200, height: 150 },
    source: { kind: 'photo', isMotionPhoto: false },
    stickers: [],
  };
  const people = [
    { id: 'a', displayOrder: 0, coverFace: { centerX: 0.5, centerY: 0.5, width: 0.2, height: 0.2, confidence: 0.9 }, avatarRef: null, placement: { auto: { scale: 1.15, offsetX: 0, offsetY: 0 }, manual: null }, track: null, status: 'unassigned' },
    // 即使误带 avatarRef，只要状态是 unassigned 也不渲染（防御性）
    { id: 'b', displayOrder: 1, coverFace: { centerX: 0.5, centerY: 0.5, width: 0.2, height: 0.2, confidence: 0.9 }, avatarRef: 'local-avatar-a', placement: { auto: { scale: 1.15, offsetX: 0, offsetY: 0 }, manual: null }, track: null, status: 'unassigned' },
  ];
  const result = renderFrame(source, { ...base, people }, { 'local-avatar-a': solid(32, 32, [255, 255, 255]) });
  assert.deepEqual([...result.data], [...source.data]);
});

test('层级：zIndex 大的后画，压在小的上面', () => {
  const source = solid(200, 150, [0, 0, 0]);
  const project = {
    schemaVersion: 1,
    canvas: { orientation: 'up', width: 200, height: 150 },
    source: { kind: 'photo', isMotionPhoto: false },
    people: [],
    stickers: [
      { id: 's1', avatarRef: 'local-red', centerX: 0.5, centerY: 0.5, diameterByCanvasWidth: 0.3, rotationDeg: 0, zIndex: 0 },
      { id: 's2', avatarRef: 'local-blue', centerX: 0.5, centerY: 0.5, diameterByCanvasWidth: 0.3, rotationDeg: 0, zIndex: 5 },
    ],
  };
  const result = renderFrame(source, project, {
    'local-red': solid(8, 8, [255, 0, 0]),
    'local-blue': solid(8, 8, [0, 0, 255]),
  });
  const [r, , b] = averageColor(result, 100, 75, 8);
  assert.ok(b > 200 && r < 60, `上层蓝色应覆盖红色，实际 r=${r} b=${b}`);
});

test('同 zIndex 时数据顺序在后的覆盖在上', () => {
  const source = solid(200, 150, [0, 0, 0]);
  const project = {
    schemaVersion: 1,
    canvas: { orientation: 'up', width: 200, height: 150 },
    source: { kind: 'photo', isMotionPhoto: false },
    people: [],
    stickers: [
      { id: 's1', avatarRef: 'local-red', centerX: 0.5, centerY: 0.5, diameterByCanvasWidth: 0.3, rotationDeg: 0, zIndex: 1 },
      { id: 's2', avatarRef: 'local-blue', centerX: 0.5, centerY: 0.5, diameterByCanvasWidth: 0.3, rotationDeg: 0, zIndex: 1 },
    ],
  };
  const result = renderFrame(source, project, { 'local-red': solid(8, 8, [255, 0, 0]), 'local-blue': solid(8, 8, [0, 0, 255]) });
  assert.ok(averageColor(result, 100, 75, 8)[2] > 200);
});

test('samplerFromImage 越界返回透明', () => {
  const s = samplerFromImage(solid(4, 4, [1, 2, 3, 4]));
  assert.deepEqual(s(0.5, 0.5), [1, 2, 3, 4]);
  assert.deepEqual(s(-0.5, 0.5), [0, 0, 0, 0]);
});

test('头像缺失时不崩溃，退化绘制占位圆', () => {
  const out = new Uint8ClampedArray(solid(200, 150, [0, 0, 0]).data);
  compositeAvatar(out, canvas, { centerX: 0.5, centerY: 0.5, diameter: 0.2 }, undefined, {});
  assert.ok(averageColor({ width: 200, height: 150, data: out }, 100, 75, 8)[0] > 150);
});

test('端到端：只改已分配头像的圆形区域，其他像素逐字节不变', async () => {
  const { makeGroupPhoto, makeAvatar } = await import('../src/demoAssets.mjs');
  const { buildPeople, toProject } = await import('../src/project.mjs');
  const photo = makeGroupPhoto({ width: 600, height: 450 });
  const avatars = new Map([['local-avatar-demo1', makeAvatar(1037, 192)], ['local-avatar-demo2', makeAvatar(1074, 192)]]);
  const people = buildPeople(photo.faces, (_f, i) => (i < 2 ? `local-avatar-demo${i + 1}` : null));
  const project = toProject({ canvas: { orientation: 'up', width: 600, height: 450 }, source: { kind: 'photo' }, people, stickers: [] });
  const out = renderFrame(photo, project, avatars);
  const circles = people
    .filter((p) => p.avatarRef)
    .map((p) => {
      const d = Math.max(p.coverFace.width, p.coverFace.height * 0.72) * 1.15 * 600;
      return { x: p.coverFace.centerX * 600, y: p.coverFace.centerY * 450, r: d / 2 + 3 };
    });
  let changed = 0;
  let outside = 0;
  for (let k = 0; k < 600 * 450; k++) {
    const i = k * 4;
    if (out.data[i] !== photo.data[i] || out.data[i + 1] !== photo.data[i + 1] || out.data[i + 2] !== photo.data[i + 2]) {
      changed++;
      const x = k % 600;
      const y = Math.floor(k / 600);
      if (!circles.some((c) => Math.hypot(x + 0.5 - c.x, y + 0.5 - c.y) <= c.r)) outside++;
    }
  }
  assert.ok(changed > 1000, '应当有头像被合成进去');
  assert.equal(outside, 0, '圆形之外不得有任何像素改变');
});

test('端到端：未分配人物所在区域像素完全不变（保持原样）', async () => {
  const { makeGroupPhoto, makeAvatar } = await import('../src/demoAssets.mjs');
  const { buildPeople, toProject } = await import('../src/project.mjs');
  const photo = makeGroupPhoto({ width: 600, height: 450 });
  const avatars = new Map([['local-avatar-demo1', makeAvatar(1037, 192)]]);
  // 只给第 1 个人分配；其余保持原样
  const people = buildPeople(photo.faces, (_f, i) => (i === 0 ? 'local-avatar-demo1' : null));
  const project = toProject({ canvas: { orientation: 'up', width: 600, height: 450 }, source: { kind: 'photo' }, people, stickers: [] });
  const out = renderFrame(photo, project, avatars);
  for (const person of people.slice(1)) {
    const cx = Math.round(person.coverFace.centerX * 600);
    const cy = Math.round(person.coverFace.centerY * 450);
    const i = (cy * 600 + cx) * 4;
    assert.deepEqual([...out.data.slice(i, i + 3)], [...photo.data.slice(i, i + 3)], `人物 ${person.displayOrder + 1} 不应被遮盖`);
  }
});
