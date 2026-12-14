# 跨端云同步协议与实现规范（Sync V2）

> 适用三端：后端 `pixshaft-api`（`https://pixshaft.com`）、Android（`:sync` + `:app`）、iOS（`ShaftSyncKit`）。
> 定位：**免费全量开放**的跨端增量云同步底座，取代强耦合 Android 内部类的旧 `MoonSync` 整包覆盖方案；浏览历史继续由现已稳定的 `History V2`（`/v2/history/*`）承载。

---

## 1. 设计原则与安全边界

1. **普通账号 Bearer 鉴权（零配对门槛）**：所有 `/v2/sync/*` 路由复用 `pixshaft.com` 的标准账号 Bearer（`Authorization: Bearer <token>` + `X-Pixshaft-Auth-Version: 2`，由 `:safe` 的 `BearerInterceptor` / `TokenAuthenticator` 统一管理 401 刷新，不走 APK 内置 HMAC 兜底）。
2. **绝不携带高敏凭据**：Pixiv `refresh_token`、自定义 AI 翻译 `aiTranslateApiKey`、`aria2RpcSecret`、WebDAV 密码**严禁**进入 `/v2/sync/*`；平台专属路径（Android SAF `downloadConfigV3`、本地模型/字体路径、本地下载目录与离线快照）同样不入云。
3. **平台无关稳定主键**：严禁使用 Room 自增 ID 或 Java `String.hashCode()` 作为跨端主键；每条记录均由 `(collection, entityKey)` 唯一确定。
4. **增量变更流 + 墓碑 + 幂等 Outbox**：沿用 `History V2` 经生产验证的 `generation + seq + tombstone + opId` 模型；支持离线写入、防抖合并、断点续传与 90 天超期全量对账（`resetRequired`）。
5. **实时生效、不重启进程**：远端拉回变更直接写回本地存储并刷新内存缓存 / `StateFlow` / `AppEventBus`，不再触发 `Common.restart()`。
6. **多账号防串数据**：云端按鉴权 `uid` 严格隔离。iOS 端本地业务表应从第一天带 `viewer_uid` 列；Android 端老业务表无 `uid` 列，由独立的 `:sync` 模块及 `pixiv_sync.db` 维护 `syncOwnerUid` 绑定，切号到非绑定账号时自动暂停推拉并提示用户决定，防止主号数据污染小号。

---

## 2. HTTP API 契约（`https://pixshaft.com`）

所有接口均要求已登录账号 Bearer，服务端从 Bearer 主体解析 `uid`（不信任客户端传入的 uid）。若服务端尚未上线或显式返回 `enabled = false` / `404` / `501`，客户端必须静默降级为「服务端未启用」，不得弹窗报错或阻塞业务。

### 2.1 `GET /v2/sync/meta`

查询同步能力、当前代际号与各集合最新水位（客户端先比对 `headSeq`，无更新时可跳过拉取）。

**Response `200 OK`**
```json
{
  "enabled": true,
  "generation": "gen_20261211_01",
  "tombstoneRetentionDays": 90,
  "maxBatchSize": 50,
  "serverTime": 1765425000000,
  "collections": {
    "mutes": 42,
    "synonyms": 15,
    "pinned": 8,
    "watch_later": 19,
    "reading_progress": 103,
    "reading_marks": 27,
    "preferences": 12
  }
}
```

### 2.2 `GET /v2/sync/changes`

按单调递增 `seq` 拉取增量变更；`after=0` 时拉取当前所有活跃记录快照（不含历史已过期的无效墓碑）用于首同步或重置对账。

**Query Params**
- `collections`：逗号分隔的集合名列表，例如 `mutes,synonyms,pinned,watch_later,reading_progress,reading_marks,preferences`
- `after`：整型游标，上次已处理的 `throughSeq`；首同步传 `0`
- `limit`：单页条数上限（默认 `200`，最大 `500`）
- `generation`（可选）：客户端本地记录的 `generation`，供服务端判断是否需要触发 `resetRequired`

**Response `200 OK`**
```json
{
  "generation": "gen_20261211_01",
  "fromSeq": 40,
  "throughSeq": 45,
  "hasMore": false,
  "resetRequired": false,
  "serverTime": 1765425010000,
  "items": [
    {
      "collection": "mutes",
      "entityKey": "tag:ai生成",
      "deleted": false,
      "rev": 3,
      "seq": 41,
      "updatedAt": 1765425001000,
      "payload": {
        "kind": "tag",
        "name": "AI生成",
        "translatedName": "AI-generated",
        "regex": false,
        "effective": true
      }
    },
    {
      "collection": "watch_later",
      "entityKey": "illust:12345678",
      "deleted": true,
      "rev": 2,
      "seq": 42,
      "updatedAt": 1765425005000,
      "payload": null
    }
  ]
}
```

**规则**
- 若客户端 `after > 0` 但落后超过墓碑保留期（90 天）或 `generation` 不一致，服务端返回 `resetRequired: true`、`items: []`。
- 客户端收到 `resetRequired: true` 后：清空本地对应账号游标，从 `after=0` 拉完所有页，调用各集合 `reconcileReset`（以云端活跃集合为准，同时保留本地 outbox 中尚未发出的新变更）。

### 2.3 `POST /v2/sync/mutations`

批量推送客户端本地变更，每批最多 `maxBatchSize`（默认 `50`，服务端上限 `100`）条。

**Request Body**
```json
{
  "deviceId": "android_a1b2c3d4",
  "clientTime": 1765425020000,
  "mutations": [
    {
      "opId": "9f2a1d80-7b12-4a62-9e12-4c0f821e3f10",
      "collection": "reading_progress",
      "entityKey": "novel:24001234",
      "deleted": false,
      "clientUpdatedAt": 1765425018000,
      "baseRev": 4,
      "payload": {
        "kind": "novel",
        "novelId": 24001234,
        "charIndex": 18420,
        "scrollPercent": 64,
        "lastReadTime": 1765425018000,
        "completed": false
      }
    }
  ]
}
```

**Response `200 OK`**
```json
{
  "generation": "gen_20261211_01",
  "throughSeq": 46,
  "serverTime": 1765425020500,
  "results": [
    {
      "opId": "9f2a1d80-7b12-4a62-9e12-4c0f821e3f10",
      "collection": "reading_progress",
      "entityKey": "novel:24001234",
      "status": "applied",
      "rev": 5,
      "seq": 46,
      "item": null
    }
  ]
}
```

**`status` 取值与客户端行为**
- `applied`：服务端已按请求落库；客户端移除 outbox 并记录 `(rev, deleted, localHash)`。
- `merged`：服务端与既有远端记录执行了语义合并（例如 `reading_progress` 的 `completed` 取逻辑或）；客户端移除 outbox，并应用返回的权威 `item`。
- `stale_ignored`：云端已有更新版本；客户端移除该旧 outbox，若返回了 `item` 直接应用，否则触发一次增量拉取。
- `invalid`：载荷非法（不可重试错误）；客户端记日志并丢弃该坏条目，不阻塞队列后续变更。

**幂等与限流**
- 服务端按 `(uid, opId)` 去重；重复提交同一 `opId` 返回原结果。
- 遇到 `429 Too Many Requests`（尊重 `Retry-After`）或 `5xx` / 网络异常时，客户端保留 outbox 并按指数退避重试。

---

## 3. 七大同步集合 Schema 与合并规则

### 3.1 `mutes`（屏蔽规则与 AI 过滤名单）

| `entityKey` 格式 | `payload` 字段 | 说明 |
| --- | --- | --- |
| `tag:<lowercase_trimmed_name>` | `{ "kind":"tag", "name":"...", "translatedName":"...", "regex":false, "effective":true, "createdAt":ms }` | 普通屏蔽标签 |
| `regex:<raw_pattern>` | `{ "kind":"tag", "name":"<raw_pattern>", "translatedName":"", "regex":true, "effective":true, "createdAt":ms }` | 正则屏蔽标签（保留大小写） |
| `allow:<lowercase_trimmed_name>` | `{ "kind":"tag_allow", "name":"...", "translatedName":"...", "regex":false, "allow":true, "effective":true, "createdAt":ms }` | 白名单标签（普通模式） |
| `allow_regex:<raw_pattern>` | `{ "kind":"tag_allow", "name":"<raw_pattern>", "translatedName":"", "regex":true, "allow":true, "effective":true, "createdAt":ms }` | 白名单标签（正则模式，保留大小写） |
| `user:<userId>` | `{ "kind":"user", "userId":123, "name":"...", "account":"...", "avatarUrl":"...", "createdAt":ms }` | 屏蔽画师 |
| `illust:<illustId>` | `{ "kind":"illust", "workId":123, "title":"...", "authorId":456, "authorName":"...", "thumbUrl":"...", "createdAt":ms }` | 屏蔽插画/漫画 |
| `novel:<novelId>` | `{ "kind":"novel", "workId":123, "title":"...", "authorId":456, "authorName":"...", "thumbUrl":"...", "createdAt":ms }` | 屏蔽小说 |
| `ai_exempt:<userId>` | `{ "kind":"ai_exempt", "userId":123, "enabled":true }` | AI 过滤豁免画师（`enabled=false` 对应停用子集） |
| `ai_tag:<lowercase_trimmed_tag>` | `{ "kind":"ai_tag", "tag":"...", "custom":true, "enabled":true }` | AI 标签识别的自定义标签与停用项 |

合并策略：按 `updatedAt` 的 Add/Remove-LWW + 墓碑。

白名单（`allow:` / `allow_regex:`）**必须是独立的 `kind:"tag_allow"`，不能复用 `"tag"` 加一个 `allow` 标志**。旧客户端的合并逻辑里只有 `"tag"` 分支，且 `when` 没有 `else`：它会拿白名单的 `name` 在本地落一条 **黑名单**，把用户「放行」的意图原地反转成「屏蔽」。换成独立 kind 后，旧客户端认不出这个 kind，整条记录原样跳过——白名单在旧设备上不生效（这正是可接受的降级），但绝不会写出错误的数据。

同名标签可以同时存在于黑白两份名单，靠 key 前缀区分，不是同一条记录。黑名单的 payload 保持原样（不带 `allow`），这样存量黑名单的内容哈希不变，不会因为协议升级触发一轮全量重推。旧客户端的墓碑删除走 `deleteFallbackByKey` 的 `else -> null`，同样不会报错。

### 3.2 `synonyms`（同义词词典）

| `entityKey` 格式 | `payload` 字段 | 说明 |
| --- | --- | --- |
| `target:<lowercase_trimmed_name>` | `{ "kind":"target", "name":"EVA", "createdAt":ms, "lastUsedAt":ms }` | 目标收藏标签 |
| `syn:<lowercase_target>:<lowercase_syn>` | `{ "kind":"synonym", "targetName":"EVA", "name":"新世紀エヴァンゲリオン", "remark":"新世纪福音战士", "createdAt":ms }` | 同义词词条（归属由 `targetName` 指定） |

合并策略：Add/Remove-LWW；`target` 删除时客户端级联清理本机该目标下同义词；拉到 `syn` 时若本地缺少目标标签则自动补建。

### 3.3 `pinned`（置顶作者与置顶标签）

| `entityKey` 格式 | `payload` 字段 | 说明 |
| --- | --- | --- |
| `user:<userId>` | `{ "kind":"user", "userId":123, "name":"...", "account":"...", "avatarUrl":"...", "pinnedAt":ms }` | 置顶作者（轻量预览，点进主页拉新鲜资料） |
| `tag:<searchType>:<normalized_keyword>` | `{ "kind":"tag", "keyword":"原神 胡桃", "searchType":0, "pinnedAt":ms }` | 置顶搜索词/组合标签；`normalized_keyword` 为空白折叠+小写，Android 落本地 `search_table` 时自行计算 `keyword.hashCode() + searchType` |

合并策略：Add/Remove-LWW + 墓碑。

### 3.4 `watch_later`（稍后再看）

| `entityKey` 格式 | `payload` 字段 | 说明 |
| --- | --- | --- |
| `illust:<illustId>` | `{ "kind":"illust", "workId":123, "title":"...", "authorId":456, "authorName":"...", "authorAvatarUrl":"...", "thumbUrl":"...", "pageCount":1, "width":1200, "height":1600, "xRestrict":0, "aiType":1, "addedAt":ms }` | 插画/漫画稍后再看（薄元数据，拒绝 20KB 原生大 JSON） |
| `novel:<novelId>` | `{ "kind":"novel", "workId":123, "title":"...", "caption":"...", "authorId":456, "authorName":"...", "thumbUrl":"...", "textLength":12000, "xRestrict":0, "aiType":1, "addedAt":ms }` | 小说稍后再看 |

合并策略：Add/Remove-LWW + 墓碑。

### 3.5 `reading_progress`（小说与漫画阅读进度）

| `entityKey` 格式 | `payload` 字段 | 说明 |
| --- | --- | --- |
| `novel:<novelId>` | `{ "kind":"novel", "novelId":123, "charIndex":18420, "scrollPercent":64, "lastReadTime":ms, "completed":false }` | **以 `charIndex` 为跨端位置锚点**，`scrollPercent`（0–100 或 -1）作列表百分比辅助 |
| `comic:<illustId>` | `{ "kind":"comic", "illustId":123, "pageIndex":14, "totalPages":28, "lastReadTime":ms, "completed":false }` | 漫画页码天然跨端一致 |

合并策略：
- 位置字段（`charIndex` / `scrollPercent` / `pageIndex` / `totalPages`）以 `lastReadTime` 较新者胜出（支持用户主动回看前文）。
- `completed = local.completed || remote.completed`。
- 本地累计时长（`totalDurationMs`）、翻页数（`totalFlips`）、打开次数（`openCount`）不参与 LWW 覆盖，保留本机统计。
- 客户端写进度时通过 outbox 主键 `(uid, collection, entityKey)` 自动去重，并做 3 秒防抖再上推。

### 3.6 `reading_marks`（小说书签 / 划线笔记 & 漫画书签）

| `entityKey` 格式 | `payload` 字段 | 说明 |
| --- | --- | --- |
| `novel_bm:<novelId>:<charIndex>` | `{ "kind":"novel_bookmark", "novelId":123, "charIndex":4200, "preview":"...", "note":"...", "createdTime":ms }` | 小说位置书签 |
| `novel_hl:<novelId>:<charStart>:<charEnd>` | `{ "kind":"novel_highlight", "novelId":123, "charStart":100, "charEnd":180, "excerpt":"...", "color":-256, "createdTime":ms, "updatedTime":ms }` | 小说划线（同范围改色直接覆盖） |
| `novel_note:<novelId>:<charStart>:<charEnd>:<createdTime>` | `{ "kind":"novel_note", "novelId":123, "charStart":100, "charEnd":180, "excerpt":"...", "note":"...", "color":-256, "createdTime":ms, "updatedTime":ms }` | 小说笔记（`createdTime` 不可变） |
| `comic_bm:<illustId>:<pageIndex>` | `{ "kind":"comic_bookmark", "illustId":123, "pageIndex":8, "totalPages":24, "previewUrl":"...", "note":"...", "createdTime":ms }` | 漫画位置书签 |

合并策略：Add/Remove-LWW + 墓碑。

### 3.7 `preferences`（跨端通用偏好白名单）

每条偏好独立占用一个 `entityKey`，逐 key LWW：

| `entityKey` | 值类型 | Android 对应字段 |
| --- | --- | --- |
| `filter.r18_default` | `Boolean` | `Settings.r18FilterDefaultEnable` |
| `filter.ai_exclude` | `Boolean` | `Settings.deleteAIIllust` |
| `filter.ai_block_strength` | `Int` (`0`/`1`) | `Settings.aiBlockStrength` |
| `filter.ai_exempt_followed` | `Boolean` | `Settings.aiBlockExemptFollowedAuthors` |
| `filter.novel_min_length` | `Int` | `Settings.novelFilterMinTextLength` |
| `filter.novel_max_length` | `Int` | `Settings.novelFilterMaxTextLength` |
| `filter.novel_max_tag_length` | `Int` | `Settings.novelFilterMaxTagNameLength` |
| `translate.target_lang` | `String` | `Settings.translateTargetLanguage` |
| `display.line_count` | `Int` (`2`–`4`) | `Settings.lineCount` |
| `display.show_like_button` | `Boolean` | `Settings.showLikeButton` |

载荷统一格式：`{ "type":"bool"|"int"|"string", "boolValue": true }` / `{ "type":"int", "intValue": 2 }` / `{ "type":"string", "stringValue": "zh-CN" }`（分字段存放，便于 Kotlin Gson 与 Swift `Codable` 零自定义解码器直接反序列化）。未知 key 静默忽略并向前兼容。

---

## 4. Android 模块化结构

- **`:sync`（独立 Android Library）**：零 Pixiv/Retrofit/Gson 依赖；拥有独立 Room 数据库 `pixiv_sync.db`（`exportSchema = true`，禁止破坏式迁移），承载 `sync_account_state`、`sync_collection_state`（按集合独立游标与 bootstrap 态）、`sync_record_state`、`sync_outbox` 四张表与 `SyncEngine` 核心状态机（合并、回声抑制、防抖、批处理、退避、多账号归属保护、`resetRequired` 对账）。
- **`:app`（`ceui.pixiv.sync`）**：
  - `CloudSyncApi` / `CloudSyncTransport`：基于 `Client.pixshaft`（`https://pixshaft.com/`）+ `AuthSessionManager.forAccount(uid)`。
  - 7 个领域 Adapter：`MutesSyncAdapter`、`SynonymsSyncAdapter`、`PinnedSyncAdapter`、`WatchLaterSyncAdapter`、`ReadingProgressSyncAdapter`、`ReadingMarksSyncAdapter`、`PreferencesSyncAdapter`。
  - `CloudSyncManager`（Hilt `@Singleton`）：生命周期接入 `Shaft.runDeferredInit()`、监听登录态与前台恢复、承接本地写入口通知、提供旧版 `MoonSync` 一次性导入。
  - `CloudSyncSettingsFragment` / `CloudSyncSettingsViewModel`：设置 · 备份与缓存 → 「跨端云同步」V3 管理页。

---

## 5. 后端（`pixshaft-api`）配套建表建议

在 `pixshaft-api` 主服务（部署拓扑 `ssh pixshaft`）新增三张表即可支撑完整协议：

1. `user_sync_state(uid PK, generation TEXT, next_seq BIGINT, updated_at BIGINT)`
2. `user_sync_items(uid, collection, entity_key, deleted BOOL, rev BIGINT, seq BIGINT, updated_at BIGINT, payload_json JSONB, PRIMARY KEY(uid, collection, entity_key))` + 索引 `(uid, seq)` 与 `(uid, collection, seq)`
3. `user_sync_ops(uid, op_id, response_json JSONB, created_at BIGINT, PRIMARY KEY(uid, op_id))`（保留 7 天定期清理，用于幂等去重）
4. 定时任务：清理 `deleted = true` 且超过 90 天的墓碑，并同步推进 `min_valid_seq`；当请求 `after > 0 && after < min_valid_seq` 时返回 `resetRequired = true`。
