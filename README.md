# Coupon Seckill

基于 Spring Boot 的限量优惠券抢券项目。Redis Lua 原子预扣，RabbitMQ 排队，MySQL 事务确认领取结果。事务同时写入库存、领取记录和请求决议，重复投递同一请求只会扣一次库存。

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

启动后打开 `/index.html`。准备一场处于活动窗口且 `ready=true` 的活动，在页面选择活动、填入演示用户 ID，点击「立即抢券」。页面会自动查询受理请求的结果，也可以用「查询结果」手动查看。

默认限流为每个应用实例 200 QPS，每个用户跨活动每秒最多提交 5 次。启动前可通过 PowerShell 环境变量 `COUPON_RATE_QPS`、`COUPON_RATE_USER_MAX_REQUESTS` 和 `COUPON_RATE_USER_WINDOW_MS` 调整。两层超限均返回 `429 RATE_LIMITED`，响应消息区分接口限流与单用户限频。

1. 向 `POST /api/activities` 提交 `name`、`totalStock`、`startTime` 和 `endTime`，通过 `X-Admin-Token` 传入 `.env` 中的管理令牌。时间使用带时区的 ISO 8601 字符串。成功返回 `201`，记录 `data.activityId` 并确认 `data.ready=true`。
2. 在活动窗口内调用 `POST /api/coupons/grab`，例如提交 `{"activityId":"1001","userId":"2001"}`。受理后返回 `202`、`PENDING` 和 `requestId`。
3. 使用相同活动与用户调用 `GET /api/coupons/result?activityId=1001&userId=2001`，轮询至 `SUCCESS` 或 `FAILED`。成功后再次抢券会返回 `409 ALREADY_CLAIMED`。

抢券受理后异步跟踪 RabbitMQ 投递确认。发送失败立即重试一次，随后由定时任务按原请求 ID 有限补发。消费者提交 MySQL 终态后用 Lua 收尾，再确认消息。消费重试用尽后转入死信队列，由死信消费者核对并完成取消。无法确认身份的消息保存在 `coupon.grab.quarantine`。

## 对账与修复

向 `POST /api/admin/reconcile` 提交 `{"activityId":"1001"}`，并用 `X-Admin-Token` 传入管理令牌。响应包含 MySQL 剩余库存、Redis 可抢库存、成功领取数和尚未落库的有效预扣数。检查口径为 MySQL 剩余库存等于 Redis 可抢库存加有效预扣数。

在本地单实例的维护窗口内，可提交 `{"activityId":"1001","repair":true}`。接口先收尾已有终态。需要重建时会关闭该活动的抢券入口，短暂暂停本实例的抢券和死信消费者，确认队列、投递与待确认项已收敛后，以 MySQL 为准重建并复核。若检查无法通过，返回 `DEFERRED`。若活动已经关闸，依赖恢复且队列排空后可再次调用修复。

| 配置项（前缀 `coupon.reliability.`） | 默认值 |
| --- | ---: |
| `confirm-timeout-ms` | 3000 |
| `resend-interval-ms` | 10000 |
| `publish-window-ms` | 120000 |
| `publish-attempts`（含首次） | 6 |
| `consume-attempts`（含首次） | 3 |
| `retry-delay-ms` | 250 |
| `recovery-delay-ms` | 1000 |
| `reconcile-delay-ms` | 60000 |
| `batch-size` | 100 |

## 测试与验收

```powershell
mvn test
```

Mockito 和 MockMvc 测试可以独立运行。历史并发数据见[阶段 1 MySQL 基线](benchmarks/phase1-load-test.md)和[阶段 2 Redis 对比](benchmarks/phase2-load-test.md)，异步链路见[阶段 3 消息验收](benchmarks/phase3-mq-verification.md)，限流与页面验证见[阶段 4 验收](benchmarks/phase4-rate-limit.md)，故障恢复见[阶段 5 验收](benchmarks/phase5-reliability.md)，监控实测见[阶段 6 演练](benchmarks/phase6-observability.md)。
