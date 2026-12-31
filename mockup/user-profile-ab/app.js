/*
 * User Profile A/B Prototype Studio Controller
 * Mounts both Variant A (Editorial Bento Gallery) and Variant B (Cinematic Studio Canvas)
 * with complete live state, scroll-driven HARD frosted glass headers, long-press private follow,
 * live tab switching across all 10 tabs, tag search, folder picker, and theme/persona controls.
 */

(() => {
  const D = window.SHAFT_DATA;
  const S = window.SHAFT_SHARED;

  const globalCfg = {
    view: 'both', // 'both' | 'a' | 'b'
    theme: 'light',
    accent: 'violet',
    personaKey: 'full',
    viewport: '396', // '396' | '320' | '430' | '720'
    fontScale: 'normal',
    reducedMotion: false,
  };

  function createInitialState(persona) {
    const tabs = D.getTabsForPersona(persona);
    return {
      activeTab: tabs[0]?.key || 'ILLUST',
      activeTag: null,
      collectionSeg: 'illust',
      gridCols: 2,
      bioExpanded: false,
      bioTranslated: false,
      workspaceOpen: true,
      isFollowed: persona.user.isFollowed,
      followRestrict: persona.user.followRestrict || 'public',
      isMuted: persona.user.isMuted,
      isPinned: persona.user.isPinned,
      communityFollowing: persona.community.following,
      folders: D.FOLDERS_DEFAULT.map((f) => ({ ...f })),
      bookmarks: new Set(D.ILLUSTS_MAIN.filter((x) => x.bookmarked).map((x) => x.id).concat(D.COLLECTION_ILLUSTS.filter((x) => x.bookmarked).map((x) => x.id))),
      savedArtlists: new Set(D.ARTLISTS.filter((x) => x.saved).map((x) => x.id)),
      likedPosts: new Set(D.PLAZA_POSTS.filter((x) => x.liked).map((x) => x.id)),
      postReactions: new Set(['90421:0']),
      menuOpen: false,
      sheetKind: null, // 'tags' | 'folders' | 'jump' | 'quick-info'
      tagQuery: '',
    };
  }

  class PhoneInstance {
    constructor(variant, rootEl) {
      this.variant = variant;
      this.rootEl = rootEl;
      this.toastTimer = null;
      this.pressTimer = null;
      this.longPressHandled = false;
      this.persona = D.PERSONAS[globalCfg.personaKey];
      this.state = createInitialState(this.persona);
      this.renderFull();
      this.bindDelegatedEvents();
    }

    setPersona(personaKey) {
      this.persona = D.PERSONAS[personaKey];
      this.state = createInitialState(this.persona);
      this.renderFull();
    }

    getFollowLabel() {
      if (!this.state.isFollowed) return '关注';
      return this.state.followRestrict === 'private' ? '悄悄关注中' : '已关注';
    }

    showToast(msg) {
      const el = this.rootEl.querySelector('.phone-toast');
      if (!el) return;
      el.textContent = msg;
      el.classList.add('show');
      clearTimeout(this.toastTimer);
      this.toastTimer = setTimeout(() => el.classList.remove('show'), 2200);
    }

    renderVariantA() {
      const persona = this.persona;
      const u = persona.user;
      const p = persona.profile;
      const c = persona.community;
      const st = this.state;
      const tabs = D.getTabsForPersona(persona);
      const totalWorks = p.totalIllusts + p.totalManga + p.totalNovels;
      const folderCount = st.folders.filter((f) => f.checked).length;

      const metrics = persona.isSelf
        ? [
            { num: D.formatCompact(totalWorks), lbl: '全部作品', action: 'focus-works' },
            { num: D.formatCompact(p.totalFollowUsers), lbl: '关注', action: 'toast', msg: '打开 Pixiv 关注列表' },
            { num: D.formatCompact(c.followingCount), lbl: '社区关注', action: 'toast', msg: '打开社区关注列表' },
            { num: D.formatCompact(c.followerCount), lbl: '社区粉丝', action: 'toast', msg: '打开社区粉丝列表' },
          ]
        : [
            { num: D.formatCompact(totalWorks), lbl: '作品', action: 'focus-works' },
            { num: D.formatCompact(p.totalFollowUsers), lbl: '关注', action: 'toast', msg: `查看 ${u.name} 的关注列表` },
            { num: D.formatCompact(p.totalMypixivUsers), lbl: '好P友', action: 'toast', msg: `查看 ${u.name} 的好P友` },
            c.followerCount > 0 || c.artlistCount > 0 || c.plazaPostCount > 0
              ? { num: D.formatShortK(c.followerCount), lbl: '社区粉丝', action: 'jump-tab', tab: c.plazaPostCount > 0 ? 'PLAZA' : 'ARTLIST' }
              : { num: D.formatCompact(p.totalBookmarksPublic), lbl: '公开收藏', action: 'jump-tab', tab: 'COLLECTION' },
          ];

      const badges = [];
      if (u.isPremium) badges.push(`<span class="va-chip-badge gold">★ Premium</span>`);
      if (!persona.isSelf && u.followedBack) badges.push(`<span class="va-chip-badge accent">互相关注</span>`);
      if (u.isMypixiv) badges.push(`<span class="va-chip-badge">好P友</span>`);
      if (!persona.isSelf && c.followedBy) badges.push(`<span class="va-chip-badge accent">${st.communityFollowing ? '社区互关' : '社区关注了你'}</span>`);
      if (u.isAcceptRequest) {
        badges.push(`<button type="button" class="va-chip-badge request" data-action="jump-tab" data-tab="REQUEST">
          <span class="pulse-dot"></span><span>约稿开放中 · ${persona.requestSummary.minPrice} 起 ›</span>
        </button>`);
      }

      const bioText = st.bioTranslated ? u.bioTranslated : u.bioOriginal;

      return `
        <div class="status-bar" data-status-bar>
          <span class="tnum">09:41</span>
          <span class="camera-punch" aria-hidden="true"></span>
          <span class="status-bar-right tnum">5G · 96%</span>
        </div>

        <header class="va-topbar" data-topbar>
          <button type="button" class="va-nav-btn" data-action="toast" data-msg="返回上一页" aria-label="返回">
            ${S.icon('back', 'ico-sm')}
          </button>
          <div class="va-mini-identity">
            ${S.tileImgHtml(u.avatarTile, u.name, 'va-mini-avatar')}
            <span class="va-mini-name">${S.escapeHtml(u.name)}</span>
            ${!persona.isSelf ? `<button type="button" class="va-mini-follow ${st.isFollowed ? 'following' : ''}" data-action="toggle-follow">
              ${this.getFollowLabel()}
            </button>` : ''}
          </div>
          <div class="va-topbar-right">
            <button type="button" class="va-nav-btn" data-action="open-tag-sheet" data-category="ILLUST" aria-label="搜索画师全部标签" title="搜索画师全部标签">
              ${S.icon('search', 'ico-sm')}
            </button>
            <button type="button" class="va-nav-btn" data-action="toggle-menu" aria-label="更多操作">
              ${S.icon('more', 'ico-sm')}
            </button>
          </div>
        </header>

        <div class="phone-scroll" data-scroller>
          <div class="va-banner-stage" data-action="open-lightbox" data-src="${S.escapeHtml(u.bannerUrl || '')}" data-caption="${S.escapeHtml(u.bannerCaption)}">
            ${u.bannerUrl ? `<img class="va-banner-img" src="${u.bannerUrl}" alt="${S.escapeHtml(u.bannerCaption)}">` : ''}
            <div class="va-banner-top-scrim"></div>
            <div class="va-banner-bottom-fade"></div>
            ${u.bannerType === 'novel-fallback' ? `<span class="va-banner-fallback-chip">${S.icon('book', 'ico-xs')}<span>封面取自最新小说</span></span>` : ''}
          </div>

          <section class="va-identity-sheet">
            <div class="va-identity-top">
              <div class="va-avatar-wrap ${u.isPremium ? 'premium' : ''}" data-action="open-avatar-lightbox">
                ${u.isPremium ? '<div class="va-avatar-ring"></div>' : ''}
                ${S.tileImgHtml(u.avatarTile, u.name, 'va-avatar-img')}
                ${u.isPremium ? '<span class="va-premium-star" aria-label="Pixiv Premium">★</span>' : ''}
              </div>
              <div class="va-name-col">
                <div class="va-name-row">
                  <h2 class="va-display-name" data-action="copy-uid-or-name" title="轻点复制 UID / 长按复制昵称">${S.escapeHtml(u.name)}</h2>
                  ${u.isOfficial ? `<span class="va-official-pill">${S.icon('verified', 'ico-xs')}官方</span>` : ''}
                </div>
                <div class="va-handle-uid">
                  <span>@${S.escapeHtml(u.account)}</span>
                  <button type="button" class="va-uid-copy tnum" data-action="copy-text" data-copy="${u.id}" data-label="UID">
                    <span>UID ${u.id}</span>${S.icon('copy', 'ico-xs')}
                  </button>
                </div>
              </div>
            </div>

            ${badges.length > 0 ? `<div class="va-badges-row">${badges.join('')}</div>` : ''}

            ${st.isMuted ? `<div class="muted-banner">
              <div class="muted-banner-left">${S.icon('ban', 'ico-sm')}<span>已屏蔽该画师的作品，信息流中已自动隐藏</span></div>
              <button type="button" class="muted-unmute-btn" data-action="toggle-mute">解除</button>
            </div>` : ''}

            <div class="va-action-row">
              ${persona.isSelf
                ? `<button type="button" class="va-follow-btn self-cta" data-action="jump-tab" data-tab="INFO">
                    ${S.icon('user', 'ico-sm')}<span>查看完整个人档案</span>
                  </button>
                  <button type="button" class="va-icon-action" data-action="toast" data-msg="打开我的画单管理" aria-label="创建画单">
                    ${S.icon('plus', 'ico-sm')}
                  </button>`
                : `<button type="button" class="va-follow-btn ${st.isFollowed ? 'following' : ''}" data-action="follow-press" title="点按关注 / 长按切换悄悄关注">
                    ${S.icon(st.isFollowed ? (st.followRestrict === 'private' ? 'lock' : 'check') : 'plus', 'ico-sm')}
                    <span>${this.getFollowLabel()}</span>
                  </button>
                  ${u.canSendMessage ? `<button type="button" class="va-icon-action" data-action="toast" data-msg="进入与 ${S.escapeHtml(u.name)} 的私聊" aria-label="发私信">
                    ${S.icon('mail', 'ico-sm')}
                  </button>` : ''}
                  <button type="button" class="va-icon-action ${folderCount > 0 ? 'has-count' : ''}" data-action="open-folder-sheet" aria-label="收纳至文件夹">
                    ${S.icon('folder', 'ico-sm')}
                    ${folderCount > 0 ? `<span class="va-icon-count tnum">${folderCount}</span>` : ''}
                  </button>`}
            </div>

            <div class="va-metrics-bento" aria-label="核心统计">
              ${metrics.map((m) => `
                <button type="button" class="va-metric-cell" data-action="${m.action}" ${m.tab ? `data-tab="${m.tab}"` : ''} ${m.msg ? `data-msg="${S.escapeHtml(m.msg)}"` : ''}>
                  <span class="va-metric-num tnum">${m.num}</span>
                  <span class="va-metric-lbl">${m.lbl}</span>
                </button>`).join('')}
            </div>

            ${u.bioOriginal ? `<div class="va-bio-panel">
              <div class="va-bio-text ${st.bioExpanded ? '' : 'clamped'} ${st.bioTranslated ? 'translated' : ''}" data-action="toggle-bio">${S.formatBioHtml(bioText)}</div>
              <div class="va-bio-toolbar">
                <div class="va-bio-tools-left">
                  <button type="button" class="va-micro-pill" data-action="toggle-bio">
                    <span>${st.bioExpanded ? '收起简介' : '展开全部'}</span>
                  </button>
                  <button type="button" class="va-micro-pill ${st.bioTranslated ? 'active' : ''}" data-action="toggle-translate">
                    ${S.icon('translate', 'ico-xs')}<span>${st.bioTranslated ? '原文' : '翻译'}</span>
                  </button>
                </div>
                ${persona.socials.length > 0 ? `<div class="va-social-icons" aria-label="社交外链">
                  ${persona.socials.slice(0, 4).map((s) => `
                    <button type="button" class="va-social-dot" data-open-url="${S.escapeHtml(s.url)}" title="${S.escapeHtml(s.platform)}: ${S.escapeHtml(s.label)}">
                      ${S.socialGlyph(s.key)}
                    </button>`).join('')}
                  ${persona.socials.length > 4 ? `<button type="button" class="va-social-dot tnum" data-action="jump-tab" data-tab="INFO" title="查看全部社交链接">+${persona.socials.length - 4}</button>` : ''}
                </div>` : ''}
              </div>
            </div>` : ''}
          </section>

          <nav class="va-tabs-sticky" data-tabs-sticky aria-label="主页分区">
            <div class="va-tabs-scroll" role="tablist">
              ${tabs.map((t) => `
                <button type="button" class="va-tab" role="tab" aria-selected="${st.activeTab === t.key}" data-action="switch-tab" data-tab="${t.key}">
                  <span>${t.label}</span>
                  ${t.count != null && t.count > 0 ? `<span class="va-tab-count tnum">${D.formatShortK(t.count)}</span>` : ''}
                </button>`).join('')}
            </div>
          </nav>

          <main class="tab-panel-host" data-tab-host>
            ${S.renderTabPanel(st.activeTab, persona, st, 'a')}
          </main>
        </div>

        ${this.renderOverlays()}
      `;
    }

    renderVariantB() {
      const persona = this.persona;
      const u = persona.user;
      const p = persona.profile;
      const c = persona.community;
      const st = this.state;
      const tabs = D.getTabsForPersona(persona);
      const totalWorks = p.totalIllusts + p.totalManga + p.totalNovels;
      const folderCount = st.folders.filter((f) => f.checked).length;

      const eyebrows = [];
      if (u.isOfficial) eyebrows.push(`<span class="vb-eyebrow-tag official">${S.icon('verified', 'ico-xs')}官方认证</span>`);
      if (!persona.isSelf && u.followedBack) eyebrows.push(`<span class="vb-eyebrow-tag mutual">互相关注</span>`);
      if (u.isMypixiv) eyebrows.push(`<span class="vb-eyebrow-tag">好P友</span>`);
      if (!persona.isSelf && c.followedBy) eyebrows.push(`<span class="vb-eyebrow-tag mutual">${st.communityFollowing ? '社区互关' : '社区关注了你'}</span>`);

      const metrics = [
        { val: D.formatCompact(totalWorks), key: '作品', action: 'focus-works' },
        { val: D.formatCompact(p.totalFollowUsers), key: '关注', action: 'toast', msg: `查看 ${u.name} 的关注列表` },
        { val: D.formatCompact(p.totalMypixivUsers), key: '好P友', action: 'toast', msg: `查看 ${u.name} 的好P友` },
        { val: D.formatCompact(p.totalBookmarksPublic), key: '公开收藏', action: 'jump-tab', tab: 'COLLECTION' },
      ];
      if (persona.isSelf) {
        metrics.push({ val: D.formatCompact(c.followingCount), key: '社区关注', action: 'toast', msg: '打开社区关注列表' });
        metrics.push({ val: D.formatShortK(c.followerCount), key: '社区粉丝', action: 'toast', msg: '打开社区粉丝列表' });
      } else if (c.followerCount > 0 || c.artlistCount > 0 || c.plazaPostCount > 0) {
        metrics.push({ val: D.formatShortK(c.followerCount), key: '社区粉丝', action: 'jump-tab', tab: c.plazaPostCount > 0 ? 'PLAZA' : 'ARTLIST' });
      }

      const bioText = st.bioTranslated ? u.bioTranslated : u.bioOriginal;
      const contextBits = [p.region, p.job].filter(Boolean);

      return `
        <div class="status-bar" data-status-bar>
          <span class="tnum">09:41</span>
          <span class="camera-punch" aria-hidden="true"></span>
          <span class="status-bar-right tnum">5G · 96%</span>
        </div>

        <header class="vb-topbar" data-topbar>
          <button type="button" class="vb-nav-btn solo" data-action="toast" data-msg="返回上一页" aria-label="返回">
            ${S.icon('back', 'ico-sm')}
          </button>
          <div class="vb-mini-bar">
            ${S.tileImgHtml(u.avatarTile, u.name, 'vb-mini-avatar')}
            <span class="vb-mini-name">${S.escapeHtml(u.name)}</span>
          </div>
          <div class="vb-glass-pill-group">
            <button type="button" class="vb-nav-btn" data-action="open-tag-sheet" data-category="ILLUST" aria-label="搜索画师全部标签" title="搜索画师全部标签">
              ${S.icon('search', 'ico-sm')}
            </button>
            <button type="button" class="vb-nav-btn" data-action="toggle-menu" aria-label="更多操作">
              ${S.icon('more', 'ico-sm')}
            </button>
          </div>
        </header>

        <div class="phone-scroll" data-scroller>
          <section class="vb-hero-canvas">
            <div class="vb-hero-bg" data-action="open-lightbox" data-src="${S.escapeHtml(u.bannerUrl || '')}" data-caption="${S.escapeHtml(u.bannerCaption)}">
              ${u.bannerUrl ? `<img src="${u.bannerUrl}" alt="${S.escapeHtml(u.bannerCaption)}">` : ''}
            </div>
            <div class="vb-hero-scrim-top"></div>
            <div class="vb-hero-melt"></div>
            <div class="vb-hero-ambient-glow"></div>

            <div class="vb-hero-identity">
              <div class="vb-avatar-eyebrow-row">
                <div class="vb-avatar-frame ${u.isPremium ? 'premium' : ''}" data-action="open-avatar-lightbox">
                  ${S.tileImgHtml(u.avatarTile, u.name, 'vb-avatar-img')}
                  ${u.isPremium ? '<span class="vb-premium-chip">★ PRO</span>' : ''}
                </div>
                ${eyebrows.length > 0 ? `<div class="vb-eyebrow-stack">${eyebrows.join('')}</div>` : ''}
              </div>

              <div>
                <h2 class="vb-name-title" data-action="copy-uid-or-name" title="轻点复制 UID / 长按复制昵称">${S.escapeHtml(u.name)}</h2>
                <div class="vb-sub-meta">
                  <span>@${S.escapeHtml(u.account)}</span>
                  <span class="sep">·</span>
                  <button type="button" class="vb-uid-tap tnum" data-action="copy-text" data-copy="${u.id}" data-label="UID">
                    UID ${u.id} ${S.icon('copy', 'ico-xs')}
                  </button>
                  ${contextBits.length > 0 ? `<span class="sep">·</span><span>${S.escapeHtml(contextBits.join(' · '))}</span>` : ''}
                </div>
              </div>
            </div>
          </section>

          <section class="vb-canvas-body">
            ${st.isMuted ? `<div class="muted-banner">
              <div class="muted-banner-left">${S.icon('ban', 'ico-sm')}<span>已屏蔽该画师作品（本地隐藏中）</span></div>
              <button type="button" class="muted-unmute-btn" data-action="toggle-mute">解除屏蔽</button>
            </div>` : ''}

            <div class="vb-action-dock">
              ${persona.isSelf
                ? `<button type="button" class="vb-follow-primary self-cta" data-action="toast" data-msg="打开个人资料编辑">
                    ${S.icon('edit', 'ico-sm')}<span>管理主页与画单</span>
                  </button>
                  <button type="button" class="vb-squircle-btn tonal" data-action="open-quick-info" aria-label="快捷档案抽屉" title="快捷查看档案与装备">
                    ${S.icon('info', 'ico-sm')}
                  </button>`
                : `<button type="button" class="vb-follow-primary ${st.isFollowed ? 'following' : ''}" data-action="follow-press" title="点按关注 / 长按切换悄悄关注">
                    ${S.icon(st.isFollowed ? (st.followRestrict === 'private' ? 'lock' : 'check') : 'plus', 'ico-sm')}
                    <span>${st.isFollowed ? this.getFollowLabel() : '关注画师'}</span>
                  </button>
                  ${u.canSendMessage ? `<button type="button" class="vb-squircle-btn" data-action="toast" data-msg="进入与 ${S.escapeHtml(u.name)} 的私聊" aria-label="发私信">
                    ${S.icon('mail', 'ico-sm')}
                  </button>` : ''}
                  <button type="button" class="vb-squircle-btn ${folderCount > 0 ? 'tonal' : ''}" data-action="open-folder-sheet" aria-label="收纳至文件夹">
                    ${S.icon('folder', 'ico-sm')}
                    ${folderCount > 0 ? `<span class="vb-squircle-count tnum">${folderCount}</span>` : ''}
                  </button>
                  <button type="button" class="vb-squircle-btn" data-action="open-quick-info" aria-label="快捷档案抽屉" title="快捷查看档案与创作环境">
                    ${S.icon('info', 'ico-sm')}
                  </button>`}
            </div>

            <div class="vb-metric-rail" aria-label="画师数据指标">
              ${metrics.map((m) => `
                <button type="button" class="vb-metric-item" data-action="${m.action}" ${m.tab ? `data-tab="${m.tab}"` : ''} ${m.msg ? `data-msg="${S.escapeHtml(m.msg)}"` : ''}>
                  <span class="vb-metric-val tnum">${m.val}</span>
                  <span class="vb-metric-key">${m.key}</span>
                </button>`).join('')}
            </div>

            ${(u.bioOriginal || persona.socials.length > 0) ? `
              <div class="vb-spotlight-card">
                ${u.bioOriginal ? `
                  <div class="vb-bio-copy ${st.bioExpanded ? '' : 'clamped'}" data-action="toggle-bio">${S.formatBioHtml(bioText)}</div>
                  <div class="vb-bio-footer">
                    <button type="button" class="vb-bio-link-btn" data-action="toggle-bio">
                      <span>${st.bioExpanded ? '收起' : '展开简介'}</span>
                    </button>
                    <button type="button" class="va-micro-pill ${st.bioTranslated ? 'active' : ''}" data-action="toggle-translate">
                      ${S.icon('translate', 'ico-xs')}<span>${st.bioTranslated ? '查看原文' : '翻译'}</span>
                    </button>
                  </div>` : ''}
                ${persona.socials.length > 0 ? `
                  <div class="vb-social-rail" aria-label="外部社交平台">
                    ${persona.socials.map((s) => `
                      <button type="button" class="vb-social-chip" data-open-url="${S.escapeHtml(s.url)}">
                        <span class="vb-social-mini-badge social-badge-ico ${escapeHtmlAttr(s.key)}">${S.socialGlyph(s.key)}</span>
                        <span>${S.escapeHtml(s.label)}</span>
                      </button>`).join('')}
                  </div>` : ''}
              </div>` : ''}

            ${u.isAcceptRequest && persona.requestSummary ? `
              <button type="button" class="vb-request-banner" data-action="jump-tab" data-tab="REQUEST">
                <div class="vb-request-icon">${S.icon('spark', 'ico-sm')}</div>
                <div class="vb-request-copy">
                  <div class="vb-request-title">
                    <span>正在接受 Pixiv 约稿</span>
                    <span class="request-slot">${persona.requestSummary.minPrice} 起</span>
                  </div>
                  <div class="vb-request-sub">${persona.requestSummary.slotsText} · 点击查看价格与交付周期</div>
                </div>
                ${S.icon('chevron', 'ico-sm')}
              </button>` : ''}
          </section>

          <nav class="vb-tabs-sticky" data-tabs-sticky aria-label="主页分区">
            <div class="vb-tabs-rail" role="tablist">
              ${tabs.map((t) => `
                <button type="button" class="vb-pill-tab" role="tab" aria-selected="${st.activeTab === t.key}" data-action="switch-tab" data-tab="${t.key}">
                  <span>${t.label}</span>
                  ${t.count != null && t.count > 0 ? `<span class="vb-pill-tab-count tnum">${D.formatShortK(t.count)}</span>` : ''}
                </button>`).join('')}
            </div>
          </nav>

          <main class="tab-panel-host" data-tab-host>
            ${S.renderTabPanel(st.activeTab, persona, st, 'b')}
          </main>
        </div>

        ${this.renderOverlays()}
      `;
    }

    renderOverlays() {
      const st = this.state;
      const backdropOpen = st.menuOpen || !!st.sheetKind;
      let sheetTitle = '';
      let sheetHtml = '';
      if (st.sheetKind === 'tags') {
        sheetTitle = '画师全量标签搜索';
        sheetHtml = S.renderTagSearchSheetBody(st.tagQuery);
      } else if (st.sheetKind === 'folders') {
        sheetTitle = '收纳至自定义文件夹';
        sheetHtml = S.renderFolderSheetBody(st);
      } else if (st.sheetKind === 'jump') {
        sheetTitle = '按日期 / 偏移跳转作品';
        sheetHtml = S.renderJumpSheetBody(this.persona);
      } else if (st.sheetKind === 'quick-info') {
        sheetTitle = `${this.persona.user.name} · 完整档案`;
        sheetHtml = S.renderInfoTab(this.persona, st);
      }

      return `
        <button type="button" class="back-top-fab" data-back-top data-action="scroll-top" aria-label="回到顶部">
          ${S.icon('arrow-up', 'ico-sm')}
        </button>
        <div class="gesture-pill-bar" aria-hidden="true"></div>
        <div class="phone-overlay-backdrop ${backdropOpen ? 'open' : ''}" data-action="close-overlays"></div>
        <div class="glass-menu ${st.menuOpen ? 'open' : ''}" role="menu">
          ${S.renderMoreMenuItems(this.persona, st)}
        </div>
        <section class="phone-sheet ${st.sheetKind ? 'open' : ''}" aria-label="${S.escapeHtml(sheetTitle || '面板')}">
          <div class="sheet-handle"></div>
          <div class="sheet-header">
            <h3 class="sheet-title">${S.escapeHtml(sheetTitle)}</h3>
            <button type="button" class="sheet-close" data-action="close-overlays" aria-label="关闭">
              ${S.icon('close', 'ico-sm')}
            </button>
          </div>
          <div class="sheet-body">${sheetHtml}</div>
        </section>
        <div class="phone-lightbox" data-lightbox data-action="close-lightbox">
          <img alt="原图预览">
          <div class="phone-lightbox-caption"></div>
        </div>
        <div class="phone-toast" role="status" aria-live="polite"></div>
      `;
    }

    renderFull(preserveScroll = false) {
      const prevScroll = preserveScroll ? (this.rootEl.querySelector('[data-scroller]')?.scrollTop || 0) : 0;
      this.rootEl.innerHTML = this.variant === 'a' ? this.renderVariantA() : this.renderVariantB();
      S.hydrateTiles(this.rootEl);
      this.bindScrollChrome();
      if (preserveScroll && prevScroll > 0) {
        const scroller = this.rootEl.querySelector('[data-scroller]');
        if (scroller) {
          scroller.scrollTop = prevScroll;
          this.syncScrollChrome(prevScroll);
        }
      }
    }

    bindScrollChrome() {
      const scroller = this.rootEl.querySelector('[data-scroller]');
      if (!scroller) return;
      let ticking = false;
      scroller.addEventListener('scroll', () => {
        if (ticking) return;
        ticking = true;
        requestAnimationFrame(() => {
          this.syncScrollChrome(scroller.scrollTop);
          ticking = false;
        });
      }, { passive: true });
    }

    syncScrollChrome(scrollTop) {
      const threshold = this.variant === 'a' ? 148 : 228;
      const frosted = scrollTop > threshold;
      const topbar = this.rootEl.querySelector('[data-topbar]');
      const tabsSticky = this.rootEl.querySelector('[data-tabs-sticky]');
      const statusBar = this.rootEl.querySelector('[data-status-bar]');
      const backTop = this.rootEl.querySelector('[data-back-top]');
      topbar?.classList.toggle('frosted', frosted);
      tabsSticky?.classList.toggle('frosted', frosted);
      statusBar?.classList.toggle('on-surface', frosted && document.documentElement.dataset.theme === 'light');
      backTop?.classList.toggle('visible', scrollTop > 420);
    }

    bindDelegatedEvents() {
      // Long press on follow button (switch public <-> private follow) & display name (copy name)
      this.rootEl.addEventListener('pointerdown', (e) => {
        const target = e.target.closest('[data-action="follow-press"], [data-action="copy-uid-or-name"]');
        if (!target) return;
        this.longPressHandled = false;
        clearTimeout(this.pressTimer);
        this.pressTimer = setTimeout(() => {
          this.longPressHandled = true;
          if (target.dataset.action === 'follow-press') {
            this.toggleFollowRestrict();
          } else if (target.dataset.action === 'copy-uid-or-name') {
            this.copyValue(this.persona.user.name, '画师昵称');
          }
        }, 460);
      });

      const cancelPress = () => clearTimeout(this.pressTimer);
      this.rootEl.addEventListener('pointerup', cancelPress);
      this.rootEl.addEventListener('pointerleave', cancelPress);
      this.rootEl.addEventListener('pointercancel', cancelPress);

      // Search input inside UserTagSearchSheet
      this.rootEl.addEventListener('input', (e) => {
        if (!e.target.classList.contains('tag-sheet-input')) return;
        this.state.tagQuery = e.target.value;
        const body = this.rootEl.querySelector('.phone-sheet .sheet-body');
        if (body) {
          const caret = e.target.selectionStart;
          body.innerHTML = S.renderTagSearchSheetBody(this.state.tagQuery);
          const nextInput = body.querySelector('.tag-sheet-input');
          if (nextInput) {
            nextInput.focus();
            nextInput.setSelectionRange(caret, caret);
          }
        }
      });

      this.rootEl.addEventListener('click', (e) => {
        const openUrlEl = e.target.closest('[data-open-url]');
        if (openUrlEl) {
          e.stopPropagation();
          this.showToast(`打开外链：${openUrlEl.dataset.openUrl}`);
          return;
        }

        const btn = e.target.closest('[data-action]');
        if (!btn) return;
        const act = btn.dataset.action;

        if ((act === 'follow-press' || act === 'copy-uid-or-name') && this.longPressHandled) {
          this.longPressHandled = false;
          return;
        }

        switch (act) {
          case 'follow-press':
          case 'toggle-follow':
            if (e.shiftKey) {
              this.toggleFollowRestrict();
              return;
            }
            this.state.isFollowed = !this.state.isFollowed;
            if (!this.state.isFollowed) this.state.followRestrict = 'public';
            this.renderFull(true);
            this.showToast(this.state.isFollowed ? '已关注（长按可切换悄悄关注）' : '已取消关注');
            break;

          case 'toggle-follow-restrict':
            this.state.menuOpen = false;
            this.toggleFollowRestrict();
            break;

          case 'toggle-community-follow':
            this.state.communityFollowing = !this.state.communityFollowing;
            this.renderFull(true);
            this.showToast(this.state.communityFollowing ? '已关注社区动态' : '已取消社区关注');
            break;

          case 'copy-uid-or-name':
            this.copyValue(String(this.persona.user.id), 'UID');
            break;

          case 'copy-text':
            this.copyValue(btn.dataset.copy, btn.dataset.label || '内容');
            break;

          case 'toggle-bio':
            this.state.bioExpanded = !this.state.bioExpanded;
            this.renderFull(true);
            break;

          case 'toggle-translate':
            this.state.bioTranslated = !this.state.bioTranslated;
            this.renderFull(true);
            this.showToast(this.state.bioTranslated ? '已切换为中文译文' : '已恢复原始简介');
            break;

          case 'switch-tab':
          case 'jump-tab': {
            const tabKey = btn.dataset.tab;
            if (!tabKey) return;
            this.state.activeTab = tabKey;
            this.state.activeTag = null;
            this.state.sheetKind = null;
            this.state.menuOpen = false;
            this.renderFull(true);
            const activeBtn = this.rootEl.querySelector(`[data-tab="${tabKey}"]`);
            activeBtn?.scrollIntoView({ behavior: 'smooth', block: 'nearest', inline: 'center' });
            break;
          }

          case 'focus-works': {
            const tabs = D.getTabsForPersona(this.persona);
            this.state.activeTab = tabs[0]?.key || 'ILLUST';
            this.renderFull(true);
            const tabSticky = this.rootEl.querySelector('[data-tabs-sticky]');
            const scroller = this.rootEl.querySelector('[data-scroller]');
            if (tabSticky && scroller) {
              scroller.scrollTo({ top: Math.max(0, tabSticky.offsetTop - 88), behavior: 'smooth' });
            }
            break;
          }

          case 'select-tag': {
            const tag = btn.dataset.tag;
            this.state.activeTag = this.state.activeTag === tag ? null : tag;
            this.renderFull(true);
            break;
          }

          case 'clear-tag':
            this.state.activeTag = null;
            this.renderFull(true);
            break;

          case 'toggle-grid-cols':
            this.state.gridCols = this.state.gridCols === 2 ? 3 : 2;
            this.renderFull(true);
            this.showToast(this.state.gridCols === 3 ? '已切换为三列紧凑方格' : '已切换为双列瀑布流');
            break;

          case 'toggle-bookmark': {
            e.stopPropagation();
            const wid = Number(btn.dataset.workId);
            if (this.state.bookmarks.has(wid)) {
              this.state.bookmarks.delete(wid);
              this.showToast('已取消收藏');
            } else {
              this.state.bookmarks.add(wid);
              this.showToast('已收藏作品');
            }
            this.renderFull(true);
            break;
          }

          case 'collection-seg':
            this.state.collectionSeg = btn.dataset.seg;
            this.renderFull(true);
            break;

          case 'toggle-artlist-save': {
            const id = Number(btn.dataset.id);
            if (this.persona.isSelf) {
              this.showToast(`编辑画单 #${id}`);
              return;
            }
            if (this.state.savedArtlists.has(id)) {
              this.state.savedArtlists.delete(id);
              this.showToast('已取消收藏画单');
            } else {
              this.state.savedArtlists.add(id);
              this.showToast('已收藏该画单');
            }
            this.renderFull(true);
            break;
          }

          case 'toggle-post-like': {
            const id = Number(btn.dataset.id);
            if (this.state.likedPosts.has(id)) this.state.likedPosts.delete(id);
            else this.state.likedPosts.add(id);
            this.renderFull(true);
            break;
          }

          case 'toggle-post-react': {
            const key = btn.dataset.key;
            if (this.state.postReactions.has(key)) this.state.postReactions.delete(key);
            else this.state.postReactions.add(key);
            this.renderFull(true);
            break;
          }

          case 'toggle-workspace':
            this.state.workspaceOpen = !this.state.workspaceOpen;
            this.renderFull(true);
            break;

          case 'toggle-mute':
            this.state.isMuted = !this.state.isMuted;
            this.state.menuOpen = false;
            this.renderFull(true);
            this.showToast(this.state.isMuted ? '已屏蔽该画师的作品' : '已取消屏蔽该画师');
            break;

          case 'toggle-pin':
            this.state.isPinned = !this.state.isPinned;
            this.state.menuOpen = false;
            this.renderFull(true);
            this.showToast(this.state.isPinned ? `已置顶画师：${this.persona.user.name}` : '已取消置顶');
            break;

          case 'toggle-menu':
            this.state.sheetKind = null;
            this.state.menuOpen = !this.state.menuOpen;
            this.renderFull(true);
            break;

          case 'open-tag-sheet':
            this.state.menuOpen = false;
            this.state.sheetKind = 'tags';
            this.state.tagQuery = '';
            this.renderFull(true);
            break;

          case 'pick-sheet-tag': {
            const tag = btn.dataset.tag;
            this.state.sheetKind = null;
            this.state.activeTag = tag;
            if (!['ILLUST', 'MANGA', 'NOVEL'].includes(this.state.activeTab)) {
              const tabs = D.getTabsForPersona(this.persona);
              this.state.activeTab = tabs[0]?.key || 'ILLUST';
            }
            this.renderFull(true);
            this.showToast(`已按 #${tag} 筛选画师作品`);
            break;
          }

          case 'open-folder-sheet':
            this.state.menuOpen = false;
            this.state.sheetKind = 'folders';
            this.renderFull(true);
            break;

          case 'toggle-folder': {
            const fid = btn.dataset.folderId;
            const folder = this.state.folders.find((f) => f.id === fid);
            if (folder) {
              folder.checked = !folder.checked;
              this.renderFull(true);
              this.showToast(folder.checked ? `已收纳至「${folder.name}」` : `已从「${folder.name}」移除`);
            }
            break;
          }

          case 'open-jump-sheet':
            this.state.menuOpen = false;
            this.state.sheetKind = 'jump';
            this.renderFull(true);
            break;

          case 'open-quick-info':
            this.state.menuOpen = false;
            this.state.sheetKind = 'quick-info';
            this.renderFull(true);
            break;

          case 'close-overlays':
            this.state.menuOpen = false;
            this.state.sheetKind = null;
            this.renderFull(true);
            break;

          case 'open-lightbox': {
            const src = btn.dataset.src;
            if (!src) {
              this.showToast('当前画师未设置自定义背景图');
              return;
            }
            this.openLightbox(src, btn.dataset.caption || '封面原图');
            break;
          }

          case 'open-avatar-lightbox': {
            const [c, r] = this.persona.user.avatarTile;
            D.getTileUrl(c, r).then((url) => {
              if (url) this.openLightbox(url, `${this.persona.user.name} 的头像原图`);
            });
            break;
          }

          case 'preview-work': {
            const tile = (btn.dataset.tile || '').split(',').map(Number);
            const title = btn.dataset.title || '作品预览';
            D.getTileUrl(tile[0], tile[1]).then((url) => {
              if (url) this.openLightbox(url, `打开作品详情：${title}`);
            });
            break;
          }

          case 'close-lightbox':
            this.rootEl.querySelector('[data-lightbox]')?.classList.remove('open');
            break;

          case 'scroll-top':
            this.rootEl.querySelector('[data-scroller]')?.scrollTo({ top: 0, behavior: 'smooth' });
            break;

          case 'toast':
            this.state.menuOpen = false;
            this.state.sheetKind = null;
            this.renderFull(true);
            this.showToast(btn.dataset.msg || '操作已触发');
            break;
        }
      });
    }

    toggleFollowRestrict() {
      if (!this.state.isFollowed) {
        this.state.isFollowed = true;
        this.state.followRestrict = 'private';
        this.renderFull(true);
        this.showToast('已开启「悄悄关注中」（仅自己可见）');
        return;
      }
      this.state.followRestrict = this.state.followRestrict === 'private' ? 'public' : 'private';
      this.renderFull(true);
      this.showToast(this.state.followRestrict === 'private' ? '已转为「悄悄关注中」' : '已转为公开关注');
    }

    copyValue(text, label) {
      if (navigator.clipboard && navigator.clipboard.writeText) {
        navigator.clipboard.writeText(text).catch(() => {});
      }
      this.showToast(`已复制 ${label}：${text}`);
    }

    openLightbox(src, caption) {
      const box = this.rootEl.querySelector('[data-lightbox]');
      if (!box) return;
      box.querySelector('img').src = src;
      box.querySelector('.phone-lightbox-caption').textContent = `${caption} · 点击任意处关闭`;
      box.classList.add('open');
    }
  }

  function escapeHtmlAttr(v) {
    return S.escapeHtml(v);
  }

  // ==================== MOUNT STUDIO WORKBENCH ====================
  const instances = [];

  function applyGlobalConfig() {
    const html = document.documentElement;
    html.dataset.theme = globalCfg.theme;
    html.dataset.accent = globalCfg.accent;
    html.dataset.fontScale = globalCfg.fontScale;
    html.dataset.reducedMotion = String(globalCfg.reducedMotion);

    const grid = document.getElementById('compare-grid');
    if (grid) {
      grid.classList.remove('focus-a', 'focus-b');
      if (globalCfg.view === 'a') grid.classList.add('focus-a');
      if (globalCfg.view === 'b') grid.classList.add('focus-b');
    }

    const w = Number(globalCfg.viewport);
    const h = w >= 700 ? 900 : w <= 330 ? 710 : 836;
    document.querySelectorAll('.phone-frame').forEach((frame) => {
      frame.style.setProperty('--phone-w', `${w}px`);
      frame.style.setProperty('--phone-h', `${h}px`);
      frame.classList.toggle('tablet-mode', w >= 700);
    });
    document.querySelectorAll('.variant-caption-card').forEach((card) => {
      card.style.setProperty('--phone-w', `${w}px`);
    });

    // Re-sync status bar polarity on theme flip
    instances.forEach((inst) => {
      const scroller = inst.rootEl.querySelector('[data-scroller]');
      if (scroller) inst.syncScrollChrome(scroller.scrollTop);
    });

    // Sync pressed states on workbench buttons
    document.querySelectorAll('[data-view]').forEach((b) => {
      b.setAttribute('aria-pressed', String(b.dataset.view === globalCfg.view));
    });
    document.querySelectorAll('[data-set-theme]').forEach((b) => {
      b.setAttribute('aria-pressed', String(b.dataset.setTheme === globalCfg.theme));
    });
    document.querySelectorAll('[data-set-accent]').forEach((b) => {
      b.setAttribute('aria-pressed', String(b.dataset.setAccent === globalCfg.accent));
    });
    const fontBtn = document.getElementById('btn-font-scale');
    if (fontBtn) fontBtn.setAttribute('aria-pressed', String(globalCfg.fontScale === 'large'));
    const motionBtn = document.getElementById('btn-reduced-motion');
    if (motionBtn) motionBtn.setAttribute('aria-pressed', String(globalCfg.reducedMotion));
  }

  function init() {
    // Allow URL query parameters for quick deep-linking / automated screenshot verification
    // e.g. ?view=a&theme=dark&accent=rose&persona=novelist&scroll=320&tab=INFO
    const params = new URLSearchParams(window.location.search);
    if (params.get('view')) globalCfg.view = params.get('view');
    if (params.get('theme')) globalCfg.theme = params.get('theme');
    if (params.get('accent')) globalCfg.accent = params.get('accent');
    if (params.get('persona') && D.PERSONAS[params.get('persona')]) globalCfg.personaKey = params.get('persona');
    if (params.get('viewport')) globalCfg.viewport = params.get('viewport');
    if (params.get('fontScale')) globalCfg.fontScale = params.get('fontScale');

    const rootA = document.getElementById('phone-variant-a');
    const rootB = document.getElementById('phone-variant-b');
    if (rootA) instances.push(new PhoneInstance('a', rootA));
    if (rootB) instances.push(new PhoneInstance('b', rootB));

    const personaSel = document.getElementById('select-persona');
    if (personaSel) personaSel.value = globalCfg.personaKey;
    const viewportSel = document.getElementById('select-viewport');
    if (viewportSel) viewportSel.value = globalCfg.viewport;

    applyGlobalConfig();

    // Optional initial tab / scroll / sheet / menu via query string for deep-linking & visual QA
    const initTab = params.get('tab');
    const initScroll = Number(params.get('scroll') || 0);
    const initSheet = params.get('sheet');
    const initMenu = params.get('menu') === '1';
    if (initTab || initSheet || initMenu) {
      instances.forEach((inst) => {
        if (initTab) inst.state.activeTab = initTab;
        if (initSheet) inst.state.sheetKind = initSheet;
        if (initMenu) inst.state.menuOpen = true;
        inst.renderFull(false);
      });
    }
    if (initScroll > 0) {
      instances.forEach((inst) => {
        const scroller = inst.rootEl.querySelector('[data-scroller]');
        if (scroller) {
          scroller.scrollTop = initScroll;
          inst.syncScrollChrome(initScroll);
        }
      });
    }

    // Bind Workbench Controls
    document.querySelectorAll('[data-view]').forEach((b) => {
      b.addEventListener('click', () => {
        globalCfg.view = b.dataset.view;
        applyGlobalConfig();
      });
    });

    document.querySelectorAll('[data-set-theme]').forEach((b) => {
      b.addEventListener('click', () => {
        globalCfg.theme = b.dataset.setTheme;
        applyGlobalConfig();
      });
    });

    document.querySelectorAll('[data-set-accent]').forEach((b) => {
      b.addEventListener('click', () => {
        globalCfg.accent = b.dataset.setAccent;
        applyGlobalConfig();
      });
    });

    personaSel?.addEventListener('change', () => {
      globalCfg.personaKey = personaSel.value;
      instances.forEach((inst) => inst.setPersona(globalCfg.personaKey));
      applyGlobalConfig();
    });

    viewportSel?.addEventListener('change', () => {
      globalCfg.viewport = viewportSel.value;
      if (Number(globalCfg.viewport) >= 700 && globalCfg.view === 'both') {
        globalCfg.view = 'a';
      }
      applyGlobalConfig();
    });

    document.getElementById('btn-font-scale')?.addEventListener('click', () => {
      globalCfg.fontScale = globalCfg.fontScale === 'large' ? 'normal' : 'large';
      applyGlobalConfig();
    });

    document.getElementById('btn-reduced-motion')?.addEventListener('click', () => {
      globalCfg.reducedMotion = !globalCfg.reducedMotion;
      applyGlobalConfig();
    });

    const auditDialog = document.getElementById('audit-dialog');
    document.getElementById('btn-open-audit')?.addEventListener('click', () => auditDialog?.showModal());
    document.getElementById('btn-close-audit')?.addEventListener('click', () => auditDialog?.close());
    auditDialog?.addEventListener('click', (e) => {
      if (e.target === auditDialog) auditDialog.close();
    });
  }

  document.addEventListener('DOMContentLoaded', init);
})();
