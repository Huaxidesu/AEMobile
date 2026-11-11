# HorizonModClient

Horizon 客户端模组：SU 侧栏 Horizon 入口、交互界面与 ME 方块客户端显示资源（仅客户端）。

- 状态：侧栏入口（SU 数据驱动按钮与自有 HUD 后备）及 ME 方块显示资源已具备；ME 方块的注册、放置验证、绑定与权限判断由 `HorizonModServer` 负责。
- 构建：`JAVA_HOME=<zulu8> ./gradlew build`（GTNH ExampleMod1.7.10 模板，Forge 10.13.4.1614）。
- 协议：无直接网络连接；与服务端模组（`HorizonModServer`，modid 同为 `dsmnhmobile`）经游戏内事件协作。
