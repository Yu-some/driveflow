# 前端开发

[启动与联调](../deploy/README.md) · [按模块找页面](../CODEMAP.md) · [原型和界面规范](../docs/04-系统实现及部署报告/原型/README.md)

Node.js 22.12 以上。在本目录运行 `npm ci` 和 `npm run dev`。Vite 把 /api 代理至 127.0.0.1:8080，其他端口可在启动前设置 API_TARGET，例如 `$env:API_TARGET='http://127.0.0.1:18080'`。

- [views](src/views) 分 portal、admin、dashboard。模块内新建 Vue 单文件组件，跨页面复用部分放 [components](src/components)。原型只用于核对交互。
- 在 [路由表](src/router/index.ts) 的 AppLayout 子路由下注册懒加载页面。管理页面和大屏标注 `meta: { admin: true }`。后端独立校验权限。
- 在 [api](src/api) 按业务封装请求，参照 session.ts。调用 `request<T>('/vehicles')` 时由客户端加前缀、令牌和错误处理。重试写操作时复用同一 Idempotency-Key。
- [会话](src/stores/session.ts) 只在内存保存。不要将凭据写入 VITE_ 变量、localStorage 或日志。
- 提交前运行 `npm run lint` 和 `npm run build`，后者包含 vue-tsc 类型检查。
