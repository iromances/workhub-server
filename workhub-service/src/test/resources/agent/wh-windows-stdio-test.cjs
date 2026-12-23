'use strict';
// 只使用合成数据。Windows 将两个文件置于隔离工位 runtime 目录，tmp 与 runtime 同级。
const native = require('node:child_process');
const fs = require('node:fs');
const path = require('node:path');
const net = require('node:net');
const { once } = require('node:events');
const { promisify } = require('node:util');
const assert = require('node:assert/strict');
const win = process.platform === 'win32';
const node = process.execPath;
const install = require('./wh-windows-stdio.cjs');
const cp = win ? native : {...native};
let phase = 'SETUP';
let root;
const pool = [];

async function prepare() {
    if (win) {

        root = path.resolve(__dirname, '../tmp');
        return;
    }
    root = fs.mkdtempSync('/private/tmp/wh-stream-');
    // 本机 Unix 不能通过 fs.openSync 打开套接字，预先建好同等的已连接管道交给子进程。
    for (let i = 0; i < 30; i++) {
        const file = path.join(root, 'p' + i);
        const server = net.createServer();
        server.listen(file);
        await once(server, 'listening');
        const accept = once(server, 'connection');
        const fd = net.createConnection(file);
        await once(fd, 'connect');
        const [peer] = await accept;
        server.close();
        pool.push({fd, peer});
    }
    install(cp, accept => {
        const { fd, peer } = pool.shift();
        queueMicrotask(() => accept(peer));
        return {fd, release:() => fd.destroy(), stop:() => {}};
    }, root);
}
async function checks() {
    await prepare();
    phase = 'SYNC';
    const args = ['-e', "const fs=require('fs');fs.writeFileSync(1,fs.readFileSync(0));fs.writeFileSync(2,'done')"];
    const binary = Buffer.alloc(512 * 1024 + 11, 0xEC);
    const result = cp.spawnSync(node, args, {input:binary});
    assert.equal(result.status, 0);
    assert(result.stdout.equals(binary));
    assert.equal(result.stderr.toString(), 'done');
    assert.equal(cp.execSync('echo WH-NATIVE', {encoding:'utf8'}).trim(), 'WH-NATIVE');
    assert.equal(cp.execFileSync(node, ['-e', "process.stdout.write('确认')"], {encoding:'utf8'}), '确认');
    phase = 'LIMIT';
    const overflow = cp.spawnSync(node, ['-e', 'process.stdout.write(Buffer.alloc(65537))'], {maxBuffer:65536});
    assert.equal(overflow.error.code, 'ENOBUFS');
    assert.equal(overflow.stdout.length, 65536);
    assert.throws(() => cp.spawnSync(node,['-e','0'], {stdio:['ignore','ignore','ipc']}), {code:'ENOTSUP'});

    phase = 'ASYNC';
    const child = cp.spawn(node, ['-e', "process.stdin.pipe(process.stdout);process.stderr.write('done')"]);
    const out = [], err = [];
    child.stdout.on('data', b => out.push(b));
    child.stderr.on('data', b => err.push(b));
    const close = once(child, 'close');
    child.stdin.end(binary);
    const status = (await close)[0];
    assert.equal(status, 0);
    assert(Buffer.concat(out).equals(binary));
    assert.equal(Buffer.concat(err).toString(), 'done');
    phase = 'EXEC';
    const execute = promisify(cp.execFile);
    const concurrent = [1,2].map(i => execute(node,['-e', 'process.stdout.write(String('+i+'))']));
    assert.equal((await Promise.all(concurrent)).map(r=>r.stdout).join(), '1,2');
    assert.equal((await promisify(cp.exec)('echo WH-NATIVE')).stdout.trim(), 'WH-NATIVE');
    phase = 'EXIT';
    await assert.rejects(execute(node, ['-e',"process.stderr.write('denied');process.exitCode=7"]),
        e => e.code === 7 && e.stderr === 'denied');
    await assert.rejects(execute(node, ['-e','process.stdout.write(Buffer.alloc(8000))'], {maxBuffer:10}),
        e => e.code === 'ERR_CHILD_PROCESS_STDIO_MAXBUFFER');
    phase = 'MISSING';
    await assert.rejects(execute(path.join(root,'missing-program.exe'), []), e => e.code === 'ENOENT');
    phase = 'NESTED';
    const nested = await execute(node, ['-e',
        "const cp=require('node:child_process');process.stdout.write(cp.execFileSync(process.execPath,['-e',\"process.stdout.write('nested')\"]))"]);
    assert.equal(nested.stdout, 'nested');
    assert.throws(() => cp.fork('unsupported'), {code:'ENOTSUP'});
    phase = 'CANCEL';
    const idle = cp.spawn(node,['-e','setInterval(()=>{},10000)'],{stdio:'ignore'});
    const stopped = once(idle,'close');
    assert(idle.kill());
    await stopped;
    phase = 'CLEAN';
    assert(!fs.readdirSync(root).some(v => /^wh-/.test(v)));
}
const timeout = setTimeout(()=>{ process.stdout.write('TIMEOUT '+phase+'\n'); process.exit(2); },20000);
checks().then(() => console.log('PASS '+(win ? 'Windows LOCAL' : 'Unix paired transport')), e => {
    console.log('FAIL '+phase+' '+(e.name || 'unknown')+' '+String(e.code || '-').slice(0,32),
        e.stack?.match(/wh-windows-stdio(-test)?\.cjs:\d+/)?.[0]);
    process.exitCode = 1;
}).finally(() => {
    clearTimeout(timeout);
    for (const {fd,peer} of pool) { fd.destroy(); peer.destroy(); }
    if (!win && root) fs.rmdirSync(root);
});
