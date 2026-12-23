'use strict';
// 本文件只在本轮私有目录随 ZCode 主进程加载。进程的网络限制由 Windows 施加。
// 将本轮模型和 MCP 的 HTTP 字节流转成标准输入输出帧，保留 CLI 原来的 JSON 行协议。
const net = require('node:net');
const { PassThrough } = require('node:stream');
const { createHash } = require('node:crypto');
const { join } = require('node:path');
const port = Number('__WORKHUB_PORT__');
const turnId = '__WORKHUB_PIPE__';
const pipe = process.platform === 'win32'
    ? '\\\\.\\pipe\\LOCAL\\wh-' + turnId
    : join('.', 'wh-' + turnId);
// Windows 的应用容器只能创建 LOCAL 管道。ZCode 另有自己的本地 IPC，
// 监听和连接必须使用同一私有名称，不能连到宿主或另一个工位的同名管道。
function privatePipe(value) {
    if (process.platform !== 'win32' || typeof value !== 'string') return;
    const lower = value.toLowerCase();
    if (!lower.startsWith('\\\\.\\pipe\\') && !lower.startsWith('\\\\?\\pipe\\')) return;
    const name = lower.slice(9);
    if (!name || name.startsWith('local\\')) return;
    // 长度与现有 LOCAL 中继相近，避免长管道名触发客户端的路径限制。
    return '\\\\.\\pipe\\LOCAL\\wh-' + createHash('sha256').update(pipe).update(name).digest('hex').slice(0, 32);
}
const listen = net.Server.prototype.listen;
net.Server.prototype.listen = function (...args) {
    const first = args[0];
    const local = privatePipe(typeof first === 'string' ? first : first?.path);
    if (local) args[0] = typeof first === 'string' ? local : { ...first, path:local };
    return listen.apply(this, args);
};
const connect = net.Socket.prototype.connect;
net.Socket.prototype.connect = function (...args) {
    const normalized = Array.isArray(args[0]) ? args[0] : args;
    const opts = normalized[0];
    const local = privatePipe(typeof opts === 'string' ? opts : opts?.path);
    if (local) {
        const endpoint = typeof opts === 'string' ? local : { ...opts, path:local };
        return connect.call(this, endpoint, ...normalized.slice(1));
    }
    const host = typeof opts === 'object' ? opts.host : normalized[1];
    const dest = typeof opts === 'object' ? opts.port : opts;
    if (host === '127.0.0.1' && Number(dest) === port) {
        const cb = normalized.find(item => typeof item === 'function');
        return cb ? connect.call(this, pipe, cb) : connect.call(this, pipe);
    }
    return connect.apply(this, args);
};
// Node 会把 --require 传给 Worker。Worker 与主线程共享本轮管道名，
// 只由主线程监听和处理标准流，避免 Worker 争用或替换自身的标准输入输出。
// 插件宿主用 process.execArgv 重新启动同一入口，也会带上预加载模块。
// 它有自己的标准流协议，不能在子进程中再次监听或改写其 stdin。
if (!require('node:worker_threads').isMainThread || process.argv[2]?.startsWith('__zcode-')) return;
const input = process.stdin;
const cli = new PassThrough();
const connections = new Map();
const output = process.stdout;
const send = (id, data) => output.write('!' + id + ':' + data + '\n');
let sequence = 0;
const server = net.createServer(socket => {
    if (connections.size >= 12) return socket.destroy();
    const id = String(++sequence);
    connections.set(id, socket);
    send(id, 'O');
    socket.on('data', chunk => {
        for (let offset = 0; offset < chunk.length; offset += 16384) {
            if (!send(id, 'D' + chunk.subarray(offset, offset + 16384).toString('base64'))) {
                socket.pause();
                output.once('drain', () => socket.resume());
            }
        }
    });
    socket.on('error', () => socket.destroy());
    socket.on('close', () => {
        if (connections.delete(id)) send(id, 'C');
    });
});
server.listen(pipe);
server.unref();
cli.ref = () => input.ref?.();
cli.unref = () => input.unref?.();
Object.defineProperty(process, 'stdin', { value: cli });
let buffer = '';
input.setEncoding('ascii');
input.on('data', part => {
    buffer += part;
    let pos;
    while ((pos = buffer.indexOf('\n')) >= 0) {
        const frame = buffer.slice(0, pos);
        buffer = buffer.slice(pos + 1);
        const colon = frame.indexOf(':');
        const id = frame.slice(1, colon);
        const socket = id === '0' ? cli : connections.get(id);
        if (!socket) continue;
        if (frame[colon + 1] === 'C') {
            connections.delete(id);
            socket.end();
        } else {
            socket.write(Buffer.from(frame.slice(colon + 2), 'base64'));
        }
    }
});
input.on('end', () => {
    server.close();
    for (const socket of connections.values()) socket.destroy();
    connections.clear();
    cli.end();
});
