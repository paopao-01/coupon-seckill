# 阶段 3 RabbitMQ 异步落库验收

验收使用 Windows、JDK 17、MySQL 8.0、Redis 7.2 和 RabbitMQ 4.2.9。应用运行在临时端口，使用独立的 MySQL 库、空闲的 Redis 逻辑库和临时 RabbitMQ virtual host。JDK 17 下执行 Maven `package`，25 项测试通过。

在另一个临时端口运行 README 的 PowerShell 启动命令，复用现有 Compose 服务。应用以 JDK 17 启动，`/actuator/health` 显示 MySQL、Redis 和 RabbitMQ 均为 `UP`。在没有 `.env` 的临时目录运行时，脚本生成与模板一致的 `.env` 并提示补全配置。

| 场景 | 验证结果 |
| --- | --- |
| 消费者暂停 | 单次请求 67 ms 返回 `202 PENDING`，轮询仍返回 `PENDING`。同用户再次提交返回原请求 ID。主队列收到一条持久化消息，MySQL 剩余 1、领取记录 0，Redis 可抢库存 0。 |
| 消息契约 | AMQP `messageId` 与正文 `requestId` 一致，活动和用户 ID 为字符串，`reservedAtMs` 与 Redis 预扣时间一致。 |
| 提交后断开，再重复投递 | 测试程序从 RabbitMQ 手动取消息，调用实际的 Spring 持久化事务，提交后关闭 Channel。Broker 标记原消息为重投。另投一次相同消息，再启动正式消费者。结果为 `SUCCESS`，MySQL 有 1 条领取记录，库存从 1 减到 0，版本只增加 1，Redis 待确认项归零。 |
| 数据库明确取消 | 在隔离数据中将 MySQL 剩余库存设为 0，保留 Redis 可抢库存。消费事务写入 `CANCELLED / DB_STOCK_EXHAUSTED`，轮询返回 `FAILED`，Lua 恢复预扣占用。 |
| 事务异常和消息格式错误 | 用临时触发器制造领取写入异常。MySQL 库存、版本和领取记录保持原值，Redis 请求仍为 `PENDING`。该消息与另外两条格式无效消息均进入死信队列，主队列待投递数和未 ACK 数均为 0。 |

67 ms 是暂停消费者情形下的一次本机测量。投递确认、补发和自动处理死信按阶段 5 验收。
