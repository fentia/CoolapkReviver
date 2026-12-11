# CoolapkReviver

让旧版酷安通过服务端版本校验，修复酷安评论区接口异常。

## 重要警告

**请勿在酷安发表任何关于恢复旧版评论区的直接教程、间接暗示、技术原理（HTTP 改写）等内容，否则你会收到：**

![img](fkcoolapk.png)

## 概述

### 解决什么问题

酷安服务端对 v6 接口做了版本白名单。客户端版本过低时，请求统一返回 403，App 弹出「评论接口异常，请尝试升级到新版酷安」，评论区、私信直接不可用。

本模块的作用是让旧版客户端在请求时自称新版，通过服务端的版本校验，从而继续使用原有功能，不需要升级、不需要换包。

### 工作原理

旧版酷安的所有版本标识由 `com.coolapk.market.AppConfig` 生成，再由 `HttpClientFactory$CoolMarketHeaderInterceptor` 逐对写入 OkHttp 请求：

```java
List<String> headers = appConfig.createHeaders();
for (int i = 0; i < headers.size(); i += 2) {
    builder.header(headers.get(i), headers.get(i + 1));
}
```

服务端靠这些头判断客户端版本。模块 hook `okhttp3.Request$Builder#header` 与 `#addHeader`，在写入前替换版本相关的头，让服务端看到一个符合白名单的版本号。

因为 hook 的是 OkHttp 而不是酷安的混淆类，客户端小版本升级一般不需要改模块。

## 快速开始

### 环境要求

| 依赖 | 版本 |
| --- | --- |
| JDK | 17 |
| Android SDK Platform | 35 |
| Build-Tools | 35.0.0 |

### 安装步骤

| 步骤 | 操作 |
| --- | --- |
| 1 | 从 Release 下载 `CoolapkReviver-1.0.apk` 并安装 |
| 2 | LSPosed 管理器 → 模块 → 启用 CoolapkReviver |
| 3 | 作用域勾选酷安（`com.coolapk.market`） |
| 4 | 强行停止酷安后重新打开 |

> 已在酷安 13.0.1（未加固版）上实测通过；其余版本请自行验证后使用。

## 配置说明

### 请求头改写规则

| Header | 原值（旧版客户端） | 改写为（当前生效值） |
| --- | --- | --- |
| `X-App-Version` | `13.0.1` | 版本标识，默认 `16.7.5`，在线更新后取在线值 |
| `X-App-Code` | `2301171` | 版本标识，默认 `2612081`，在线更新后取在线值 |
| `X-Api-Version` | `13` | 版本标识首段，默认 `16` |
| `X-App-Supported` | `2301171` | `2310232`（静态基线） |
| `User-Agent` | `+CoolMarket/13.0.1-2301171-...` | `+CoolMarket/<名>-<码>...`，随版本标识同步 |

未命中以上名称的请求原样放行。

### 版本号获取与更新

版本标识按三级提供：

| 优先级 | 来源 | 说明 |
| --- | --- | --- |
| 1 | 模块内置兜底 | 内置的官方较新版本，首次启动直接使用，不等待网络请求 |
| 2 | 上次在线结果 | 持久化在模块远程 SharedPreferences，下次启动以此为基础 |
| 3 | 在线抓取 | 后台静默请求 vivo 商店酷安详情接口，解析 `version_name` / `version_code` |

在线抓取接口：`h5-api.appstore.vivo.com.cn/detailInfo?appId=234834`（酷安）。解析结果按以下规则处理：

| 在线值情况 | 行为 | 日志 |
| --- | --- | --- |
| 更高 | 替换当前生效版本并持久化 | `updated` |
| 相同 | 沿用当前 | `unchanged` |
| 更低 | 沿用当前（只升不降） | `online lower` |
| 抓取失败 | 沿用当前 | `fetch failed` |

抓取只发生在主进程、每个进程生命周期一次，走模块自带的后台线程，不阻塞请求流程；唯一代价是首次请求可能短暂使用内置值。

#### 内置兜底常量

正常情况下无需改动。仅当在线抓取长期失效时才需要更新，且保持为最新官方版本：

```java
private static final String DEFAULT_VERSION_NAME = "16.7.5";
private static final String DEFAULT_VERSION_CODE = "2612081";
private static final String DEFAULT_API_VERSION = "16";
```

| 约束 | 说明 |
| --- | --- |
| `API_VERSION` | 取 `VERSION_NAME` 的首段，两者需一起改 |
| `X-App-Supported` | 无在线来源，作为静态基线（`APP_SUPPORTED = "2310232"`）保持不变 |

## 参考

### 日志说明

主进程启动、后台抓取及状态变化会在 LSPosed 日志输出：

| 场景 | 日志示例 | 含义 |
| --- | --- | --- |
| hook 成功 | `I CoolapkReviver: hook ok: 16.7.5 / 2612081 / api 16` | 模块已生效 |
| 在线更新 | `I CoolapkReviver: updated: 16.7.5-2612081 -> 16.8.0-2614001` | 在线获取到更高版本并已持久化 |
| 版本未变 | `I CoolapkReviver: unchanged: 16.7.5-2612081` | 在线值未变化 |
| 商店回退 | `I CoolapkReviver: online lower (...), keep ...` | 在线值更低，沿用当前 |
| 抓取失败 | `E CoolapkReviver: fetch failed: <异常>` | 在线抓取失败，沿用当前值 |
| hook 失败 | `E CoolapkReviver: hook failed: java.lang.ClassNotFoundException: okhttp3.Request$Builder` | 目标类无法加载 |

### 项目目录

| 文件 | 用途 |
| --- | --- |
| `app/src/main/java/io/github/fentia/coolapkreviver/ModuleMain.java` | 模块逻辑 |
| `app/src/main/resources/META-INF/xposed/module.prop` | 模块声明 |
| `app/src/main/resources/META-INF/xposed/java_init.list` | 入口类 |
| `app/src/main/resources/META-INF/xposed/scope.list` | 作用域 |

### 构建

```bash
./gradlew assembleRelease
```

产物在 `app/build/outputs/apk/release/app-release.apk`。

`app/libs/libxposed-api-102.jar` 是 `io.github.libxposed:api:102.0.0` 的 classes.jar，以本地文件方式引入，保证离线可构建。若想改用仓库依赖，把它删掉并改成：

```kotlin
compileOnly("io.github.libxposed:api:102.0.0")
```

## 已知限制

| 限制 | 影响 | 应对 |
| --- | --- | --- |
| 仅处理 OkHttp 出站请求头 | 评论、私信、点赞等 v6 接口走此链路；WebSocket 通道不在覆盖范围 | 无 |
| 依赖目标版本未加固 | 13.0.1 未使用 360 加固是 hook 生效前提；加固后 dex 加密，hook 入口失效 | 改为 hook `AppConfig` 混淆方法，或在壳完成类加载后再 hook |
| `okhttp3` 未混淆 | 若酷安混淆 `okhttp3`（未加固前提下），`Class.forName` 同样失败 | 同上 |
| 客户端代码仍是旧版 | 服务端若在 v6 接口新增字段，旧版解析可能不完整 | 无 |

## 免责声明

仅供学习与研究使用。使用本模块产生的任何后果由使用者自行承担。
