// 内存编辑状态 ↔ AvatarPinProject.json（contracts/avatarpin-project.schema.json v1）。
import { DEFAULT_BORDER_COLOR, DEFAULT_BORDER_WIDTH, DEFAULT_FACE_SCALE, readingOrder } from './geometry.mjs';

/** 生成 uuid v4（浏览器与 Node 22 都可用）。 */
export function uuid() {
  if (globalThis.crypto?.randomUUID) return globalThis.crypto.randomUUID();
  // 兜底：非加密随机，仅用于本地 ID
  const hex = [...Array(32)].map(() => Math.floor(Math.random() * 16).toString(16));
  hex[12] = '4';
  hex[16] = ((parseInt(hex[16], 16) & 3) | 8).toString(16);
  const s = hex.join('');
  return `${s.slice(0, 8)}-${s.slice(8, 12)}-${s.slice(12, 16)}-${s.slice(16, 20)}-${s.slice(20)}`;
}

/** PersonSlot：检测结果 → 编辑模型。 */
export function makePerson({ face, index, avatarRef = null }) {
  return {
    id: uuid(),
    displayOrder: index,
    coverFace: {
      centerX: face.centerX,
      centerY: face.centerY,
      width: face.width,
      height: face.height,
      confidence: face.confidence ?? 0.9,
      ...(face.rotationDeg !== undefined ? { rotationDeg: face.rotationDeg } : {}),
    },
    avatarRef,
    placement: {
      auto: { scale: DEFAULT_FACE_SCALE, offsetX: 0, offsetY: 0, lockedDiameter: null },
      manual: null,
    },
    track: null,
    status: avatarRef ? 'ready' : 'unassigned',
    ...(avatarRef ? { style: { shape: 'circle', borderWidth: DEFAULT_BORDER_WIDTH, borderColor: DEFAULT_BORDER_COLOR } } : {}),
  };
}

/**
 * 检测到的人脸 → 按阅读顺序排列的 PersonSlot 列表。
 * @param {Array<object>} faces 归一化人脸框
 * @param {(face:object, index:number)=>string|null} avatarFor 根据第 index 个人决定是否预分配头像
 */
export function buildPeople(faces, avatarFor = () => null) {
  return readingOrder(faces).map((face, index) => makePerson({ face, index, avatarRef: avatarFor(face, index) }));
}

/** 重新检测时保留已有的人脸与头像分配（用户修正绝不丢失）。 */
export function mergeDetection(existingPeople, newFaces) {
  const faces = readingOrder(newFaces);
  const assignments = new Map(existingPeople.map((p) => [p.displayOrder, p]));
  return faces.map((face, index) => {
    const prev = assignments.get(index);
    if (prev) {
      return {
        ...prev,
        displayOrder: index,
        coverFace: { ...prev.coverFace, ...face },
        status: prev.avatarRef ? prev.status : 'unassigned',
      };
    }
    return makePerson({ face, index });
  }).map((p, i) => ({ ...p, displayOrder: i }));
}

/** 编辑状态 → AvatarPinProject（只输出 schema 声明的字段）。 */
export function toProject(state) {
  return {
    schemaVersion: 1,
    canvas: {
      orientation: state.canvas.orientation ?? 'up',
      width: state.canvas.width,
      height: state.canvas.height,
    },
    source: {
      kind: state.source.kind,
      isMotionPhoto: state.source.kind !== 'photo',
      ...(state.source.kind !== 'photo'
        ? { durationMs: state.source.durationMs, coverTimestampMs: state.source.coverTimestampMs ?? 0, formatFamily: state.source.formatFamily ?? 'standardMotionPhoto' }
        : { formatFamily: 'stillImage' }),
      hasAudio: Boolean(state.source.hasAudio),
    },
    people: state.people
      .slice()
      .sort((a, b) => a.displayOrder - b.displayOrder)
      .map((p) => ({
        id: p.id,
        displayOrder: p.displayOrder,
        coverFace: { ...p.coverFace },
        avatarRef: p.avatarRef,
        placement: {
          auto: { ...p.placement.auto },
          manual: p.placement.manual ? { ...p.placement.manual } : null,
        },
        track: p.track ?? null,
        status: p.status,
        ...(p.style ? { style: { ...p.style } } : {}),
      })),
    stickers: state.stickers.map((s) => ({
      id: s.id,
      avatarRef: s.avatarRef,
      centerX: s.centerX,
      centerY: s.centerY,
      diameterByCanvasWidth: s.diameterByCanvasWidth,
      rotationDeg: s.rotationDeg ?? 0,
      zIndex: s.zIndex ?? 0,
      ...(s.style ? { style: { ...s.style } } : {}),
      ...(s.pinnedToPersonId ? { pinnedToPersonId: s.pinnedToPersonId } : {}),
    })),
  };
}

/**
 * 读取 AvatarPinProject → 编辑状态。
 * 未通过校验的文档直接抛错（不在 UI 层静默修复脏数据）。
 * @param {object} doc
 * @param {(doc:object)=>{ok:boolean,errors:object[]}} validate 可选：contracts/validate.mjs 的 validateProject
 */
export function fromProject(doc, validate) {
  if (validate) {
    const result = validate(doc);
    if (!result.ok) {
      const err = new Error(`工程文件校验失败：${result.errors.map((e) => `${e.path} ${e.message}`).join('; ')}`);
      err.errors = result.errors;
      throw err;
    }
  } else {
    if (doc?.schemaVersion !== 1) throw new Error('不支持的工程文件版本');
  }
  return {
    canvas: { ...doc.canvas },
    source: {
      kind: doc.source.kind,
      durationMs: doc.source.durationMs ?? 0,
      coverTimestampMs: doc.source.coverTimestampMs ?? 0,
      formatFamily: doc.source.formatFamily,
      hasAudio: Boolean(doc.source.hasAudio),
    },
    people: doc.people.map((p) => ({
      ...p,
      placement: { auto: { ...p.placement.auto }, manual: p.placement.manual ? { ...p.placement.manual } : null },
    })),
    stickers: doc.stickers.map((s) => ({ ...s })),
  };
}

/**
 * 分配头像：写入 avatarRef；人脸过小（宽度 < 0.03 画布宽）或置信度低时状态为 needsReview。
 */
export function assignAvatar(person, avatarRef) {
  const needsReview = person.coverFace.confidence < 0.5 || person.coverFace.width < 0.03;
  return {
    ...person,
    avatarRef,
    status: needsReview ? 'needsReview' : person.track ? person.status : 'ready',
    style: person.style ?? { shape: 'circle', borderWidth: DEFAULT_BORDER_WIDTH, borderColor: DEFAULT_BORDER_COLOR },
  };
}

export function unassignAvatar(person) {
  const { style, ...rest } = person;
  return { ...rest, avatarRef: null, status: 'unassigned', placement: { ...person.placement, manual: null } };
}

/** 记录人工修正（拖动/缩放/旋转）；人工修正优先于自动结果。 */
export function applyManual(person, manual) {
  return { ...person, placement: { ...person.placement, manual: { ...manual } } };
}

/** 撤销栈：不可变快照。 */
export class UndoStack {
  constructor(limit = 30) {
    this.limit = limit;
    this.past = [];
    this.future = [];
  }
  push(snapshot) {
    this.past.push(snapshot);
    if (this.past.length > this.limit) this.past.shift();
    this.future = [];
  }
  undo(current) {
    if (!this.past.length) return null;
    const prev = this.past.pop();
    this.future.push(current);
    return prev;
  }
  redo(current) {
    if (!this.future.length) return null;
    const next = this.future.pop();
    this.past.push(current);
    return next;
  }
  get canUndo() { return this.past.length > 0; }
  get canRedo() { return this.future.length > 0; }
}
