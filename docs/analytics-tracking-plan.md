# Firebase Analytics（GA4）埋点方案

代码入口：`app/src/main/java/ceui/pixiv/analytics/`（`Analytics` 服务、`ScreenTracker`、`AnalyticsClassifiers`）。
**加事件、加参数、改取值先改这份文档，再改代码**；命名限制由 `AnalyticsContractTest` 锁住。

---

## 1. 为什么改

改造前 GA4 里只有 SDK 自动事件（`screen_view` / `user_engagement` / `session_start` / `first_open` /
`app_remove` / `app_exception` / `os_update`），回答不了任何产品问题：

- `screen_view` 只认 Activity 类名。一百多个 `TemplateActivity` 路由挤在 `TemplateActivity` 一行，
  首页五个 tab 都是 `MainActivity`——报表里排第一的「页面」其实是几十个不同的页面。
- 没有任何自定义事件。收藏、关注、下载、搜索、登录这些核心行为有没有人用、从哪个入口来、
  失败率多少，全都看不到。

## 2. 三路埋点各管什么

| | 回答什么 | 带内容 id / 用户输入 | 去哪 |
|---|---|---|---|
| **GA4（本文）** | 功能有没有人用、从哪个入口来、转化掉在哪一步、失败面 | **不带** | Google |
| `EventReporter` | 社区热度榜的原始数据 | 带作品 id | 自家服务端 |
| `Nana7miSearchTelemetry` | 服务端代搜的逐请求链路 | 带搜索词 | 自家服务端 |

口径向后两者看齐：

- 收藏 / 关注和 `EventReporter` 一样，**服务端确认之后**才记（`PixivActionQueue.report()`），
  用户连点、被新点击覆盖、终态失败回滚的都不算。
- 失败原因和 Nana7mi 遥测用**同一套词**（见 §5 `reason`），两边报表能直接对照。
- 和 Nana7mi 一样走 Hilt `@Singleton` + `ServicesProvider`，Java 侧
  `ServiceProviderKt.appServices(ctx).getAnalytics()`，Kotlin 侧 `ctx.appServices().analytics`。

## 3. 隐私红线

1. **不发身份**：不调 `setUserId`，不带 pixiv uid，不带作品 / 小说 / 用户 id。GA4 的
   `app_instance_id` 配上内容 id 就能拼出单个人的完整浏览记录。
2. **不发用户输入**：搜索词、评论、标签原文一律不进参数，只记「搜了几个词」这类形状。
3. **不发单件内容的分级**：作品的 R-18 / AI 标记不进参数。
   页面级的导航结构不在此列——首页 R-18 tab 的页面名是 `home_r18`（它是产品入口，和其余 tab
   同等看待），但不会出现任何「这一件作品是 R-18」的信号。
4. 用户在「试验性设置」里关掉 Firebase 后什么都不发（SDK 侧 `setAnalyticsCollectionEnabled(false)`，
   `Analytics.isEnabled()` 也提前短路）。

## 4. 页面浏览（screen_view）

manifest 里关掉了 SDK 的自动上报（`google_analytics_automatic_screen_reporting_enabled=false`），
由 `ScreenTracker`（`ActivityLifecycleCallbacks`）手动报：

| 参数 | 值 |
|---|---|
| `screen_name` | 逻辑页面名，snake_case |
| `screen_class` | 仍是 Activity 类名——和改造前的历史数据同口径，按类名看的报表不断档 |
| `surface` | 进入本页之前的浏览页（见下），首屏没有 |

**页面名从哪来**

| 页面 | `screen_name` |
|---|---|
| `TemplateActivity` | 路由常量名小写：`TemplateRoute.NOVEL_READER` → `novel_reader`。**常量名因此是埋点契约**，改名会让这一页的历史断开 |
| `MainActivity` | 按当前 tab：`home_recommend` / `home_discover` / `home_following` / `home_r18` / `home_me`；切 tab 也记一次 |
| `VActivity` | `illust_detail` |
| `ImageDetailActivity` | `image_viewer` |
| `SearchActivity` | `search_results` |
| `UActivity` / `UserActivityV3` | `user_profile`（新旧版靠 `screen_class` 区分） |
| `RankActivity` | `ranking` |
| `OutWakeActivity` | `deep_link`（外链 / 通知 / 浏览器登录回调的中转页） |
| `OutReversActivity` | `share_receiver` |
| 其余 Activity | 类名去掉 `Activity` 后缀转 snake_case：`AppLockActivity` → `app_lock` |

触发时机对齐 SDK 原来的行为：换到另一个 Activity（含返回）记一次，熄屏再亮这种「没换页」的
resume 不记。每次 screen_view 同时把 Crashlytics 自定义键 `screen` 设成当前页面名。

**surface（入口归因）**

`surface` = 把用户领到当前页的那个**浏览页**的 `screen_name`。看内容的页面（详情、大图、阅读器、
评论、点赞列表、作者资料、AI 放大 / 抠图预览、举报…，完整列表见 `ScreenTracker.CONTENT_SCREENS`）
不算浏览页，它的 `surface` 按**它被打开那一刻**定，回到它时恢复。所以在详情里点收藏、在阅读器里点下载，
带出去的都是把用户领进来的那个列表页；推荐流 → 详情 → 作者主页 → 返回详情再收藏，入口仍是推荐流。
「哪个入口带来的收藏」直接按 `surface` 切。

除 `screen_view` 外的所有事件都自动带 `surface`。收藏 / 关注是异步确认的，`surface` 和 `method`
在**点击那一刻**写进动作队列的 payload（`AnalyticsOrigin`），确认时原样带出——用户点完立刻
换页、进程被杀后下次启动才确认，归因都不会错。老版本入队的动作没有这个字段，就不带。

## 5. 事件字典

| 事件 | 什么时候记 | 参数 |
|---|---|---|
| `illust_view` | 插画详情翻到一幅作品 | `content_type`、`nav` |
| `bookmark` | 收藏 / 取消收藏**服务端确认** | `content_type`、`action`、`visibility`（仅 add）、`method` |
| `follow` | 关注 / 取关**服务端确认**（公开↔悄悄切换不记） | `action`、`visibility`（仅 add）、`method` |
| `action_fail` | 收藏 / 关注打满重试后终态失败、界面回滚（被新点击覆盖的不算；进程内最多 30 条） | `action_type`、`reason` |
| `download` | 下载**入队**（不等结果） | `content_type`、`method`、`item_count` |
| `download_fail` | 插画单页 / 小说单篇下载失败（进程内最多 30 条） | `content_type`、`reason` |
| `search` | 发起一次搜索（GA4 推荐事件名，但**不带** `search_term`） | `search_type`、`query_kind`、`trigger`、`term_count` |
| `login_begin` | 用户真正发起登录（打开浏览器 / 提交 token / 导入） | `method` |
| `login` | 登录成功（GA4 推荐事件名） | `method` |
| `login_fail` | 登录失败 | `method`、`reason` |
| `logout` | 退出登录（被踢下线每进程只记一次） | `reason` |
| `load_error` | 列表加载失败、错误文案展示给了用户（同一异常只记一次，进程内最多 50 条） | `reason` |
| `rank_gate_entry` | 发现页点击付费榜单入口（区分已解锁与受限预览态） | `rank_route`、`required_tier`、`current_tier`、`action` |
| `rank_gate_preview` | 付费榜单首次落入预览截断态（后面还有更多内容；每页视图按 `rank_route + required_tier` 去重一次） | `rank_route`、`required_tier`、`current_tier`、`item_count` |
| `rank_gate_footer_view` | 预览列表末尾的内联升级卡真正滚动上屏（`onAttached`；每页视图去重一次） | `rank_route`、`required_tier`、`current_tier`、`item_count` |
| `rank_gate_block` | 用户触发付费榜单拦截（点内联卡/按钮、切月份/年份选择器、点专题画师/最新） | `rank_route`、`required_tier`、`current_tier`、`trigger`、`method`、`item_count`（仅 `pagination`） |
| `rank_upgrade_sheet_view` | PRO/MAX 升级说明弹窗展示（旋转屏重建不重复记） | `rank_route`、`required_tier`、`current_tier`、`target_tier`、`trigger`、`method`、`item_count` |
| `rank_upgrade_tier_select` | 在升级弹窗里手动切换 PRO / MAX 方案卡 | `rank_route`、`required_tier`、`current_tier`、`target_tier`、`trigger` |
| `rank_upgrade_cta_click` | 点击升级弹窗的主按钮（去开通）或次按钮（免费领体验卡） | `action`、`rank_route`、`required_tier`、`current_tier`、`target_tier`、`trigger`、`duration_sec` |
| `rank_upgrade_sheet_dismiss` | 升级弹窗关闭（不含旋转屏重建） | `rank_route`、`required_tier`、`current_tier`、`target_tier`、`trigger`、`reason`、`duration_sec` |
| `subscription_page_view` | 打开借号用量 / 订阅页（每实例一次，含未登录被挡统计） | `entry`、`rank_route`（仅 `rank_gate`）、`current_tier`、`target_tier`（有预选时）、`result` |
| `checkout_start` | 在订阅页点击某一档方案发起下单 | `entry`、`rank_route`（仅 `rank_gate`）、`current_tier`、`target_tier`、`action` |
| `checkout_result` | 下单换链与拉起收银台（Custom Tab）的结果 | `entry`、`rank_route`（仅 `rank_gate`）、`current_tier`、`target_tier`、`action`、`result`、`reason`（仅失败时） |
| `subscription_fulfilment` | 从收银台返回后，订阅到账或轮询超时 | `entry`、`rank_route`（仅 `rank_gate`）、`current_tier`、`target_tier`、`result`、`duration_sec` |
| `subscription_claim` | 打开「恢复购买 / 订单号认领」弹窗或提交认领的结果 | `entry`、`rank_route`（仅 `rank_gate`）、`current_tier`、`action`、`result` |
| `referral_card_activate` | 在推介计划激活免费体验卡的结果（带是否由榜单拦截引流而来） | `entry`、`rank_route`（仅 `rank_gate`）、`target_tier`、`result`、`reason`（仅失败时） |
| `rank_gate_unlocked` | 处于预览门控的榜单页在当前会话内原地解锁 | `rank_route`、`required_tier`、`current_tier`、`method` |
| `rank_gate_server_deny` | 服务端榜单鉴权拦截或票据重试结果（进程内最多 30 条） | `rank_route`、`required_tier`、`current_tier`、`result`、`method` |
| `corpus_entry` | 从各流量入口跳转进入 Shaft 珍藏体系（珍藏库 / 极速搜 / 标签详情 / 画师收录 / 专题） | `entry`、`corpus_scope`、`current_tier` |
| `corpus_tab_select` | 珍藏库 Hub 4 工作区或极速搜 3 搜索范围的着陆、切换、Hero 脉冲跳转与回顶（`initial` 跨转屏去重） | `corpus_scope`、`trigger`、`current_tier` |
| `corpus_filter` | 珍藏页内实际生效的筛选、排序、统计窗口切换、高级筛选应用或重置（门控回弹不记） | `corpus_scope`、`filter_key`、`filter_value`、`method`（可选）、`item_count`（可选）、`current_tier` |
| `corpus_search` | 珍藏极速搜提交查询、跨范围切 Tab 重搜或前置校验拦截（**不带搜索词原文**） | `corpus_scope`、`trigger`、`result`、`method`（可选）、`term_count`（非空时）、`current_tier` |
| `corpus_feed_result` | 珍藏各数据流每次新查询首屏加载落定后的结果质量（有结果 / 预览 / 不完整 / 空态 / 锁态，首屏去重一次） | `corpus_scope`、`result`、`method`、`item_count`、`current_tier` |
| `corpus_channel` | 自定义兴趣频道与智能频道的打开、创建、编辑、加标签、改名、删除、撤销及编辑器校验（**不带频道名 / 标签原文**） | `action`、`entry`（可选）、`method`（可选）、`item_count`（可选）、`reason`（仅失败）、`current_tier` |
| `corpus_tag_action` | 标签墙与标签详情页的本地过滤（防抖，不带原文）、点卡、菜单操作、Pixiv 搜索、复制及代表画师交互 | `corpus_scope`、`action`、`method`（可选）、`item_count`（可选）、`current_tier` |
| `corpus_artist_action` | 画师高赞收录页、极速搜画师与题材代表画师页的主页跳转、长按菜单与搜作品交互 | `corpus_scope`、`action`、`method`、`current_tier` |
| `corpus_feed_action` | 珍藏流手动续页、专题局部刷新、保存专题频道、清空搜索词，以及洞察/筛选时间桶加载失败与重试（失败类每进程最多 30 条） | `corpus_scope`、`action`、`method`（可选）、`item_count`（可选）、`reason`（仅失败）、`current_tier` |

所有事件另带 `surface`（见 §4）。

**参数取值**

| 参数 | 取值 |
|---|---|
| `content_type` | `illust` / `manga` / `ugoira` / `novel` / `mixed`（批量入队，类型混合）。`download_fail` 的插画管线拿不到作品类型，漫画 / 动图也记 `illust` |
| `nav` | `open`（从列表点进来的第一幅）/ `swipe`（详情里左右滑到的）。两者之比 = 详情页连刷深度 |
| `action` | `add` / `remove`（收藏、关注）；`unlocked` / `preview_gated`（`rank_gate_entry`）；`checkout` / `referral`（`rank_upgrade_cta_click`）；`subscribe` / `upgrade` / `renew`（`checkout_*`）；`open` / `submit`（`subscription_claim`）；珍藏频道 `open_custom` / `open_smart` / `editor_open` / `create` / `update` / `add_tag` / `rename` / `delete` / `undo_delete` / `editor_pick_suggestion` / `editor_validation_fail`；珍藏标签 `local_filter` / `open_detail` / `menu_authors` / `menu_add_channel` / `menu_copy` / `pixiv_search` / `save_channel` / `copy_tag` / `see_all_authors` / `author_profile` / `author_works`；珍藏画师 `open_profile` / `search_works` / `card_menu_works` / `card_menu_profile` / `open_tag_search`；珍藏流动作 `continue_paging` / `partial_refresh` / `save_topic_channel` / `topic_open_authors` / `clear_search` / `stats_retry` / `stats_load_fail` / `filter_buckets_retry` / `filter_buckets_fail` |
| `visibility` | `public` / `private` |
| `method`（bookmark） | `single` / `with_tags` / `bulk` |
| `method`（follow） | `manual` / `auto_after_bookmark` / `bulk`（关注库批量清理失效关注） |
| `method`（download） | `direct`（单个作品 / 单篇小说）/ `bulk`（批量选择、作者全部作品、收藏夹；小说多选也算）/ `series`（小说系列整部）/ `auto_after_bookmark`（小说收藏后自动下载；插画的自动下载走同一入口，记 `direct`） |
| `method`（login*） | `oauth` / `signup`（仅 `login_begin`；浏览器回调分不出入口，结果统一记 `oauth`）/ `refresh_token` / `import` |
| `method`（rank_gate_*） | `card` / `cta` / `picker` / `topic_authors` / `topic_updates`（`rank_gate_block`）；`with_referral` / `checkout_only`（`rank_upgrade_sheet_view`）；`entitlement` / `gate_disabled`（`rank_gate_unlocked`）；`with_ticket` / `no_ticket`（`rank_gate_server_deny`） |
| `method`（corpus_*） | 筛选来源 `control` / `menu` / `chip_remove` / `sheet` / `empty_state`；搜索/结果子模式 `illust` / `manga` / `novel` / `total` / `avg` / `keyword` / `tag` / `tags_catalog` / `topic_updates` / `topic_authors`；频道模式 `create` / `edit` / `exclude_ai` / `include_ai` / `pinned` / `recent_search` / `profile`；交互位置 `card` / `menu` / `long_click` / `hero` / `hero_pill` / `avatar` / `toolbar` / `banner` / `footer` / `month` / `year` |
| `item_count` | 本次入队数量（下载：插画页数 / 小说篇数 / 批量作品数）；付费榜单门控类事件为当前预览内容条数（如 `15` / `30`）；珍藏类事件为首屏产出条数、生效高级筛选数、频道标签数、标签本地过滤命中数或续页时已浏览作品数 |
| `action_type` | 动作队列的 type：`illust_bookmark` / `novel_bookmark` / `user_follow` |
| `search_type` | `illust` / `novel` / `user`（结果页当前 tab） |
| `query_kind` | `keyword` / `url`（粘贴链接直达）/ `numeric_id`（纯数字按 id 直达） |
| `trigger` | 搜索：`navigation`（带着关键词进搜索页：点标签、热门标签、深链…）/ `in_page`（在搜索页里回车、改 chip、换筛选）；榜单门控：`pagination`（底栏升级卡）/ `picker`（月份或年份选择器）/ `topic_action`（专题画师或最新）；珍藏 Tab：`initial` / `select` / `hero_pulse` / `reselect`；珍藏搜索：`submit_button` / `ime_action` / `quick_suggestion` / `navigation` / `scope_switch` |
| `term_count` | 关键词按空白拆开的个数，区分单标签浏览和组合筛选 |
| `reason`（失败类） | `http_<状态码>`、`decode_json`、`network_timeout` / `network_dns` / `network_tls` / `network_connect` / `network_socket` / `network_cronet` / `network_io` / `network_cancelled`、`unexpected`；下载另有 `storage_full` / `storage_permission` / `storage_unavailable`；登录另有 `missing_code` / `missing_verifier` / `persist_failed`；推介卡激活另有服务端有限错误码（`higher_tier_active` / `already_activated` / `reward_expired` / `unknown_reward` / `unauthorized` / `rate_limited` / `uid_forbidden` / `login_required` / `referral_disabled` / `network_io`）；频道编辑器校验另有 `limit` / `invalid` / `withheld` / `duplicate` / `muted` / `empty_tags` |
| `reason`（logout） | `user` / `token_invalid` |
| `reason`（sheet_dismiss） | `close_button` / `outside_or_back` / `checkout` / `referral` / `unlocked` |
| `rank_route` | 付费榜单 / 珍藏门控路由 `TemplateRoute.screenName`：`month_rank` / `series_rank` / `wallpaper_rank` / `ugoira_rank` / `novel_length_rank` / `trending_artists` / `corpus_search` / `tag_rank` / `corpus_library` / `corpus_tag_detail` / `corpus_artist_works` / `corpus_topic_authors` / `corpus_topic_updates` / `artist_avg_rank` / `year_rank` / `consistent_artists` / `conversion_works` / `single_works` / `gallery_works` |
| `required_tier` | 榜单要求的最低订阅档：`pro` / `max` |
| `current_tier` | 触发事件时用户的实时身份/档位：`guest`（未登录）/ `free` / `pro` / `max` |
| `target_tier` | 目标订阅档（弹窗选中、切换、预聚焦、下单或体验卡目标档位）：`pro` / `max` |
| `entry` | 订阅 / 推介入口：`rank_gate` / `usage_page` / `quota_notice` / `translate_quota` / `referral_page`；珍藏流量入口：`discover_rank` / `discover_topic_rail` / `search_home_card` / `search_home_search_cta` / `search_home_hub_cta` / `search_home_pinned_topic` / `search_home_recent_topic` / `search_user_alias` / `hub_hero_search` / `hub_toolbar_search` / `hub_stats_search` / `rank_toolbar_search` / `user_profile_menu` / `tag_long_press` / `artist_card_menu` / `tag_detail_author` / `artist_works_search` / `tags_tab_card` / `tag_rank_card`；频道编辑入口：`channels_fab` / `channels_empty` / `channel_menu` / `stats_tab` / `tag_menu` / `tag_detail` / `topic_updates` |
| `result` | 多结果事件的离散结论：`ready` / `login_required`（`subscription_page_view`）；`opened` / `browser_unavailable` / `unavailable` / `failed`（`checkout_result`）；`arrived` / `timeout`（`subscription_fulfilment`）；`success` / `not_found` / `not_paid` / `not_a_plan` / `taken` / `refused` / `bad_number` / `retry` / `login_required`（`subscription_claim`）；`success` / `failed`（`referral_card_activate`）；`plan_required` / `upgrade_required` / `preview_downgrade` / `renewed_ok`（`rank_gate_server_deny`）；珍藏搜索 `submitted` / `empty` / `too_long` / `invalid_chars` / `withheld`（`corpus_search`）；珍藏流首屏 `ok` / `preview` / `incomplete` / `empty` / `locked`（`corpus_feed_result`） |
| `duration_sec` | 停留或等待时长（非负整数秒）：升级弹窗展示到点击/关闭的停留秒数；下单拉起收银台到确认到账或超时的等待秒数 |
| `corpus_scope` | 珍藏工作区 / 搜索范围 / 二级页标识：`explore` / `channels` / `tags` / `stats` / `works` / `artists` / `corpus` / `tag_detail` / `artist_works` / `topic_updates` / `topic_authors` |
| `filter_key` | 珍藏筛选或排序维度：`kind` / `sort` / `min_bookmarks` / `exclude_ai` / `work_type` / `restrict` / `ai` / `length` / `tag` / `time` / `artist_sort` / `corpus_mode` / `advanced_sheet` / `stats_window` / `reset` |
| `filter_value` | 珍藏筛选有限枚举值：`illust` / `manga` / `novel` / `roam` / `popular` / `new` / `shelf` / `bm_any` / `bm_1k` / `bm_5k` / `bm_10k` / `bm_30k` / `on` / `off` / `all` / `exclude` / `only` / `short` / `medium` / `long` / `sfw` / `r18` / `any` / `month` / `year` / `set` / `clear` / `total` / `avg` / `keyword` / `tag` / `day` / `week` / `open` / `apply` / `reset`（高级筛选精确标签仅记 `set`/`clear`，时间仅记 `any`/`month`/`year`，不传具体值） |

**几条口径**

- 下载记**请求**：它没有服务端真值可等，点了就是一次产品行为。成功量 ≈ 请求页数 − 失败页数。
  不逐页记成功：一次作者全部作品的批量下载能有上万页，会让一个人淹掉所有人。
- 失败类事件有进程级配额：断网时一屏几十个请求同时失败、批量下载连着失败几百页，不设上限会把
  真实分布淹掉。看失败**率**用「有失败的会话占比」，不要拿事件数除以请求数。
- `reason` 只按异常**类型**和状态码分档，不读响应正文、不拿 message 当值（正文是一次性的，
  错误文案映射还要读它判 Cloudflare 拦截；message 是无限基数）。

## 6. 用户属性

| 属性 | 取值 | 何时更新 |
|---|---|---|
| `login_state` | `logged_in` / `guest` | 登录 / 切号 / 退登 |
| `pixiv_premium` | `true` / `false`（未知时清空，不猜） | 同上 |
| `membership_tier` | `free` / `pro` / `max`（按真实购买/体验卡 `owned` 且未过期；Lite 恒为 `free`） | 启动配置同步 / 切号 / 下单到账 / 体验卡激活 |
| `app_channel` | `github` / `google` | 冷启动 |
| `theme_mode` | `light` / `dark` / `system` | 冷启动 |
| `detail_ui` | `v3` / `classic` | 冷启动 |
| `app_locale` | 语言 tag，如 `zh-CN`；跟随系统时 `system` | 冷启动 |

设置类属性改了要到下次冷启动才更新，按人群切分足够了。

## 7. GA4 后台要做的（一次性）

自定义参数不注册成自定义维度 / 指标，在探索和标准报表里**看不到**（DebugView 里能看到）。
注册只对之后的数据生效，越早越好。

**管理 → 自定义定义 → 自定义维度（范围：事件）**

`surface`、`nav`、`action`、`visibility`、`action_type`、`reason`、`search_type`、`query_kind`、`trigger`、`rank_route`、`required_tier`、`current_tier`、`target_tier`、`entry`、`result`、`corpus_scope`、`filter_key`、`filter_value`

（`method`、`content_type` 是 GA4 预定义维度，不用注册。）

**自定义指标（范围：事件，单位：标准）**

`item_count`、`term_count`、`duration_sec`

**自定义维度（范围：用户）**

`login_state`、`pixiv_premium`、`membership_tier`、`app_channel`、`theme_mode`、`detail_ui`、`app_locale`

**关键事件**：`bookmark`、`follow`、`download`、`login`、`checkout_start`、`subscription_fulfilment`。

免费版上限是事件维度 50 个、用户维度 25 个、指标 50 个，目前远没到。

## 8. 调试

```bash
# 实时看事件进 DebugView（debug 包名 ceui.pixiv.cshaft，release 是 ceui.pixiv.pshaft）
adb shell setprop debug.firebase.analytics.app ceui.pixiv.cshaft
# debug 包每条事件都会打一行
adb logcat -s Analytics
# 用完关掉
adb shell setprop debug.firebase.analytics.app .none.
```

## 9. 加一个事件

1. 先在本文 §5 写清楚：什么时候记、参数、取值、口径。
2. `Analytics.Event` / `Param` 加常量并登记进 `ALL`；取值有限的参数做成带 `wire` 的 enum。
3. 在 `Analytics` 上加一个按业务命名的方法，调用方只传业务对象，不在调用点拼 Bundle。
4. 跑 `AnalyticsContractTest`（名字长度、snake_case、保留名）。
5. 新参数去 GA4 后台注册（§7）。

不要：拼动态字符串当参数值（超过维度基数上限后全进 `(other)`）、在调用点直接调
`FirebaseAnalytics.logEvent`、为了埋点改 `:feeds` 框架或动作队列的语义。
