# 阶段 6 故障演练与监控

2026-12-02（Asia/Shanghai）在 Windows 11 本机验证。应用使用 JDK 17，独立 Compose 项目运行 MySQL 8.0.46、Redis 7.2.17、RabbitMQ 4.2.9、Prometheus 3.13.5 和 Grafana 13.2.1。应用、压测客户端和中间件同机运行。执行 `mvn package`，38 项自动化测试通过。

Redis 演练按每秒约 6 个请求发送，使用独立用户 ID 和 512 张初始库存。消费者与 RabbitMQ 演练分别使用新活动。演练应用将投递确认超时设为 500 ms、补发间隔设为 1200 ms、投递窗口设为 60 秒，最多尝试 30 次，为停启 Broker 和 JVM 留出时间。

## 监控

Prometheus 每 5 秒采集 Actuator 和 RabbitMQ。Grafana 按状态码显示抢券 QPS，用 HTTP 直方图计算 P95/P99，按队列显示待投递与未确认数。抓取状态和队列面板保留中断信息，应用与 Broker 的恢复可以分别观察。[Spring Boot Actuator 指标](https://docs.spring.io/spring-boot/3.5/reference/actuator/metrics.html) · [RabbitMQ Prometheus 指标](https://www.rabbitmq.com/docs/prometheus)

`promtool check config` 通过。用实际的 `start-dev.ps1 -Monitoring` 启动时，应用和 RabbitMQ 两个目标均为 `UP`。独立启动默认 JAR 时健康检查为 200，采集端点为 404。Chromium 中四个面板均渲染真实数据，查询均返回 HTTP 200。匿名 Grafana 访问个人收藏接口时返回 401，查看面板仍可正常进行。

演练期间，按 20 秒窗口计算的 `202` 和 `503` QPS 峰值分别为 5.47 和 5.67，服务端 P99 峰值约 1203 ms。主队列观测到 40 条待投递和 1 条未确认的峰值。下图使用同一轮演练的固定时间范围。

![Grafana 阶段 6 实测监控](evidence/phase6-dashboard.png)

## 故障演练

| 场景 | 表现与影响 | 恢复与核对 |
| --- | --- | --- |
| 停止 Redis | 持续发送抢券请求，停机前后合计 216 次。117 次返回 `202`，99 次返回 `503 SERVICE_UNAVAILABLE`。客户端 `503` 平均耗时 1020.18 ms，与演练设置的 1 秒 Redis 命令超时接近。 | 启动 Redis 后恢复受理，117 个受理请求全部落库。MySQL 和 Redis 剩余均为 395，待确认 0。 |
| 暂停抢券消费者 | 保持应用运行，提交 40 个不同用户请求，全部返回 `202`。主队列待投递升到 40。对账时 MySQL 剩余 48、Redis 剩余 8、有效预扣 40，结果为 `CONSISTENT`。 | 恢复消费者后，主队列待投递和待确认集合归零。MySQL 成功领取 40 条，MySQL 和 Redis 剩余均为 8。 |
| 重复投递 | 重投同一已成功请求 12 次，使用完全相同的消息 ID 与正文。队列采集到 12 条待投递。 | 恢复消费后积压清零，原请求保持 `APPLIED`，该活动仍有 40 条领取记录，库存版本仍为 40，MySQL 和 Redis 剩余均为 8。 |
| RabbitMQ 暂时不可用 | 停止 Broker 后，Prometheus 的 RabbitMQ 采集降为 0。3 个新请求返回 `202`，结果均为 `PENDING`。MySQL 剩余 4、Redis 剩余 1、有效预扣 3。 | 约 18.8 秒后观察到 Broker 抓取恢复。补发沿用原请求 ID，3 条请求均成功。两端剩余均为 1，待确认和主队列待投递均为 0。 |
| 预扣后应用退出 | 用调试器在发布方法入口暂停应用。Redis 已有 1 条待确认且尚未发起投递，MySQL 没有领取记录。终止该 JVM，应用抓取降为 0。 | 重启后约 15.6 秒的抓取中断结束。从 Redis 按原请求 ID 补发并落库 1 条，两端剩余和待确认均为 0。 |

四个独立活动最终通过管理对账，共 161 条成功领取，均无超卖、重复领取或未收尾预扣。Redis 演练逐条核对了 117 个 HTTP `202` 的用户和请求 ID，全部与 MySQL 领取记录相符。99 个 HTTP `503` 用户均无领取记录。

## 复跑

使用独立 Compose 项目和新建活动，分别记录故障前、故障期间和恢复后的指标。队列暂停演练通过隔离进程中 Spring 的监听容器控制，仅暂停主队列消费者。重复投递前从测试活动的原始预扣取得消息 ID、活动和用户 ID，以及预扣时间。监控启动方式见 [README](../README.md#本地监控)。

原始 Prometheus 查询、应用日志与演练脚本保存在本机 `target/phase6-check/`。Redis 故障场景保留原持久化数据卷。
