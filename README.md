# Horizon

| 仓库 | 是什么 |
|---|---|
| **[Horizon](https://github.com/Huaxidesu/Horizon)** | 服务端 mod（本仓库）：AE 监控器、TCP 服务、图标导出命令 |
| [HorizonApp](https://github.com/Huaxidesu/HorizonApp) | 手机端 App：AE 监控、物品 / 流体 / 源质终端、公屏聊天 |
| [HorizonIcoOutput](https://github.com/Huaxidesu/HorizonIcoOutput) | 图标库维护包：导出、建库、出包脚本 |
| [HorizonBridge](https://github.com/Huaxidesu/HorizonBridge) | 代理插件（BungeeCord）：App 命令桥、TAB 样式下发、超长聊天守卫 |
| [HorizonChat](https://github.com/Huaxidesu/HorizonChat) | 聊天增强与跨服转发 mod：富文本格式化、跨服转发、成就公告 |

服务端 mod：把 GTNH 服务器里的 AE 网络暴露给手机 App，用自定义 TCP 协议传输。

> 本项目修改自 [koiNoCirculation/AEMobile](https://github.com/koiNoCirculation/AEMobile)。
> 原版通过 HTTP 与浏览器 WebUI 提供监控能力；本分支移除了 Tomcat 与 WebUI，
> 改为自定义 TCP 协议（协议 3.0.0），由手机 App 直接连接。

## 指令与兼容

- `/horizon ...` 是新的主指令入口；`/aemobile ...` 作为长期兼容别名同时注册，已有子命令与参数不变。
- 图标导出 `/horizonicons ...` 为主名，旧 `/aemobileicons ...`（含 `dump` / `dumpicons` / `dumpcolors`）继续可用。
- Forge 内部 mod id 仍为 `aemobile`，既有配置、绑定码与客户端协议保持兼容，升级服务端不要求玩家重学指令。

## 功能

- 查询 AE 网络里的物品、流体、神秘时代源质
- 提交合成计划，查看每台 CPU 的进度与剩余任务
- 导出图标，供 App 的图标库使用
- 客户端后备渲染 ServerUtilities 的现代 TAB（见下）

## 客户端：现代 TAB

3.5.0 起，客户端会以后备方式渲染 ServerUtilities 的现代 TAB：居中面板、页眉页脚、ping 数字。
文案由服务器侧 [HorizonBridge](https://github.com/Huaxidesu/HorizonBridge) 通过 `SU|TabHF` 信道下发，
客户端不需要改任何配置。

工作原理：监听 `RenderGameOverlayEvent.Pre(PLAYER_LIST)`，**只有该事件被其它模组取消**（即 SU 的
mixin 分支被跳过）时，才反射调用 `serverutils.client.tab.ModernTabRenderer.render()`，
绘制完成再把事件重新取消，避免和原版重复绘制。SU 正常接管时本模组不做任何处理。

- 依赖 GTNH 整合包自带的 ServerUtilities；找不到该渲染器时静默跳过。
- 3.5.1 起，服务端还会把本服 `serverutilities.cfg` 的 `tab.headerText` / `tab.footerText`
  通过 `HorizonBridge` 的 `tab_source` 上报给代理 —— 代理无需再复制一份文案，改 SU 配置即可，
  下一次有玩家登录时自动生效。未安装 ServerUtilities 或未启用 `[bridge]` 时该功能静默跳过。
- 3.5.2 起上报会带上本服 `server.properties` 的 `server-port`，代理据此自动识别出这是哪个子服
  （具体映射由代理配置决定）；**`[bridge] server-name` 保持默认空即可**，只有代理连本服的端口和
  `server.properties` 不一致时才需要手动填写。
- 3.7.2 起还会通过 `tab_teams` 上报本服各玩家的队伍组名与队伍颜色，供代理在 TAB 里拼
  `[组名] 玩家名`（组名按队伍色渲染，本服玩家排在前面、跨服玩家灰色）。
  队伍数据读自 HorizonChat 的 `TeamInfo`，没装 HorizonChat 时该项静默跳过。
  内容有变化才发；代理重启会丢缓存，所以另有每 1 分钟的定时重发兜底。
- 已知冲突：`BetterPingDisplay` 会取消该事件并整份重画原版 TAB，和 SU 的 `showPingNumber`
  功能重复，装了它页眉页脚就不显示，建议移除。
- `NecroTempus` 的 PlayerTab 模块也会接管 TAB：它先取消 `PLAYER_LIST` 事件再自行绘制一份，
  而本模组为使 SU 的渲染器正常运行会撤销这次取消，结果两份 TAB 叠在一起。
  **3.6.1 起只要装了 SU，就会在启动时自动把 NecroTempus 的 `PlayerTab` 停用**
  （日志：`检测到 NecroTempus 的 PlayerTab 已开启…`）；也可手动在
  `config/NecroTempusConfig.cfg` 里设 `"PlayerTab"` 的 `B:PlayerTab=false`。

## 使用

1. 服务端安装本 mod
2. 在 ME 控制器旁边放置「AE 监控器」，方块会把网络注册到服务，并在聊天栏输出访问密码
3. 手机端打开 [HorizonApp](https://github.com/Huaxidesu/HorizonApp)，填写服务器地址、端口与密码

合成表：

![](./recipe.png)

## 配置

配置文件 `config/AEMobile.cfg`：

| 配置项 | 说明 |
|---|---|
| `server.port` | TCP 监听端口，默认 `44444`。App 里填的端口必须与之一致 |

端口需要在防火墙或端口映射中放行，App 才能连上。

## 图标

App 的图标库由 [HorizonIcoOutput](https://github.com/Huaxidesu/HorizonIcoOutput) 生成。
客户端进入世界后执行：

```
/horizonicons dump all
```

物品图标、流体颜色与方块图集快照、源质颜色与贴图路径会写入 `dumps/aemobile/`，
再按该仓库的 `AGENTS.md` 建库打包。

也可以只导其中一类：

```
/horizonicons dump items [尺寸]    仅物品图标，默认 128px
/horizonicons dump fluids          仅流体
/horizonicons dump aspects         仅源质
```

## Build

```bash
./gradlew build
```

产物在 `build/libs/`：`*.jar` 为发布包，`*-dev.jar` 为开发调试用。

## Development

发布包对部分依赖做了重定位（shadow jar），直接用 IDE 的 runClient 可能加载到未重定位的依赖而报错。
推荐用打包产物运行：

1. `./gradlew build`
2. 把 `build/libs/horizon-*-dev.jar` 复制到 `run/mods`
3. 由 GradleStart 加载该 dev 包启动客户端或服务端

## Credits

- 原项目：[koiNoCirculation/AEMobile](https://github.com/koiNoCirculation/AEMobile)，最初的 HTTP 与 WebUI 监控实现
- 图标素材版权归各模组作者所有（GregTech、Thaumcraft 及 GTNH 各模组）
