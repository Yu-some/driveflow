# 后端开发

[环境与测试命令](../deploy/README.md) · [代码目录](../CODEMAP.md) · [业务契约](../docs/03-设计规格说明书/接口/接口规范.md)

JDK 17，使用仓库的 Maven Wrapper。在本目录运行 `.\mvnw.cmd spring-boot:run`，macOS 和 Linux 使用 `./mvnw spring-boot:run`。入口为 [DriveFlowApplication](src/main/java/com/driveflow/DriveFlowApplication.java)。

- [modules](src/main/java/com/driveflow/modules) 按业务分包。参照 [user](src/main/java/com/driveflow/modules/user) 在包内建 controller、service、mapper、entity 与必要的 dto。接口入参校验后交给服务，响应使用 ApiResponse，禁止直接序列化数据库实体。Mapper 接口加 @Mapper。
- [security](src/main/java/com/driveflow/security) 负责身份与角色。公开入口为登录及普通健康检查。新增注册等公开端点时按方法和路径单独放行并补权限测试。管理接口挂在 /api/v1/admin 下，资源归属仍由服务校验。
- [common](src/main/java/com/driveflow/common) 管理请求号、统一响应、错误与幂等。写操作先校验访问权，再向 IdempotencyService 传入服务端操作者 ID、方法和具体路径、UUID、已校验的命令对象及操作回调。禁止由客户端指定身份。注入 Clock，业务日按 Asia/Shanghai 换算。
- [db/migration](src/main/resources/db/migration) 使用 Flyway。新增脚本按 `V时间戳__描述.sql` 命名，先同步 main 确保版本递增，不修改已合并迁移。样例数据在 [DevelopmentData](src/main/java/com/driveflow/config/DevelopmentData.java)。
- [测试](src/test/java/com/driveflow) 和主代码保持相同包结构。数据库、权限与工作流联调参考 [FoundationIntegrationTest](src/test/java/com/driveflow/FoundationIntegrationTest.java)。
