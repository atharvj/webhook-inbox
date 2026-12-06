import { spawn } from 'node:child_process';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { randomUUID } from 'node:crypto';
import { signingKey } from './synthetic-key.mjs';

const directory = mkdtempSync(join(tmpdir(), 'webhook-inbox-e2e-'));
writeFileSync(join(directory, 'browser-signed'), `whsec_${signingKey.toString('base64')}\n`, { mode: 0o600 });

const database = `webhook_inbox_e2e_${randomUUID().replaceAll('-', '')}`;
const java = spawn('java', [
  '-jar', '../target/webhook-inbox-0.1.0-SNAPSHOT.jar',
  '--server.port=18182',
  '--spring.mongodb.uri=mongodb://127.0.0.1:27017/' + database + '?serverSelectionTimeoutMS=2000&timeoutMS=3000',
  '--inbox.local-destination-ports=19192',
  '--inbox.signing-secret-dir=' + directory,
  '--inbox.initial-backoff=2200ms',
  '--spring.main.banner-mode=off',
], { stdio: 'inherit' });

for (const signal of ['SIGTERM', 'SIGINT']) {
  process.on(signal, () => java.kill(signal));
}
java.once('exit', code => {
  rmSync(directory, { recursive: true, force: true });
  process.exitCode = code ?? 0;
});
java.once('error', error => {
  rmSync(directory, { recursive: true, force: true });
  console.error(error.message);
  process.exitCode = 1;
});
