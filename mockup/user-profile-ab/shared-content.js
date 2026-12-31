/*
 * Shared content renderers (all 10 Pixiv/Shaft tabs + interactive overlays & sheets)
 * used by both Variant A and Variant B phone instances.
 */

window.SHAFT_SHARED = (() => {
  const D = window.SHAFT_DATA;

  function icon(name, cls = '') {
    return `<svg class="ico ${cls}" aria-hidden="true"><use href="#i-${name}"/></svg>`;
  }

  function escapeHtml(str) {
    return String(str ?? '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  function socialGlyph(key) {
    switch (key) {
      case 'twitter': return '𝕏';
      case 'youtube': return '▶';
      case 'instagram': return 'IG';
      case 'pawoo': return 'P';
      case 'github': return 'GH';
      default: return '↗';
    }
  }

  function formatBioHtml(text) {
    const safe = escapeHtml(text);
    return safe.replace(/(https?:\/\/[^\s<]+)/g, '<a href="javascript:void(0)" data-open-url="$1">$1</a>');
  }

  function tileImgHtml(tile, alt, cls = '') {
    const [c, r] = tile;
    return `<img class="${cls}" data-tile="${c},${r}" alt="${escapeHtml(alt)}" style="${D.tileBgStyle(c, r)}" src="data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7">`;
  }

  function hydrateTiles(container) {
    const imgs = container.querySelectorAll('img[data-tile]');
    imgs.forEach((img) => {
      if (img.dataset.hydrated === '1') return;
      const parts = img.dataset.tile.split(',').map(Number);
      D.getTileUrl(parts[0], parts[1]).then((url) => {
        if (url && img.isConnected) {
          img.src = url;
          img.style.backgroundImage = 'none';
          img.dataset.hydrated = '1';
        }
      });
    });
  }

  function renderWorkGrid(items, state, variant) {
    const colsClass = variant === 'b' && state.gridCols === 3 ? 'cols-3' : '';
    const filtered = state.activeTag
      ? items.filter((it) => (it.tags || []).some((t) => t === state.activeTag))
      : items;
    const list = filtered.length > 0 ? filtered : items;

    const activeStrip = state.activeTag
      ? `<div class="active-tag-strip">
          <span>已按标签筛选：#${escapeHtml(state.activeTag)}（命中 ${filtered.length || items.length} 件）</span>
          <button type="button" class="active-tag-clear" data-action="clear-tag">清除</button>
        </div>`
      : '';

    const renderCard = (it) => {
      const bm = state.bookmarks.has(it.id);
      const ratio = colsClass ? '1/1' : (it.ratio || '3/4');
      return `<article class="work-tile" data-action="preview-work" data-work-id="${it.id}" data-tile="${it.tile[0]},${it.tile[1]}" data-title="${escapeHtml(it.title)}">
        <div class="work-img-box" style="aspect-ratio:${ratio}">
          ${tileImgHtml(it.tile, it.title)}
          ${it.ugoira ? `<span class="work-ugoira-badge">GIF</span>` : ''}
          ${it.pages > 1 ? `<span class="work-page-badge tnum">${icon('layers', 'ico-xs')}${it.pages}P</span>` : ''}
          <button type="button" class="work-heart-btn ${bm ? 'bookmarked' : ''}" data-action="toggle-bookmark" data-work-id="${it.id}" aria-label="${bm ? '取消收藏' : '收藏作品'}">
            ${icon('heart', 'ico-sm')}
          </button>
        </div>
        <div class="work-meta-foot">
          <div class="work-title">${escapeHtml(it.title)}</div>
          <div class="work-likes tnum">${icon('heart', 'ico-xs')} ${D.formatShortK(it.likes + (bm ? 1 : 0))}</div>
        </div>
      </article>`;
    };

    if (colsClass) {
      return `${activeStrip}<div class="work-masonry ${colsClass}">${list.map(renderCard).join('')}</div>`;
    }

    // True 2-column staggered waterfall matching Android StaggeredGridLayoutManager
    const leftCol = [];
    const rightCol = [];
    list.forEach((it, i) => {
      (i % 2 === 0 ? leftCol : rightCol).push(renderCard(it));
    });
    return `${activeStrip}<div class="work-masonry">
      <div class="work-col">${leftCol.join('')}</div>
      <div class="work-col">${rightCol.join('')}</div>
    </div>`;
  }

  function renderWorkTagBar(variant, category, state) {
    const sampleTags = category === 'MANGA'
      ? [
          { raw: 'オリジナル漫画', trans: '原创漫画' },
          { raw: '日常', trans: '日常' },
          { raw: '4コマ', trans: '四格' },
          { raw: '学園', trans: '校园' },
          { raw: '短編', trans: '短篇' },
        ]
      : category === 'NOVEL'
        ? [
            { raw: 'オリジナル小説', trans: '原创小说' },
            { raw: '青春', trans: '青春' },
            { raw: '幻想', trans: '幻想' },
            { raw: '日常', trans: '日常' },
            { raw: 'SF', trans: '科幻' },
          ]
        : [
            { raw: 'オリジナル', trans: '原创' },
            { raw: '背景', trans: '风景' },
            { raw: '星空', trans: '星空' },
            { raw: '女の子', trans: '女孩' },
            { raw: '夏', trans: '夏日' },
            { raw: '幻想', trans: '幻想' },
            { raw: '夕暮れ', trans: '黄昏' },
          ];

    if (variant === 'a') {
      const chips = sampleTags.map((t) => `
        <button type="button" class="va-tag-chip ${state.activeTag === t.raw ? 'selected' : ''}" data-action="select-tag" data-tag="${escapeHtml(t.raw)}">
          <span>${escapeHtml(t.raw)}</span>
          ${t.trans && t.trans !== t.raw ? `<span class="tag-trans">${escapeHtml(t.trans)}</span>` : ''}
        </button>`).join('');
      return `<div class="va-tag-flow" aria-label="高频标签筛选">
        ${chips}
        <button type="button" class="va-tag-chip adv-search" data-action="open-tag-sheet" data-category="${category}">
          ${icon('filter', 'ico-xs')}<span>高级搜索</span>
        </button>
      </div>`;
    }

    // Variant B: single-row horizontal swipeable tag ribbon + pinned search pill + 2/3-col toggle
    const chips = sampleTags.map((t) => `
      <button type="button" class="vb-tag-pill ${state.activeTag === t.raw ? 'selected' : ''}" data-action="select-tag" data-tag="${escapeHtml(t.raw)}">
        <span>${escapeHtml(t.trans || t.raw)}</span>
      </button>`).join('');
    const showDensity = category === 'ILLUST' || category === 'MANGA';
    return `<div class="vb-works-toolbar" aria-label="作品筛选与密度">
      <div class="vb-tags-scroller">${chips}</div>
      <div class="vb-toolbar-actions">
        <button type="button" class="vb-tool-pill" data-action="open-tag-sheet" data-category="${category}">
          ${icon('search', 'ico-xs')}<span>全部标签</span>
        </button>
        ${showDensity ? `<button type="button" class="vb-density-btn" data-action="toggle-grid-cols" title="切换双列/三列" aria-label="切换作品列数">
          ${icon(state.gridCols === 3 ? 'grid2' : 'grid3', 'ico-sm')}
        </button>` : ''}
      </div>
    </div>`;
  }

  function renderNovelList(novels) {
    return `<div class="novel-list">${novels.map((n) => `
      <article class="novel-row" data-action="toast" data-msg="打开小说：${escapeHtml(n.title)}">
        <div class="novel-cover">${tileImgHtml(n.tile, n.title)}</div>
        <div class="novel-body">
          ${n.series ? `<div class="novel-series-tag">系列 · ${escapeHtml(n.series)}</div>` : ''}
          <div class="novel-title">${escapeHtml(n.title)}</div>
          <div class="novel-meta tnum">${n.chars.toLocaleString()} 字 · 约 ${n.mins} 分钟 · ${n.date}</div>
          <div class="novel-excerpt">${escapeHtml(n.excerpt)}</div>
          ${n.progress > 0 ? `
            <div class="novel-progress-pill ${n.progress >= 100 ? 'done' : ''}">
              <div class="novel-progress-fill" style="width:${n.progress}%"></div>
              <span>${n.progress >= 100 ? '✓ 已读完' : '继续阅读'}</span>
              <span class="tnum">${n.progress}%</span>
            </div>` : ''}
        </div>
      </article>`).join('')}</div>`;
  }

  function renderSeriesList(list, kind) {
    return `<div class="series-list">${list.map((s) => `
      <article class="series-card" data-action="toast" data-msg="打开${kind === 'manga' ? '漫画' : '小说'}系列：${escapeHtml(s.title)}">
        <div class="series-stack">
          <div class="series-page-back"></div>
          <div class="series-page-mid"></div>
          <div class="series-cover">${tileImgHtml(s.tile, s.title)}</div>
        </div>
        <div class="series-body">
          <div class="series-eyebrow">
            <span class="status-dot ${s.status === '已完结' ? 'done' : ''}"></span>
            <span>${kind === 'manga' ? '漫画系列' : `小说系列 · ${s.status || '连载中'}`}</span>
          </div>
          <div class="series-title">${escapeHtml(s.title)}</div>
          <div class="series-caption">${escapeHtml(s.caption)}</div>
          <div class="series-meta tnum">
            <span>共 ${s.count} 篇</span>
            ${s.totalChars ? `<span>· ${s.totalChars}</span>` : ''}
            ${s.duration ? `<span>· ${s.duration}</span>` : ''}
            <span>· ${escapeHtml(s.updated)}</span>
          </div>
        </div>
      </article>`).join('')}</div>`;
  }

  function renderCommunityBanner(persona, state, isArtlist) {
    if (persona.isSelf) {
      return `<div class="community-banner">
        <div class="community-banner-copy">
          <div class="community-banner-title">${isArtlist ? '管理我的公开画单' : '发布新的广场动态'}</div>
          <div class="community-banner-desc">${isArtlist ? '把喜爱的作品策展成主题画单，供同好收藏' : '分享创作过程、画材体验与作品推荐'}</div>
        </div>
        <button type="button" class="community-banner-btn tonal" data-action="toast" data-msg="${isArtlist ? '打开创建画单页' : '打开广场发帖页'}">
          ${isArtlist ? '创建画单' : '去发帖'}
        </button>
      </div>`;
    }
    const cf = state.communityFollowing;
    return `<div class="community-banner">
      <div class="community-banner-copy">
        <div class="community-banner-title">${cf ? '已关注社区动态' : '关注这位同好'}</div>
        <div class="community-banner-desc">${cf ? '新画单更新与广场动态将推送至社区信息流' : '第一时间收到 TA 的画单更新与广场帖子'}</div>
      </div>
      <button type="button" class="community-banner-btn ${cf ? 'muted' : ''}" data-action="toggle-community-follow">
        ${cf ? '已关注' : '关注同好'}
      </button>
    </div>`;
  }

  function renderInfoTab(persona, state) {
    const u = persona.user;
    const p = persona.profile;
    const bioText = state.bioTranslated ? u.bioTranslated : u.bioOriginal;

    const detailItems = [
      { label: 'User ID', val: String(u.id), copy: String(u.id) },
      { label: 'Account', val: `@${u.account}`, copy: u.account },
      p.gender ? { label: '性别', val: p.gender } : null,
      p.region ? { label: '地区', val: p.region } : null,
      p.birthday ? { label: '生日', val: p.birthday } : null,
      p.job ? { label: '职业', val: p.job } : null,
      { label: '会员状态', val: u.isPremium ? '★ Pixiv Premium' : 'Standard', gold: u.isPremium },
      { label: '约稿状态', val: u.isAcceptRequest ? '接受约稿中' : '未开放约稿' },
      { label: 'Pixiv 主页链接', val: p.pixivUrl, url: p.pixivUrl, full: true },
    ].filter(Boolean);

    const socialsHtml = persona.socials.length > 0
      ? `<div>
          <div class="v3-info-card-head" style="margin-bottom:8px;padding:0 2px;">
            <div class="v3-info-title">社交与外链（${persona.socials.length}）</div>
          </div>
          <div class="v3-seg-list">
            ${persona.socials.map((s) => `
              <button type="button" class="v3-seg-row" data-open-url="${escapeHtml(s.url)}">
                <span class="social-badge-ico ${escapeHtml(s.key)}">${socialGlyph(s.key)}</span>
                <div class="v3-seg-row-copy">
                  <div class="v3-seg-row-title">${escapeHtml(s.label)}</div>
                  <div class="v3-seg-row-sub">${escapeHtml(s.platform)} · ${escapeHtml(s.url.replace(/^https?:\/\//, ''))}</div>
                </div>
                ${icon('chevron', 'ico-sm')}
              </button>`).join('')}
          </div>
        </div>`
      : '';

    const workspaceHtml = persona.workspace.length > 0
      ? `<section class="v3-info-card">
          <button type="button" class="v3-info-card-head" data-action="toggle-workspace" aria-expanded="${state.workspaceOpen}">
            <div class="v3-info-title">创作环境 Workspace（${persona.workspace.length}）</div>
            <span style="display:inline-flex;transform:rotate(${state.workspaceOpen ? '90deg' : '0deg'});transition:transform 200ms;color:var(--muted);">
              ${icon('chevron', 'ico-sm')}
            </span>
          </button>
          ${state.workspaceOpen ? `
            <div class="v3-detail-grid">
              ${persona.workspace.map((w) => `
                <div class="v3-detail-cell ${w.full ? 'full' : ''}">
                  <span class="v3-detail-label">${escapeHtml(w.key)}</span>
                  <span class="v3-detail-val">${escapeHtml(w.value)}</span>
                </div>`).join('')}
            </div>` : ''}
        </section>`
      : '';

    const muteHtml = !persona.isSelf
      ? `<div class="mute-card-row">
          <div>
            <div style="font-size:13.5px;font-weight:700;color:var(--ink);">屏蔽该画师的作品</div>
            <div style="font-size:11.5px;color:var(--muted);margin-top:2px;">在推荐、搜索与榜单中隐藏其作品（本地规则）</div>
          </div>
          <button type="button" class="v3-switch" role="switch" aria-checked="${state.isMuted}" data-action="toggle-mute" aria-label="屏蔽该画师的作品"></button>
        </div>`
      : '';

    return `<div class="info-tab-wrap">
      <section class="v3-info-card">
        <div class="v3-info-card-head">
          <div class="v3-info-title">个人简介</div>
          <button type="button" class="va-micro-pill ${state.bioTranslated ? 'active' : ''}" data-action="toggle-translate">
            ${icon('translate', 'ico-xs')}<span>${state.bioTranslated ? '查看原文' : '翻译简介'}</span>
          </button>
        </div>
        <div class="v3-info-bio-text">${formatBioHtml(bioText)}</div>
      </section>

      ${socialsHtml}

      <section class="v3-info-card">
        <div class="v3-info-card-head">
          <div class="v3-info-title">画师档案</div>
        </div>
        <div class="v3-detail-grid">
          ${detailItems.map((it) => `
            <div class="v3-detail-cell ${it.full ? 'full' : ''} ${(it.copy || it.url) ? 'clickable' : ''}"
              ${it.copy ? `data-action="copy-text" data-copy="${escapeHtml(it.copy)}" data-label="${escapeHtml(it.label)}"` : ''}
              ${it.url ? `data-open-url="${escapeHtml(it.url)}"` : ''}>
              <span class="v3-detail-label">${escapeHtml(it.label)}</span>
              <span class="v3-detail-val tnum ${it.url ? 'link' : ''} ${it.gold ? 'gold' : ''}">${escapeHtml(it.val)}</span>
            </div>`).join('')}
        </div>
      </section>

      ${workspaceHtml}
      ${muteHtml}
    </div>`;
  }

  function renderTabPanel(tabKey, persona, state, variant) {
    switch (tabKey) {
      case 'ILLUST':
        return renderWorkTagBar(variant, 'ILLUST', state) + renderWorkGrid(D.ILLUSTS_MAIN, state, variant);
      case 'MANGA':
        return renderWorkTagBar(variant, 'MANGA', state) + renderWorkGrid(D.MANGA_MAIN, state, variant);
      case 'MANGA_SERIES':
        return renderSeriesList(D.MANGA_SERIES, 'manga');
      case 'NOVEL':
        return renderWorkTagBar(variant, 'NOVEL', state) + renderNovelList(D.NOVELS_MAIN);
      case 'NOVEL_SERIES':
        return renderSeriesList(D.NOVEL_SERIES, 'novel');
      case 'COLLECTION': {
        const isNovel = state.collectionSeg === 'novel';
        return `<div class="collection-seg-wrap">
          <div class="wit-seg-control" role="tablist" aria-label="收藏类型">
            <button type="button" class="wit-seg-item" role="tab" aria-selected="${!isNovel}" data-action="collection-seg" data-seg="illust">插画 / 漫画收藏</button>
            <button type="button" class="wit-seg-item" role="tab" aria-selected="${isNovel}" data-action="collection-seg" data-seg="novel">小说收藏</button>
          </div>
        </div>
        ${isNovel ? renderNovelList(D.COLLECTION_NOVELS) : renderWorkGrid(D.COLLECTION_ILLUSTS, state, variant)}`;
      }
      case 'ARTLIST':
        return renderCommunityBanner(persona, state, true) + `<div class="artlist-list">
          ${D.ARTLISTS.map((al) => {
            const saved = state.savedArtlists.has(al.id);
            return `<article class="artlist-card">
              <div class="artlist-top">
                <div class="artlist-stack">
                  <div class="layer-2">${tileImgHtml(al.covers[1], al.name)}</div>
                  <div class="layer-1">${tileImgHtml(al.covers[0], al.name)}</div>
                </div>
                <div class="artlist-info">
                  <div class="artlist-head-row">
                    <div class="artlist-name">${escapeHtml(al.name)}</div>
                    <button type="button" class="artlist-save-btn ${saved ? 'saved' : ''}" data-action="toggle-artlist-save" data-id="${al.id}" aria-label="${saved ? '取消收藏画单' : '收藏画单'}">
                      ${icon(persona.isSelf ? 'edit' : 'heart', 'ico-sm')}
                    </button>
                  </div>
                  <div class="artlist-pills tnum">
                    ${al.overlap > 0 && !persona.isSelf ? `<span class="artlist-ctx-pill">重合 ${al.overlap} 幅</span>` : `<span class="artlist-ctx-pill">画单 #${al.id}</span>`}
                    <span>${al.workCount} 作品 · ${al.saveCount + (saved ? 1 : 0)} 收藏</span>
                    <span>· ${al.updated}</span>
                  </div>
                </div>
              </div>
              <div class="artlist-desc-bar">${escapeHtml(al.desc)}</div>
            </article>`;
          }).join('')}
        </div>`;
      case 'PLAZA':
        return renderCommunityBanner(persona, state, false) + D.PLAZA_POSTS.map((post) => {
          const liked = state.likedPosts.has(post.id);
          return `<article class="plaza-post">
            <div class="plaza-head">
              <div class="plaza-meta">
                <span class="plaza-topic">${escapeHtml(post.topic)}</span>
                <span>${post.time}</span>
              </div>
              <span style="font-size:11px;color:var(--muted);" class="tnum">${post.comments} 条评论</span>
            </div>
            <div class="plaza-text">${escapeHtml(post.text)}</div>
            <div class="plaza-imgs n${post.images.length}">
              ${post.images.map((t) => tileImgHtml(t, post.topic)).join('')}
            </div>
            <div class="plaza-reactions">
              <button type="button" class="react-pill ${liked ? 'active' : ''}" data-action="toggle-post-like" data-id="${post.id}">
                ${icon('heart', 'ico-xs')}<span class="tnum">${post.likes + (liked ? 1 : 0)}</span>
              </button>
              ${post.reactions.map((r, idx) => {
                const key = `${post.id}:${idx}`;
                const active = state.postReactions.has(key);
                return `<button type="button" class="react-pill ${active ? 'active' : ''}" data-action="toggle-post-react" data-key="${key}">
                  <span>${r.emoji}</span><span class="tnum">${r.count + (active ? 1 : 0)}</span>
                </button>`;
              }).join('')}
            </div>
          </article>`;
        }).join('');
      case 'REQUEST':
        return `<div class="request-list">
          ${D.REQUEST_PLANS.map((plan) => `
            <article class="request-card" data-action="toast" data-msg="打开约稿方案详情：${escapeHtml(plan.title)}">
              <div class="request-top">
                <div class="request-thumb">${tileImgHtml(plan.sample, plan.title)}</div>
                <div style="flex:1;min-width:0;">
                  <div class="request-title">${escapeHtml(plan.title)}</div>
                  <div class="request-price-row">
                    <span class="request-price tnum">${plan.price}</span>
                    <span class="request-slot">${plan.slots}</span>
                  </div>
                </div>
              </div>
              <div class="request-desc">${escapeHtml(plan.desc)}</div>
              <div class="request-flags">
                ${plan.flags.map((f, i) => `<span class="request-flag ${i > 1 ? 'neutral' : ''}">${escapeHtml(f)}</span>`).join('')}
                <span class="request-flag neutral">${escapeHtml(plan.delivery)}</span>
              </div>
            </article>`).join('')}
        </div>`;
      case 'INFO':
        return renderInfoTab(persona, state);
      default:
        return '';
    }
  }

  function renderMoreMenuItems(persona, state) {
    const hasIllust = persona.profile.totalIllusts > 0;
    const hasManga = persona.profile.totalManga > 0;
    const folderCount = state.folders.filter((f) => f.checked).length;

    const items = [];
    if (!persona.isSelf) {
      items.push(`<button type="button" class="glass-menu-item" data-action="open-folder-sheet">
        ${icon('folder', 'ico-sm')}<span>加入文件夹</span>${folderCount > 0 ? `<span class="glass-menu-badge tnum">${folderCount}</span>` : ''}
      </button>`);
      if (state.isFollowed) {
        items.push(`<button type="button" class="glass-menu-item" data-action="toggle-follow-restrict">
          ${icon('lock', 'ico-sm')}<span>${state.followRestrict === 'private' ? '转为公开关注' : '转为悄悄关注'}</span>
        </button>`);
      }
      items.push('<div class="glass-menu-divider"></div>');
    }
    if (hasIllust || hasManga) {
      items.push(`<button type="button" class="glass-menu-item" data-action="open-jump-sheet">
        ${icon('calendar', 'ico-sm')}<span>按日期 / 偏移跳转作品…</span>
      </button>`);
    }
    items.push(`<button type="button" class="glass-menu-item" data-action="toast" data-msg="打开「相关推荐画师」列表">
      ${icon('users', 'ico-sm')}<span>相关用户</span>
    </button>`);
    items.push(`<button type="button" class="glass-menu-item" data-action="toast" data-msg="打开 Shaft 珍藏库 · 该画师全量归档">
      ${icon('spark', 'ico-sm')}<span>Shaft 珍藏库作品</span>
    </button>`);
    if (hasIllust || hasManga) {
      items.push(`<button type="button" class="glass-menu-item" data-action="toast" data-msg="已加入批量抓取队列：${escapeHtml(persona.user.name)}">
        ${icon('download', 'ico-sm')}<span>批量下载全部作品</span>
      </button>`);
    }
    items.push(`<button type="button" class="glass-menu-item" data-action="toast" data-msg="打开本地下载管理">
      ${icon('layers', 'ico-sm')}<span>下载管理</span>
    </button>`);
    items.push('<div class="glass-menu-divider"></div>');
    items.push(`<button type="button" class="glass-menu-item" data-action="toggle-pin">
      ${icon('pin', 'ico-sm')}<span>${state.isPinned ? '取消置顶画师' : '置顶画师'}</span>
    </button>`);
    items.push(`<button type="button" class="glass-menu-item" data-action="toast" data-msg="已创建桌面快捷方式：${escapeHtml(persona.user.name)}">
      ${icon('share', 'ico-sm')}<span>添加到桌面</span>
    </button>`);
    if (!persona.isSelf) {
      items.push('<div class="glass-menu-divider"></div>');
      items.push(`<button type="button" class="glass-menu-item danger" data-action="toggle-mute">
        ${icon('ban', 'ico-sm')}<span>${state.isMuted ? '取消屏蔽画师作品' : '屏蔽该画师作品'}</span>
      </button>`);
      items.push(`<button type="button" class="glass-menu-item danger" data-action="toast" data-msg="打开 Pixiv 官方拉黑二次确认弹窗">
        ${icon('shield', 'ico-sm')}<span>Pixiv 官方拉黑</span>
      </button>`);
    }
    return items.join('');
  }

  function renderTagSearchSheetBody(query) {
    const q = (query || '').trim().toLowerCase();
    const list = q
      ? D.ALL_TAGS_CATALOG.filter((t) => t.raw.toLowerCase().includes(q) || t.trans.toLowerCase().includes(q))
      : D.ALL_TAGS_CATALOG;

    const rows = list.length > 0
      ? `<div class="v3-seg-list">
          ${list.map((t) => `
            <button type="button" class="tag-search-row" data-action="pick-sheet-tag" data-tag="${escapeHtml(t.raw)}">
              <div style="min-width:0;">
                <div style="font-size:13.5px;font-weight:700;color:var(--ink);">${escapeHtml(t.trans || `#${t.raw}`)}</div>
                ${t.trans && t.trans !== t.raw ? `<div style="font-size:11.5px;color:var(--muted);">#${escapeHtml(t.raw)}</div>` : ''}
              </div>
              <span class="tag-search-count tnum">${t.count}</span>
            </button>`).join('')}
        </div>`
      : `<div style="text-align:center;padding:36px 16px;color:var(--muted);font-size:13px;">没有匹配的标签</div>`;

    return `<div class="sheet-search-box">
      ${icon('search', 'ico-sm')}
      <input type="search" class="tag-sheet-input" value="${escapeHtml(query || '')}" placeholder="搜索日文原标签或中文译名（共 ${D.ALL_TAGS_CATALOG.length} 项）">
    </div>${rows}`;
  }

  function renderFolderSheetBody(state) {
    return `<p style="font-size:12.5px;color:var(--muted);margin-bottom:12px;">可同时收纳至多个云端拟物文件夹，不影响 Pixiv 关注状态。</p>
      ${state.folders.map((f) => `
        <button type="button" class="folder-row ${f.checked ? 'checked' : ''}" data-action="toggle-folder" data-folder-id="${f.id}">
          <span class="folder-swatch" style="background:${f.color}"></span>
          <div style="min-width:0;">
            <div style="font-size:14px;font-weight:700;color:var(--ink);">${escapeHtml(f.name)}</div>
            <div style="font-size:11.5px;color:var(--muted);" class="tnum">${f.count + (f.checked ? 1 : 0)} 项内容</div>
          </div>
          <span class="folder-check">${icon('check', 'ico-xs')}</span>
        </button>`).join('')}`;
  }

  function renderJumpSheetBody(persona) {
    return `<p style="font-size:12.5px;color:var(--muted);margin-bottom:14px;">快速定位 ${escapeHtml(persona.user.name)} 的历史作品，支持按页码偏移或发布年份跳转。</p>
      <div class="v3-seg-list">
        <button type="button" class="v3-seg-row" data-action="toast" data-msg="跳转到 2025 年作品区间（偏移 #180）">
          <div class="v3-seg-row-copy"><div class="v3-seg-row-title">2025 年作品</div><div class="v3-seg-row-sub">约从第 180 件开始浏览</div></div>${icon('chevron', 'ico-sm')}
        </button>
        <button type="button" class="v3-seg-row" data-action="toast" data-msg="跳转到 2023 年作品区间（偏移 #640）">
          <div class="v3-seg-row-copy"><div class="v3-seg-row-title">2023 年作品</div><div class="v3-seg-row-sub">约从第 640 件开始浏览</div></div>${icon('chevron', 'ico-sm')}
        </button>
        <button type="button" class="v3-seg-row" data-action="toast" data-msg="跳转到最早投稿作品（偏移 #1600）">
          <div class="v3-seg-row-copy"><div class="v3-seg-row-title">最早期的投稿</div><div class="v3-seg-row-sub">直达画师出道初期作品</div></div>${icon('chevron', 'ico-sm')}
        </button>
      </div>`;
  }

  return {
    icon,
    escapeHtml,
    socialGlyph,
    formatBioHtml,
    tileImgHtml,
    hydrateTiles,
    renderTabPanel,
    renderMoreMenuItems,
    renderTagSearchSheetBody,
    renderFolderSheetBody,
    renderJumpSheetBody,
    renderInfoTab,
  };
})();
