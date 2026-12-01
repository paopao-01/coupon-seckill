# 阶段 1 · 纯 MySQL 抢券基线

测试于 2026-12-01（Asia/Shanghai）在本机完成。被测版本以 MySQL 同步写入领取记录和库存。多事务可以读取相同旧库存，再分别将旧值减一写回，造成更新丢失。本次实验使用专用数据库，结束后已删除该数据库并撤销临时授权。

## 测试环境

| 项目 | 配置 |
| --- | --- |
| 宿主机 | Windows 11，Intel Core i7-1255U，10 核 / 12 逻辑处理器，可用物理内存约 15.65 GiB |
| 容器环境 | Docker Desktop 的 Linux 引擎，分配 12 个逻辑处理器及约 7.58 GiB 内存 |
| 应用与数据库 | JDK 17.0.0.1、Spring Boot 3.5.16、MySQL 8.0.46（镜像 `mysql:8.0`） |
| 压测工具 | Apache JMeter 5.6.3，CLI 模式，JDK 17，同机施压，JMeter 堆 256 MiB 至 1 GiB，线程栈 512 KiB |
| 负载 | 每档使用新活动和 100 张初始库存，每线程用不同用户 ID 发送一次 POST，升压时间 0 秒，连接超时 5 秒，响应超时 30 秒，禁用 HTTP 重试 |

## 实测结果

| 线程数 | 采样数 | 采样峰值活跃线程 | QPS | 平均耗时 ms | P99 ms | 失败率 | HTTP 200 | 售罄 HTTP 409 | 技术失败 | MySQL 余量 | 实际发出 | 超卖 | 重复领取 |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 500 | 500 | 390 | 39.99 | 5238.60 | 10834 | 18.80% | 406 | 0 | 94 | 59 | 406 | 306 | 0 |
| 1000 | 1000 | 967 | 37.82 | 13367.49 | 24086 | 0.00% | 1000 | 0 | 0 | 0 | 1000 | 900 | 0 |
| 2000 | 2000 | 1902 | 74.22 | 17718.95 | 22474 | 50.00% | 1000 | 971 | 29 | 0 | 1000 | 900 | 0 |

- QPS 包含全部样本，用采样数除以首个请求开始到最后一个请求结束的时长，三档分别为 12.504、26.441 和 26.947 秒。P99 取排序后第 `ceil(0.99 × N)` 个耗时。
- 失败率包含售罄和技术失败。技术失败均为 JMeter 的 `HttpHostConnectException`，三档占比分别为 18.80%、0.00% 和 1.45%。2000 线程档整体 QPS 升高，同时包含 971 次售罄拒绝，成功发券吞吐约为 37.11 张/秒。
- 实际发出按 MySQL 的领取记录数核对，三档都与 HTTP 200 数相等。超卖为 `max(0, 实际发出 - 初始库存)`。采样活跃线程数来自 JMeter CSV 的 `grpThreads` 列。
- 同一用户的 24 个并发请求产生 1 个 HTTP 200 和 23 个 `ALREADY_CLAIMED`。响应中的请求 ID 一致，MySQL 只有一条领取记录，库存由 10 减到 9。强制领取记录插入失败时，库存仍为 7，版本仍为 0，领取记录数为 0。
- 构建使用 JDK 17，Maven 执行 21 个自动化测试，0 失败、0 错误、0 跳过。原始 JMeter CSV 及汇总保存在本机 `target/phase1-00497ab0b4cc/`。

## 复跑方法

先在本机 MySQL 中创建独立的 `phase1benchmark` 数据库，并授权本地开发账号访问。项目根目录的 `.env` 提供 MySQL 连接配置和管理令牌。在使用 JDK 17 的 PowerShell 中打包并启动应用。

```powershell
mvn package
$env:MYSQL_DATABASE = 'phase1benchmark'
java -jar target/coupon-seckill-0.0.1-SNAPSHOT.jar --server.port=18081 --management.health.redis.enabled=false --management.health.rabbit.enabled=false
```

在另一个 PowerShell 窗口按档创建一个已开始的新活动。将 `$threads` 分别设为 500、1000、2000。首次运行时输入本机的管理令牌。

```powershell
$token = Read-Host 'COUPON_ADMIN_TOKEN' -MaskInput
$threads = 500
$now = [DateTimeOffset]::UtcNow
$format = "yyyy-MM-dd'T'HH:mm:ss.fff'Z'"
$request = @{
    name = "phase1 jmeter $threads"
    totalStock = 100
    startTime = $now.AddHours(-1).ToString($format)
    endTime = $now.AddHours(2).ToString($format)
} | ConvertTo-Json -Compress
$activity = Invoke-RestMethod http://127.0.0.1:18081/api/activities -Method Post -Headers @{ 'X-Admin-Token' = $token } -ContentType 'application/json' -Body $request
$activityId = $activity.data.activityId

$jmeter = 'D:/develop/apache-jmeter-5.6.3/bin/jmeter.bat'
$env:JVM_ARGS = '-Xss512k'
$env:HEAP = '-Xms256m -Xmx1024m -XX:MaxMetaspaceSize=256m'
$run = "target/phase1-$threads-$(Get-Date -Format yyyyMMdd-HHmmss)"
& $jmeter -n -t benchmarks/jmeter/coupon-grab.jmx -l "$run.jtl" -j "$run.log" -Jport=18081 "-Jthreads=$threads" "-JactivityId=$activityId" -JrampSeconds=0 -Jhttpclient4.retrycount=0 -Jsampleresult.timestamp.start=true -Jjmeter.save.saveservice.output_format=csv -Jjmeter.save.saveservice.print_field_names=true -Jjmeter.save.saveservice.timestamp_format=ms
```

令 `$jmeter` 指向本机的 JMeter 5.6.3 启动脚本。JMeter 使用 JDK 17，按 [CLI 文档](https://jmeter.apache.org/usermanual/get-started.html)执行 [压测计划](jmeter/coupon-grab.jmx)。

使用以下查询核对实际发出数量、余量和重复领取数。将 `1001` 换成对应活动 ID。

```sql
SELECT a.total_stock,
       s.remain_stock,
       COUNT(u.id) AS issued,
       GREATEST(0, COUNT(u.id) - a.total_stock) AS oversold,
       COUNT(u.id) - COUNT(DISTINCT u.user_id) AS duplicate_claims
FROM coupon_activity a
JOIN coupon_stock s ON s.activity_id = a.id
LEFT JOIN user_coupon u ON u.activity_id = a.id
WHERE a.id = 1001
GROUP BY a.id, a.total_stock, s.remain_stock;
```
