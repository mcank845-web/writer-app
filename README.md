# 码字台（writer-app）

一个 Android 写作 App：原生 Java + WebView（编辑器 `writer.html`）。
全原生 Java，minSdk 26 / targetSdk 35。

## 版本线（每个 commit 对应一个版本，按版本号顺序提交）

| 版本 | 包名 | 说明 |
|---|---|---|
| 1.2.0 → 1.3.14 | `io.github.mcank845.writer` | 正式版，完整可构建工程（含 gradle 脚本） |
| 1.4.x（10407 → 10420） | `io.github.mcank845.writer` | 正式版，**源码只有 `app/` 模块**（原包未带 gradle 脚本）；1.4.0–1.4.6（10400–10406）源码未留存 |
| 2.0.2 → 2.0.7 | `io.github.mcank845.writer.dev` | 开发者版，**源码只有 `app/` 模块** |
| 2.0.8 → 2.0.22 | `io.github.mcank845.writer.dev` | 开发者版，完整可构建工程（含 gradle 脚本） |

说明：
- 版本号规则：`x0yz` 的 versionCode → `x.y.z` 的 versionName（如 10314 → 1.3.14、20022 → 2.0.22）；早年 10407–10412 的 versionName 仍是 "1.4.0"，以各自 build.gradle 为准。
- “只有 app 模块”的版本：把该版本的 `app/` 放进一个带 gradle 脚本的同版本工程里即可构建。

## 构建

JDK 17 + Android SDK 35（Gradle 8.9 / AGP 8.7.3）。

```bash
./gradlew :app:assembleRelease
```

## 许可

MIT（见 `LICENSE`）。本仓库代码全部自行编写，未引用第三方代码。
