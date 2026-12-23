'use strict';
// 本文件只在本轮私有目录随 ZCode 主进程加载。进程的网络限制由 Windows 施加。
// 将本轮模型和 MCP 的 HTTP 字节流转成标准输入输出帧，保留 CLI 原来的 JSON 行协议。
const net = require('node:net');
const { PassThrough } = require('node:stream');
const { randomUUID } = require('node:crypto');
const { join } = require('node:path');
const port = Number('__WORKHUB_PORT__');
const pipe = process.platform === 'win32'
    ? '\\\\.\\pipe\\LOCAL\\wh-' + randomUUID()
    : join('.', 'wh-' + randomUUID());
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
const connect = net.Socket.prototype.connect;
net.Socket.prototype.connect = function (...args) {
    const normalized = Array.isArray(args[0]) ? args[0] : args;
    const opts = normalized[0];
    const host = typeof opts === 'object' ? opts.host : normalized[1];
    const dest = typeof opts === 'object' ? opts.port : opts;
    if (host === '127.0.0.1' && Number(dest) === port) {
        const cb = normalized.find(item => typeof item === 'function');
        return cb ? connect.call(this, pipe, cb) : connect.call(this, pipe);
    }
    return connect.apply(this, args);
};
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
