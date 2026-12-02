# Coupon Seckill

基于 Spring Boot 的限量优惠券抢券项目。演示环境以请求中的用户 ID 模拟身份，同一用户在每个活动限领一张。

## 本地运行

准备 JDK 17、Maven 和正在运行的 Docker Desktop。从项目根目录运行下面的命令，它会启动并等待 MySQL、Redis、RabbitMQ 就绪，然后启动应用。

```powershell
powershell -NoProfile -File .\scripts\start-dev.ps1
```

首次运行会根据 [`.env.example`](.env.example) 生成 `.env`。填写 `MYSQL_PASSWORD`、`MYSQL_ROOT_PASSWORD`、`RABBITMQ_PASSWORD` 和 `COUPON_ADMIN_TOKEN`，然后再次运行。已有容器时沿用原密码。若 Maven 默认使用其他 JDK，在 `.env` 中配置 `APP_JAVA_HOME`，例如 `D:/develop/jdk-17`。已有配置时直接运行这条命令。

默认应用地址为 `http://127.0.0.1:8080`，可用 `.env` 的 `APP_PORT` 修改。查看健康状态时访问 `/actuator/health`。按 `Ctrl+C` 停止应用。如需关闭中间件，运行 `docker compose stop`，数据卷会保留。

| 中间件 | 版本 | 默认本机端口 |
| --- | --- | --- |
| MySQL | 8.0 | `13306` |
| Redis | 7.2 | `16379` |
| RabbitMQ | 4.2.9 | AMQP `15673`，管理界面 `15674` |

## 本地监控

在 Docker Desktop 环境中，加上 `-Monitoring` 可同时启动 Prometheus 和 Grafana。监控配置使用 Compose 的内联配置，要求 Docker Compose 2.23.1 或更新版本。[Docker Compose 配置参考](https://docs.docker.com/reference/compose-file/configs/)

```powershell
powershell -NoProfile -File .\scripts\start-dev.ps1 -Monitoring
```

监控模式在 `/actuator/prometheus` 暴露应用指标。Prometheus 在本机 `19090` 端口提供查询，Grafana 在 `13000` 端口以本机只读模式自动加载「优惠券抢领监控」面板。它展示抢券 QPS、P95/P99、各队列待投递与未确认数，以及采集状态。需要改端口时在 `.env` 设置 `PROMETHEUS_PORT` 和 `GRAFANA_PORT`。Prometheus 使用同一份 `APP_PORT` 配置定位宿主机应用。

结束时用 `Ctrl+C` 停止应用，运行 `docker compose -f compose.yaml -f compose.monitoring.yaml stop` 停止容器。监控数据保留在 Compose 数据卷。

## 验证抢券

应用启动后，在另一个 PowerShell 窗口执行下方命令。输入 `.env` 中的 `COUPON_ADMIN_TOKEN`，命令会创建一场现在可抢、库存为 1 的活动。若修改了 `APP_PORT`，请同步替换命令和页面地址中的 `8080`。

```powershell
$base = 'http://127.0.0.1:8080'
(Invoke-RestMethod "$base/actuator/health").status
$secureToken = Read-Host 'COUPON_ADMIN_TOKEN' -AsSecureString
$admin = @{ 'X-Admin-Token' = [System.Net.NetworkCredential]::new('', $secureToken).Password }
$now = [DateTimeOffset]::UtcNow
$activityJson = @{
    name = "Demo coupon $(Get-Date -Format 'HHmmss')"
    totalStock = 1
    startTime = $now.AddMinutes(-1).ToString("yyyy-MM-dd'T'HH:mm:ss.fff'Z'")
    endTime = $now.AddHours(1).ToString("yyyy-MM-dd'T'HH:mm:ss.fff'Z'")
} | ConvertTo-Json -Compress
$activity = (Invoke-RestMethod "$base/api/activities" -Method Post -Headers $admin -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($activityJson))).data
$activity | ConvertTo-Json
```

1. 确认健康检查为 `UP`、活动为 `ACTIVE` 且 `ready=true`。打开 [抢券页面](http://127.0.0.1:8080/index.html)，选中终端返回的 `Demo coupon` 活动，输入用户 ID `2001`，点击「立即抢券」。
2. 页面显示排队并轮询至「领取成功」。同一用户再次抢券应提示已领取。切换为用户 `2002` 再抢，应提示售罄。
3. 回到原 PowerShell 窗口，查询用户 `2001` 的结果并执行只读对账。预期领取状态为 `SUCCESS`，对账为 `CONSISTENT`，`claimed=1`，`dbRemaining`、`redisRemaining` 和 `pending` 均为 0。

```powershell
$id = $activity.activityId
(Invoke-RestMethod "$base/api/coupons/result?activityId=$id&userId=2001").data | ConvertTo-Json
$reconcileJson = @{ activityId = $id } | ConvertTo-Json -Compress
(Invoke-RestMethod "$base/api/admin/reconcile" -Method Post -Headers $admin -ContentType 'application/json' -Body $reconcileJson).data | ConvertTo-Json
```

| 接口 | 说明 |
| --- | --- |
| `POST /api/activities` | 管理员创建活动并预热库存 |
| `GET /api/activities` | 查询未结束活动，页面从此接口加载列表 |
| `POST /api/coupons/grab` | 提交字符串字段 `activityId` 和 `userId`。受理返回 HTTP 202 |
| `GET /api/coupons/result` | 按活动和用户查询 `PENDING`、`SUCCESS` 或 `FAILED` |
| `POST /api/admin/reconcile` | 管理员检查或修复库存 |

限流默认每实例 200 QPS、每用户跨活动每秒 5 次。启动前可通过 PowerShell 环境变量 `COUPON_RATE_QPS`、`COUPON_RATE_USER_MAX_REQUESTS` 和 `COUPON_RATE_USER_WINDOW_MS` 调整，两层超限均返回 `429 RATE_LIMITED`。

## 对账与修复

向 `POST /api/admin/reconcile` 提交 `{"activityId":"1001"}`，并用 `X-Admin-Token` 传入管理令牌。响应包含 MySQL 剩余库存、Redis 可抢库存、成功领取数和尚未落库的有效预扣数。检查口径为 MySQL 剩余库存等于 Redis 可抢库存加有效预扣数。

在本地单实例维护窗口，可提交 `{"activityId":"1001","repair":true}` 执行修复。若返回 `DEFERRED`，可在依赖恢复且队列排空后再次调用。

## 测试与验收

```powershell
mvn test
```

Mockito 和 MockMvc 测试可独立运行。
