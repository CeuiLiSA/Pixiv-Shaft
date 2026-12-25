# 借号会话库接入说明（`pixiv-premium-session`）

借号会话内核已抽离并开源发布为独立纯 JVM Kotlin 库 **[`SoxiaLiSA/pixiv-premium-session`](https://github.com/SoxiaLiSA/pixiv-premium-session)**（MIT 协议，JitPack 分发），在 `:app` 中通过 `implementation libs.pixivPremiumSession`（`com.github.SoxiaLiSA:pixiv-premium-session`）引入，与 `pixiv-login` 保持一致的依赖管理方式。

完整 API 与独立接入文档见上游仓库的 [`README.md`](https://github.com/SoxiaLiSA/pixiv-premium-session/blob/main/README.md)。

## 1. 核心职责划分

- **上游库 `com.github.SoxiaLiSA:pixiv-premium-session`**（包名 `ceui.pixiv.nana7mi.session`）：
  - 纯 JVM 11 字节码，运行时仅依赖 `kotlinx-coroutines-core-jvm` 与 `kotlin-stdlib`，零 Android / OkHttp / Retrofit / Gson / MMKV / Timber / Hilt 依赖。
  - 负责会话有限状态机（`Idle` / `CachedCursor` / `Active` / `Lost`）、强制借号来源归属（`BorrowSource`，含 `X-Borrow-Source`/`X-Borrow-App` 约定与 Shaft 渠道变体自动归属 `shaft`）、最小权限凭据视图（`BorrowedAccess`，请求闭包不暴露 `refreshToken` 或宿主 `payload`）、跨客户端共享搜索缓存协议（`SearchCacheProtocol` 规范 SHA-256 Key / TTL 分档 / `isSafePixivNextUrl` 安全校验 + 每页操作级回填凭证 `SearchCacheFillReceipt` / `SearchCacheFillReceiptStore` + `CacheLookupRequest`/`CacheStoreRequest` 自动透传 `requesterUid`/`requestId`/`bypassCache` 与有界重试，并保证 `store` 在 `aroundBorrowedRequest` 返回之后、`postProcess` 之前执行）、页面来源回调（`onBorrowedPageResult(fromCache)`）、借号搜索路由决策（`PixivSearchRouting` / `PixivSearchSorts`）、Pixiv OAuth 400 过期匹配器（`PixivOAuthFailureMatcher`）、遥测协议模型与 R8 安全异常分类器（`BorrowTelemetryEvent` / `BorrowTelemetryPolicy` / `BorrowTelemetryErrorClassifier` / `BorrowTelemetryFlow`）、面向第三方开发者的开箱即用客户端（`PixShaftBorrowClient`）、主动/被动 OAuth 续期、`NonCancellable` 持久化前置校验、防取消早释的 FIFO 串行租约、有界预算重试、缓存游标 409 重放切换与会员归属合并策略（`MembershipPolicy`）。
- **本仓宿主适配层（`:app`）**：
  - 适配器：`app/src/main/java/ceui/pixiv/nana7mi/host/ShaftNana7miAdapters.kt`（桥接 `PixshaftApi`、`PixivLogin`、`AccountResponse`、`AccountOnlineReportOutbox`、Retrofit `HttpException`、`Nana7miQuotaNotice`、`Timber`、`Nana7miSearchCache`、`Nana7miSearchTelemetry`）。
  - 进程级组合根：`app/src/main/java/ceui/pixiv/nana7mi/host/ShaftNana7miSession.kt`（`@Singleton`，经 `ServicesProvider.nana7miSession` 注入）。
  - 消费方：`SearchIllustRepo` 与 `SearchNovelRepo` 复用 `PixivSearchRouting.decide`、`SearchCacheProtocol`、`executeFirstPage` / `executeNextPage` 及 `ShaftNana7miSession.retryExecutor`；`TokenFetcherInterceptor` / `TokenInterceptor` / `PixivOAuthFailureClassifier` 统一复用 `PixivOAuthFailureMatcher`；`SessionManager.freshPremiumOf` 复用 `MembershipPolicy.attribute`；`NetworkFailureClassifier` 复用 `TransportFailureClassifier`；`Nana7miSearchTelemetry` 复用 `BorrowTelemetryErrorClassifier` 与协议常量（`BorrowTelemetryEvent` / `BorrowTelemetryPolicy`）；`Nana7miQuotaNotice` 复用 `RateLimitInfo`。

## 2. 依赖位置

- 版本目录：`gradle/libs.versions.toml`（`pixivPremiumSession`）
- 宿主引入：`app/build.gradle`（`implementation libs.pixivPremiumSession`）
- 升级流程：在上游仓库 `SoxiaLiSA/pixiv-premium-session` 发新 tag → 等待 JitPack 构建就绪 → 更新 `gradle/libs.versions.toml` 中的版本号并跑宿主单测校验。
