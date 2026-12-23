'use strict';
// libuv 1.51 的自动管道名不在 AppContainer 的 LOCAL 命名空间。所有子进程仍由
// Node 创建，继承原隔离和 Job，只替换自动创建的标准流。仅对真机核对的版本启用。
const fs = require('node:fs');
const net = require('node:net');
const path = require('node:path');
const { randomUUID } = require('node:crypto');
const { PassThrough } = require('node:stream');
const { promisify } = require('node:util');

const affected = process.platform === 'win32' && process.versions.node === '24.11.1' && process.versions.uv === '1.51.0';
if (affected) {
    install(require('node:child_process'), windowsPair, path.resolve(__dirname, '../tmp'));
    require('node:module').syncBuiltinESMExports();
} else if (process.platform !== 'win32') {
    // 在非 Windows 上用测试专属的已连接管道验证数据、并发和退出次序，不触碰宿主默认 API。
    module.exports = install;
}

function unsupported() {
    throw Object.assign(new Error('Unsupported child stdio in AppContainer'), { code:'ENOTSUP' });
}

function windowsPair(accept, error) {
    const local = '\\\\.\\pipe\\LOCAL\\wh-' + randomUUID();
    const server = net.createServer(socket => { server.close(); accept(socket); });
    server.maxConnections = 1;
    server.on('error', error);
    try {
        server.listen({ path:local, exclusive:true });
        if (!server.listening) unsupported();
        const fd = fs.openSync(local, 'r+');
        return { fd, release:() => fs.closeSync(fd), stop:() => server.close() };
    } catch (err) {
        server.close();
        throw err;
    }
}

// 缺省或负数 fd 在 Node 中均可表示“新建管道”，必须处理全部三个标准流。
function descriptors(mode, create) {
    const list = Array.isArray(mode) ? [...mode] : Array(3).fill(mode);
    for (let i = 0; i < Math.max(3, list.length); i++) {
        const value = list[i] ?? (i < 3 ? 'pipe' : 'ignore');
        if (value === 'ipc') unsupported();
        list[i] = value === 'pipe' || value === 'overlapped' || typeof value === 'number' && value < 0
            ? (i < 3 ? create(i) : unsupported()) : value;
    }
    return list;
}

function channel(pair, input) {
    const stream = new PassThrough();
    const ready = new Promise(resolve => {
        stream.once('close', resolve);
        stream.once('end', resolve);
    });
    let peer;
    const fail = () => stream.destroy(Object.assign(new Error('Child stdio failed'), { code:'EIO' }));
    const pipe = pair(socket => {
        if (stream.destroyed) return socket.destroy();
        peer = socket;
        socket.on('error', fail);
        if (input) {
            stream.pipe(socket);
            socket.once('finish', () => socket.destroy());
        } else {
            socket.pipe(stream);
        }
    }, fail);
    // 即使调用方没有监听 error，也要收回另一个端点。
    stream.on('error', () => peer?.destroy());
    stream.once('close', () => {
        // stdin 可在 socket 把大块数据写完之前读尽，正常结束时等 socket 的 finish。
        if (!input || !stream.readableEnded) peer?.destroy();
        pipe.stop();
    });
    return { ...pipe, stream, ready, fail };
}

function install(cp, pair, tmp) {
    const nativeSpawn = cp.spawn;
    const nativeSync = cp.spawnSync;
    // 只为同一份 Node 的直接子进程保留适配，不改宿主或子进程的 NODE_OPTIONS。
    const childArgs = (file, args) => affected && typeof file === 'string'
        && path.resolve(file).toLowerCase() === process.execPath.toLowerCase()
        ? ['--preserve-symlinks', '--preserve-symlinks-main', '--no-global-search-paths', '--require', __filename, ...args] : args;

    cp.spawn = (file, args, options) => {
        if (!Array.isArray(args)) { options = args ?? options; args = []; }
        const channels = [];
        let child;
        try {
            const stdio = descriptors(options?.stdio, i => {
                channels[i] = channel(pair, i === 0);
                return channels[i].fd;
            });
            child = nativeSpawn(file, childArgs(file, args), { ...options, stdio });
        } finally {
            channels.forEach(ch => {
                ch.release();
                if (!child) ch.stream.destroy();
            });
        }
        if (!channels.length) return child;
        if (!child.stdio) {
            channels.forEach(ch => ch.stream.destroy());
            return child;
        }
        channels.forEach((ch, i) => {
            child.stdio[i] = child[['stdin','stdout','stderr'][i]] = ch.stream;
        });
        // 对继承的 fd，原生 close 只等待进程，不等待父端完结。保留原 ChildProcess 的
        // pid、信号、退出事件和方法，等流全部读完再通知使用方。
        const emit = child.emit;
        child.emit = function (name, ...values) {
            if (name !== 'close') return emit.call(this, name, ...values);
            channels[0]?.stream.destroy();
            const output = channels.slice(1).filter(Boolean);
            const timer = setTimeout(() => output.forEach(ch => ch.fail()), 5000);
            Promise.all(output.map(ch => ch.ready)).then(() => {
                clearTimeout(timer);
                this.emit = emit;
                if (values[0] === 0 && output.some(ch => ch.stream.errored)) values[0] = 1;
                emit.call(this, name, ...values);
            });
            return true;
        };
        return child;
    };

    // 同步执行期间 JS 事件循环无法代为排空管道。使用本轮独占文件，按已打开的句柄读取。
    cp.spawnSync = (file, args, options) => {
        if (!Array.isArray(args)) { options = args ?? options; args = []; }
        const { input, encoding, maxBuffer = 1024 * 1024, ...opts } = options ?? {};
        const dir = fs.mkdtempSync(path.join(tmp, 'wh-'));
        const opened = new Map();
        try {
            const stdio = descriptors(opts.stdio, i => {
                const name = path.join(dir, String(i));
                if (i === 0) {
                    if (input == null) return 'ignore';
                    fs.writeFileSync(name, input, {flag:'wx', encoding:encoding === 'buffer' ? undefined : encoding});
                }
                const fd = fs.openSync(name, i === 0 ? 'r' : 'wx+');
                opened.set(i, fd);
                return fd;
            });
            const result = nativeSync(file, childArgs(file, args), { ...opts, stdio, maxBuffer });
            if (!result.output) return result;
            for (const [i, fd] of opened) {
                if (i === 0) continue;
                const size = fs.fstatSync(fd).size;
                if (size > maxBuffer) result.error ??= Object.assign(new Error('Child output too large'), {code:'ENOBUFS'});
                const bytes = Buffer.alloc(Math.min(size, maxBuffer));
                let offset = 0;
                while (offset < bytes.length) {
                    const count = fs.readSync(fd, bytes, offset, bytes.length - offset, offset);
                    if (!count) throw new Error('Incomplete child output');
                    offset += count;
                }
                result.output[i] = result[i === 1 ? 'stdout' : 'stderr'] = decode(bytes, encoding);
            }
            return result;
        } finally {
            for (const fd of opened.values()) fs.closeSync(fd);
            for (const id of ['0','1','2']) fs.rmSync(path.join(dir,id), {force:true});
            fs.rmdirSync(dir);
        }
    };

    function decode(buffer, encoding) {
        return encoding && encoding !== 'buffer' ? buffer.toString(encoding) : buffer;
    }
    function failure(result) {
        return Object.assign(result.error ?? new Error('Child command failed'), {
            code:result.error?.code ?? result.status, signal:result.signal, killed:result.killed,
            status:result.status, stdout:result.stdout, stderr:result.stderr, output:result.output
        });
    }
    cp.execFileSync = (...params) => {
        const result = cp.spawnSync(...params);
        if (result.error || result.status !== 0) throw failure(result);
        return result.stdout;
    };
    const shell = options => ({...options, shell: typeof options?.shell === 'string' ? options.shell : true});
    cp.execSync = (command, options) => cp.execFileSync(command, [], shell(options));

    cp.execFile = (file, ...params) => {
        const args = Array.isArray(params[0]) ? params.shift() : [];
        const done = typeof params.at(-1) === 'function' ? params.pop() : () => {};
        const { encoding='utf8', maxBuffer=1024*1024, ...opts } = params[0] ?? {};
        const child = cp.spawn(file, args, { ...opts, stdio:'pipe' });
        let error;
        function collector(stream) {
            const chunks = [];
            let length = 0;
            if (!stream) return () => decode(Buffer.alloc(0), encoding);
            stream.on('data', chunk => {
                if (error) return;
                if ((length += chunk.length) > maxBuffer) {
                    error = Object.assign(new RangeError('Child output too large'), {code:'ERR_CHILD_PROCESS_STDIO_MAXBUFFER'});
                    child.kill(opts.killSignal);
                } else chunks.push(chunk);
            });
            stream.on('error', err => { error ??= err; });
            return () => decode(Buffer.concat(chunks), encoding);
        }
        const out = collector(child.stdout), err = collector(child.stderr);
        child.once('error', cause => { error ??= cause; });
        child.once('close', (status, signal) => {
            const stdout = out(), stderr = err();
            done(error || status !== 0 ? failure({error, status, signal, stdout, stderr, killed:child.killed}) : null,
                stdout, stderr);
        });
        return child;
    };
    cp.exec = (command, options, callback) => cp.execFile(command, [], shell(options),
        typeof options === 'function' ? options : callback);
    for (const fn of [cp.exec, cp.execFile]) {
        fn[promisify.custom] = (...args) => {
            let child;
            const promise = new Promise((resolve, reject) => {
                child = fn(...args, (err, stdout, stderr) => err ? reject(err) : resolve({stdout, stderr}));
            });
            promise.child = child;
            return promise;
        };
    }
    // fork 强制引入 IPC，不能在当前 libuv 上等待其原生重试。
    cp.fork = unsupported;
}
