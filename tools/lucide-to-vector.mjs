#!/usr/bin/env node
// Converts the Lucide icons listed in tools/icons.txt into Android VectorDrawables.
//
// Why VectorDrawables and not an icon font or PNGs:
//  - Only the icons we use ship in the APK (a few KB in total).
//  - They stay razor sharp on 300 ppi e-ink screens at any size.
//  - A slightly thicker stroke than Lucide's default reads better on e-ink.
//
// Usage:
//   npm pack lucide-static && tar xzf lucide-static-*.tgz
//   node tools/lucide-to-vector.mjs package/icon-nodes.json
//
// Lucide is ISC licensed; see third_party/lucide/LICENSE.

import { readFileSync, writeFileSync, mkdirSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const STROKE_WIDTH = 2.25; // Lucide default is 2; bolder reads better on e-ink.
const here = dirname(fileURLToPath(import.meta.url));
const root = join(here, "..");
const outDir = join(root, "app/src/main/res/drawable");

const nodesPath = process.argv[2];
if (!nodesPath) {
  console.error("usage: node tools/lucide-to-vector.mjs <icon-nodes.json>");
  process.exit(1);
}
const nodes = JSON.parse(readFileSync(nodesPath, "utf8"));

const list = readFileSync(join(here, "icons.txt"), "utf8")
  .split("\n")
  .map((l) => l.trim())
  .filter((l) => l && !l.startsWith("#"))
  .map((l) => l.split(/\s+/));

const num = (v) => Number(v ?? 0);
const fmt = (n) => +n.toFixed(3);

function circlePath(cx, cy, rx, ry) {
  return `M${fmt(cx - rx)},${fmt(cy)} a${rx},${ry} 0 1,0 ${fmt(2 * rx)},0 a${rx},${ry} 0 1,0 ${fmt(-2 * rx)},0 Z`;
}

function rectPath(a) {
  const x = num(a.x), y = num(a.y), w = num(a.width), h = num(a.height);
  let rx = a.rx != null ? num(a.rx) : a.ry != null ? num(a.ry) : 0;
  let ry = a.ry != null ? num(a.ry) : rx;
  rx = Math.min(rx, w / 2);
  ry = Math.min(ry, h / 2);
  if (!rx && !ry) return `M${x},${y} h${w} v${h} h${-w} Z`;
  return (
    `M${fmt(x + rx)},${y} h${fmt(w - 2 * rx)} a${rx},${ry} 0 0,1 ${rx},${ry} ` +
    `v${fmt(h - 2 * ry)} a${rx},${ry} 0 0,1 ${-rx},${ry} h${fmt(-(w - 2 * rx))} ` +
    `a${rx},${ry} 0 0,1 ${-rx},${-ry} v${fmt(-(h - 2 * ry))} a${rx},${ry} 0 0,1 ${rx},${-ry} Z`
  );
}

function pointsPath(points, close) {
  const p = points.trim().split(/[\s,]+/).map(Number);
  let d = `M${p[0]},${p[1]}`;
  for (let i = 2; i < p.length; i += 2) d += ` L${p[i]},${p[i + 1]}`;
  return close ? d + " Z" : d;
}

function toPathData(tag, a) {
  switch (tag) {
    case "path": return a.d;
    case "line": return `M${num(a.x1)},${num(a.y1)} L${num(a.x2)},${num(a.y2)}`;
    case "polyline": return pointsPath(a.points, false);
    case "polygon": return pointsPath(a.points, true);
    case "circle": return circlePath(num(a.cx), num(a.cy), num(a.r), num(a.r));
    case "ellipse": return circlePath(num(a.cx), num(a.cy), num(a.rx), num(a.ry));
    case "rect": return rectPath(a);
    default: throw new Error(`unsupported element <${tag}>`);
  }
}

mkdirSync(outDir, { recursive: true });
let count = 0;
for (const [lucideName, androidName] of list) {
  const shapes = nodes[lucideName];
  if (!shapes) throw new Error(`Lucide icon not found: ${lucideName}`);
  const paths = shapes
    .map(([tag, attrs]) => {
      const filled = attrs.fill && attrs.fill !== "none";
      return (
        `    <path\n` +
        `        android:pathData="${toPathData(tag, attrs)}"\n` +
        (filled ? `        android:fillColor="#FF000000"\n` : "") +
        `        android:strokeColor="#FF000000"\n` +
        `        android:strokeWidth="${STROKE_WIDTH}"\n` +
        `        android:strokeLineCap="round"\n` +
        `        android:strokeLineJoin="round" />`
      );
    })
    .join("\n");
  const xml =
    `<?xml version="1.0" encoding="utf-8"?>\n` +
    `<!-- Generated from Lucide "${lucideName}" (ISC) by tools/lucide-to-vector.mjs. Do not edit. -->\n` +
    `<vector xmlns:android="http://schemas.android.com/apk/res/android"\n` +
    `    android:width="24dp"\n` +
    `    android:height="24dp"\n` +
    `    android:viewportWidth="24"\n` +
    `    android:viewportHeight="24"\n` +
    `    android:autoMirrored="${["arrow-left", "corner-left-up", "chevron-left", "chevron-right"].includes(lucideName)}">\n` +
    `${paths}\n` +
    `</vector>\n`;
  writeFileSync(join(outDir, `${androidName}.xml`), xml);
  count++;
}
console.log(`wrote ${count} icons to ${outDir}`);
