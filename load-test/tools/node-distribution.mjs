#!/usr/bin/env node
// 讀 k6 `--out json=…` 的原始結果，統計各節點承接的請求數與搶票結果（證明跨節點情境確實發生）。
// 用法：node tools/node-distribution.mjs results/raw-xxx.json
import { createReadStream } from 'node:fs';
import { createInterface } from 'node:readline';

const file = process.argv[2];
if (!file) {
  console.error('用法：node tools/node-distribution.mjs <k6 原始 JSON 檔>');
  process.exit(1);
}

const byNode = new Map(); // node → { read, reserve, results: Map }

function entry(node) {
  if (!byNode.has(node)) {
    byNode.set(node, { read: 0, reserve: 0, results: new Map() });
  }
  return byNode.get(node);
}

const lines = createInterface({ input: createReadStream(file), crlfDelay: Infinity });
for await (const line of lines) {
  if (!line.includes('"type":"Point"')) {
    continue;
  }
  const point = JSON.parse(line);
  const { metric, data } = point;
  const tags = data.tags || {};
  if (metric === 'node_hits') {
    const e = entry(tags.node || 'unknown');
    e[tags.type === 'reserve' ? 'reserve' : 'read'] += data.value;
  } else if (metric.startsWith('reserve_result_')) {
    const e = entry(tags.node || 'unknown');
    const result = metric.substring('reserve_result_'.length);
    e.results.set(result, (e.results.get(result) || 0) + data.value);
  }
}

const rows = [...byNode.entries()].sort(([a], [b]) => a.localeCompare(b));
const total = rows.reduce((sum, [, e]) => sum + e.read + e.reserve, 0);
console.log('節點\t讀取\t搶票\t占比\t搶票結果');
for (const [node, e] of rows) {
  const share = total ? (((e.read + e.reserve) / total) * 100).toFixed(1) + '%' : '-';
  const results = [...e.results.entries()].map(([k, v]) => `${k}=${v}`).join(' ');
  console.log(`${node}\t${e.read}\t${e.reserve}\t${share}\t${results}`);
}
