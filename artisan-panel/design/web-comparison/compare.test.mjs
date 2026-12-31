// Run against the two production dist trees. All uploaded bytes are synthetic.
import assert from 'node:assert/strict';
import { once } from 'node:events';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { chromium } from 'playwright';
import { assets, start } from './server.mjs';

const builds = assets();
for (const name of ['svelte', 'rune']) assert(builds.has('/' + name + '/index.html'), 'Build both apps first');
const browser = await chromium.launch({ channel: process.env.CHROME_CHANNEL || 'chrome' });
const server = start();
await once(server, 'listening');
const root = 'http://127.0.0.1:' + server.address().port;
const desktop = { width: 1280, height: 800 };
const mobile = { width: 390, height: 844 };
const directory = mkdtempSync(join(tmpdir(), 'artisan-comparison-'));
const big = 'test-35MiB.gcode';
const bytes = 35 * 1024 * 1024;
const pages = { svelte:'/svelte/', rune:'/rune/?cpu=1' };
const results = { chrome: browser.version(), svelte: [], rune: [] };
const testErrors = [];
const screenshot = (page, file) => page.screenshot({path:join(tmpdir(), 'artisan-' + file + '.png')});
const ready = page => page.waitForFunction(() => performance.getEntriesByName('panel-ready').length);
const displayed = (page, text) => page.waitForFunction(t => document.body.innerText.includes(t), text);
const click = (page, name) => page.getByRole('button', { name, exact:true }).click({ force:true });

async function newPage() {
  const page = await browser.newPage({ viewport:desktop, hasTouch:true });
  page.setDefaultTimeout(7500);
  page.on('pageerror', e => testErrors.push(e.message));
  return page;
}

async function coldStart(name) {
  const page = await newPage();
  await page.goto(root + pages[name]);
  await ready(page);
  await page.waitForFunction(() => performance.getEntriesByType('resource').some(r => r.name.includes('helix')));
  await page.evaluate(() => document.fonts.ready);
  await page.waitForLoadState('networkidle');
  const metrics = await page.evaluate(() => {
    const resources = [...performance.getEntriesByType('navigation'), ...performance.getEntriesByType('resource')];
    return {
      readyMs: Math.round(performance.getEntriesByName('panel-ready')[0].startTime),
      encodedBytes: resources.reduce((sum, r) => sum + r.encodedBodySize, 0),
      rawBytes: resources.reduce((sum, r) => sum + r.decodedBodySize, 0),
      cpuCanvas: !!document.querySelector('canvas[data-rune-cpu]')
    };
  });
  assert.equal(metrics.cpuCanvas, name === 'rune');
  await page.close();
  return metrics;
}

async function upload(page, invoke, size) {
  const response = page.waitForResponse(r => r.url() === root + '/upload');
  await invoke();
  const reply = await response;
  assert.equal(reply.status(), 200);
  assert.equal(Number(await reply.headerValue('x-uploaded-bytes')), size);
}

async function controls(name) {
  const page = await newPage();
  await page.goto(root + pages[name]);
  await ready(page);
  await displayed(page, 'Pause');
  await page.waitForLoadState('networkidle');
  await screenshot(page, name + '-desktop');

  // Click an inert part of the panel to focus the Rune canvas before Tab.
  await page.mouse.click(100, 300);
  await page.keyboard.press('Tab');
  await page.keyboard.press('Space');
  await displayed(page, 'Resume');
  await page.keyboard.press('Tab');
  await page.keyboard.press('Enter');
  await displayed(page, 'Left nozzle target');
  await page.keyboard.type('301');
  await displayed(page, 'Enter a whole number');
  await page.keyboard.press('Enter');
  await displayed(page, 'Enter a whole number');
  await page.keyboard.press('Escape');
  await page.waitForFunction(() => !document.body.innerText.includes('Left nozzle target'));
  await click(page, 'Set nozzle');
  await displayed(page, 'Left nozzle target');
  await page.keyboard.type('231');
  await page.keyboard.press('Enter');
  await displayed(page, '231°');
  await click(page, 'Resume');
  await displayed(page, 'Pause');
  await page.getByRole('switch', { name:'Auto standby' }).tap({force:true});
  await page.waitForFunction(() => document.querySelector('[role=switch]')?.getAttribute('aria-checked') === 'true');
  await page.locator('input[type=file]').setInputFiles({ name:'invalid.txt', mimeType:'text/plain', buffer:Buffer.from('bad') });
  await displayed(page, 'Choose one .gcode file');
  const drop = () => page.evaluate(() => {
    const dataTransfer = new DataTransfer();
    dataTransfer.items.add(new File(['G28\n'], 'dropped.gcode'));
    for (const type of ['dragenter','dragover','drop'])
      window.dispatchEvent(new DragEvent(type, { dataTransfer, bubbles:true, cancelable:true }));
  });
  await upload(page, drop, 4);
  await displayed(page, 'dropped.gcode');

  const chooser = page.waitForEvent('filechooser');
  await click(page, 'Browse');
  const picker = await chooser;
  const start = performance.now();
  await upload(page, () => picker.setFiles(join(directory, big)), bytes);
  const uploadMs = Math.round(performance.now() - start);
  await displayed(page, big);
  await page.reload();
  await ready(page);
  await page.setViewportSize(mobile);
  await page.waitForLoadState('networkidle');
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await screenshot(page, name + '-mobile');
  await page.close();
  return uploadMs;
}

async function resize(name) {
  const page = await newPage();
  // One live dashboard only. The parent frame clocks a round trip over the responsive breakpoint.
  await page.route(root + '/resize', route => route.fulfill({ contentType:'text/html',
    body:'<body style="margin:0;overflow:hidden"><iframe style="border:0;width:1280px;height:800px" src="' + pages[name] + '"></iframe>' }));
  await page.goto(root + '/resize');
  await ready(page.frames()[1]);
  await page.waitForLoadState('networkidle');
  const session = await page.context().newCDPSession(page);
  await session.send('Performance.enable');
  async function taskMs() {
    const { metrics } = await session.send('Performance.getMetrics');
    return metrics.find(m => m.name === 'TaskDuration').value * 1000;
  }
  const initial = await taskMs();
  const timings = await page.evaluate(async () => {
    const iframe = document.querySelector('iframe');
    const frame = () => new Promise(resolve => requestAnimationFrame(resolve));
    const intervals = [];
    let last = await frame();
    for (let i=1; i<=120; i++) {
      iframe.style.width = Math.round(390 + 890 * Math.abs(1 - i/60)) + 'px';
      const next = await frame();
      intervals.push(next - last);
      last = next;
    }
    return {
      resizeMs: Math.round(intervals.reduce((x,y) => x + y)),
      p95FrameMs: Math.round(intervals.sort((x,y) => x-y)[113] * 10) / 10
    };
  });
  timings.mainThreadMs = Math.round(await taskMs() - initial);
  await page.close();
  return timings;
}

try {
  // 16-byte valid comment lines, no machine instructions.
  writeFileSync(join(directory, big), Buffer.alloc(bytes, '; sample upload\n'));
  for (let trial = 0; trial < 3; trial++) {
    for (const name of trial % 2 ? ['rune','svelte'] : ['svelte','rune']) {
      const row = { ...await coldStart(name), ...await resize(name) };
      results[name].push(row);
      console.log(name, row);
    }
  }
  for (const name of Object.keys(pages)) {
    results[name + 'UploadMs'] = await controls(name);
    console.log(name, 'passed controls, invalid extension, drop and 35 MiB file picker');
  }
  const page = await newPage();
  await page.setViewportSize({width:1920,height:940});
  await page.goto(root + '/');
  for (const frame of page.frames().slice(1)) await ready(frame);
  await page.waitForLoadState('networkidle');
  await screenshot(page,'comparison');
  for (const width of [390,768,1280]) {
    await page.locator('[data-width="' + width + '"]').click();
    for (const frame of page.frames().slice(1))
      await frame.waitForFunction(w => innerWidth === w, width);
  }
  assert.deepEqual(testErrors, []);
  const file = join(tmpdir(), 'artisan-comparison.json');
  writeFileSync(file, JSON.stringify(results, null, 2));
  console.log('Measurements saved to', file);
} finally {
  rmSync(directory, { recursive:true, force:true });
  await browser.close();
  server.close();
}
