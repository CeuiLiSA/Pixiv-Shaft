---
name: chat-doctor
description: >-
  [Pixiv-Shaft] 将 shaft-api-v2 上用户朝向开发者账号 meppoi（UID 31660292）发起的私聊反馈
  （bug report / 功能建议）拉取、分诊、严格去重并整理发布为 CeuiLiSA/Pixiv-Shaft 的 GitHub Issue
  或已有 Issue 的补充评论。当用户调用 /chat-doctor、$chat-doctor，或要求查看、同步、转化
  shaft-api-v2 私聊给开发者的反馈为 GitHub issue 时使用。
---

# chat-doctor — 开发者私聊反馈转 GitHub Issue

形状：**只读拉取 → 分诊合并 → 三层防重 → 脱敏草稿 + 预检 → 确认发布 → 收尾汇报**。

## 核心约束

1. **锁定开发者身份与只读采集**：
   - 线上开发者账号为 `meppoi`，Pixiv UID = `31660292`（与 `MainActivity.java` 的 `DEVELOPER_UID` 一致）。
   - 只通过 `ssh shaft-v2` 调本机 `http://127.0.0.1:8080` 只读接口拉取私聊，**绝不直接写库、不创建 root 属主的 `-wal`/`-shm` 文件，绝不打印或回传 `/etc/shaft-api-v2/` 中的任何密钥**。
2. **只收用户朝向 meppoi 发起的有效反馈**：
   - 自动排除空房、纯开发者自测房（如仅 `meppoi` 发言的测试对话）、纯寒暄/致谢/表情/已当场完结的纯闲聊。
   - **不要按 `unread_count > 0` 过滤**：开发者常先在 App 里回复「已收到，感谢你的反馈…」，这类已回复但尚未建单的私聊仍必须纳入。
3. **三层硬防重（确保绝不发重复 Issue）**：
   - **第一层（机器精确防重，跨机真源在 GitHub）**：所有通过本 skill 发出的 Issue 与评论末尾均强制写入不可见 HTML 标记：
     `<!-- chat-doctor:v1 thread=<12hex> msgs=<id1,id2,...> fp=<12hex> -->`
     发布前脚本实时拉取 GitHub 仓库最新 Issue 及评论，若任意 `msg_id` 或 `fp` 已存在，直接中止（exit 2），**禁止绕过防重锁**。
   - **第二层（同会话跟进判定）**：同一私聊房间后续新增用户消息时（状态 `FOLLOWUP_ON_EXISTING`），优先判断是否为已有 Issue 的补充信息——若是则走 `comment-issue` 追加评论并带标记，只有确认属于完全独立的新问题时才新建 Issue。
   - **第三层（跨用户语义防重）**：逐条比对 GitHub 当前全部 `OPEN` 及近 45 天 `CLOSED` Issue，并核对最新 `git log`：
     - 已有未关闭同款 Issue → **不新开重复单**，改用 `comment-issue` 附补充反馈与标记；
     - 已在新版本修复且用户停留在旧版 → 记录跳过依据，不盲目建单。
4. **强隐私边界（公开仓库防泄密）**：
   - `CeuiLiSA/Pixiv-Shaft` 为公开仓库。**绝不在 Issue 标题或正文中暴露用户的 Pixiv UID、`匿名_<uid>`、`room_id`、`client_id` 或用户浏览/收藏记录**；只标注「App 内私聊反馈」及可选的 `平台 / App 版本`。
   - 自动检查并脱敏用户消息中误贴的 token、cookie、邮箱、手机号或密钥。
5. **默认先审后发**：
   - 默认在展示分诊清单与 `--dry-run` 预检结果后，等用户确认再真正调用 GitHub 写入；若用户本次指令明确要求「直接发 / 自动同步成 issue」，则在 `--dry-run` 全绿通过后直接发布。

---

## Phase 1 — 只读拉取私聊与 GitHub 现状

直接运行零依赖配套脚本 [chat_doctor.mjs](./scripts/chat_doctor.mjs)：

```bash
# 拉取未同步的私聊反馈候选 + GitHub 现有 Open Issue 与精确/语义去重提示
node .agents/skills/chat-doctor/scripts/chat_doctor.mjs scan

# 需要查看完整 JSON 或连同已同步会话一起审计时
node .agents/skills/chat-doctor/scripts/chat_doctor.mjs scan --include-synced --json
```

- 常用可选参数：
  - `--since-days <N>`：仅看近 N 天有用户消息的反馈（默认覆盖服务端 30 天保留期内全部留存消息）。
  - `--gap-hours <N>`：同一房间内拆分不同轮次（episode）的静默间隔阈值，默认 `24` 小时。
  - `--include-ignored`：连同本地忽略表中的纯噪音消息一并列出。
  - `--ssh-host <host>` / `--dev-uid <uid>` / `--repo <owner/name>`：覆盖默认目标。
- 若 `ssh shaft-v2`、`gh auth status` 或网络报错，直接停止并如实报告，不绕过权限限制。

---

## Phase 2 — 分诊、合并与语义去重

逐条阅读 `scan` 输出的每个候选 episode，结合上下文做出明确处置：

1. **先通读整轮消息再定性**：
   - 用户经常连续发 3–6 条短消息，并可能在后面自我更正（例如先说「自动快照炸了」，10 分钟后更正「不对，是离线收藏快照补齐」）。**以用户更正后的完整语义为准**，不要只截取第一句。
   - 若同一轮里混杂两个完全独立的 bug / 需求，可拆分成两条独立 Issue，分别只传各自对应的 `--msgs` 子集（切勿重叠，也切勿把同一轮的普通寒暄漏在外面形成悬挂消息）。
   - 若用户附带了私聊图片（`attachments > 0`），由于聊天媒体签名链接短时失效且涉及用户私图，不直接贴外链，在 Issue 正文中注明「用户私聊附带了 N 张截图（需在 App 私聊记录中对照）」。
2. **分类决策（四选一）**：
   - **`新建 Issue`**：明确的 bug report（标 `bug`）或具体可落地的产品/功能建议（标 `enhancement`），且 GitHub 无同款未关闭 Issue。
   - **`追加评论到 #N`**：
     - 同一会话对已有 Issue `#N` 的补充说明（`FOLLOWUP_ON_EXISTING`），或
     - 与 GitHub 上已存在的未关闭 Issue `#N` 属于**同一问题/需求**（跨用户语义重复）。
     统一走 `comment-issue` 追加摘要并写入 `chat-doctor:v1` 标记，彻底关闭该批消息的重复风险。
   - **`忽略噪音`**：纯寒暄、致谢、单表情、开发者自测、或开发者已在私聊中当场答复完毕且无后续开发项的提问。经确认后可用 `ignore` 记入本地忽略表，避免后续每次 `scan` 反复出现。
   - **`暂缓 / 需澄清`**：信息过稀（如只有「闪退了」「加载不出来」且无截图/上下文）或疑似已在最新 `classic` 提交中修复（先用 `git log --oneline -n 30` 核对），标注原因交用户决定。
3. **标签约束**：
   - 仅使用 `CeuiLiSA/Pixiv-Shaft` 现有标签（最常用 `bug`、`enhancement`；极少数需公开追踪的疑问用 `question`）。脚本会实时校验标签合法性。

---

## Phase 3 — 编写脱敏 Issue / 评论草稿并跑 `--dry-run` 预检

将每条待发布正文写入临时文件（例如 `/tmp/chat-doctor-draft-1.md`），遵循精简、信息完整的中文格式：

### 新建 Bug Report 推荐模板

```markdown
> 来源：Shaft App 内「联系开发者」私聊反馈

### 环境信息
- 平台 / 版本：Android / Shaft 4.9.15（如未查到填「未知」）
- 反馈时间：2026-12-20（UTC+8）

### 问题描述
<用 1-3 句清晰概括症状、触发入口与用户补充更正后的真实问题>

### 原始反馈摘录
> <按时间顺序摘录脱敏后的关键原话>

### 补充说明
- 附件：无（或：用户私聊附带了 N 张截图，需在 App 私聊中查看）
- 关联作品 ID：<若消息带 illust_id 则列出，否则省略>
```

### 新建 Feature Request 推荐模板

```markdown
> 来源：Shaft App 内「联系开发者」私聊反馈

### 环境信息
- 平台 / 版本：Android / Shaft 4.9.15
- 反馈时间：2026-12-18（UTC+8）

### 需求背景与诉求
<条理化列出用户场景与具体建议点>

### 原始反馈摘录
> <脱敏后的关键原话>
```

### 追加评论推荐模板（同会话跟进 / 跨用户同款反馈）

```markdown
> 来自 Shaft App 内「联系开发者」私聊的补充反馈（Android / Shaft 4.9.15，2026-12-20）

- 补充内容：<整理后的新信息 / 复现细节 / +1 反馈要点>
- 附件：无（或注明附带 N 张私聊截图）
```

写完草稿后，**每一条都先执行 `--dry-run` 预检**（实时校验 GitHub 防重锁、标签、以及隐私/密钥守卫）：

```bash
# 预检新建 Issue（必须传 scan 输出的 thread / msgs / fp）
node .agents/skills/chat-doctor/scripts/chat_doctor.mjs create-issue \
  --title "画质增强处理后输出纯黑图片" \
  --body-file /tmp/chat-doctor-draft-1.md \
  --label bug \
  --thread "<12hex>" \
  --msgs "1515" \
  --fp "<12hex>" \
  --dry-run

# 预检追加评论
node .agents/skills/chat-doctor/scripts/chat_doctor.mjs comment-issue \
  --issue 1463 \
  --body-file /tmp/chat-doctor-comment-1.md \
  --thread "<12hex>" \
  --msgs "1510" \
  --fp "<12hex>" \
  --dry-run
```

---

## Phase 4 — 确认与正式发布

1. **展示分诊清单等待用户确认**（除非用户已明确授权直接发布）：
   - 表格列清：序号、动作（`新建 Issue` / `追加评论 #N` / `跳过/忽略`）、拟定标题、标签、关键摘要、对应 `msgs`、语义去重核对结论。
2. **正式执行发布**（去掉 `--dry-run`）：
   - 脚本在正式调用 `gh issue create` / `gh issue comment` 前会再次实时查询 GitHub 校验防重锁，并自动在正文末尾追加标准 `<!-- chat-doctor:v1 ... -->` 标记。
   - **禁止直接手敲 `gh issue create` 绕过 `chat_doctor.mjs`**，否则缺失防重标记会导致下次运行重复建单。
3. **可选清理纯噪音**：
   ```bash
   node .agents/skills/chat-doctor/scripts/chat_doctor.mjs ignore \
     --msgs "1650" \
     --thread "<12hex>" \
     --reason "纯致谢/非反馈"
   ```
4. 发布完毕后顺手删除 `/tmp/chat-doctor-*.md` 临时草稿，并可再跑一次 `scan` 验证目标消息均已转为已同步（`candidates=0`）。

---

## Phase 5 — 收尾汇报

每次运行结束按以下顺序给出简洁汇总：

1. **扫描概览**：拉取时间、扫描私聊房数、已同步/跳过数、本次处理条数。
2. **已创建 / 已追加清单**：每条给出完整可点击的 GitHub 链接（如 `https://github.com/CeuiLiSA/Pixiv-Shaft/issues/1470`）、标题、标签、对应消息 ID，以及是否含未上传的私聊截图提示。
3. **跳过 / 忽略清单**：逐条写明排除依据（已同步 `#N` / 与 `#M` 重复 / 开发者自测 / 纯寒暄等）。
4. **复检结果**：确认二次 `scan` 无残留重复风险。
