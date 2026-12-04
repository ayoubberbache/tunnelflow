#!/usr/bin/env node
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, '..');
const srcDir = path.join(rootDir, 'backend', 'src');
const outDir = path.join(rootDir, 'backend', 'out');

function collectJavaFiles(dir, list = []) {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      collectJavaFiles(full, list);
    } else if (entry.name.endsWith('.java')) {
      list.push(full);
    }
  }
  return list;
}

export function ensureBuilt(force = false) {
  const marker = path.join(outDir, 'dev', 'tunnel', 'agent', 'TunnelAgent.class');
  if (!force && fs.existsSync(marker)) {
    return;
  }
  fs.mkdirSync(outDir, { recursive: true });
  const files = collectJavaFiles(srcDir);
  if (files.length === 0) {
    throw new Error(`No Java source files found under ${srcDir}`);
  }
  execFileSync('javac', ['--release', '21', '-d', outDir, ...files], { stdio: 'inherit' });
}

if (process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url))) {
  try {
    ensureBuilt(true);
    console.log('[TunnelFlow] Compiled Java 21 engine -> backend/out');
  } catch (err) {
    console.error('[TunnelFlow] Build failed (ensure JDK 21+ javac is on PATH):', err.message);
    process.exit(1);
  }
}
