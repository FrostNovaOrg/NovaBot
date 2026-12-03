# 贡献指南

## 开始之前

请在本仓库提交 issue，写清问题与复现步骤。

## 开发环境

需要 JDK 17 与 Maven 3.9 或更高版本。JDK 高于 17 时 `./build.sh` 会停下：本工程只在 Java 17 上验过，高版本上 Lombok 会静默失效，报错会伪装成一串「cannot find symbol: variable log」，指向的位置与真实原因无关。请把 JDK 17 的 `bin` 放在 PATH 最前（只设 `JAVA_HOME` 不算数）。确要在未验版本上试，设置 `NOVABOT_ALLOW_UNTESTED_JDK=1`。

```bash
./build.sh
```

`build-tools/nova-plugin-processor` 需要先单独安装，`build.sh` 已处理。若要单独构建某个模块：

```bash
mvn -Pinstall -f plugins/nova-bilibili/pom.xml test
```

注意 `-Pinstall`：`nova-core` 的默认 profile 会做 Spring Boot 重打包，产出的 jar 无法作为依赖使用。

## 代码风格

跟随现有代码：

- 注释与日志使用中文，公开方法写 Javadoc 并标注 `@param` 与 `@return`
- 使用 Lombok 的 `@Getter` / `@Setter` / `@Slf4j`，不手写样板代码
- 解析外部数据（哔哩哔哩接口响应、直播间消息）时**一律做空值防护**。
  这些结构随版本频繁变动，一次拆箱空指针就会中断整个直播间的消息处理
- 注释说明「为什么」而不是「做了什么」。代码本身已经说明做了什么

## 测试

新增逻辑请附带测试，尤其是：

- 安全相关代码（鉴权、限流、凭据处理）
- 协议解析（数据包编解码、消息解析）
- 边界与异常路径（字段缺失、长度非法、解压失败）

不要编写依赖真实网络请求的测试。需要接口返回值时用固定的 JSON 样本。

```bash
mvn -Pinstall test
```

**改配置类时可能被 `nova-console` 的 `ConfigurationConsistencyTest` 拦下。**
单独运行它之前，先用 `mvn -B -Pinstall -DskipTests install` 打包各模块。
它会检查配置项是否生效、模板是否还有已删除的配置项，以及中文说明是否齐全。
它红了先看是不是真的漏了什么，而不是先想怎么让它变绿——这个测试已经拦下过两次真实的回归。
详见[架构说明](docs/architecture.md#三条不变量)。

## 更新日志

有使用者可见的改动时，在 `changelog.d/<类>/<短名>.md` 放一两句说明，不加开头的 `- `。
短名用英文小写字母、数字和连字符，各段以单个连字符分隔。
类为 `added`、`changed`、`fixed`、`security`；具体用法见[碎片说明](changelog.d/README.md)。
发版前运行 `tools/release/set-version.sh VER`，统一版本号并合并碎片，再将改动提交、合进主线。

## 提交

- 提交信息使用中文，说明改动的意图
- 一个提交只做一件事
- 涉及安全的改动请在 PR 中明确说明影响面

## 许可证

提交即表示同意你的贡献以 AGPL-3.0 发布。
