import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  uuid,
  makePerson,
  buildPeople,
  mergeDetection,
  toProject,
  fromProject,
  assignAvatar,
  unassignAvatar,
  applyManual,
  UndoStack,
} from '../src/project.mjs';
import { validateProject } from '../../contracts/validate.mjs';
import { rectForPerson } from '../src/geometry.mjs';

const here = dirname(fileURLToPath(import.meta.url));

function baseState() {
  return {
    canvas: { orientation: 'up', width: 4032, height: 3024 },
    source: { kind: 'photo', durationMs: 0, coverTimestampMs: 0, hasAudio: false },
    people: [],
    stickers: [],
  };
}

test('uuid 格式合法且唯一', () => {
  const ids = new Set([...Array(1000)].map(() => uuid()));
  assert.equal(ids.size, 1000);
  for (const id of ids) assert.match(id, /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
});

test('buildPeople 按阅读顺序生成 PersonSlot，未分配者为 unassigned', () => {
  const people = buildPeople(
    [
      { centerX: 0.8, centerY: 0.5, width: 0.1, height: 0.12, confidence: 0.9 },
      { centerX: 0.2, centerY: 0.5, width: 0.1, height: 0.12, confidence: 0.9 },
      { centerX: 0.5, centerY: 0.2, width: 0.1, height: 0.12, confidence: 0.9 },
    ],
    (_face, index) => (index === 0 ? 'local-avatar-1' : null),
  );
  assert.deepEqual(people.map((p) => p.coverFace.centerX), [0.5, 0.2, 0.8]);
  assert.deepEqual(people.map((p) => p.displayOrder), [0, 1, 2]);
  assert.deepEqual(people.map((p) => p.status), ['ready', 'unassigned', 'unassigned']);
  assert.equal(people[0].placement.auto.scale, 1.15);
});

test('分配头像后自动定位：直径 = 脸宽 × 1.15', () => {
  const person = assignAvatar(makePerson({ face: { centerX: 0.3, centerY: 0.3, width: 0.1, height: 0.13, confidence: 0.9 }, index: 0 }), 'local-avatar-1');
  assert.equal(person.status, 'ready');
  const rect = rectForPerson(person);
  assert.ok(Math.abs(rect.diameter - 0.115) < 1e-9);
});

test('低置信度或过小的人脸分配后标记 needsReview', () => {
  const low = assignAvatar(makePerson({ face: { centerX: 0.3, centerY: 0.3, width: 0.1, height: 0.13, confidence: 0.3 }, index: 0 }), 'local-avatar-1');
  assert.equal(low.status, 'needsReview');
  const small = assignAvatar(makePerson({ face: { centerX: 0.3, centerY: 0.3, width: 0.02, height: 0.03, confidence: 0.9 }, index: 0 }), 'local-avatar-1');
  assert.equal(small.status, 'needsReview');
});

test('取消分配回到 unassigned 并清除人工修正', () => {
  let person = assignAvatar(makePerson({ face: { centerX: 0.3, centerY: 0.3, width: 0.1, height: 0.13, confidence: 0.9 }, index: 0 }), 'local-avatar-1');
  person = applyManual(person, { scale: 1.5, offsetX: 0.1, offsetY: 0 });
  person = unassignAvatar(person);
  assert.equal(person.status, 'unassigned');
  assert.equal(person.avatarRef, null);
  assert.equal(person.placement.manual, null);
});

test('重新检测保留头像分配与人工修正（重新检测绝不覆盖用户修正）', () => {
  const people = buildPeople([
    { centerX: 0.2, centerY: 0.4, width: 0.1, height: 0.12, confidence: 0.9 },
    { centerX: 0.6, centerY: 0.4, width: 0.1, height: 0.12, confidence: 0.9 },
  ], (_f, i) => (i === 1 ? 'local-avatar-2' : null));
  const withManual = [people[0], applyManual(people[1], { scale: 1.5, offsetX: 0.02, offsetY: 0 })];
  const merged = mergeDetection(withManual, [
    // 重新检测结果：位置略变
    { centerX: 0.21, centerY: 0.41, width: 0.11, height: 0.13, confidence: 0.92 },
    { centerX: 0.62, centerY: 0.4, width: 0.11, height: 0.13, confidence: 0.92 },
  ]);
  assert.equal(merged[1].avatarRef, 'local-avatar-2');
  assert.deepEqual(merged[1].placement.manual, { scale: 1.5, offsetX: 0.02, offsetY: 0 });
  assert.ok(Math.abs(merged[0].coverFace.centerX - 0.21) < 1e-9, '未修正的人使用新检测框');
});

test('工程 JSON 通过 contracts 校验器，并可完整回读', () => {
  const state = baseState();
  let person = makePerson({ face: { centerX: 0.3, centerY: 0.3, width: 0.1, height: 0.13, confidence: 0.9 }, index: 0 });
  person = assignAvatar(person, 'local-avatar-1');
  person = applyManual(person, { scale: 1.4, offsetX: 0.01, offsetY: -0.02, rotationDeg: 8 });
  state.people = [person, makePerson({ face: { centerX: 0.7, centerY: 0.35, width: 0.1, height: 0.13, confidence: 0.9 }, index: 1 })];
  state.stickers = [
    { id: uuid(), avatarRef: 'local-avatar-9', centerX: 0.5, centerY: 0.9, diameterByCanvasWidth: 0.2, rotationDeg: 0, zIndex: 2, style: { shape: 'circle', borderWidth: 0.004, borderColor: '#FFFFFF' } },
  ];
  const project = toProject(state);
  const result = validateProject(project);
  assert.deepEqual(result.errors, []);

  const back = fromProject(project, validateProject);
  assert.equal(back.people.length, 2);
  assert.deepEqual(back.people[0].placement.manual, { scale: 1.4, offsetX: 0.01, offsetY: -0.02, rotationDeg: 8 });
  assert.equal(back.stickers[0].avatarRef, 'local-avatar-9');
  // 往返幂等
  assert.deepEqual(toProject(back), project);
});

test('动态照片工程：含轨迹时通过校验', () => {
  const state = {
    canvas: { orientation: 'up', width: 1920, height: 1440 },
    source: { kind: 'motionPhoto', durationMs: 3000, coverTimestampMs: 480, formatFamily: 'standardMotionPhoto', hasAudio: true },
    people: [],
    stickers: [],
  };
  const person = assignAvatar(makePerson({ face: { centerX: 0.4, centerY: 0.4, width: 0.1, height: 0.13, confidence: 0.9 }, index: 0 }), 'local-avatar-1');
  state.people = [{
    ...person,
    track: {
      interpolation: 'linear',
      source: 'automatic',
      anchorTimestampMs: 480,
      keyframes: [
        { timestampMs: 0, centerX: 0.39, centerY: 0.4, width: 0.1, height: 0.13, confidence: 0.9, source: 'automatic' },
        { timestampMs: 3000, centerX: 0.45, centerY: 0.41, width: 0.1, height: 0.13, confidence: 0.9, source: 'automatic' },
      ],
      uncertainRangesMs: [],
    },
  }];
  assert.deepEqual(validateProject(toProject(state)).errors, []);
});

test('fromProject 拒绝非法文档，不静默修复', () => {
  const doc = toProject(baseState());
  doc.people = [{ id: 'not-a-uuid' }];
  assert.throws(() => fromProject(doc, validateProject), /校验失败/);
  assert.throws(() => fromProject({ schemaVersion: 99 }), /版本/);
});

test('toProject 不输出未声明字段（防止把内部状态写进工程文件）', () => {
  const state = baseState();
  const person = { ...makePerson({ face: { centerX: 0.3, centerY: 0.3, width: 0.1, height: 0.13, confidence: 0.9 }, index: 0 }), selected: true, pixelCache: [1, 2, 3] };
  state.people = [person];
  const project = toProject(state);
  assert.equal('selected' in project.people[0], false);
  assert.equal('pixelCache' in project.people[0], false);
});

test('撤销栈：撤销/重做与上限', () => {
  const stack = new UndoStack(3);
  stack.push(1); stack.push(2); stack.push(3); stack.push(4);
  assert.equal(stack.canUndo, true);
  assert.equal(stack.undo(5), 4);
  assert.equal(stack.undo(4), 3);
  assert.equal(stack.redo(3), 4);
  stack.push(9); // 新操作清空 redo
  assert.equal(stack.canRedo, false);
  assert.equal(stack.past.length, 3);
  assert.equal(stack.undo(10), 9);
  assert.equal(stack.undo(9), 3);
  assert.equal(stack.undo(3), 2);
  assert.equal(stack.undo(2), null);
});

test('示例工程文件可被 fromProject 读取（与 contracts 示例互通）', () => {
  const doc = JSON.parse(readFileSync(resolve(here, '../../contracts/examples/still-photo.AvatarPinProject.json'), 'utf8'));
  const state = fromProject(doc, validateProject);
  assert.equal(state.people.length, 3);
  // 语义等价（写方只写声明字段：显式 null 会被规范化为省略）
  assert.deepEqual(validateProject(toProject(state)).errors, []);
  assert.deepEqual(toProject(state), toProject(fromProject(toProject(state))));
});
