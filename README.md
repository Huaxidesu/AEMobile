> **停止开发声明**
> 本分支是已停止开发的旧 Horizon 实现，仅作历史存档与最低限度参考。
> 代码质量低下，仅供最低限度参考；请勿继续修复、扩展、合并进主分支或用于部署。
> 当前开发与维护请查看本仓库主分支。

# HorizonModServer

Horizon 服务端模组（modid `dsmnhmobile`，包 `com.dsmnh.mobile.modserver`）：把子服接入 Horizon
后端节点平面（协议 1.6.0），并负责向 HorizonBridge 上报 TAB 页眉页脚、队伍表与电压。

本模组只运行在服务端。节点平面与代理桥是两条独立链路：没有签发节点凭证时，TAB 上报照常工作。

## 构建

```bash
JAVA_HOME=<jdk8 安装路径> ./gradlew build
```

产物为 `build/libs/dsmnhmobile-1.7.10-*.jar`。构建同时执行单元测试，测试源码在
`src/test/java/com/dsmnh/mobile/modserver/`。

## 职责

- 节点平面：注册与鉴权、登记表六类下行操作、metrics 与 rankings 上报、chat.relay、在线玩家名上报。
- TAB 上报：读 ServerUtilities 的 TAB 文案与本服玩家队伍，经 HorizonBridge 转给代理，供代理拼装跨服列表。
- 兼容层：反射读取 GTNHLib 官方队伍、ServerUtilities 与聊天模组，任一缺失时只关闭对应功能。

## 配置

配置文件为 `config/dsmnhmobile.cfg`，缺键在启动时按默认值补齐。

| 段 | 键 | 缺省 | 说明 |
|---|---|---|---|
| `node` | `backendHost` | `127.0.0.1` | 后端节点平面地址 |
| `node` | `backendPort` | `44443` | 后端节点平面端口 |
| `node` | `nodeName` | 空 | 注册时自报名称，仅展示用 |
| `node` | `euJoinTemplate` | `/gt global_energy_join {player} {team}` | eu.join 命令模板 |
| `team` | `mode` | `auto` | `auto`/`official` 用 GTNHLib 官方队伍，`su` 用 ServerUtilities |
| `bridge` | `enabled` | `false` | 启用代理桥；关闭时不创建上报线程 |
| `bridge` | `host` | `127.0.0.1` | 代理桥地址 |
| `bridge` | `port` | `44445` | 代理桥端口，与 HorizonBridge 的 `port` 一致 |
| `bridge` | `secret` | `horizon-bridge` | 代理桥共享密钥，与 HorizonBridge 的 `secret` 一致 |
| `tab` | `enabled` | `true` | 上报 TAB 页眉页脚与队伍表 |
| `tab` | `intervalTicks` | `1200` | 周期重发间隔（tick），用于代理重启后恢复文案 |
| `tab` | `voltage` | `true` | 随队伍表上报电压档位 |

`[bridge] enabled` 与 `[tab] enabled` 同时为真才创建上报器；任一为假时启动日志会写明两项的取值。

## 与 HorizonBridge 的配对部署

1. 代理侧 `plugins/HorizonBridge/config.yml` 保持 `port: 44445`、`secret: horizon-bridge`，
   并确认 `tab.enabled: true`、`tab.global-list: true`。
2. 子服 `config/dsmnhmobile.cfg` 写入 `[bridge]` 的 `enabled=true` 与 `host`、`port`、`secret`，
   取值与第 1 步一致；`[tab] enabled` 保持 `true`。
3. 子服不必填写子服名：上报带本服监听端口，代理按 `port` 在 BungeeCord 的 `servers:` 中反查；
   查不到时才退回手填的 `server`，仍为空则落到通配键，对所有子服生效。
4. 接通判据：代理日志出现 `tab_source: port <端口> -> backend '<子服名>'`，以及
   `[tab_teams] '<子服名>' 收到 N 条`（需要代理开启 `tab.debug`）。

## 上报语义

- `tab_source`：上报页眉页脚，取自 `serverutilities/serverutilities.cfg` 的
  `tab.headerText` 与 `tab.footerText`。未安装 ServerUtilities 时只跳过文案，队伍表照常上报。
- `tab_teams`：上报 `玩家名 → 组名 + 制表符 + 颜色码 + 制表符 + 电压`。颜色码是单个字符，
  代理拼成 `§色` 使用；没有队伍但有电压的玩家同样上报，两者都没有的玩家不出现在表里。
- 队伍来源：`[team] mode` 为 `auto`/`official` 且 GTNHLib 可用时取官方队伍名，颜色用缺省青色；
  其余情况取聊天模组解析出的 ServerUtilities 队伍名与队伍颜色。
- 去重与重发：内容指纹不变则不发；玩家登录与离线各触发一次；每 `[tab] intervalTicks`
  无条件重发一次，使代理重启后能在该间隔内恢复文案。
- 线程：采集在主线程（经主线程队列投递），发送在 `dsmnhmobile-tab` 后台线程，
  主线程不等待 socket。

## 诊断

- `/dsmnhmobile status` 查看节点连接状态与在线玩家名上报情况。
- 上报成功各记一条 INFO：`已把 ServerUtilities 的 TAB 文案上报给代理`、
  `已把 TAB 队伍表上报给代理（N 名玩家）`。
- 代理桥不可达、密钥不符或代理未实现对应 op 时只记一条 WARN，之后保持静默。

## 已知限制

- GTNHLib 官方队伍没有颜色配置，TAB 中统一按青色显示。
- 电压档位来自聊天模组；该模组未提供电压查询时电压段为空。
- 代理侧未实现 `tab_source`/`tab_teams` 时，上报失败只记一条日志，TAB 维持代理侧配置的文案。
