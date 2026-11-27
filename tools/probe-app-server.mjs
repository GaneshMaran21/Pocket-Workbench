import { spawn } from 'node:child_process';
import { createInterface } from 'node:readline';
import path from 'node:path';

const adb = path.resolve('.tools/android-sdk/platform-tools/adb.exe');
const root = '/data/local/tmp/pocket-runtime';
const proc = spawn(adb, ['shell', `mkdir -p ${root}/home/.codex ${root}/workspace && cd ${root}/workspace && env HOME=${root}/home CODEX_HOME=${root}/home/.codex TMPDIR=${root}/home SHELL=/system/bin/sh SSL_CERT_FILE=${root}/cert.pem LD_LIBRARY_PATH=${root} ${root}/codex app-server`], { stdio: ['pipe', 'pipe', 'pipe'] });
const timer = setTimeout(() => { console.error('Probe timed out'); proc.kill(); process.exitCode = 1; }, 30_000);
const send = (message) => proc.stdin.write(JSON.stringify(message) + '\n');
proc.stderr.on('data', data => process.stderr.write(data));
const reader = createInterface({ input: proc.stdout });
reader.on('line', line => {
    let response;
    try { response = JSON.parse(line); } catch { console.log(line); return; }
    console.log(JSON.stringify(response));
    if (response.id === 1 && response.result) {
        send({ method: 'initialized' });
        send({ id: 2, method: 'account/read', params: {} });
    }
    if (response.id === 2) {
        send({ id: 3, method: 'command/exec', params: {
            command: ['/system/bin/sh', '-c', 'printf pocket-runtime-ok'],
            cwd: `${root}/workspace`,
            sandboxPolicy: { type: 'workspaceWrite', writableRoots: [`${root}/workspace`], networkAccess: false },
            timeoutMs: 5000
        } });
    }
    if (response.id === 3) {
        proc.stdin.end();
        clearTimeout(timer);
    }
});
proc.on('exit', code => { clearTimeout(timer); console.log(`Probe exited ${code}`); if (code) process.exitCode = code; });
proc.on('error', error => { clearTimeout(timer); console.error(error.message); process.exitCode = 1; });
send({ id: 1, method: 'initialize', params: { clientInfo: { name: 'pocket_workbench_probe', version: '0.1.0' } } });
