// 演示页面交互编排：所有编辑都作用于不可变的 state，渲染走 render.mjs 的纯函数内核。
import { MIN_DIAMETER, MAX_DIAMETER, rectForPerson, circleContains, sortedByZ, hitTest, dragTo, pinchTo, rotateTo, resizeTo, toPixels } from './geometry.mjs';
import { renderFrame } from './render.mjs';
import {
  buildPeople, mergeDetection, toProject, fromProject, assignAvatar, unassignAvatar, applyManual, UndoStack, uuid,
} from './project.mjs';
import { makeGroupPhoto, makeAvatar } from './demoAssets.mjs';

const $ = (id) => document.getElementById(id);
const stage = $('stage');
const ctx = stage.getContext('2d', { willReadFrequently: true });

/** 全量状态（不可变更新，撤销靠快照）。 */
let state;
let undo = new UndoStack(40);
let selected = null; // { kind: 'person'|'sticker', id }
let activeAvatarSeed = 1;
let drag = null;
const avatarCache = new Map(); // ref → ImageData

const log = (line) => {
  const el = $('log');
  el.textContent = `${new Date().toLocaleTimeString()}  ${line}\n${el.textContent}`.slice(0, 2000);
};
let toastTimer = 0;
const toast = (message) => {
  const el = $('toast');
  el.textContent = message;
  el.classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.remove('show'), 2200);
};

// ---------- 素材 ----------

function loadImageData(source) {
  const image = new Image();
  image.src = source;
  return image.decode().then(() => {
    const c = document.createElement('canvas');
    c.width = image.naturalWidth;
    c.height = image.naturalHeight;
    const g = c.getContext('2d');
    g.drawImage(image, 0, 0);
    return g.getImageData(0, 0, c.width, c.height);
  });
}

function imageDataCanvas(image, size = 512) {
  const c = document.createElement('canvas');
  c.width = image.width;
  c.height = image.height;
  const tmp = document.createElement('canvas');
  tmp.width = image.width;
  tmp.height = image.height;
  tmp.getContext('2d').putImageData(new ImageData(new Uint8ClampedArray(image.data), image.width, image.height), 0, 0);
  // 居中方形裁切后再缩放（与原生的圆形裁切规则一致）
  const side = Math.min(image.width, image.height);
  const g = c.getContext('2d');
  g.drawImage(tmp, (image.width - side) / 2, (image.height - side) / 2, side, side, 0, 0, size, size);
  return c;
}

function avatarRefFor(image) {
  const ref = `local-avatar-${uuid().slice(0, 8)}`;
  avatarCache.set(ref, image);
  return ref;
}

function avatarCss(ref, size = 96) {
  const image = avatarCache.get(ref);
  if (!image) return null;
  const c = imageDataCanvas(image, size);
  return c.toDataURL('image/png');
}

// ---------- 初始载入 ----------

function loadDemo() {
  const photo = makeGroupPhoto({ width: 900, height: 675 });
  const people = buildPeople(photo.faces, (_face, index) => {
    // 前两个人物预置头像，演示“已自动定位”；其余保持未分配，演示“保持原样”
    if (index < 2) {
      const ref = `local-avatar-demo${index + 1}`;
      if (!avatarCache.has(ref)) avatarCache.set(ref, makeAvatar(1000 + (index + 1) * 37));
      return ref;
    }
    return null;
  });
  state = {
    canvas: { orientation: 'up', width: photo.width, height: photo.height },
    source: { kind: 'photo', durationMs: 0, coverTimestampMs: 0, hasAudio: false },
    people,
    stickers: [],
    photo,
  };
  selected = people.length ? { kind: 'person', id: people[0].id } : null;
  undo = new UndoStack(40);
  log(`载入示例合照：检测到 ${people.length} 张人脸`);
  render();
}

async function loadUserPhoto(file) {
  const photo = await loadImageData(URL.createObjectURL(file));
  state = {
    canvas: { orientation: 'up', width: photo.width, height: photo.height },
    source: { kind: 'photo', durationMs: 0, coverTimestampMs: 0, hasAudio: false },
    people: [],
    stickers: [],
    photo,
  };
  selected = null;
  undo = new UndoStack(40);
  log(`载入照片 ${photo.width}×${photo.height}。Web 演示不含端侧人脸模型：点击“重新检测”后框选人脸。`);
  toast('已载入照片：点“重新检测”框选人脸');
  render();
}

function detectFaces() {
  const { photo } = state;
  if (photo.faces?.length) {
    snapshot();
    const merged = mergeDetection(state.people, photo.faces);
    state = { ...state, people: merged };
    log(`重新检测：${merged.length} 张人脸（保留已有头像分配与人工修正）`);
    render();
    return;
  }
  // 真实产品由 Vision / ML Kit 完成；演示里退化为手工框选，明确告知用户
  toast('Web 演示没有人脸模型：请在画面上拖一个框住人脸的方框');
  log('等待手工框选人脸…');
  beginManualFaceSelection();
}

function beginManualFaceSelection() {
  let start = null;
  let rectEl = null;
  stage.style.cursor = 'crosshair';
  const onDown = (event) => {
    const p = pointerNorm(event);
    start = p;
    rectEl = document.createElement('div');
    Object.assign(rectEl.style, {
      position: 'absolute', border: '2px dashed #4da3ff', borderRadius: '4px', pointerEvents: 'none', zIndex: 5,
    });
    document.body.appendChild(rectEl);
    event.preventDefault();
  };
  const onMove = (event) => {
    if (!start || !rectEl) return;
    const p = pointerNorm(event);
    const box = stage.getBoundingClientRect();
    const x = Math.min(start.x, p.x) * box.width + box.left;
    const y = Math.min(start.y, p.y) * box.height + box.top;
    const w = Math.abs(p.x - start.x) * box.width;
    const h = Math.abs(p.y - start.y) * box.height;
    Object.assign(rectEl.style, { left: `${x}px`, top: `${y}px`, width: `${w}px`, height: `${h}px` });
  };
  const onUp = (event) => {
    if (!start) return;
    const p = pointerNorm(event);
    const face = {
      centerX: (start.x + p.x) / 2,
      centerY: (start.y + p.y) / 2,
      width: Math.max(0.03, Math.abs(p.x - start.x)),
      height: Math.max(0.04, Math.abs(p.y - start.y)),
      confidence: 1,
    };
    rectEl?.remove();
    start = null;
    stage.style.cursor = '';
    window.removeEventListener('pointerdown', onDown, true);
    window.removeEventListener('pointermove', onMove, true);
    window.removeEventListener('pointerup', onUp, true);
    snapshot();
    const people = buildPeople([...state.people.map((person) => ({ ...person.coverFace })), face]);
    // 保留已有人物的头像与修正
    const byOrder = new Map(state.people.map((person) => [person.displayOrder, person]));
    state = {
      ...state,
      people: people.map((person) => {
        const prev = [...byOrder.values()].find((p) => Math.hypot(p.coverFace.centerX - person.coverFace.centerX, p.coverFace.centerY - person.coverFace.centerY) < 0.02);
        return prev ? { ...prev, displayOrder: person.displayOrder, coverFace: person.coverFace } : person;
      }),
    };
    selected = state.people.length ? { kind: 'person', id: state.people[state.people.length - 1].id } : null;
    log(`手工框选人脸：现有 ${state.people.length} 个`);
    render();
  };
  window.addEventListener('pointerdown', onDown, true);
  window.addEventListener('pointermove', onMove, true);
  window.addEventListener('pointerup', onUp, true);
}

// ---------- 状态修改 ----------

function snapshot() {
  undo.push(structuredClone({ ...state, photo: undefined, faces: undefined }));
}

function mutate(fn, { record = true } = {}) {
  if (record) snapshot();
  const next = fn(state);
  state = { ...next, photo: state.photo };
  render();
}

function selectedPerson() {
  return selected?.kind === 'person' ? state.people.find((p) => p.id === selected.id) ?? null : null;
}
function selectedSticker() {
  return selected?.kind === 'sticker' ? state.stickers.find((s) => s.id === selected.id) ?? null : null;
}

// ---------- 绘制 ----------

function render() {
  stage.width = state.canvas.width;
  stage.height = state.canvas.height;
  // 背景：把源照片画到临时 canvas，交给纯函数内核合成
  const base = document.createElement('canvas');
  base.width = state.photo.width;
  base.height = state.photo.height;
  base.getContext('2d').putImageData(new ImageData(new Uint8ClampedArray(state.photo.data), state.photo.width, state.photo.height), 0, 0);
  const sourceImage = base.getContext('2d').getImageData(0, 0, base.width, base.height);
  const project = toProject(state);
  const result = renderFrame(sourceImage, project, avatarCache);
  ctx.putImageData(new ImageData(new Uint8ClampedArray(result.data), result.width, result.height), 0, 0);
  drawOverlays(project);
  renderPeopleList(project);
  renderAvatarPicker();
  syncSlider(project);
  $('face-count').textContent = state.people.length;
  $('assigned-count').textContent = state.people.filter((p) => p.status !== 'unassigned').length;
  $('undo').disabled = !undo.canUndo;
  $('redo').disabled = !undo.canRedo;
}

function layerRects(document) {
  const rects = [];
  for (const person of document.people) {
    if (person.status === 'unassigned') {
      rects.push({ kind: 'face', id: person.id, rect: { ...person.coverFace, diameter: Math.max(person.coverFace.width, person.coverFace.height) }, face: true });
    } else {
      rects.push({ kind: 'person', id: person.id, rect: rectForPerson(person) });
    }
  }
  for (const sticker of document.stickers) {
    rects.push({
      kind: 'sticker',
      id: sticker.id,
      rect: { centerX: sticker.centerX, centerY: sticker.centerY, diameter: sticker.diameterByCanvasWidth, rotationDeg: sticker.rotationDeg },
    });
  }
  return rects;
}

function drawOverlays(document) {
  const scale = stage.width / state.canvas.width;
  ctx.save();
  ctx.lineWidth = Math.max(1.5, 2 * scale);
  for (const item of layerRects(document)) {
    const isSelected = selected && selected.id === item.id;
    if (item.face) {
      // 未分配的人：画虚线人脸框，表示“保持原样”
      const p = toPixels({ centerX: item.rect.centerX, centerY: item.rect.centerY, diameter: item.rect.diameter }, stage.width, stage.height);
      ctx.setLineDash([8 * scale, 6 * scale]);
      ctx.strokeStyle = isSelected ? 'rgba(77,163,255,0.95)' : 'rgba(230,236,245,0.55)';
      const w = item.rect.width * stage.width;
      const h = item.rect.height * stage.height;
      ctx.strokeRect(p.cx - w / 2, p.cy - h / 2, w, h);
      ctx.setLineDash([]);
      continue;
    }
    const p = toPixels(item.rect, stage.width, stage.height);
    const ring = isSelected ? 'rgba(77,163,255,0.95)' : 'rgba(255,255,255,0.55)';
    ctx.setLineDash(isSelected ? [] : [7 * scale, 5 * scale]);
    ctx.strokeStyle = ring;
    ctx.beginPath();
    ctx.arc(p.cx, p.cy, p.radius + 3 * scale, 0, Math.PI * 2);
    ctx.stroke();
    ctx.setLineDash([]);
    if (isSelected) {
      // 旋转手柄：顶部一个小圆
      const a = ((item.rect.rotationDeg ?? 0) * Math.PI) / 180;
      const hx = p.cx + Math.sin(a) * (p.radius + 14 * scale);
      const hy = p.cy - Math.cos(a) * (p.radius + 14 * scale);
      ctx.fillStyle = '#4da3ff';
      ctx.beginPath();
      ctx.arc(hx, hy, 7 * scale, 0, Math.PI * 2);
      ctx.fill();
      // 删除按钮：右上角
      ctx.fillStyle = '#ff5d6c';
      ctx.beginPath();
      ctx.arc(p.cx + p.radius * 0.72, p.cy - p.radius * 0.72, 9 * scale, 0, Math.PI * 2);
      ctx.fill();
      ctx.strokeStyle = '#fff';
      ctx.lineWidth = 2 * scale;
      ctx.beginPath();
      ctx.moveTo(p.cx + p.radius * 0.72 - 4 * scale, p.cy - p.radius * 0.72 - 4 * scale);
      ctx.lineTo(p.cx + p.radius * 0.72 + 4 * scale, p.cy - p.radius * 0.72 + 4 * scale);
      ctx.moveTo(p.cx + p.radius * 0.72 + 4 * scale, p.cy - p.radius * 0.72 - 4 * scale);
      ctx.lineTo(p.cx + p.radius * 0.72 - 4 * scale, p.cy - p.radius * 0.72 + 4 * scale);
      ctx.stroke();
    }
  }
  ctx.restore();
}

const STATUS_TEXT = {
  unassigned: '未设置',
  ready: '已自动定位',
  needsReview: '需要修正',
  trackingUncertain: '跟踪不确定',
};

function renderPeopleList(document) {
  const host = $('people');
  host.innerHTML = '';
  $('people-title').textContent = `${state.people.length} 人`;
  if (!state.people.length) {
    const empty = document.createElement('div');
    empty.className = 'hint';
    empty.textContent = '还没有人物。点“重新检测”自动识别，或直接“添加头像”手工贴。';
    host.append(empty);
    return;
  }
  state.people.forEach((person) => {
    const row = document.createElement('div');
    row.className = `person${selected?.id === person.id ? ' selected' : ''}`;
    row.dataset.id = person.id;
    const faceCanvas = imageDataCanvas({ ...state.photo, data: cropFace(state.photo, person.coverFace) }, 92);
    const faceDiv = document.createElement('div');
    faceDiv.className = 'face-thumb';
    faceDiv.style.backgroundImage = `url(${faceCanvas.toDataURL('image/png')})`;
    const main = document.createElement('div');
    main.className = 'person-main';
    const title = document.createElement('div');
    title.className = 'person-name';
    title.append(`人物 ${person.displayOrder + 1}`);
    const badge = document.createElement('span');
    badge.className = `badge ${person.status}`;
    badge.textContent = STATUS_TEXT[person.status] ?? person.status;
    title.append(badge);
    const sub = document.createElement('div');
    sub.className = 'person-sub';
    const r = rectForPerson(person);
    sub.textContent = `脸框 ${(person.coverFace.width * 100).toFixed(1)}% 宽 · 头像 ${(r.diameter * 100).toFixed(1)}% · 置信度 ${(person.coverFace.confidence * 100).toFixed(0)}%`;
    main.append(title, sub);
    const thumb = document.createElement('div');
    const avatar = person.avatarRef ? avatarCss(person.avatarRef) : null;
    thumb.className = `avatar-thumb${avatar ? '' : ' empty'}`;
    if (avatar) thumb.style.backgroundImage = `url(${avatar})`;
    else thumb.textContent = '+';
    row.append(faceDiv, main, thumb);
    row.addEventListener('click', () => {
      selected = { kind: 'person', id: person.id };
      activeAvatarSeed = person.displayOrder + 1;
      render();
    });
    host.append(row);
  });
}

function cropFace(photo, face, size = 96) {
  const width = Math.max(2, Math.round(face.width * photo.width));
  const height = Math.max(2, Math.round(face.height * photo.height));
  const x = Math.round(face.centerX * photo.width - width / 2);
  const y = Math.round(face.centerY * photo.height - height / 2);
  const out = new Uint8ClampedArray(size * size * 4);
  for (let j = 0; j < size; j++) {
    for (let i = 0; i < size; i++) {
      const sx = Math.min(photo.width - 1, Math.max(0, Math.round(x + (i / size) * width)));
      const sy = Math.min(photo.height - 1, Math.max(0, Math.round(y + (j / size) * height)));
      const src = (sy * photo.width + sx) * 4;
      const dst = (j * size + i) * 4;
      out[dst] = photo.data[src];
      out[dst + 1] = photo.data[src + 1];
      out[dst + 2] = photo.data[src + 2];
      out[dst + 3] = 255;
    }
  }
  return out;
}

function renderAvatarPicker() {
  const host = $('avatars');
  host.innerHTML = '';
  const person = selectedPerson();
  $('selected-name').textContent = person ? `人物 ${person.displayOrder + 1}` : selected?.kind === 'sticker' ? '贴纸' : '未选中人物';
  const options = [];
  for (let i = 1; i <= 6; i++) {
    const ref = `local-avatar-demo${i}`;
    if (!avatarCache.has(ref)) avatarCache.set(ref, makeAvatar(1000 + i * 37));
    options.push(ref);
  }
  for (const ref of avatarCache.keys()) if (!options.includes(ref)) options.push(ref);
  for (const ref of options) {
    const b = document.createElement('button');
    b.title = `头像 ${options.indexOf(ref) + 1}`;
    if (person?.avatarRef === ref) b.classList.add('selected');
    const av = document.createElement('div');
    av.className = 'av';
    av.style.backgroundImage = `url(${avatarCss(ref, 96)})`;
    b.append(av);
    b.addEventListener('click', () => {
      if (!person) {
        toast('先选一个“人物”，或使用“添加头像”手工贴');
        return;
      }
      mutate((s) => ({
        ...s,
        people: s.people.map((p) => (p.id === person.id ? assignAvatar(p, ref) : p)),
      }));
      log(`人物 ${person.displayOrder + 1} 已分配头像，自动定位直径 ${(rectForPerson({ ...person, avatarRef: ref }).diameter * 100).toFixed(1)}% 画布宽`);
    });
    host.append(b);
  }
}

function syncSlider(document) {
  const item = currentItem(document);
  const sizeEl = $('size');
  const rotEl = $('rotate');
  if (!item) {
    $('size-val').textContent = '–';
    $('rotate-val').textContent = '–';
    $('layer-kind').textContent = '';
    return;
  }
  const diameterPercent = item.rect.diameter * 100;
  sizeEl.value = String(Math.min(45, Math.max(6, diameterPercent)).toFixed(1));
  $('size-val').textContent = `${diameterPercent.toFixed(1)}%`;
  rotEl.value = String(item.rect.rotationDeg ?? 0);
  $('rotate-val').textContent = `${Math.round(item.rect.rotationDeg ?? 0)}°`;
  $('layer-kind').textContent = item.kind === 'sticker' ? '· 手工贴纸' : '· 人物头像';
}

function currentItem(document = toProject(state)) {
  const lists = layerRects(document).filter((item) => !item.face);
  return lists.find((item) => selected && item.id === selected.id) ?? null;
}

// ---------- 手势 ----------

/** 指针位置 → 归一化画布坐标（考虑 CSS 显示缩放与偏移）。 */
function pointerNorm(event) {
  const box = stage.getBoundingClientRect();
  return {
    x: ((event.clientX - box.left) / box.width),
    y: ((event.clientY - box.top) / box.height),
  };
}

const pointers = new Map();

stage.addEventListener('pointerdown', (event) => {
  stage.setPointerCapture(event.pointerId);
  pointers.set(event.pointerId, pointerNorm(event));
  if (pointers.size === 1) {
    const p = pointerNorm(event);
    const document = toProject(state);
    const scale = stage.width / state.canvas.width;
    // 删除按钮命中
    const item = currentItem(document);
    if (item) {
      const px = toPixels(item.rect, stage.width, stage.height);
      const hitDelete = Math.hypot(p.x * stage.width - (px.cx + px.radius * 0.72), p.y * stage.height - (px.cy - px.radius * 0.72)) < 14 * scale;
      if (hitDelete) {
        deleteSelected();
        return;
      }
    }
    const layers = layerRects(document);
    const hit = hitTest(layers.filter((i) => !i.face), p.x, p.y, stage.width, stage.height);
    if (!hit) {
      // 点到未分配头像的人脸框：选中该人物（方便立刻分配头像）
      const faceHit = layers.find((i) => i.face && Math.abs(p.x - i.rect.centerX) <= i.rect.width / 2 && Math.abs(p.y - i.rect.centerY) <= i.rect.height / 2);
      selected = faceHit ? { kind: 'person', id: faceHit.id } : null;
      render();
      return;
    }
    selected = { kind: 'person', id: hit.id };
    if (hit.kind === 'sticker') selected = { kind: 'sticker', id: hit.id };
    undo.push(structuredClone(project));
    drag = {
      id: hit.id,
      kind: hit.kind,
      startRect: hit.rect,
      startPointer: p,
      shift: event.shiftKey,
      moved: false,
    };
    render();
  } else if (pointers.size === 2 && drag) {
    const [a, b] = [...pointers.values()];
    drag.pinch = { startDistance: Math.hypot(a.x - b.x, a.y - b.y), startRect: currentItem()?.rect ?? drag.startRect };
  }
});

stage.addEventListener('pointermove', (event) => {
  if (!pointers.has(event.pointerId)) return;
  pointers.set(event.pointerId, pointerNorm(event));
  if (!drag) return;
  const p = pointerNorm(event);
  if (pointers.size === 2 && drag.pinch) {
    const [a, b] = [...pointers.values()];
    const distance = Math.hypot(a.x - b.x, a.y - b.y);
    const next = pinchTo(drag.pinch.startRect, distance / Math.max(1e-6, drag.pinch.startDistance));
    drag.moved = true;
    applyRectToLayer(drag.kind, drag.id, next);
    // 缩放结束后 pointers 记录保持，但重置基准，避免累计
    drag.pinch.startRect = next;
    drag.pinch.startDistance = distance;
    return;
  }
  if (drag.shift) {
    const start = drag.startRect;
    const startAngle = Math.atan2(drag.startPointer.y - start.centerY, drag.startPointer.x - start.centerX);
    const angle = Math.atan2(p.y - start.centerY, p.x - start.centerX);
    const delta = ((angle - startAngle) * 180) / Math.PI;
    drag.moved = true;
    applyRectToLayer(drag.kind, drag.id, rotateTo(drag.lastRect ?? start, delta - (drag.lastDelta ?? 0)));
    drag.lastDelta = delta;
    return;
  }
  const next = dragTo(drag.startRect, drag.startPointer.x, drag.startPointer.y, p.x, p.y);
  drag.moved = true;
  drag.lastRect = next;
  applyRectToLayer(drag.kind, drag.id, { ...next, rotationDeg: drag.startRect.rotationDeg ?? 0 });
});

function endPointer(event) {
  pointers.delete(event.pointerId);
  if (pointers.size === 0 && drag) {
    if (drag.moved) log(drag.shift ? '已旋转（人工修正优先）' : '已移动（人工修正优先）');
    drag = null;
  }
}
stage.addEventListener('pointerup', endPointer);
stage.addEventListener('pointercancel', endPointer);

/** 把拖动结果实时写进 state（不压撤销栈；手势开始时压一次）。 */
function applyRectToLayer(kind, id, rect) {
  state = {
    ...state,
    people: kind === 'person'
      ? state.people.map((person) => {
          if (person.id !== id) return person;
          const auto = person.placement.auto;
          const base = rectForPerson({ ...person, placement: { auto, manual: null } });
          return applyManual(person, {
            scale: (rect.diameter / Math.max(1e-6, base.diameter)) * auto.scale,
            offsetX: rect.centerX - (base.centerX - auto.offsetX) - auto.offsetX,
            offsetY: rect.centerY - (base.centerY - auto.offsetY) - auto.offsetY,
            rotationDeg: rect.rotationDeg ?? 0,
          });
        })
      : state.stickers.map((sticker) => (sticker.id === id
          ? { ...sticker, centerX: rect.centerX, centerY: rect.centerY, diameterByCanvasWidth: rect.diameter, rotationDeg: rect.rotationDeg ?? 0 }
          : sticker)),
  };
  render();
}

stage.addEventListener('wheel', (event) => {
  const item = currentItem();
  if (!item) return;
  event.preventDefault();
  undo.push(structuredClone({ ...state, photo: undefined }));
  const factor = event.deltaY < 0 ? 1.05 : 1 / 1.05;
  const next = resizeTo(item.rect, Math.min(MAX_DIAMETER, Math.max(MIN_DIAMETER, item.rect.diameter * factor)));
  applyRectToLayer(item.kind, item.id, next);
}, { passive: false });

// ---------- 按钮 ----------

function deleteSelected() {
  const person = selectedPerson();
  const sticker = selectedSticker();
  if (person) {
    mutate((s) => ({ ...s, people: s.people.map((p) => (p.id === person.id ? unassignAvatar(p) : p)) }));
    log(`人物 ${person.displayOrder + 1} 已清除头像（保持原样）`);
  } else if (sticker) {
    mutate((s) => ({ ...s, stickers: s.stickers.filter((x) => x.id !== sticker.id) }));
    selected = null;
    log('已删除贴纸');
  }
}

function addSticker(image) {
  const ref = avatarRefFor(image);
  const sticker = {
    id: uuid(),
    avatarRef: ref,
    centerX: 0.5,
    centerY: 0.35,
    diameterByCanvasWidth: 0.18,
    rotationDeg: 0,
    zIndex: state.stickers.reduce((m, s) => Math.max(m, s.zIndex), 0) + 1,
    style: { shape: 'circle', borderWidth: 0.004, borderColor: '#FFFFFF' },
  };
  mutate((s) => ({ ...s, stickers: [...s.stickers, sticker] }));
  selected = { kind: 'sticker', id: sticker.id };
  render();
  log('已添加手工贴纸：拖动移动、滚轮缩放、Shift+拖动旋转');
}

function exportPng() {
  const project = toProject(state);
  const base = document.createElement('canvas');
  base.width = state.photo.width;
  base.height = state.photo.height;
  base.getContext('2d').putImageData(new ImageData(new Uint8ClampedArray(state.photo.data), base.width, base.height), 0, 0);
  const sourceImage = base.getContext('2d').getImageData(0, 0, base.width, base.height);
  const result = renderFrame(sourceImage, project, avatarCache);
  const out = document.createElement('canvas');
  out.width = result.width;
  out.height = result.height;
  out.getContext('2d').putImageData(new ImageData(new Uint8ClampedArray(result.data), result.width, result.height), 0, 0);
  out.toBlob((blob) => download(blob, 'AvatarPin-export.png'), 'image/png');
  log(`已导出 PNG（全分辨率 ${result.width}×${result.height}），原图未修改`);
  toast('已导出新照片（原图未修改）');
}

function exportJson() {
  const project = toProject(state);
  download(new Blob([JSON.stringify(project, null, 2)], { type: 'application/json' }), 'AvatarPinProject.json');
  log(`已导出工程 JSON：${project.people.length} 人 · ${project.stickers.length} 贴纸`);
  toast('已导出 AvatarPinProject.json');
}

function download(blob, name) {
  const a = document.createElement('a');
  a.href = URL.createObjectURL(blob);
  a.download = name;
  a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 4000);
}

$('demo').addEventListener('click', loadDemo);
$('upload').addEventListener('change', (e) => {
  const file = e.target.files?.[0];
  if (file) loadUserPhoto(file).catch((err) => toast(`载入失败：${err.message}`));
});
$('detect').addEventListener('click', detectFaces);
$('export').addEventListener('click', exportPng);
$('export-png').addEventListener('click', exportPng);
$('export-json').addEventListener('click', exportJson);
$('clear-avatar').addEventListener('click', deleteSelected);
$('delete').addEventListener('click', deleteSelected);
$('add-avatar').addEventListener('click', () => $('avatar-upload').click());
$('avatar-upload').addEventListener('change', async (e) => {
  const file = e.target.files?.[0];
  if (!file) return;
  const image = await loadImageData(URL.createObjectURL(file));
  if (selectedPerson()) {
    const ref = avatarRefFor(image);
    const person = selectedPerson();
    mutate((s) => ({ ...s, people: s.people.map((p) => (p.id === person.id ? assignAvatar(p, ref) : p)) }));
    log('已为该人物上传头像');
  } else {
    addSticker(image);
  }
});
$('move-back').addEventListener('click', () => moveZ(-1));
$('move-front').addEventListener('click', () => moveZ(1));
$('reset-manual').addEventListener('click', () => {
  const person = selectedPerson();
  if (!person || !person.placement.manual) return;
  mutate((s) => ({ ...s, people: s.people.map((p) => (p.id === person.id ? { ...p, placement: { ...p.placement, manual: null } } : p)) }));
  log('已恢复自动定位');
});
$('size').addEventListener('input', (e) => {
  const item = currentItem();
  if (!item) return;
  undo.push(structuredClone({ ...state, photo: undefined }));
  syncLiveSlider();
  applyRectToLayer(item.kind, item.id, resizeTo(item.rect, Number(e.target.value) / 100));
});
$('rotate').addEventListener('input', (e) => {
  const item = currentItem();
  if (!item) return;
  undo.push(structuredClone({ ...state, photo: undefined }));
  applyRectToLayer(item.kind, item.id, rotateTo({ ...item.rect, rotationDeg: 0 }, Number(e.target.value)));
});
function syncLiveSlider() {
  const item = currentItem();
  if (!item) return;
  $('size-val').textContent = `${(item.rect.diameter * 100).toFixed(1)}%`;
}

function moveZ(direction) {
  const sticker = selectedSticker();
  if (!sticker) {
    toast('只有手工贴纸可调层级；人物头像按人物顺序叠放');
    return;
  }
  mutate((s) => ({ ...s, stickers: s.stickers.map((x) => (x.id === sticker.id ? { ...x, zIndex: x.zIndex + direction } : x)) }));
}

function undoAction() {
  const prev = undo.undo(structuredClone({ ...state, photo: undefined }));
  if (!prev) return;
  state = { ...prev, photo: state.photo };
  render();
  log('撤销');
}
function redoAction() {
  const next = undo.redo(structuredClone({ ...state, photo: undefined }));
  if (!next) return;
  state = { ...next, photo: state.photo };
  render();
  log('重做');
}
$('undo').addEventListener('click', undoAction);
$('redo').addEventListener('click', redoAction);
window.addEventListener('keydown', (event) => {
  const meta = event.metaKey || event.ctrlKey;
  if (meta && event.key.toLowerCase() === 'z') {
    event.preventDefault();
    if (event.shiftKey) redoAction();
    else undoAction();
  }
  if (event.key === 'Delete' || event.key === 'Backspace') {
    if (document.activeElement?.tagName !== 'INPUT') deleteSelected();
  }
});

// 开发/调试入口：无头截图与自动化验证也走这个 API
window.AvatarPinDemo = {
  get state() { return state; },
  get selected() { return selected; },
  loadDemo,
  detectFaces,
  exportProject: () => toProject(state),
  renderFrameToDataURL() {
    const project = toProject(state);
    const base = document.createElement('canvas');
    base.width = state.photo.width;
    base.height = state.photo.height;
    base.getContext('2d').putImageData(new ImageData(new Uint8ClampedArray(state.photo.data), base.width, base.height), 0, 0);
    const result = renderFrame(base.getContext('2d').getImageData(0, 0, base.width, base.height), project, avatarCache);
    const out = document.createElement('canvas');
    out.width = result.width;
    out.height = result.height;
    out.getContext('2d').putImageData(new ImageData(new Uint8ClampedArray(result.data), result.width, result.height), 0, 0);
    return { dataURL: out.toDataURL('image/png'), project };
  },
  assignToPerson(order, ref) {
    const person = state.people.find((p) => p.displayOrder === order);
    if (!person) throw new Error('no such person');
    mutate((s) => ({ ...s, people: s.people.map((p) => (p.id === person.id ? assignAvatar(p, ref) : p)) }));
  },
};

loadDemo();
