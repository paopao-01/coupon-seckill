# Coupon Seckill

基于 Spring Boot 的限量优惠券抢券项目。当前阶段使用 Redis Lua 原子预扣和 MySQL 同步落库，支持创建活动、抢券和查询单个用户的领取结果。

## 当前实现

- 创建活动时在 MySQL 中同时提交活动与库存，再预热 Redis。预热结果通过 `ready` 返回。
- Lua 在一次执行中检查活动时间、库存和用户资格，并登记预扣请求。MySQL 使用条件扣减、领取唯一索引和请求决议表确认终态。
- MySQL 确认取消后，按请求 ID 返还对应预扣。数据库结果暂时未知时返回 `202`，可以用结果接口查询。

[阶段 1 基线](benchmarks/phase1-load-test.md)和[阶段 2 对比报告](benchmarks/phase2-load-test.md)记录了三档 JMeter 验收结果。RabbitMQ 异步落库是阶段 3 的开发内容。

## 本地运行

使用 JDK 17、Maven 和 Docker Compose。项目使用 MySQL 8.0、Redis 7.2 和 RabbitMQ 4.2.9。当前抢券路径连接 MySQL 和 Redis。

首次运行时复制 [`.env.example`](.env.example) 为 `.env`，填写 MySQL 用户密码、MySQL root 密码、RabbitMQ 密码和管理令牌。然后在项目根目录运行。

```powershell
docker compose up -d --wait mysql redis
```

下面的 PowerShell 命令从 `.env` 读取本机配置。新克隆的项目也可以直接使用这组环境变量启动。已有本地 `src/main/resources/application.yaml` 的工作区可以继续使用该文件。

```powershell
$local = ConvertFrom-StringData (Get-Content .env -Raw)
$mysqlPort = if ($local.MYSQL_PORT) { $local.MYSQL_PORT } else { 13306 }
$mysqlDatabase = if ($local.MYSQL_DATABASE) { $local.MYSQL_DATABASE } else { 'coupon_seckill' }
$env:SERVER_ADDRESS = '127.0.0.1'
$env:SERVER_PORT = $local.APP_PORT
$env:SPRING_DATASOURCE_URL = "jdbc:mysql://127.0.0.1:$mysqlPort/${mysqlDatabase}?connectionTimeZone=UTC&sslMode=DISABLED&allowPublicKeyRetrieval=true"
$env:SPRING_DATASOURCE_USERNAME = $local.MYSQL_USER
$env:SPRING_DATASOURCE_PASSWORD = $local.MYSQL_PASSWORD
$env:SPRING_DATA_REDIS_HOST = '127.0.0.1'
$env:SPRING_DATA_REDIS_PORT = $local.REDIS_PORT
$env:SPRING_SQL_INIT_MODE = 'always'
$env:MANAGEMENT_HEALTH_RABBIT_ENABLED = 'false'
$env:COUPON_ADMIN_TOKEN = $local.COUPON_ADMIN_TOKEN
mvn spring-boot:run
```

`.env` 和本地 `application.yaml` 受 Git 忽略规则保护。Compose 默认使用本机端口 13306 和 16379，修改端口时在 `.env` 同步配置。

## 调用接口

| 请求 | 用途 |
| --- | --- |
| `POST /api/activities` | 创建活动。请求头提供 `X-Admin-Token`，成功返回 `201` 和活动 ID |
| `POST /api/coupons/grab` | 抢券。请求体含字符串 `activityId`、`userId` |
| `GET /api/coupons/result?activityId=1&userId=2001` | 查询 `PENDING`、`SUCCESS` 或 `FAILED` |
| `GET /actuator/health` | 检查应用健康状态 |

另开一个 PowerShell 窗口，从项目根目录创建一个正在进行的活动并抢券。

```powershell
$local = ConvertFrom-StringData (Get-Content .env -Raw)
$base = "http://127.0.0.1:$($local.APP_PORT)"
$now = [DateTimeOffset]::UtcNow
$body = @{
    name = '本地演示活动'
    totalStock = 10
    startTime = $now.AddMinutes(-1).ToString("yyyy-MM-dd'T'HH:mm:ss.fff'Z'")
    endTime = $now.AddHours(1).ToString("yyyy-MM-dd'T'HH:mm:ss.fff'Z'")
} | ConvertTo-Json
$activity = Invoke-RestMethod "$base/api/activities" -Method Post -ContentType 'application/json; charset=utf-8' -Headers @{ 'X-Admin-Token' = $local.COUPON_ADMIN_TOKEN } -Body $body
$id = $activity.data.activityId
$claim = @{ activityId = [string]$id; userId = '2001' } | ConvertTo-Json
Invoke-RestMethod "$base/api/coupons/grab" -Method Post -ContentType 'application/json' -Body $claim
Invoke-RestMethod "$base/api/coupons/result?activityId=$id&userId=2001"
```

使用阶段 2 创建的活动验证抢券，活动应返回 `ready=true`。旧活动需要先核对 MySQL 已领取记录和剩余库存，再恢复 Redis 状态。

如果进程在 Redis 预扣后、MySQL 形成终态前退出，领取结果会保持 `PENDING`。阶段 2 的恢复步骤是暂停抢券，等待在途写入退出，从待确认记录核对活动、用户和请求 ID，并检查 MySQL 请求决议。对于确认尚无终态的请求，在 MySQL 记录 `CANCELLED / PROCESSING_FAILED` 后，恢复应用并调用结果接口。接口会按同一请求 ID 收尾 Redis。已经提交的终态须保留。

## 测试与基线

```powershell
mvn test
```

自动化测试使用 Mockito 和 MockMvc，可在未启动中间件时运行。真库并发验证使用 [JMeter 计划](benchmarks/jmeter/coupon-grab.jmx)和隔离测试数据。

主要代码在 `src/main/java/com/couponseckill`，建表脚本和 Lua 位于 `src/main/resources`，测试位于 `src/test`。
