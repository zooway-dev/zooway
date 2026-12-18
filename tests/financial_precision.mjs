import assert from 'node:assert/strict';
import { readFile, writeFile } from 'node:fs/promises';
import { join } from 'node:path';

// Read the actual gateway HTTP responses with the same JSON parser that fetch uses in a browser.
const directory = process.argv[2];
async function responseJson(file) {
  const body = await readFile(join(directory, file));
  return new Response(body, { headers: { 'Content-Type': 'application/json' } }).json();
}

const expected = await responseJson('video-decimal-wallet.json');
const result = {};
for (const side of ['admin', 'portal']) {
  const {data: ledger, code} = await responseJson(side + '-wallet-entries.json');
  assert.equal(code, 200);
  const sales = (ledger.items ?? ledger).filter(row => row.kind === 'sale');
  const debits = Object.fromEntries(sales.map(row => [row.requestId ?? row.request_id, row.amount]));
  assert.equal(sales.length, 2);
  for (const [request, evidence] of Object.entries(expected.requests)) {
    assert.equal(debits[request], evidence.walletEntryCny);
  }
  assert.equal(new Set(Object.values(debits)).size, 2);
  result[side] = debits;
}
const {data: history, code} = await responseJson('price-versions.json');
assert.equal(code, 200);
assert.equal(history.total, 2);
result.prices = Object.fromEntries(history.items.map(row => [row.versionId, row.rates.native.videoSecond]));
assert.deepEqual(result.prices, expected.priceVersions);
assert.equal(new Set(Object.values(result.prices)).size, 2);
await writeFile(join(directory, 'javascript-wallet-precision.json'), JSON.stringify(result, null, 2));
