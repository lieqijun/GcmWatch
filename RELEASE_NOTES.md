## v1.8：包名/签名变更 + 性能清理 + 两个开关

功能没变，主要是把「每 8 秒一次的 root 开销」压下去，并换成正式签名发布。

### ⚠️ 装之前先看：包名和签名都换了

| | 旧 | 新 |
|---|---|---|
| 包名 | `com.gcmwatch` | `com.lieqijun.gcmwatch` |
| 签名 | debug key | `app.p12`（`CN=app`） |

包名变了，系统会把它当成**另一个应用**，不会覆盖安装，两个可以同时存在。
所以先把旧的卸掉，别留着一个还在弹通知的僵尸：

```bash
adb uninstall com.gcmwatch
```

（v1.7 是 debug 签名，就算包名没变也装不上去，同样得先卸载。）

卸载会清掉勾选的应用和基线，装完重新点一次「读取应用列表」→「开始监听」即可。

### 界面新增两个开关

- **开机自动启动**（默认开）：关掉后重启手机不再自动拉起监听。
  只拦真正的开机广播，应用被覆盖安装时仍然会把服务接回来。
- **显示后台监听通知**（默认开）：关掉后不再常驻通知栏，状态只在界面里显示。
  代价是服务失去前台优先级、更容易被系统清掉，界面里也写明了这一点。
  实现上是先按系统要求进一次前台再立刻退出，否则 `startForegroundService`
  会在 5 秒后抛异常。

两个开关都立即生效，不用重启应用。

### 常驻 root shell（最实质的一处）

以前每轮轮询都要 fork 一次 `su`，Magisk 的授权握手 + exec 才是主要成本；
一次轮询最多要 fork 四次（stat + 主库 + -wal + -shm），一天上万次。

现在开一个常驻的 root shell，命令写进它的 stdin，用哨兵行取回退出码和内容，
单条命令的成本从「创建进程」降到「写一次管道」。会话一旦异常（授权被收回、
shell 意外退出、命令超时）立刻作废，本进程后续全部退回 v1.7 的一次性 su ——
优化不会变成新故障源。

顺带修了一个一直没生效的超时：旧代码在调用线程里 drain stdout，
进程一卡住就永远阻塞，后面的 `waitFor(40s)` 根本没机会执行。

### 其他

- **快照一次抓全**：主库 / `-wal` / `-shm` 合成一条命令取回，错位窗口小得多，
  并且加了 SQLite 文件头校验 —— 抓到半截文件会明确报错重试，而不是抛个看不懂的异常
- **只读优先**：副本先用 `OPEN_READONLY` 打开，失败（缺 `-shm` 的 WAL 库）才退到读写
- **轮询串行化**：单线程定时器替代「每次 poll 新开线程 + Handler 回调」，
  「立即检查」不会再和定时轮询抢 su、抢快照
- **通知带增量**：`微信 有新消息 · 新增 3 条推送`；前台通知 30 秒节流，不再每 8 秒重发
- **补 `QUERY_ALL_PACKAGES`**：之前对没在 `<queries>` 里声明的应用拿不到名字和启动 Intent，
  通知只能显示包名、点了也打不开
- **Android 14 前台服务兜底**：从 `BOOT_COMPLETED` 拉 `dataSync` 类型会被拒，
  额外声明 `specialUse`，启动失败自动切换
- `WakeReceiver` 改为不导出，避免任意应用发广播把监听服务拉起来
- **「请求忽略电池优化」按钮**：调系统的 `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`
  弹窗，被 ROM 拦掉时退回电池优化列表；进白名单后按钮直接消失（和「申请通知权限」一致）。
  MIUI 上这和「省电策略 → 无限制」是两套开关，都要开
- 界面：root 检测和读取列表共用一条工作线程；列表显示最近收报时间、
  字节数换成 KB/MB；回到界面时先用上次的列表渲染，不必重新 su

### 去掉 LSPosed

整块移除，不再是个 Xposed 模块：

- 删 `xposed/XposedEntry.java`（system_server 保活 hook）
- 删 `META-INF/xposed/`（`module.prop` / `scope.list` / `java_init.list`）
- 删 `compileOnly io.github.libxposed:api` 依赖和对应的 ProGuard 规则

所以装完不会出现在 LSPosed 的模块列表里，**也不需要装 LSPosed**。保活只剩两条路：
前台服务 + `JobScheduler` 每 15 分钟兜底，以及 MIUI 的「省电策略 → 无限制 / 自启动」。
代价是被系统强杀后要等下一次 Job 才会被拉回来，不像 hook 那样立刻重启。

### 签名与发布

- `app/build.gradle` 从环境变量读签名参数，仓库里没有任何密钥
- CI 用 `KEYSTORE_TOKEN` 拉私有仓库 `lieqijun/keystore` 里的 `app.p12`，
  用 `keytool` 自动探测别名，`KEYSTORE_PASSWORD` 作为库密码（密钥密码默认同库密码）
- 构建后 `apksigner verify` 校验，签名不对直接失败
- push `main` 出 artifact；打 `v*` tag 自动建 Release 并附上 APK

## 原理

microG 的 `McsService.handleAppMessage()` 第一行就是 `database.noteAppMessage(...)`，消息一到就记账，跟目标应用有没有被唤醒无关。本 app 用 root 轮询 `gcmstatus` 的 `apps` 表，`total_message_count` 涨了就弹通知。目标应用可以完全冻结、零进程。

拿不到消息内容（`app_data` 是密文），只能提示「有新消息」。
