# CraftEnginePackOptimizer

[English](#english)

CraftEngine（CE）资源包优化插件。生成资源包时，把各个自定义命名空间并入 `minecraft`，原命名空间变成路径前缀，客户端不必再为每个命名空间各扫描一遍资源包。例如 `example:item/tool` 变为 `minecraft:example/item/tool`。

- CE 配置、物品、方块、配方的 ID 全部不变，不用改现有的包。
- 发给玩家的物品模型、字体、声音等 ID 由插件自动转译，物品和存档里的数据保持原样。
- 玩家不用装 Mod，接受服务器资源包即可。

## 使用

| | 最低要求 | 实测通过 |
| --- | --- | --- |
| Minecraft 服务端 | 1.20.1 | Paper 1.20.1、1.21.4、26.3 |
| CraftEngine | 26.9 | 26.9.2、26.12.2 |
| PacketEvents | 2.8.0 | 2.15.1 |
| Java | 21 | 21、25 |

社区版和高级版 CE 都能用。PacketEvents 早于 2.9.5 时，进度界面的文字、图标和背景不转译。

1. 安装 CraftEngine、PacketEvents 和本插件，启动服务器。只装插件、不改工作流时，CE 照常生成和发送原来的资源包。
2. 在 CE 的 `config.yml` 里，把工作流中的 `zip` 步骤换成下面这步，其他步骤和托管方式不动：

```yaml
- type: cepackoptimizer:protected_prefix_zip
  path: ./generated/resource_pack.zip
  store-png: false
  # 可选：匹配的资源留在原命名空间，不归并也不转译，路径从 assets/ 开始
  # keep-namespace:
  #   - assets/example/textures/painting/**
```

例如 CE 默认工作流改完后是这样：

```yaml
resource-pack:
  workflows:
    default:
      trigger: reload_pack
      steps:
        - type: generate
        - type: validate
        - type: cepackoptimizer:protected_prefix_zip
          path: "./generated/resource_pack.zip"
          store-png: false
        - type: upload
          pack: default
          path: "./generated/resource_pack.zip"
        - type: send_pack
          pack: default
```

3. 如果开启了 CE 高级版的混淆（`obfuscation.enable: true`），还要改两项。没开混淆的跳过这一步：

```yaml
resource-pack:
  protection:
    obfuscation:
      item-model:
        enable: false
      namespace:
        amount: 0
```

4. 执行 `ce reload all`。看到 `Merged pack namespaces into minecraft` 和 CE 的上传成功提示就完成了，玩家重新接收资源包后生效。上传失败时继续使用上一个包和它的映射。

**换回原来的方式：** 把这一步改回 `zip`，执行 `ce reload all`，插件会自动停用转译，之后可以卸载。

**托管的包 ID 不是 `default`：** 在本插件 `config.yml` 里把 `pack` 改成对应 ID，重启服务器。

**外链等手动上传方式：** 不加 `upload` 和 `send_pack` 步骤。生成后手动上传 ZIP，在 CE 里填写下载地址和这个 ZIP 的 SHA-1，执行 `ce reload`，再运行原来的发包工作流。SHA-1 缺少或对不上时，插件会拒绝发包，避免玩家收到对不上映射的资源包。

### 可选字体合并

需要时，在 `protected_prefix_zip` 之前加入：

```yaml
- type: cepackoptimizer:font_merge
  # 可选：只处理匹配的字体，路径从 assets/ 开始，overlay 内同路径也会匹配；省略时处理全部字体
  fonts:
    - assets/example/font/*.json
```

它只合并兼容的 bitmap 字体 provider，保留字形、度量及优先级；有参数或字码冲突时保留原顺序。不添加此步骤就不会执行。

## 转译范围和注意事项

- 原版 `minecraft` 路径保留；原 `custom` 也会变成路径前缀，资源冲突拒绝覆盖。原来的保护豁免规则需要检查是否覆盖归并后的路径。
- 路径混淆、图集合成、错误 CRC、假目录等仍由 CE 执行，普通解压工具可能因此报错。不要重新压缩成品，插件会拒绝上传被改动过的包。
- 默认流程不删除资源、不做模型去重、overlay 扁平化或八包分发。归并需要读取资源树并改写引用，不是仅改目录名。
- 世界方块外观通过包内引用改写；不逐块转译世界方块。区块包只在可能含资源 ID 时解析其中的方块实体（告示牌、自定义名称、展示物品等），方块和光照数据原样保留。背包中的方块物品仍走物品转译。
- 原本依靠原版 atlas 目录收录的贴图（如 `gui/sprites`、`particle`）迁移后会自动补上对应 atlas 来源；自定义命名空间的 `tooltip_style` 同步转译。
- 数据包注册表同步给客户端的数据也会转译：画、旗帜/盾牌图案、装饰陶罐图案、盔甲纹饰的 `asset_id`，生物变种贴图，唱片、山羊角、生物音效、生物群系与维度音乐、附魔音效等声音，以及聊天类型、对话框等文本中的字体。客户端按固定目录拼接路径的贴图（`painting/`、`entity/banner/`、`entity/shield/`、`entity/decorated_pot/`、`trims/…`）归并到该目录下的 `<原命名空间>/` 子目录。注册表条目本身的 ID 不变。
- 聊天、标题、Tab 列表、计分板（含右侧数字格式）、Boss 栏、队伍、告示牌、死亡界面、进度、Dialog、配方书、交易、物品粒子和定位栏图标都会转译。玩家聊天只转译未签名内容和发送者显示名，已签名正文不变。
- 当前维护一个优化包的全局映射，不支持不同玩家同时使用互不兼容的优化映射。其他命名包的托管入口保留。
- 发布状态默认保存在本插件的 `state/`。不要单独删除映射文件；多服共享同一优化包时，应配置相同的 `namespace-state-directory`，保留整个状态目录，且不要并发生成。`state/objects/` 只保留当前发布、待发布和最近一个旧版本的 ZIP，更早的版本会自动清理。
- 旧版工作流 `slim`、`namespace_candidate`、`namespace_merge`、`namespace_bind`、`namespace_strict` 及托管类型 `cepackoptimizer:shards` 已停用，配置中仍使用时会报错提示改用 `protected_prefix_zip`。
- **从旧版升级：** 换 JAR 后先完整生成并上传一次新包，再开放玩家进入；外链同步更新 URL 和 SHA-1。
- 本插件配置修改后正常重启；普通 `ce reload` 不重新生成资源包。优化效果取决于资源包和客户端，不承诺固定加载时间。

控制台可用 `cepackpreview status` 查看转译计数，`cepackpreview verify-host` 检查托管路由，`cepackpreview verify` 检查已发布物品映射的往返。这些检查不代替实际客户端显示验证。

## 许可证

采用 **Apache License 2.0 + Commons Clause 1.0**，完整条款见仓库 `LICENSE`，JAR 内也附带许可证。

- 使用、修改和分发须同时遵守两部分条款，保留许可与归属信息。
- 不授予 Commons Clause 定义的“Sell”权利，包括价值全部或主要来自本插件功能的收费产品或服务。这不是纯 Apache 2.0 授权。
- 第三方依赖及资源仍遵守各自条款。

## English

CraftEnginePackOptimizer merges every custom namespace of a CraftEngine resource pack into `minecraft` when the pack is generated, so the client no longer scans the pack once per namespace. `example:item/tool` becomes `minecraft:example/item/tool`. Your CraftEngine configuration, item IDs and saved items stay the same: the plugin translates models, fonts, sounds and other resource IDs in packets sent to players. Players need no mod.

Requires Java 21, Minecraft 1.20.1+, CraftEngine 26.9+ and PacketEvents 2.8.0+. Tested on Paper 1.20.1, 1.21.4 and 26.3.

1. Install CraftEngine, PacketEvents and this plugin, then start the server.
2. In CraftEngine's `config.yml`, replace the workflow's `zip` step with:

```yaml
- type: cepackoptimizer:protected_prefix_zip
  path: ./generated/resource_pack.zip
  store-png: false
```

3. Only if you enabled obfuscation in the premium edition: set `obfuscation.item-model.enable: false` and `obfuscation.namespace.amount: 0`.
4. Run `ce reload all`.

To go back, restore the `zip` step and run `ce reload all` again. For hosts without automatic upload, upload the generated ZIP yourself and enter its URL and SHA-1 in CraftEngine.

Licensed under Apache 2.0 with the Commons Clause: free to use, modify and share, but not to sell. See `LICENSE`.
