import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  validateProject,
  checkCapabilities,
  loadCapabilities,
  isOutputAvailable,
  ENUMS,
  SCHEMA,
} from '../validate.mjs';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const load = (name) => JSON.parse(readFileSync(resolve(root, 'examples', name), 'utf8'));
const clone = (v) => JSON.parse(JSON.stringify(v));

test('合法示例通过校验', () => {
  for (const f of ['still-photo.AvatarPinProject.json', 'motion-photo.AvatarPinProject.json']) {
    const r = validateProject(load(f));
    assert.deepEqual(r.errors, [], `${f}: ${JSON.stringify(r.errors)}`);
    assert.equal(r.ok, true);
  }
});

test('能力矩阵自洽', () => {
  const r = checkCapabilities();
  assert.deepEqual(r.errors, []);
});

test('schema 中的枚举与代码侧 ENUMS 保持一致', () => {
  const d = SCHEMA.$defs;
  assert.deepEqual(d.canvas.properties.orientation.enum, ENUMS.orientation);
  assert.deepEqual(d.source.properties.kind.enum, ENUMS.sourceKind);
  assert.deepEqual(d.source.properties.formatFamily.enum, ENUMS.formatFamily);
  assert.deepEqual(d.personSlot.properties.status.enum, ENUMS.personStatus);
  assert.deepEqual(d.keyframe.properties.source.enum, ENUMS.keyframeSource);
  assert.deepEqual(d.faceTrack.properties.interpolation.enum, ENUMS.interpolation);
});

test('隐私字段被拒绝：路径 / URI / GPS / 姓名 / 人脸向量', () => {
  const forbidden = [
    ['path', 'source/path'],
    ['filePath', 'source/filePath'],
    ['uri', 'people/0/avatarUri'],
    ['localIdentifier', 'source/localIdentifier'],
    ['gps', 'source/gps'],
    ['latitude', 'source/latitude'],
    ['name', 'people/0/name'],
    ['faceVector', 'people/0/faceVector'],
    ['embedding', 'people/0/embedding'],
  ];
  for (const [key, at] of forbidden) {
    const doc = load('still-photo.AvatarPinProject.json');
    const parts = at.split('/');
    let target = doc;
    for (const seg of parts.slice(0, -1)) target = target[Number.isNaN(Number(seg)) ? seg : Number(seg)];
    target[key] = key === 'gps' ? { lat: 1 } : 'x';
    const r = validateProject(doc);
    assert.equal(r.ok, false, `字段 ${at} 应被拒绝`);
    assert.ok(r.errors.some((e) => e.message.includes(key)), `${at} 应给出禁用字段错误: ${JSON.stringify(r.errors)}`);
  }
});

test('avatarRef 不能是文件路径或系统 URI', () => {
  for (const bad of ['file:///var/mobile/a.jpg', 'content://media/external/images/1', 'ph://ABC', '/Users/x/a.png', 'C:\\x.png']) {
    const doc = load('still-photo.AvatarPinProject.json');
    doc.people[0].avatarRef = bad;
    const r = validateProject(doc);
    assert.equal(r.ok, false, `${bad} 应被拒绝`);
  }
});

test('未分配头像的人必须为 unassigned；指派后不能仍为 unassigned', () => {
  const a = load('still-photo.AvatarPinProject.json');
  a.people[1].avatarRef = 'local-avatar-xyz';
  assert.equal(validateProject(a).ok, false);

  const b = load('still-photo.AvatarPinProject.json');
  b.people[0].avatarRef = null;
  assert.equal(validateProject(b).ok, false);
});

test('普通照片不得伪装成动态照片', () => {
  const doc = load('still-photo.AvatarPinProject.json');
  doc.source.isMotionPhoto = true;
  assert.equal(validateProject(doc).ok, false);
});

test('动态照片必须有 durationMs / coverTimestampMs', () => {
  for (const key of ['durationMs', 'coverTimestampMs']) {
    const doc = load('motion-photo.AvatarPinProject.json');
    delete doc.source[key];
    const r = validateProject(doc);
    assert.equal(r.ok, false, `缺少 ${key} 应被拒绝`);
  }
});

test('关键帧必须升序唯一且不超出视频时长', () => {
  const dup = load('motion-photo.AvatarPinProject.json');
  dup.people[0].track.keyframes[1] = clone(dup.people[0].track.keyframes[0]);
  assert.equal(validateProject(dup).ok, false);

  const outOfRange = load('motion-photo.AvatarPinProject.json');
  outOfRange.people[0].track.keyframes.push({
    timestampMs: 99999, centerX: 0.5, centerY: 0.5, width: 0.1, height: 0.1, confidence: 0.5, source: 'automatic',
  });
  assert.equal(validateProject(outOfRange).ok, false);
});

test('几何越界被拒绝', () => {
  const cases = [
    ['centerX', 1.2], ['centerY', -0.01], ['width', 0], ['confidence', 2],
  ];
  for (const [k, v] of cases) {
    const doc = load('still-photo.AvatarPinProject.json');
    doc.people[0].coverFace[k] = v;
    assert.equal(validateProject(doc).ok, false, `${k}=${v} 应被拒绝`);
  }
  const rot = load('still-photo.AvatarPinProject.json');
  rot.people[0].placement.manual.rotationDeg = 200;
  assert.equal(validateProject(rot).ok, false);

  const sticker = load('still-photo.AvatarPinProject.json');
  sticker.stickers[0].diameterByCanvasWidth = 0.9;
  assert.equal(validateProject(sticker).ok, false);
});

test('人物顺序必须与 displayOrder 一致，且 displayOrder 唯一', () => {
  const dup = load('still-photo.AvatarPinProject.json');
  dup.people[1].displayOrder = 0;
  assert.equal(validateProject(dup).ok, false);

  const swapped = load('still-photo.AvatarPinProject.json');
  [swapped.people[0].displayOrder, swapped.people[1].displayOrder] = [swapped.people[1].displayOrder, swapped.people[0].displayOrder];
  assert.equal(validateProject(swapped).ok, false);
});

test('未知字段被拒绝（写方只能写 schema 声明字段）', () => {
  const doc = load('still-photo.AvatarPinProject.json');
  doc.people[0].emotion = 'happy';
  assert.equal(validateProject(doc).ok, false);
});

test('动态照片中已分配头像的人物必须有 track', () => {
  const doc = load('motion-photo.AvatarPinProject.json');
  delete doc.people[0].track;
  assert.equal(validateProject(doc).ok, false);
});

test('能力矩阵：blocked 输出不可展示，未验证的厂商原生输出被拦截', () => {
  const caps = loadCapabilities();
  assert.equal(isOutputAvailable(caps, 'android', 'standard-motion-photo-1.0-out', 'standard-motion-photo-1.0'), true);
  assert.equal(isOutputAvailable(caps, 'android', 'xiaomi-native-out', 'standard-motion-photo-1.0'), false);
  assert.equal(isOutputAvailable(caps, 'android', 'vivo-native-out', 'vendor-paired-files'), false);
  assert.equal(isOutputAvailable(caps, 'ios', 'apple-live-photo-new-asset', 'apple-still'), false, '输入不匹配时不可展示');
  assert.equal(isOutputAvailable(caps, 'ios', 'apple-live-photo-new-asset', 'apple-live-photo'), true);
});

test('能力矩阵：任何 verified 状态必须指向真机报告', () => {
  const caps = loadCapabilities();
  for (const [plat, p] of Object.entries(caps.platforms)) {
    for (const o of [...(p.inputFormats || []), ...(p.outputFormats || [])]) {
      if (o.status === 'verified') {
        assert.match(o.evidence || '', /docs\/reports\//, `${plat}/${o.id} 标记 verified 但证据不是真机报告`);
      }
    }
  }
});

test('能力矩阵：降级规则不得静默降级', () => {
  const caps = loadCapabilities();
  for (const r of caps.degradeRules) {
    assert.ok(r.action !== 'silent', '不允许 silent 降级');
    if (r.action !== 'block') assert.ok(r.notice, `规则 ${r.trigger} 必须给用户可见文案`);
  }
});
