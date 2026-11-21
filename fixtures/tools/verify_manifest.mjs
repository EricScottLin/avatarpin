#!/usr/bin/env node
/**
 * 校验 fixtures/manifest.json：
 *  1. 每个合成样本文件存在、大小与 sha256 匹配；
 *  2. 样本必备字段齐全、id 唯一；
 *  3. 真机样本（deviceSamples）不含任何隐私/路径字段（与 contracts 同一份禁用名单）；
 *  4. 合成样本条目里也不得出现禁用字段（防止有人图省事把真机文件名写进 manifest）。
 *
 * 用法：node fixtures/tools/verify_manifest.mjs [--manifest fixtures/manifest.json] [--check-files]
 */
import { createHash } from 'node:crypto';
import { existsSync, readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { SCHEMA } from '../../contracts/validate.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const fixturesRoot = resolve(here, '..');

const args = process.argv.slice(2);
const manifestArg = args.indexOf('--manifest');
const manifestPath = manifestArg >= 0 ? resolve(args[manifestArg + 1]) : resolve(fixturesRoot, 'manifest.json');
const checkFiles = !args.includes('--no-check-files');

const REQUIRED_SAMPLE_FIELDS = ['id', 'file', 'bytes', 'sha256', 'mime', 'privacy', 'expected'];
const REQUIRED_DEVICE_FIELDS = ['id', 'sha256', 'privacy', 'device', 'osVersion', 'input', 'expected'];
const forbidden = new Set(SCHEMA['x-forbiddenKeys'] ?? []);

/** 递归收集对象里的所有键。 */
function collectKeys(value, keys = new Set()) {
  if (Array.isArray(value)) {
    for (const item of value) collectKeys(item, keys);
  } else if (value && typeof value === 'object') {
    for (const [k, v] of Object.entries(value)) {
      keys.add(k);
      collectKeys(v, keys);
    }
  }
  return keys;
}

/** 检查 manifest 条目里的“路径型”字段：只允许 fixtures 内的相对 media/ 路径。 */
function checkFilePath(file) {
  if (typeof file !== 'string' || file.length === 0) return 'file 必须是字符串';
  if (file.startsWith('/') || file.includes('..') || /^[a-zA-Z]:\\/.test(file)) return 'file 必须是 fixtures 内的相对路径';
  if (!file.startsWith('media/')) return '合成样本必须放在 media/ 目录下';
  return null;
}

const errors = [];
const warnings = [];

if (!existsSync(manifestPath)) {
  console.error(`manifest 不存在: ${manifestPath}`);
  process.exit(1);
}
const manifest = JSON.parse(readFileSync(manifestPath, 'utf8'));

if (manifest.schemaVersion !== 1) errors.push(`schemaVersion 必须是 1，实际 ${manifest.schemaVersion}`);
if (!Array.isArray(manifest.samples)) errors.push('samples 必须是数组');

const ids = new Set();
let checkedFiles = 0;

for (const [index, sample] of (manifest.samples ?? []).entries()) {
  const label = sample.id ?? `#${index}`;
  for (const field of REQUIRED_SAMPLE_FIELDS) {
    if (!(field in sample)) errors.push(`samples[${label}] 缺少字段 ${field}`);
  }
  if (sample.id) {
    if (ids.has(sample.id)) errors.push(`样本 id 重复: ${sample.id}`);
    ids.add(sample.id);
  }
  const pathError = checkFilePath(sample.file);
  if (pathError) errors.push(`samples[${label}] ${pathError}（${sample.file}）`);
  if (sample.privacy !== 'synthetic') errors.push(`samples[${label}] privacy 必须是 synthetic`);
  if (typeof sample.sha256 !== 'string' || !/^[0-9a-f]{64}$/.test(sample.sha256)) {
    errors.push(`samples[${label}] sha256 格式不合法`);
  }
  if (checkFiles && !pathError) {
    const abs = resolve(fixturesRoot, sample.file);
    if (!existsSync(abs)) {
      errors.push(`samples[${label}] 文件不存在: ${sample.file}（先运行 python3 fixtures/tools/make_fixtures.py）`);
    } else {
      const bytes = readFileSync(abs);
      checkedFiles += 1;
      if (bytes.length !== sample.bytes) {
        errors.push(`samples[${label}] 大小不匹配: manifest=${sample.bytes} 实际=${bytes.length}`);
      }
      const digest = createHash('sha256').update(bytes).digest('hex');
      if (digest !== sample.sha256) {
        errors.push(`samples[${label}] sha256 不匹配（样本被手动改过？请重新生成并更新 manifest）`);
      }
    }
  }
  if (!sample.expected || typeof sample.expected !== 'object') {
    errors.push(`samples[${label}] expected 必须是对象`);
  }
}

for (const [index, sample] of (manifest.deviceSamples ?? []).entries()) {
  const label = sample.id ?? `device#${index}`;
  for (const field of REQUIRED_DEVICE_FIELDS) {
    if (!(field in sample)) errors.push(`deviceSamples[${label}] 缺少字段 ${field}`);
  }
  if (sample.privacy === 'synthetic') errors.push(`deviceSamples[${label}] privacy 不能是 synthetic`);
  if (sample.sha256 && !/^[0-9a-f]{64}$/.test(sample.sha256)) {
    errors.push(`deviceSamples[${label}] sha256 格式不合法`);
  }
  if (!sample.sha256) {
    warnings.push(`deviceSamples[${label}] 未登记 sha256，无法核对样本身份`);
  }
}

// 隐私字段检查：整份 manifest 都不允许出现
const keys = collectKeys(manifest);
const present = [...forbidden].filter((k) => keys.has(k));
if (present.length > 0) {
  errors.push(`manifest 中出现禁用字段（隐私风险）: ${present.join(', ')}`);
}

if (checkedFiles === 0 && checkFiles) warnings.push('没有校验任何样本文件');

for (const w of warnings) console.warn(`warn: ${w}`);
if (errors.length > 0) {
  for (const e of errors) console.error(`error: ${e}`);
  console.error(`\nmanifest 校验失败：${errors.length} 个问题`);
  process.exit(1);
}
console.log(
  `manifest OK: ${manifest.samples?.length ?? 0} 个合成样本（校验文件 ${checkedFiles} 个），` +
    `${manifest.deviceSamples?.length ?? 0} 个真机样本声明，无隐私字段`,
);
