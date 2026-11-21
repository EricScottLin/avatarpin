// 用与页面相同的渲染内核，在 Node 中生成“导出前后对照”与头像细节图。
// 产物写入 ../screenshots/，用于 README 与设计评审（不需要浏览器、不需要联网）。
import { mkdirSync, writeFileSync } from 'node:fs';
import { resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { makeGroupPhoto, makeAvatar } from '../src/demoAssets.mjs';
import { buildPeople, toProject, assignAvatar } from '../src/project.mjs';
import { renderFrame } from '../src/render.mjs';
import { encodePng } from '../src/png.mjs';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..', '..');
const outDir = resolve(root, 'screenshots');
mkdirSync(outDir, { recursive: true });

const photo = makeGroupPhoto({ width: 1200, height: 900 });
const avatars = new Map();
for (let i = 1; i <= 6; i++) avatars.set(`local-avatar-demo${i}`, makeAvatar(1000 + i * 37, 384));

const people = buildPeople(photo.faces, (_face, index) => (index < 3 ? `local-avatar-demo${index + 1}` : null));
const state = {
  canvas: { orientation: 'up', width: photo.width, height: photo.height },
  source: { kind: 'photo', durationMs: 0, coverTimestampMs: 0, hasAudio: false },
  people,
  stickers: [],
};
const before = { width: photo.width, height: photo.height, data: photo.data };
const after = renderFrame(before, toProject(state), avatars);

writeFileSync(resolve(outDir, 'web-01-before.png'), encodePng(before));
writeFileSync(resolve(outDir, 'web-02-after.png'), encodePng(after));

// 细节图：一个人物 400% 放大的裁剪（展示圆形裁切 + 白色描边）
const avatarRef = people[0].avatarRef;
const portrait = avatars.get(avatarRef);
writeFileSync(resolve(outDir, 'web-03-avatar.png'), encodePng(portrait));

// 工程 JSON 样本
writeFileSync(resolve(outDir, 'web-04-AvatarPinProject.json'), `${JSON.stringify(toProject(state), null, 2)}\n`);

console.log(`screenshots written to ${outDir}`);
console.log('people:', people.map((p) => `#${p.displayOrder + 1} ${p.status}`).join(', '));
console.log('size:', `${before.width}x${before.height}`);
