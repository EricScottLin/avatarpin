#!/usr/bin/env node
// AvatarPin 共享协议校验器（零依赖，Node >= 22）。
// 用法：
//   node validate.mjs <file.json> [file2.json ...]
//   node validate.mjs --capabilities      # 只校验能力矩阵与枚举一致性
// 作为库使用：import { validateProject, loadCapabilities, checkCapabilities } from './validate.mjs'
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, resolve } from 'node:path';

const here = dirname(fileURLToPath(import.meta.url));
export const SCHEMA_PATH = resolve(here, 'avatarpin-project.schema.json');
export const CAPABILITIES_PATH = resolve(here, 'export-capabilities.json');

export const SCHEMA = JSON.parse(readFileSync(SCHEMA_PATH, 'utf8'));

/** 与 schema 中 enum 保持一致的“代码侧枚举”，两端实现也必须与其一致。 */
export const ENUMS = {
  orientation: ['up', 'right', 'down', 'left'],
  sourceKind: ['photo', 'livePhoto', 'motionPhoto'],
  formatFamily: ['appleLivePhoto', 'standardMotionPhoto', 'legacyMotionPhoto', 'pairedFiles', 'vendorUnknown', 'stillImage'],
  personStatus: ['unassigned', 'ready', 'needsReview', 'trackingUncertain'],
  keyframeSource: ['automatic', 'userCorrection'],
  interpolation: ['linear', 'held'],
  shape: ['circle', 'original'],
  platform: ['ios', 'android', 'web'],
  capabilityStatus: ['verified', 'codeReady', 'experimental', 'blocked'],
};

const isObj = (v) => v !== null && typeof v === 'object' && !Array.isArray(v);
const num = (v) => typeof v === 'number' && Number.isFinite(v);
const int = (v) => Number.isInteger(v);

/**
 * 校验一个 AvatarPinProject 对象。
 * 返回 { ok, errors: [{path, message}] }。错误路径使用 JSON Pointer 风格（/people/0/coverFace/centerX）。
 */
export function validateProject(doc, { schema = SCHEMA } = {}) {
  const errors = [];
  const err = (path, message) => errors.push({ path: path || '/', message });
  const unit = (v, path, { min = 0, max = 1, name = 'unit' } = {}) => {
    if (!num(v)) return err(path, `${name} 必须是数字`);
    if (v < min || v > max) err(path, `${name} 必须落在 ${min}…${max}，实际 ${v}`);
  };
  const rot = (v, path) => unit(v, path, { min: -180, max: 180, name: 'rotationDeg' });
  const color = (v, path) => {
    if (typeof v !== 'string' || !/^#[0-9A-Fa-f]{6}$/.test(v)) err(path, 'borderColor 必须是 #RRGGBB');
  };
  const enumField = (v, path, values, name) => {
    if (!values.includes(v)) err(path, `${name} 必须是 ${values.join('|')} 之一，实际 ${JSON.stringify(v)}`);
  };
  const uuidRe = /^([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}|uuid:[0-9a-fA-F-]{36})$/;
  const refRe = /^(local-[A-Za-z0-9._-]+|uuid:[0-9a-fA-F-]{36}|asset:[0-9]{1,9})$/;
  const noExtra = (obj, path, allowed) => {
    if (!isObj(obj)) return err(path, '必须是对象');
    for (const k of Object.keys(obj)) if (!allowed.includes(k)) err(`${path}/${k}`, `不允许的字段 "${k}"（保护隐私与协议稳定性）`);
  };
  const forbidden = schema['x-forbiddenKeys'] || [];

  // 全局禁用键名扫描：任何层级出现都拒绝
  const scanForbidden = (node, path) => {
    if (Array.isArray(node)) return node.forEach((n, i) => scanForbidden(n, `${path}/${i}`));
    if (!isObj(node)) return;
    for (const [k, v] of Object.entries(node)) {
      if (forbidden.some((f) => f.toLowerCase() === k.toLowerCase())) {
        err(`${path}/${k}`, `禁用字段 "${k}"：工程文件不得包含路径/URI/GPS/姓名/人脸向量`);
      }
      scanForbidden(v, `${path}/${k}`);
    }
  };
  scanForbidden(doc, '');

  if (!isObj(doc)) {
    err('/', '工程文件必须是 JSON 对象');
    return { ok: false, errors };
  }
  noExtra(doc, '', ['schemaVersion', 'canvas', 'source', 'people', 'stickers', 'updatedAt']);
  if (doc.schemaVersion !== 1) err('/schemaVersion', 'schemaVersion 必须为 1');

  // canvas
  if (!isObj(doc.canvas)) {
    err('/canvas', '缺少 canvas');
  } else {
    noExtra(doc.canvas, '/canvas', ['orientation', 'width', 'height']);
    enumField(doc.canvas.orientation, '/canvas/orientation', ENUMS.orientation, 'orientation');
    for (const k of ['width', 'height']) {
      if (!int(doc.canvas[k]) || doc.canvas[k] < 1 || doc.canvas[k] > 20000) err(`/canvas/${k}`, `${k} 必须是 1…20000 的整数`);
    }
  }

  // source
  if (!isObj(doc.source)) {
    err('/source', '缺少 source');
  } else {
    noExtra(doc.source, '/source', ['kind', 'isMotionPhoto', 'durationMs', 'coverTimestampMs', 'hasAudio', 'formatFamily']);
    enumField(doc.source.kind, '/source/kind', ENUMS.sourceKind, 'kind');
    if (typeof doc.source.isMotionPhoto !== 'boolean') err('/source/isMotionPhoto', 'isMotionPhoto 必须是布尔值');
    if (doc.source.formatFamily !== undefined) enumField(doc.source.formatFamily, '/source/formatFamily', ENUMS.formatFamily, 'formatFamily');
    for (const k of ['durationMs', 'coverTimestampMs']) {
      if (doc.source[k] !== undefined && (!int(doc.source[k]) || doc.source[k] < 0 || doc.source[k] > 120000)) err(`/source/${k}`, `${k} 必须是 0…120000 的整数`);
    }
    if (doc.source.hasAudio !== undefined && typeof doc.source.hasAudio !== 'boolean') err('/source/hasAudio', 'hasAudio 必须是布尔值');
    const isMotion = doc.source.kind === 'livePhoto' || doc.source.kind === 'motionPhoto';
    if (isMotion) {
      if (doc.source.isMotionPhoto !== true) err('/source/isMotionPhoto', 'kind 为动态照片时 isMotionPhoto 必须为 true');
      if (!int(doc.source.durationMs) || doc.source.durationMs <= 0) err('/source/durationMs', '动态照片必须给出正数 durationMs');
      if (!int(doc.source.coverTimestampMs)) err('/source/coverTimestampMs', '动态照片必须给出 coverTimestampMs');
    }
    if (!isMotion && doc.source.isMotionPhoto === true) err('/source/kind', '普通照片不得声明 isMotionPhoto=true（禁止把普通图片伪装成动态照片）');
  }

  // 人脸矩形校验（共享）
  const checkFaceRect = (r, path, extraKeys = []) => {
    noExtra(r, path, ['centerX', 'centerY', 'width', 'height', 'rotationDeg', 'confidence', ...extraKeys]);
    unit(r.centerX, `${path}/centerX`);
    unit(r.centerY, `${path}/centerY`);
    unit(r.width, `${path}/width`, { min: 0.001, max: 1, name: 'width' });
    unit(r.height, `${path}/height`, { min: 0.001, max: 1, name: 'height' });
    if (r.rotationDeg !== undefined) rot(r.rotationDeg, `${path}/rotationDeg`);
    unit(r.confidence, `${path}/confidence`);
    if (num(r.centerX) && num(r.width) && r.centerX + r.width / 2 > 1.001) err(`${path}/centerX`, '人脸框超出画布右边界');
    if (num(r.centerY) && num(r.height) && r.centerY + r.height / 2 > 1.001) err(`${path}/centerY`, '人脸框超出画布下边界');
  };

  const checkStyle = (s, path) => {
    noExtra(s, path, ['shape', 'borderWidth', 'borderColor']);
    if (s.shape !== undefined) enumField(s.shape, `${path}/shape`, ENUMS.shape, 'shape');
    if (s.borderWidth !== undefined) unit(s.borderWidth, `${path}/borderWidth`, { min: 0, max: 0.05, name: 'borderWidth' });
    if (s.borderColor !== undefined) color(s.borderColor, `${path}/borderColor`);
  };

  const checkPlacement = (p, path) => {
    noExtra(p, path, ['auto', 'manual']);
    if (!isObj(p.auto)) {
      err(`${path}/auto`, '缺少 placement.auto');
    } else {
      noExtra(p.auto, `${path}/auto`, ['scale', 'offsetX', 'offsetY', 'lockedDiameter']);
      unit(p.auto.scale, `${path}/auto/scale`, { min: 0.5, max: 3, name: 'scale' });
      unit(p.auto.offsetX, `${path}/auto/offsetX`, { min: -1, max: 1, name: 'offsetX' });
      unit(p.auto.offsetY, `${path}/auto/offsetY`, { min: -1, max: 1, name: 'offsetY' });
      if (p.auto.lockedDiameter !== undefined && p.auto.lockedDiameter !== null) {
        unit(p.auto.lockedDiameter, `${path}/auto/lockedDiameter`, { min: 0.06, max: 0.45, name: 'lockedDiameter' });
      }
    }
    if (p.manual !== undefined && p.manual !== null) {
      if (!isObj(p.manual)) return err(`${path}/manual`, 'manual 必须是对象或 null');
      noExtra(p.manual, `${path}/manual`, ['scale', 'offsetX', 'offsetY', 'rotationDeg']);
      unit(p.manual.scale, `${path}/manual/scale`, { min: 0.5, max: 3, name: 'scale' });
      unit(p.manual.offsetX, `${path}/manual/offsetX`, { min: -1, max: 1, name: 'offsetX' });
      unit(p.manual.offsetY, `${path}/manual/offsetY`, { min: -1, max: 1, name: 'offsetY' });
      if (p.manual.rotationDeg !== undefined) rot(p.manual.rotationDeg, `${path}/manual/rotationDeg`);
    }
  };

  const checkTrack = (t, path) => {
    noExtra(t, path, ['interpolation', 'source', 'anchorTimestampMs', 'keyframes', 'uncertainRangesMs']);
    enumField(t.interpolation, `${path}/interpolation`, ENUMS.interpolation, 'interpolation');
    enumField(t.source, `${path}/source`, ENUMS.keyframeSource, 'source');
    if (!int(t.anchorTimestampMs) || t.anchorTimestampMs < 0) err(`${path}/anchorTimestampMs`, 'anchorTimestampMs 必须是非负整数');
    if (!Array.isArray(t.keyframes) || t.keyframes.length < 1) {
      err(`${path}/keyframes`, 'keyframes 至少 1 个');
    } else {
      let prev = -1;
      t.keyframes.forEach((k, i) => {
        const kp = `${path}/keyframes/${i}`;
        noExtra(k, kp, ['timestampMs', 'centerX', 'centerY', 'width', 'height', 'rotationDeg', 'confidence', 'source']);
        if (!int(k.timestampMs) || k.timestampMs < 0) err(`${kp}/timestampMs`, 'timestampMs 必须是非负整数');
        else {
          if (k.timestampMs <= prev) err(`${kp}/timestampMs`, 'keyframes 必须按 timestampMs 严格升序且唯一');
          prev = k.timestampMs;
        }
        checkFaceRect(k, kp, ['timestampMs', 'source']);
        enumField(k.source, `${kp}/source`, ENUMS.keyframeSource, 'source');
      });
      if (doc.source && int(doc.source.durationMs) && doc.source.durationMs > 0 && int(t.keyframes.at(-1).timestampMs)) {
        if (t.keyframes.at(-1).timestampMs > doc.source.durationMs) err(`${path}/keyframes/${t.keyframes.length - 1}/timestampMs`, '关键帧时间戳超出视频时长');
      }
    }
    if (t.uncertainRangesMs !== undefined) {
      if (!Array.isArray(t.uncertainRangesMs)) err(`${path}/uncertainRangesMs`, '必须是数组');
      else t.uncertainRangesMs.forEach((r, i) => {
        const rp = `${path}/uncertainRangesMs/${i}`;
        if (!Array.isArray(r) || r.length !== 2 || !int(r[0]) || !int(r[1]) || r[0] < 0 || r[1] < r[0]) err(rp, '区间必须是 [startMs, endMs] 且 start <= end');
      });
    }
  };

  // people
  if (!Array.isArray(doc.people)) {
    err('/people', 'people 必须是数组');
  } else {
    if (doc.people.length > 64) err('/people', 'people 数量超过 64');
    const ids = new Set();
    const orders = new Set();
    doc.people.forEach((p, i) => {
      const pp = `/people/${i}`;
      noExtra(p, pp, ['id', 'displayOrder', 'coverFace', 'avatarRef', 'placement', 'track', 'status', 'style']);
      if (typeof p.id !== 'string' || !uuidRe.test(p.id)) err(`${pp}/id`, 'id 必须是 uuid');
      else if (ids.has(p.id.toLowerCase())) err(`${pp}/id`, 'id 重复');
      else ids.add(p.id.toLowerCase());
      if (!int(p.displayOrder) || p.displayOrder < 0 || p.displayOrder > 64) err(`${pp}/displayOrder`, 'displayOrder 必须是 0…64 的整数');
      else if (orders.has(p.displayOrder)) err(`${pp}/displayOrder`, 'displayOrder 重复');
      else orders.add(p.displayOrder);
      if (!isObj(p.coverFace)) err(`${pp}/coverFace`, '缺少 coverFace');
      else checkFaceRect(p.coverFace, `${pp}/coverFace`);
      if (p.avatarRef !== null && p.avatarRef !== undefined) {
        if (typeof p.avatarRef !== 'string' || !refRe.test(p.avatarRef)) err(`${pp}/avatarRef`, 'avatarRef 必须是本地不透明引用（local-*/uuid:*/asset:<数字>）');
      }
      if (!isObj(p.placement)) err(`${pp}/placement`, '缺少 placement');
      else checkPlacement(p.placement, `${pp}/placement`);
      if (p.track !== undefined && p.track !== null) checkTrack(p.track, `${pp}/track`);
      enumField(p.status, `${pp}/status`, ENUMS.personStatus, 'status');
      if (p.style !== undefined) checkStyle(p.style, `${pp}/style`);
      // 状态一致性
      if (p.status === 'unassigned' && p.avatarRef) err(`${pp}/status`, 'status=unassigned 但已分配 avatarRef');
      if (p.status !== 'unassigned' && !p.avatarRef) err(`${pp}/status`, `status=${p.status} 但未分配 avatarRef（未分配头像的人必须为 unassigned）`);
      const isMotion = doc.source && (doc.source.kind === 'livePhoto' || doc.source.kind === 'motionPhoto');
      if (isMotion && p.avatarRef && p.track === undefined) {
        err(`${pp}/track`, '动态照片中已分配头像的人物必须给出 track（或显式 null 并标记 needsReview）');
      }
    });
    // 阅读顺序：displayOrder 的序列必须与数组顺序一致（数组顺序本身即展示顺序）
    const sorted = [...doc.people].sort((a, b) => a.displayOrder - b.displayOrder);
    if (sorted.some((p, i) => p !== doc.people[i])) err('/people', 'people 数组顺序必须与 displayOrder 升序一致');
  }

  // stickers
  if (!Array.isArray(doc.stickers)) {
    err('/stickers', 'stickers 必须是数组');
  } else {
    const sids = new Set();
    doc.stickers.forEach((s, i) => {
      const sp = `/stickers/${i}`;
      noExtra(s, sp, ['id', 'avatarRef', 'centerX', 'centerY', 'diameterByCanvasWidth', 'rotationDeg', 'zIndex', 'style', 'pinnedToPersonId']);
      if (typeof s.id !== 'string' || !uuidRe.test(s.id)) err(`${sp}/id`, 'id 必须是 uuid');
      else if (sids.has(s.id.toLowerCase())) err(`${sp}/id`, 'id 重复');
      else sids.add(s.id.toLowerCase());
      if (typeof s.avatarRef !== 'string' || !refRe.test(s.avatarRef)) err(`${sp}/avatarRef`, 'avatarRef 必须是本地不透明引用');
      unit(s.centerX, `${sp}/centerX`);
      unit(s.centerY, `${sp}/centerY`);
      unit(s.diameterByCanvasWidth, `${sp}/diameterByCanvasWidth`, { min: 0.06, max: 0.45, name: 'diameterByCanvasWidth' });
      rot(s.rotationDeg, `${sp}/rotationDeg`);
      if (!int(s.zIndex) || Math.abs(s.zIndex) > 1024) err(`${sp}/zIndex`, 'zIndex 必须是 -1024…1024 的整数');
      if (s.style !== undefined) checkStyle(s.style, `${sp}/style`);
      if (s.pinnedToPersonId !== undefined && s.pinnedToPersonId !== null) {
        if (typeof s.pinnedToPersonId !== 'string') err(`${sp}/pinnedToPersonId`, '必须是字符串或 null');
        else if (Array.isArray(doc.people) && !doc.people.some((p) => p.id === s.pinnedToPersonId)) err(`${sp}/pinnedToPersonId`, 'pinnedToPersonId 未指向已存在的 person');
      }
    });
  }

  return { ok: errors.length === 0, errors };
}

export function loadCapabilities() {
  return JSON.parse(readFileSync(CAPABILITIES_PATH, 'utf8'));
}

/** 能力矩阵自洽性检查：平台枚举、状态枚举、降级回退目标存在、family 均在共享枚举内。 */
export function checkCapabilities(caps = loadCapabilities()) {
  const errors = [];
  const err = (path, message) => errors.push({ path, message });
  if (caps.schemaVersion !== 1) err('/schemaVersion', '能力矩阵 schemaVersion 必须为 1');
  for (const [plat, p] of Object.entries(caps.platforms || {})) {
    if (!ENUMS.platform.includes(plat)) err(`/platforms/${plat}`, '未知平台');
    const inputIds = new Set();
    for (const f of p.inputFormats || []) {
      if (inputIds.has(f.id)) err(`/platforms/${plat}/inputFormats`, `输入格式 id 重复：${f.id}`);
      inputIds.add(f.id);
      if (!ENUMS.formatFamily.includes(f.family)) err(`/platforms/${plat}/inputFormats/${f.id}/family`, `family 不在共享枚举内：${f.family}`);
      if (!ENUMS.capabilityStatus.includes(f.status)) err(`/platforms/${plat}/inputFormats/${f.id}/status`, '非法状态');
    }
    const outIds = new Set((p.outputFormats || []).map((o) => o.id));
    for (const o of p.outputFormats || []) {
      if (!ENUMS.capabilityStatus.includes(o.status)) err(`/platforms/${plat}/outputFormats/${o.id}/status`, '非法状态');
      for (const req of o.requires || []) {
        const [kind, id] = req.split(':');
        if (kind !== 'input') err(`/platforms/${plat}/outputFormats/${o.id}/requires`, `requires 只支持 input:<id>，实际 ${req}`);
        else if (!inputIds.has(id)) err(`/platforms/${plat}/outputFormats/${o.id}/requires`, `引用了不存在的输入格式 ${id}`);
      }
      if (!o.evidence) err(`/platforms/${plat}/outputFormats/${o.id}/evidence`, '每个输出格式必须写明证据来源');
    }
    for (const u of p.unsupported || []) {
      if (u.status !== 'blocked') err(`/platforms/${plat}/unsupported`, 'unsupported 条目的状态必须为 blocked');
    }
  }
  for (const [i, r] of (caps.degradeRules || []).entries()) {
    if (r.action === 'fallbackFormat') {
      const exists = Object.values(caps.platforms || {}).some((p) => (p.outputFormats || []).some((o) => o.id === r.fallback));
      if (!exists) err(`/degradeRules/${i}/fallback`, `回退目标不存在：${r.fallback}`);
    }
    if (!r.trigger || !r.action) err(`/degradeRules/${i}`, '降级规则必须包含 trigger 与 action');
    if (r.action === 'explicitNotice' && !r.notice) err(`/degradeRules/${i}/notice`, '显式提示必须给出文案');
  }
  return { ok: errors.length === 0, errors };
}

/** 判断某输出在给定输入下是否应展示（UI 侧使用同一逻辑）。 */
export function isOutputAvailable(caps, platform, outputId, inputFormatId) {
  const p = caps.platforms?.[platform];
  const o = p?.outputFormats?.find((x) => x.id === outputId);
  if (!o || o.status === 'blocked') return false;
  return (o.requires || []).includes(`input:${inputFormatId}`);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const args = process.argv.slice(2);
  let failed = false;
  if (args.includes('--capabilities') || args.length === 0) {
    const r = checkCapabilities();
    if (!r.ok) {
      failed = true;
      console.error('✗ 能力矩阵校验失败');
      for (const e of r.errors) console.error(`  ${e.path}: ${e.message}`);
    } else {
      console.log('✓ 能力矩阵一致');
    }
  }
  for (const f of args.filter((a) => !a.startsWith('--'))) {
    const doc = JSON.parse(readFileSync(f, 'utf8'));
    const r = validateProject(doc);
    if (!r.ok) {
      failed = true;
      console.error(`✗ ${f}`);
      for (const e of r.errors) console.error(`  ${e.path}: ${e.message}`);
    } else {
      console.log(`✓ ${f}`);
    }
  }
  process.exit(failed ? 1 : 0);
}
