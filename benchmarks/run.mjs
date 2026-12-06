import assert from 'node:assert/strict';
import { execFile, spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import os from 'node:os';
import { setTimeout as delay } from 'node:timers/promises';
import { promisify } from 'node:util';
import { gzipSync } from 'node:zlib';

const exec = promisify(execFile);
const output = process.argv[2];
if (!output) throw new Error('Usage: node benchmarks/run.mjs OUTPUT.json.gz [JAR]');
const jar = process.argv[3] ?? 'target/webhook-inbox-1.0.0.jar';
const database = 'webhook_inbox_bench_' + randomUUID().replaceAll('-', '');
const children = new Set();
const received = new Map();

const config = {
  ingestionTrials: 3,
  ingestionEvents: 600,
  ingestionConcurrency: 16,
  deliveryEvents: 240,
  deliveryDelaysMs: [0, 20],
  workerOrderByRound: [[1, 2, 4, 8], [8, 4, 2, 1], [2, 8, 1, 4]],
  pollIntervalMs: 25,
  retentionDays: 30,
  requestTimeoutMs: 1000,
  leaseMs: 4000,
  initialRetryMs: 200,
  resourceSampleMs: 200,
  heapInitialMiB: 128,
  heapMaxMiB: 512,
};
const payload = JSON.stringify({ type: 'benchmark.synthetic', padding: 'x'.repeat(981) });
assert.equal(Buffer.byteLength(payload), 1024);

const receiver = createServer(async (request, response) => {
  const path = request.url;
  for await (const chunk of request) {
    // Consume the full webhook before recording its receipt.
  }
  const records = received.get(path) ?? [];
  received.set(path, records);
  const attempt = records.length + 1;
  const record = { key: request.headers['idempotency-key'], receivedAt: Date.now(), status: null };
  records.push(record);
  if (path === '/crash' && attempt === 1) return;
  const delayMs = Number(path.split('/')[2] ?? 0);
  if (delayMs > 0) await delay(delayMs);
  record.status = path === '/retry' && attempt <= 2 ? 500 : 204;
  response.writeHead(record.status).end();
});
receiver.listen(0, '127.0.0.1');
await once(receiver, 'listening');
const port = receiver.address().port;
const destination = `http://127.0.0.1:${port}`;

async function mongo(program) {
  const { stdout } = await exec('docker', ['compose', 'exec', '-T', 'mongo', 'mongosh', '--quiet', database,
    '--eval', program], { maxBuffer: 8 * 1024 * 1024, timeout: 95_000 });
  return JSON.parse(stdout.trim().split('\n').at(-1));
}

async function waitUntil(check, timeout = 20_000) {
  const deadline = performance.now() + timeout;
  do {
    const result = await check();
    if (result) return result;
    await delay(30);
  } while (performance.now() < deadline);
  throw new Error('Timed out waiting for benchmark state');
}

async function startApp(workers) {
  const child = spawn('java', [
    `-Xms${config.heapInitialMiB}m`, `-Xmx${config.heapMaxMiB}m`, '-jar', jar, '--server.port=0',
    '--spring.mongodb.uri=mongodb://127.0.0.1:27017/' + database + '?serverSelectionTimeoutMS=2000&timeoutMS=3000',
    '--spring.main.banner-mode=off', '--inbox.workers=' + workers, '--inbox.local-destination-ports=' + port,
    '--inbox.poll-interval=' + config.pollIntervalMs + 'ms', '--inbox.lease=' + config.leaseMs + 'ms',
    '--inbox.request-timeout=' + config.requestTimeoutMs + 'ms',
    '--inbox.initial-backoff=' + config.initialRetryMs + 'ms', '--inbox.retention=' + config.retentionDays + 'd',
    '--inbox.ingestion-per-second=10000', '--inbox.ingestion-burst=50000',
  ], { stdio: ['ignore', 'pipe', 'pipe'] });
  children.add(child);
  let logs = '';
  let failure;
  child.stdout.on('data', chunk => { logs = (logs + chunk).slice(-12_000); });
  child.stderr.on('data', chunk => { logs = (logs + chunk).slice(-12_000); });
  child.on('error', error => { failure = error; });
  const address = await waitUntil(async () => {
    if (failure) throw failure;
    if (child.exitCode !== null) throw new Error(logs);
    const match = logs.match(/Tomcat started on port (\d+)/);
    if (!match) return undefined;
    const origin = 'http://127.0.0.1:' + match[1];
    try {
      const response = await fetch(origin + '/api/endpoints', { signal: AbortSignal.timeout(1000) });
      if (response.ok) {
        await response.json();
        return origin;
      }
    } catch {
      // The HTTP server has opened its socket but may still be initializing.
    }
  });
  return { child, address };
}

async function stopApp(child, signal = 'SIGTERM') {
  if (child.exitCode === null && child.signalCode === null) {
    const closed = once(child, 'exit');
    child.kill(signal);
    const exited = await Promise.race([closed.then(() => true), delay(5000, false, { ref: false })]);
    if (!exited) {
      child.kill('SIGKILL');
      await closed;
    }
  }
  children.delete(child);
}

async function configure(app, name, path = null) {
  const response = await fetch(app.address + '/api/endpoints/' + name, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ maxAttempts: 4, destination: path === null ? null : destination + path }),
    signal: AbortSignal.timeout(5000),
  });
  assert.equal(response.status, 200, await response.text());
}

async function ingest(app, endpoint, count) {
  const started = performance.now();
  const requests = new Array(count);
  let index = 0;
  async function postEvents() {
    while (index < count) {
      const sequence = index++;
      const sent = performance.now();
      const response = await fetch(app.address + '/hooks/' + endpoint, {
        method: 'POST', body: payload, signal: AbortSignal.timeout(10_000),
        headers: { 'Content-Type': 'application/json', 'X-Webhook-Event-Id': 'synthetic-' + sequence },
      });
      const saved = await response.json();
      assert.equal(response.status, 202, JSON.stringify(saved));
      requests[sequence] = { sentMs: sent - started, ackMs: performance.now() - started, status: response.status };
    }
  }
  await Promise.all(Array.from({ length: Math.min(count, config.ingestionConcurrency) }, postEvents));
  return { elapsedMs: performance.now() - started, requests };
}

async function measure(child, operation) {
  const resources = [];
  async function sample() {
    const { stdout } = await exec('ps', ['-o', 'time=', '-o', 'rss=', '-p', String(child.pid)]);
    const [time, rss] = stdout.trim().split(/\s+/);
    const [days, hours, minutes, seconds] = [0, 0, 0, 0].concat(time.split(/[-:]/).map(Number)).slice(-4);
    resources.push({
      stampMs: Date.now(), cpuSeconds: days * 86_400 + hours * 3600 + minutes * 60 + seconds, rssKiB: Number(rss),
    });
  }
  await sample();
  let sampling = Promise.resolve();
  const timer = setInterval(() => {
    sampling = sampling.then(sample);
  }, config.resourceSampleMs);
  try {
    const result = await operation();
    return { ...result, resources };
  } finally {
    clearInterval(timer);
    await sampling;
    await sample();
  }
}

async function awaitQueue(endpoint, count, release = false) {
  return mongo(`
    const filter = {endpoint: ${JSON.stringify(endpoint)}};
    const releaseAt = ${release} ? new Date(Date.now() + 250) : null;
    if (releaseAt) db.events.updateMany(filter, {$set: {availableAt: releaseAt}}, {writeConcern: {w: 1}});
    const deadline = Date.now() + 80000;
    while (db.events.countDocuments({...filter, state: {$in: ["DELIVERED", "DEAD_LETTER"]}}) < ${count}) {
      if (Date.now() > deadline) throw new Error("Delivery timed out");
      sleep(100);
    }
    print(JSON.stringify({
      releaseAt,
      events: db.events.find(filter, {state: 1, receivedAt: 1, history: 1}).sort({_id: 1}).toArray()
    }));
  `);
}

async function deliveryRun(ingester, workers, destinationDelay, round) {
  const endpoint = `delivery-${destinationDelay}-${round}-${workers}`;
  const path = `/load/${destinationDelay}/${endpoint}`;
  await configure(ingester, endpoint, path);
  await ingest(ingester, endpoint, config.deliveryEvents);
  // Park the seeded queue so every worker count starts after its process is listening.
  await mongo(`print(JSON.stringify(db.events.updateMany({endpoint: "${endpoint}"},
    {$set: {availableAt: new Date(Date.now() + 3600000)}})));`);
  const app = await startApp(workers);
  try {
    const result = await measure(app.child, () => awaitQueue(endpoint, config.deliveryEvents, true));
    const calls = received.get(path);
    assert.equal(calls.length, config.deliveryEvents);
    assert.equal(new Set(calls.map(call => call.key)).size, config.deliveryEvents);
    assert.deepEqual(calls.map(call => call.key).sort(), result.events.map(event => event._id).sort());
    assert.ok(result.events.every(event => event.state === 'DELIVERED' && event.history.length === 1));
    console.error(`delivery round ${round}, ${workers} workers, ${destinationDelay} ms destination complete`);
    return { workers, destinationDelay, round, ...result, calls };
  } finally {
    await stopApp(app.child);
  }
}

async function recoveryAndRetry(ingester) {
  await configure(ingester, 'crash', '/crash');
  await ingest(ingester, 'crash', 1);
  const failed = await startApp(1);
  await waitUntil(() => received.get('/crash')?.length === 1);
  const killedAt = Date.now();
  await stopApp(failed.child, 'SIGKILL');
  const restarted = await startApp(1);
  try {
    const crash = await awaitQueue('crash', 1);
    const crashCalls = received.get('/crash');
    assert.equal(crashCalls.length, 2);
    assert.equal(crashCalls[0].key, crashCalls[1].key);
    assert.deepEqual(crash.events[0].history.map(attempt => attempt.outcome), ['LEASE_EXPIRED', 'DELIVERED']);

    await configure(ingester, 'retry', '/retry');
    await ingest(ingester, 'retry', 1);
    const retry = await awaitQueue('retry', 1);
    assert.deepEqual(retry.events[0].history.map(attempt => attempt.httpStatus), [500, 500, 204]);
    return { killedAt, crash, crashCalls, retry, retryCalls: received.get('/retry') };
  } finally {
    await stopApp(restarted.child);
  }
}

async function queuePlans(ingester) {
  await configure(ingester, 'explain', '/unused');
  await ingest(ingester, 'explain', 1);
  return mongo(`
    const query = {state: "QUEUED", availableAt: {$lte: new Date()}};
    const work = hint => db.events.find(query).sort({availableAt: 1, _id: 1}).limit(1).hint(hint).explain("executionStats");
    print(JSON.stringify({documents: db.events.countDocuments({}), natural: work({$natural: 1}), indexed: work("delivery_due")}));
  `);
}

try {
  const startedAt = new Date().toISOString();
  const [git, java, docker, mongoVersion] = await Promise.all([
    exec('git', ['rev-parse', 'HEAD']), exec('java', ['-version']),
    exec('docker', ['info', '--format', '{{.ServerVersion}} {{.Architecture}} {{.NCPU}} {{.MemTotal}}']),
    mongo('print(JSON.stringify(db.version()));'),
  ]);
  const environment = {
    revision: git.stdout.trim(), java: java.stderr.trim(), node: process.version, mongo: mongoVersion,
    docker: docker.stdout.trim(), os: os.version(), arch: os.arch(), cpu: os.cpus()[0].model,
    logicalCpus: os.cpus().length, hostMemoryBytes: os.totalmem(),
  };
  const ingester = await startApp(0);
  await configure(ingester, 'warm');
  await ingest(ingester, 'warm', 48);

  const ingestion = [];
  for (let round = 1; round <= config.ingestionTrials; round++) {
    const endpoint = 'capture-' + round;
    await configure(ingester, endpoint);
    ingestion.push(await measure(ingester.child, () => ingest(ingester, endpoint, config.ingestionEvents)));
    console.error(`ingestion round ${round} complete`);
  }

  const delivery = [];
  for (const [roundIndex, order] of config.workerOrderByRound.entries()) {
    const delays = roundIndex % 2 ? [...config.deliveryDelaysMs].reverse() : config.deliveryDelaysMs;
    for (const destinationDelay of delays) {
      for (const workers of order) delivery.push(await deliveryRun(ingester, workers, destinationDelay, roundIndex + 1));
    }
  }

  const faults = await recoveryAndRetry(ingester);
  const index = await queuePlans(ingester);
  const raw = { startedAt, finishedAt: new Date().toISOString(), environment,
    config: { ...config, payloadBytes: Buffer.byteLength(payload) }, ingestion, delivery, faults, index };
  await writeFile(output, gzipSync(JSON.stringify(raw)));
  console.error('Raw benchmark results saved to ' + output);
} finally {
  await Promise.all([...children].map(child => stopApp(child)));
  receiver.closeAllConnections();
  await new Promise(resolve => receiver.close(resolve));
  await mongo('print(JSON.stringify(db.dropDatabase()));');
}
