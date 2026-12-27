# 本地开发与演示

[启动前后端](../README.md) · [按模块找代码](../CODEMAP.md) · [验证环境](../docs/04-系统实现及部署报告/开发环境与部署方案.md)

在仓库根目录先运行 `node deploy/init-env.mjs`。脚本生成各机独立的随机口令，已有 `.env` 时不会覆盖。不要把这个文件发到群里或推到远端。纯本地开发推荐只用 Docker 运行 MySQL，后端和页面分别用 IDE 与 npm 启动。

## 选择启动方式

| 场景 | 仓库根目录命令 | 访问方式 |
| --- | --- | --- |
| 边写边调 | `docker compose up -d --wait db` | 按首页启动 server 和 web，打开 http://localhost:5173 |
| 整套演示 | `docker compose --profile app up -d --build` | 等待后端就绪后打开 http://127.0.0.1/login |
| 隔离测试 | `docker compose up -d --wait test-db` | 临时库 driveflow_test 监听 127.0.0.1:13306 |
| 停止容器 | `docker compose --profile app --profile test down` | 保留开发库卷，测试库随容器清空 |

同一开发库一次只启动一个后端。首次构建需要联网下载依赖。演示入口限本机，端口冲突可在根目录 `.env` 添加 `WEB_PORT=8088`。数据库端口冲突可修改 `DB_PORT`，容器内始终使用 3306。

**已有 MySQL 8.4** 可以跳过开发库容器。在本机创建空的 utf8mb4 数据库和仅有该库权限的开发账号，按实际值填写 `DB_HOST`、`DB_PORT`、`DB_NAME`、`DB_USER`、`DB_PASSWORD`。避免在 properties 格式的密码中使用反斜线、空格或 Compose 插值符号。保留独立的 JWT_SECRET。后端在仓库根或 server 下启动时会读配置，系统环境变量优先。

**首次启动** 由 Flyway 自动迁移 15 张业务表，Flowable 初始化引擎表。开启 DEMO_ENABLED 时会补齐 driver、admin、101 在售车、102 维护车、103～107 原型样例车和基础价格版本。修改配置不会重置已有账号或数据库卷的密码。请在首次启动前确定配置，保留匹配的本机文件。演示账号只用于隔离开发环境。

## 提交前验证

以下命令用 PowerShell，从仓库根目录开始。没有 Docker 时可自行在本机 MySQL 准备独立的 driveflow_test 库，并将下方端口换成实际值。

```powershell
docker compose up -d --wait test-db
if ($LASTEXITCODE -ne 0) { throw '测试库启动失败' }
Push-Location server
try {
  $env:DB_PORT='13306'
  $env:RUN_MYSQL_TESTS='true'
  .\mvnw.cmd -B -ntp verify
  if ($LASTEXITCODE -ne 0) { throw '后端检查失败' }
} finally {
  Remove-Item Env:RUN_MYSQL_TESTS, Env:DB_PORT -ErrorAction SilentlyContinue
  Pop-Location
}
Set-Location web
npm ci
npm run lint
npm run build
```

建议在独立测试终端执行。macOS / Linux 在 server 目录运行 `DB_PORT=13306 RUN_MYSQL_TESTS=true ./mvnw -B -ntp verify`。不设置 RUN_MYSQL_TESTS 时跳过真实库测试，可用 Maven Wrapper 的 test 目标快速跑单测。覆盖率见 `server/target/site/jacoco/index.html`。Windows 运行打包 JAR 时先停止旧进程再打包。

## 如何判断接通

- 本地开发访问 http://127.0.0.1:8080/api/v1/health 应返回 OK 和 UP。整套演示使用同源的 /api/v1/health。启动期间 Nginx 可能短暂返回 502，可用 `docker compose logs --tail 60 server` 查看启动情况。
- 用 driver 登录进入租车首页，用 admin 登录进入门店工作台。登录前后可点击服务状态重试。浏览器刷新需重新登录。
- 数据库连不上时先检查端口、容器健康和本机配置。禁止把带密码的 Compose 展开结果、令牌或原始日志贴到公开 Issue。
