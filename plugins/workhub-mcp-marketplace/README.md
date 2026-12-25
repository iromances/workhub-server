# WorkHub 企业开放能力私有插件市场壳

本目录是一套极轻量的远程 MCP 插件市场模板，兼容 ZCode、Claude Code 与 Codex 的插件市场结构。

## 为什么安装一次即可随服务端自动更新？

- 插件包内**不包含任何业务代码，也不包含任何账号密码或 Token**；
- `plugins/workhub-mcp/.mcp.json` 里仅写入一个指向 WorkHub 服务器的远程 MCP 网址；
- 客户端首次连接时收到 `401` 与 OAuth 2.1 发现地址，自动弹出浏览器使用 WorkHub 账号登录授权（后续可无痛平替为企业微信扫码登录）；
- 后续 WorkHub 后端新接入公司业务系统或调整角色权限时，员工**无需升级插件**，下一次对话自动生效。

## 分发步骤

1. 在 WorkHub 页面 **系统管理 → MCP → 开放治理与风控** 的「对外访问地址」里配置对外地址（开发期可用内网 `http://<IP>:<端口>`，将来换公网 `https://mcp.公司域名`）。
2. 把本目录 `plugins/workhub-mcp/.mcp.json` 里的 `url` 换成 `<对外地址>/api/mcp/runtime`，再推送至公司内部 Git 仓库。原先能在页面上复制 `.mcp.json` 的「AI 插件与一键接入」页签已于 2026-12-25 下线（REQ-f9aea9cb）；需要程序化生成时，带登录态调用 `GET /api/mcp/access/plugin-bundle`，响应里的 `marketplaceFiles` 仍按对外地址生成 `plugins/workhub-mcp/.mcp.json` 和 `marketplace.json`。
3. 员工在对应 AI 客户端添加本市场路径/仓库地址后点一次 **安装** 即可。
