'use strict';
// 在合成客户端内标记阶段，只输出固定集合。绝不输出参数、路径、协议或异常原文。
const fs = require('node:fs');
const path = require('node:path');
const file = path.resolve(__dirname, '../tmp/probe.tags');
const tags = new Set();
if (!require('node:worker_threads').isMainThread || process.argv[2]?.startsWith('__zcode-')) return;
function mark(tag) {
    if (tags.has(tag)) return;
    tags.add(tag);
    try { fs.appendFileSync(file, (tags.size > 1 ? ',' : '') + tag); } catch { /* 不改变被测结果 */ }
}
mark('ENTRY');
const net = require('node:net');
const listen = net.Server.prototype.listen;
net.Server.prototype.listen = function (...args) {
    const name = typeof args[0] === 'string' ? args[0] : args[0]?.path;
    const kind = !name ? 'OTHER' : name.toLowerCase().includes('local') ? 'LOCAL' : 'IPC';
    mark('START_' + kind);
    this.once('listening', () => mark('LISTENING_' + kind));
    return listen.apply(this, args);
};
function classify(value) {
    const text = String(value).toUpperCase();
    for (const tag of [
        'EPERM','EACCES','ENOENT','EINVAL','EADDRINUSE','ENOTSUP','ECONNREFUSED','EPIPE',
        'ERR_INVALID_ARG','ERR_ACCESS_DENIED','ERR_MODULE_NOT_FOUND','MODULE_NOT_FOUND',
        'TYPEERROR','REFERENCEERROR','SYNTAXERROR','RANGEERROR','UV_','SQLITE','DATABASE',
        'UNABLE TO OPEN','READONLY','WORKSPACE','PROVIDER','STORAGE','CREDENTIAL','CONFIG','PLUGIN',
        'LOGS','SESSION','GIT','USERPROFILE','HOMEDIR','TMPDIR','SYSTEMROOT','REQUIRE','REALPATH',
        'LSTAT','MKDIR','SCANDIR','READFILE','OPEN','CHDIR','STDIN','STDOUT','STDIO',
        'SOCKET','PIPE','LISTEN','SPAWN','GLM','ZCODE.CJS','BRIDGE.CJS','WINDOWS-STDIO.CJS',
        'WORKER','THREAD','TIMEOUT','NOT FOUND','REJECTED','FAILED','INVALID','INITIALIZE',
        'PERMISSION','MODEL','ACCESS','LOCK','TEMP','APPDATA','BUSY','TRUST','UNAVAILABLE'
    ]) if (text.includes(tag)) mark(tag.replace(/[^A-Z0-9]/g, '_'));
}
process.on('uncaughtExceptionMonitor', error => {
    mark('UNCAUGHT');
    classify(error?.code);
    classify(error?.stack);
});
process.on('exit', code => mark(code ? 'NONZERO' : 'ZERO'));
mark('HOOKS');
const stderr = process.stderr.write;
process.stderr.write = function (chunk, ...args) {
    mark('STDERR');
    classify(chunk);
    return stderr.call(this, chunk, ...args);
};
const stdout = process.stdout.write;
process.stdout.write = function (chunk, ...args) {
    const data = String(chunk);
    mark(data.startsWith('!') ? 'RELAY' : 'OUTPUT');
    if (data.includes('"error"') && !data.startsWith('!')) {
        try {
            const reply = JSON.parse(data);
            if (reply.error) classify(reply.error.message);
        } catch { /* 分片帧由 Java 测试端判定 */ }
    }
    return stdout.call(this, chunk, ...args);
};
setImmediate(() => mark('EVENT_LOOP'));
mark('PRELOADED');
