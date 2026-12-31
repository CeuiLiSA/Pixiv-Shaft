/*
 * Complete realistic Pixiv + Shaft Community fixtures for User Profile A/B Prototype.
 * Every single field from UserActivityV3 / UserV3InfoFragment / UserV3WorkTabFragment /
 * UserV3CollectionFragment / UserCommunityTabs / RequestPlanFeedFragment is represented.
 * All imagery is loaded 100% locally offline from repository assets (zero external network calls).
 */

window.SHAFT_DATA = (() => {
  const ATLAS_URL = '../../app/src/main/assets/prime_square/tunnel_atlas.webp';
  const BANNER_DUSK = '../../docs/tablet-design/magazine-assets/dusk.webp';
  const BANNER_BALCONY = '../../app/src/main/res/drawable-xxhdpi/user_bg_main.webp';
  const ATLAS_COLS = 28;
  const ATLAS_ROWS = 16;
  const TILE_SIZE = 200;

  // Hand-curated all-ages, visually crisp tiles verified from tunnel_atlas.webp
  const tileCache = new Map();
  let atlasImagePromise = null;

  function loadAtlas() {
    if (!atlasImagePromise) {
      atlasImagePromise = new Promise((resolve) => {
        const img = new Image();
        img.onload = () => resolve(img);
        img.onerror = () => resolve(null);
        img.src = ATLAS_URL;
      });
    }
    return atlasImagePromise;
  }

  async function getTileUrl(col, row) {
    const key = `${col},${row}`;
    if (tileCache.has(key)) return tileCache.get(key);
    const img = await loadAtlas();
    if (!img) return null;
    try {
      const canvas = document.createElement('canvas');
      canvas.width = TILE_SIZE;
      canvas.height = TILE_SIZE;
      const ctx = canvas.getContext('2d');
      ctx.drawImage(img, col * TILE_SIZE, row * TILE_SIZE, TILE_SIZE, TILE_SIZE, 0, 0, TILE_SIZE, TILE_SIZE);
      const url = canvas.toDataURL('image/webp', 0.9);
      tileCache.set(key, url);
      return url;
    } catch (_) {
      // Graceful fallback when opened via file:// with tainted canvas
      return null;
    }
  }

  function tileBgStyle(col, row) {
    const xPct = (col / (ATLAS_COLS - 1)) * 100;
    const yPct = (row / (ATLAS_ROWS - 1)) * 100;
    return `background-image:url('${ATLAS_URL}');background-size:${ATLAS_COLS * 100}% ${ATLAS_ROWS * 100}%;background-position:${xPct.toFixed(4)}% ${yPct.toFixed(4)}%;`;
  }

  const ILLUSTS_MAIN = [
    { id: 128409112, title: '星降る桜と夜の観測所', tile: [7, 0], ratio: '3/4', pages: 1, likes: 18420, bookmarked: true, r18: false, ugoira: false, tags: ['オリジナル', '星空', '桜', '背景'] },
    { id: 128190443, title: '蒼穹の鳥居・夏至', tile: [11, 1], ratio: '4/5', pages: 4, likes: 12910, bookmarked: false, r18: false, ugoira: false, tags: ['背景', '夏', '神社', 'オリジナル'] },
    { id: 127988210, title: 'Summer Breeze 2026', tile: [10, 0], ratio: '1/1', pages: 1, likes: 9640, bookmarked: true, r18: false, ugoira: false, tags: ['女の子', '夏', 'オリジナル', 'ポートレート'] },
    { id: 127812004, title: '月光の波紋', tile: [10, 1], ratio: '4/5', pages: 2, likes: 15200, bookmarked: false, r18: false, ugoira: true, tags: ['星空', '幻想', 'オリジナル'] },
    { id: 127541098, title: '路地裏の残照', tile: [9, 0], ratio: '3/4', pages: 1, likes: 8140, bookmarked: false, r18: false, ugoira: false, tags: ['女の子', '夕暮れ', '背景'] },
    { id: 127310902, title: '夏の記憶・檸檬', tile: [11, 0], ratio: '1/1', pages: 3, likes: 11320, bookmarked: true, r18: false, ugoira: false, tags: ['夏', '女の子', 'ポートレート'] },
    { id: 127008415, title: '蒼い窓辺と君の影', tile: [12, 1], ratio: '4/5', pages: 1, likes: 7490, bookmarked: false, r18: false, ugoira: false, tags: ['オリジナル', '女の子', '幻想'] },
    { id: 126890112, title: '境界の空へ堕ちる', tile: [3, 0], ratio: '3/4', pages: 6, likes: 21500, bookmarked: true, r18: false, ugoira: false, tags: ['背景', '幻想', '青空'] },
    { id: 126500321, title: '夕焼けの並木道', tile: [13, 11], ratio: '4/3', pages: 1, likes: 6820, bookmarked: false, r18: false, ugoira: false, tags: ['背景', '夕暮れ', '秋'] },
    { id: 126214099, title: '藍色の魔女', tile: [4, 0], ratio: '3/4', pages: 2, likes: 14110, bookmarked: false, r18: false, ugoira: false, tags: ['オリジナル', '幻想', '女の子'] },
    { id: 125901234, title: '雨上がりの校舎', tile: [1, 11], ratio: '4/5', pages: 1, likes: 10940, bookmarked: true, r18: false, ugoira: false, tags: ['青空', '夏', '背景'] },
    { id: 125600812, title: '灯火の祈り', tile: [9, 11], ratio: '1/1', pages: 1, likes: 9280, bookmarked: false, r18: false, ugoira: false, tags: ['幻想', '星空', 'オリジナル'] },
  ];

  const MANGA_MAIN = [
    { id: 128011201, title: '放課後の観測日誌 第4話', tile: [0, 0], ratio: '3/4', pages: 18, likes: 6420, bookmarked: false, tags: ['オリジナル漫画', '学園', '日常'] },
    { id: 127401118, title: '小動物たちの冬支度 4コマ', tile: [6, 0], ratio: '1/1', pages: 6, likes: 4890, bookmarked: true, tags: ['4コマ', '日常', '動物'] },
    { id: 126998431, title: '雨宿りの約束（短編）', tile: [8, 0], ratio: '4/5', pages: 14, likes: 7120, bookmarked: false, tags: ['オリジナル漫画', '恋愛', '短編'] },
    { id: 126114209, title: '真夜中のスケッチブック', tile: [10, 10], ratio: '3/4', pages: 22, likes: 5310, bookmarked: false, tags: ['日常', '学園'] },
  ];

  const MANGA_SERIES = [
    { id: 481201, title: '放課後の観測日誌', count: 14, updated: '3 天前更新', tile: [0, 0], tile2: [8, 0], caption: '天文部のふたりが古い屋上で見つけた小さな記録と、季節ごとの短編連作。' },
    { id: 452910, title: '星屑商店街の休日', count: 8, updated: '2 周前更新', tile: [6, 0], tile2: [10, 10], caption: '海辺の商店街で暮らす猫と絵描きのゆるやかな日常4コマ集。' },
  ];

  const NOVELS_MAIN = [
    { id: 23104811, title: '青空と硝子瓶の往復書簡', tile: [2, 11], chars: 14280, mins: 29, date: '2026-12-22', likes: 1840, progress: 68, series: '夏至の観測録', tags: ['オリジナル小説', '青春', 'SF'], excerpt: '梅雨明けの午後、旧校舎の郵便受けに届いた切手のない封筒には、十年後の日付が記されていた。' },
    { id: 22984012, title: '星降る坂道のレコード店', tile: [4, 11], chars: 8650, mins: 18, date: '2026-12-08', likes: 1290, progress: 100, series: null, tags: ['オリジナル小説', '日常', '音楽'], excerpt: '終電を逃した夜だけ開く坂道途中の小さなレコード屋で、僕は名前のない青い盤を手に取った。' },
    { id: 22710590, title: '霧の向こうの灯台守', tile: [6, 10], chars: 21400, mins: 43, date: '2026-11-19', likes: 2410, progress: 0, series: '夏至の観測録', tags: ['幻想', '短編集', 'オリジナル小説'], excerpt: '潮が引く午前三時、石段の先に現れる古い灯台には、忘れられた手紙が今も積もっている。' },
  ];

  const NOVEL_SERIES = [
    { id: 1189402, title: '夏至の観測録', count: 9, totalChars: '12.4 万字', duration: '约 4.1 小时', status: '连载中', updated: '2026-12-22', tile: [2, 11], tile2: [6, 10], caption: '海辺の小さな観測所を舞台に、季節ごとに交差する九つの記憶の記録。' },
    { id: 1094821, title: '真夜中の珈琲と画集', count: 5, totalChars: '4.8 万字', duration: '约 1.6 小时', status: '已完结', updated: '2026-08-14', tile: [4, 11], tile2: [9, 11], caption: '深夜のアトリエで交わされる短い対話集。全五篇完結。' },
  ];

  const COLLECTION_ILLUSTS = [
    { id: 128399001, title: '白昼夢のパラソル', author: '水瀬はる', tile: [7, 11], ratio: '3/4', pages: 1, likes: 24100, bookmarked: true },
    { id: 128200145, title: '蒼穹の羽音', author: '蒼井れい', tile: [8, 11], ratio: '4/5', pages: 2, likes: 16400, bookmarked: true },
    { id: 128019412, title: '翠色の双星', author: 'kurokawa', tile: [12, 10], ratio: '1/1', pages: 1, likes: 19800, bookmarked: true },
    { id: 127712008, title: '雨の帰り道', author: '雨宮', tile: [9, 10], ratio: '4/5', pages: 3, likes: 13200, bookmarked: false },
    { id: 127490332, title: '不思議の国の午後', author: 'アリス工房', tile: [8, 10], ratio: '3/4', pages: 1, likes: 27900, bookmarked: true },
    { id: 127100219, title: '夜景のバルコニー', author: '夜凪', tile: [0, 10], ratio: '4/5', pages: 1, likes: 11200, bookmarked: false },
  ];

  const COLLECTION_NOVELS = [
    { id: 23001822, title: '七月の海辺と白い自転車', author: '風見鶏', tile: [1, 11], chars: 11200, mins: 23, date: '2026-12-15', likes: 3120, progress: 42, tags: ['青春', '夏'], excerpt: '防波堤の影が長くなるころ、錆びたペダルを漕ぐ音だけが潮風に混ざって響いていた。' },
    { id: 22819044, title: '星図を折りたたむ方法', author: '天野つむぎ', tile: [7, 0], chars: 16900, mins: 34, date: '2026-11-28', likes: 4850, progress: 0, tags: ['星空', '幻想'], excerpt: '古書店の奥で譲り受けた星座早見盤は、雨の日にだけ知らない星の名前を浮かび上がらせる。' },
  ];

  const ARTLISTS = [
    { id: 10842, name: '光影与透明感 · 蓝调风景精选', desc: '收录近三年最喜欢的高透明感天空、水面反射与黄昏光影插画，持续更新。', workCount: 148, saveCount: 892, saved: true, updated: '2 小时前', covers: [[7, 0], [11, 1], [1, 11]], overlap: 12 },
    { id: 9421, name: '厚涂角色光色参考集', desc: '自用色彩与边缘光学习画单，偏暖夕阳与冷夜景对比构图。', workCount: 86, saveCount: 431, saved: false, updated: '5 天前', covers: [[8, 1], [9, 0], [12, 1]], overlap: 4 },
    { id: 8104, name: '夏日清凉感人像企划归档', desc: '每年夏天的柠檬、海风与白衬衫主题合集。', workCount: 64, saveCount: 318, saved: false, updated: '3 周前', covers: [[10, 0], [11, 0], [7, 11]], overlap: 0 },
  ];

  const PLAZA_POSTS = [
    {
      id: 90421,
      time: '3 小时前',
      topic: '#创作过程',
      text: '新画的《星降る桜と夜の観測所》终于收尾啦！这次尝试把背景的空气透视压低半档，让樱花边缘的冷青逆光更透气。完整分层感想整理在最新画单里了。',
      images: [[7, 0], [11, 1]],
      likes: 284,
      liked: true,
      comments: 36,
      reactions: [{ emoji: '✨', count: 64, selected: true }, { emoji: '💙', count: 41, selected: false }, { emoji: '🎨', count: 19, selected: false }],
    },
    {
      id: 89814,
      time: '4 天前',
      topic: '#画材交流',
      text: '换了新数位屏以后色彩校准顺手很多，顺便把春季约稿名额重新开放了 3 席，欢迎查看约稿方案或直接私信沟通档期。',
      images: [[10, 0]],
      likes: 152,
      liked: false,
      comments: 18,
      reactions: [{ emoji: '🔥', count: 27, selected: false }, { emoji: '👏', count: 15, selected: false }],
    },
  ];

  const REQUEST_PLANS = [
    {
      id: 5012,
      title: '半身角色插画（含简易光影背景）',
      price: '¥15,000',
      delivery: '预计 21 天内交付',
      slots: '剩余 2 席',
      desc: '适合原创角色、头像及纪念图。默认分辨率 2800×3600px PNG，含一次草图方向确认。',
      flags: ['插画', '可匿名'],
      adult: false,
      ai: false,
      sample: [10, 0],
    },
    {
      id: 5019,
      title: '完整场景氛围插画（封面 / 壁纸级）',
      price: '¥32,000',
      delivery: '预计 35 天内交付',
      slots: '剩余 1 席',
      desc: '强光影风景 + 1–2 名角色构图，支持 16:9 横幅或 3:4 竖版封面比例，可作轻小说/音乐封面参考。',
      flags: ['插画', '动图', '可匿名'],
      adult: false,
      ai: false,
      sample: [7, 0],
    },
    {
      id: 5027,
      title: '短篇漫画 / 四格小剧场（4P 起）',
      price: '¥18,000',
      delivery: '预计 28 天内交付',
      slots: '开放中',
      desc: '黑白网点或双色印刷风短篇漫画，擅长日常互动与校园氛围描写。',
      flags: ['漫画', '小说插图'],
      adult: false,
      ai: false,
      sample: [0, 0],
    },
  ];

  const ALL_TAGS_CATALOG = [
    { raw: 'オリジナル', trans: '原创', count: 842 },
    { raw: '背景', trans: '风景背景', count: 516 },
    { raw: '女の子', trans: '女孩子', count: 498 },
    { raw: '星空', trans: '星空', count: 312 },
    { raw: '夏', trans: '夏日', count: 284 },
    { raw: '幻想', trans: '幻想', count: 249 },
    { raw: '青空', trans: '蓝天', count: 221 },
    { raw: '夕暮れ', trans: '黄昏', count: 196 },
    { raw: '桜', trans: '樱花', count: 174 },
    { raw: 'ポートレート', trans: '人像特写', count: 158 },
    { raw: '神社', trans: '神社鸟居', count: 132 },
    { raw: '制服', trans: '制服', count: 121 },
    { raw: '海', trans: '大海', count: 109 },
    { raw: '雨', trans: '雨景', count: 97 },
    { raw: '猫', trans: '猫咪', count: 88 },
    { raw: 'オリジナル10000users入り', trans: '原创 10000 收藏', count: 76 },
    { raw: '夜景', trans: '夜景', count: 69 },
    { raw: '秋', trans: '秋天', count: 58 },
    { raw: '冬', trans: '冬雪', count: 52 },
    { raw: '水彩', trans: '水彩质感', count: 45 },
    { raw: '学園', trans: '校园', count: 41 },
    { raw: '創作男女', trans: '原创男女', count: 34 },
    { raw: 'コンセプトアート', trans: '概念艺术', count: 29 },
    { raw: 'メイキング', trans: '绘画过程', count: 22 },
  ];

  const FOLDERS_DEFAULT = [
    { id: 'f1', name: '神仙光影画师', count: 24, color: '#6a4bc5', checked: true },
    { id: 'f2', name: '色彩厚涂参考', count: 18, color: '#28665e', checked: true },
    { id: 'f3', name: '约稿候选清单', count: 7, color: '#a43b65', checked: false },
    { id: 'f4', name: '治愈系短篇漫画', count: 15, color: '#9c6500', checked: false },
  ];

  const PERSONAS = {
    full: {
      key: 'full',
      label: '全能人气画师（全量业务）',
      isSelf: false,
      user: {
        id: 19482710,
        name: '蒼月ミナト',
        account: 'aotsuki_minato',
        avatarTile: [8, 1],
        bannerType: 'image',
        bannerUrl: BANNER_DUSK,
        bannerCaption: '画师主页自定义封面图',
        isPremium: true,
        isOfficial: true,
        isAcceptRequest: true,
        followedBack: true,
        isMypixiv: true,
        canSendMessage: true,
        isFollowed: true,
        followRestrict: 'public', // 'public' | 'private'
        isMuted: false,
        isPinned: false,
        bioOriginal: 'イラストレーター・背景美術を中心に描いています。光と空気感、少し懐かしい夏の情景が好きです。\nお仕事のご連絡はサイト内メールフォーム、または pixiv リクエストよりお願いいたします。無断転載・AI学習利用はご遠慮ください。\n▶ 新刊画集『蒼穹の記憶』BOOTHにて通販中 https://aotsuki.booth.pm',
        bioTranslated: '自由插画师，以背景美术与光影氛围插画为主。喜欢透明感光线、空气透视与略带怀旧气息的夏日风景。\n商业合作请通过个人主页表单联系，个人约稿请走 Pixiv Request。请勿未经授权转载或用于 AI 训练。\n▶ 新刊画集《苍穹的记忆》现已于 BOOTH 开启通贩 https://aotsuki.booth.pm',
      },
      profile: {
        gender: '女性',
        region: '日本 · 东京都',
        birthday: '07-18',
        job: '自由插画师 / 背景美术',
        pixivUrl: 'https://www.pixiv.net/users/19482710',
        totalFollowUsers: 296,
        totalMypixivUsers: 18,
        totalIllusts: 1642,
        totalManga: 747,
        totalMangaSeries: 2,
        totalNovels: 330,
        totalNovelSeries: 2,
        totalBookmarksPublic: 1280,
      },
      socials: [
        { key: 'twitter', label: '@aotsuki_minato', platform: 'X (Twitter)', url: 'https://x.com/aotsuki_minato' },
        { key: 'webpage', label: 'aotsuki.studio', platform: '个人网站', url: 'https://aotsuki.studio' },
        { key: 'youtube', label: 'Aotsuki Art', platform: 'YouTube', url: 'https://youtube.com/@aotsuki' },
        { key: 'instagram', label: '@aotsuki.illust', platform: 'Instagram', url: 'https://instagram.com/aotsuki.illust' },
        { key: 'pawoo', label: 'pawoo.net/@aotsuki', platform: 'Pawoo', url: 'https://pawoo.net/@aotsuki' },
      ],
      workspace: [
        { key: 'PC', value: 'Mac Studio M2 Ultra / 64GB', icon: 'pc' },
        { key: 'Monitor', value: 'EIZO ColorEdge CS2740 4K', icon: 'monitor' },
        { key: 'Tool', value: 'CLIP STUDIO PAINT EX · Photoshop CC', icon: 'tool' },
        { key: 'Tablet', value: 'Wacom Cintiq Pro 24 Touch', icon: 'tablet' },
        { key: 'Mouse', value: 'Logitech MX Master 3S', icon: 'mouse' },
        { key: 'Music', value: 'ヨルシカ / 映画サントラ / Lo-Fi', icon: 'music' },
        { key: 'Desk', value: 'FlexiSpot E7 Pro 昇降デスク', icon: 'desk' },
        { key: 'Chair', value: 'Herman Miller Sayl', icon: 'chair' },
        { key: 'Comment', value: '窓際の自然光が入る位置で描いています。温かい紅茶が必需品。', icon: 'comment', full: true },
      ],
      community: {
        artlistCount: 3,
        plazaPostCount: 2,
        followerCount: 1482,
        followingCount: 64,
        following: true,
        followedBy: true,
      },
      requestSummary: { count: 3, minPrice: '¥15,000', slotsText: '3 个方案开放中' },
    },

    novelist: {
      key: 'novelist',
      label: '纯小说作者（无 Banner 兜底）',
      isSelf: false,
      user: {
        id: 40821933,
        name: '雨宮しおり',
        account: 'amamiya_words',
        avatarTile: [2, 10],
        bannerType: 'novel-fallback',
        bannerUrl: BANNER_BALCONY,
        bannerCaption: '自动采用最新小说《青空と硝子瓶の往復書簡》封面',
        isPremium: false,
        isOfficial: false,
        isAcceptRequest: false,
        followedBack: false,
        isMypixiv: false,
        canSendMessage: true,
        isFollowed: false,
        followRestrict: 'public',
        isMuted: false,
        isPinned: false,
        bioOriginal: '海辺の町と季節の記憶をテーマに短編小説を書いています。ゆっくり更新ですが、眠る前のひとときに読んでいただけたら嬉しいです。感想やブックマークいつも励みになっています。',
        bioTranslated: '以海边小镇与季节记忆为主题创作短篇小说。更新节奏较慢，如果能在睡前片刻陪伴你阅读就太开心了。每一条感想与收藏都是我的动力。',
      },
      profile: {
        gender: '保密',
        region: '日本 · 神奈川县',
        birthday: '11-03',
        job: '文字创作者',
        pixivUrl: 'https://www.pixiv.net/users/40821933',
        totalFollowUsers: 84,
        totalMypixivUsers: 3,
        totalIllusts: 0,
        totalManga: 0,
        totalMangaSeries: 0,
        totalNovels: 48,
        totalNovelSeries: 2,
        totalBookmarksPublic: 412,
      },
      socials: [
        { key: 'twitter', label: '@amamiya_words', platform: 'X (Twitter)', url: 'https://x.com/amamiya_words' },
        { key: 'webpage', label: 'note.com/amamiya', platform: '个人主页', url: 'https://note.com/amamiya' },
      ],
      workspace: [
        { key: 'PC', value: 'MacBook Air 15" M3', icon: 'pc' },
        { key: 'Tool', value: 'Ulysses · 縦式エディタ', icon: 'tool' },
        { key: 'Music', value: 'ピアノソロ・雨音環境音', icon: 'music' },
      ],
      community: {
        artlistCount: 0,
        plazaPostCount: 0,
        followerCount: 0,
        followingCount: 0,
        following: false,
        followedBy: false,
      },
      requestSummary: null,
    },

    self: {
      key: 'self',
      label: '我自己的主页（创作者视角）',
      isSelf: true,
      user: {
        id: 31660292,
        name: 'meppoi',
        account: 'ceuilisa_shaft',
        avatarTile: [6, 1],
        bannerType: 'image',
        bannerUrl: BANNER_BALCONY,
        bannerCaption: '我的个人主页背景图',
        isPremium: true,
        isOfficial: false,
        isAcceptRequest: false,
        followedBack: false,
        isMypixiv: false,
        canSendMessage: false,
        isFollowed: false,
        followRestrict: 'public',
        isMuted: false,
        isPinned: false,
        bioOriginal: 'Pixiv-Shaft 开发者。平时收藏喜欢的插画与风景，也在社区整理主题画单与更新动态。',
        bioTranslated: 'Pixiv-Shaft 开发者。平时收藏喜欢的插画与风景，也在社区整理主题画单与更新动态。',
      },
      profile: {
        gender: '男性',
        region: '中国 · 上海',
        birthday: '05-12',
        job: '软件工程师',
        pixivUrl: 'https://www.pixiv.net/users/31660292',
        totalFollowUsers: 512,
        totalMypixivUsers: 9,
        totalIllusts: 26,
        totalManga: 0,
        totalMangaSeries: 0,
        totalNovels: 0,
        totalNovelSeries: 0,
        totalBookmarksPublic: 2490,
      },
      socials: [
        { key: 'github', label: 'CeuiLiSA/Pixiv-Shaft', platform: 'GitHub', url: 'https://github.com/CeuiLiSA/Pixiv-Shaft' },
        { key: 'webpage', label: 'pixshaft.com', platform: '官网', url: 'https://pixshaft.com' },
      ],
      workspace: [
        { key: 'PC', value: 'Mac Studio M4 Max · Pixel 8', icon: 'pc' },
        { key: 'Tool', value: 'Android Studio · Kotlin · AGSL', icon: 'tool' },
      ],
      community: {
        artlistCount: 3,
        plazaPostCount: 2,
        followerCount: 3290,
        followingCount: 128,
        following: false,
        followedBy: false,
      },
      requestSummary: null,
    },

    muted: {
      key: 'muted',
      label: '已屏蔽画师态（风控提示）',
      isSelf: false,
      user: {
        id: 88102944,
        name: '黒羽カゲロウ',
        account: 'kuroha_kagerou',
        avatarTile: [4, 0],
        bannerType: 'gradient',
        bannerUrl: null,
        bannerCaption: '无自定义背景，使用主题渐变',
        isPremium: false,
        isOfficial: false,
        isAcceptRequest: false,
        followedBack: false,
        isMypixiv: false,
        canSendMessage: false,
        isFollowed: false,
        followRestrict: 'public',
        isMuted: true,
        isPinned: false,
        bioOriginal: 'ダークファンタジー中心のイラスト投稿アカウントです。過激表現を含む作品があります。',
        bioTranslated: '以暗黑奇幻风格为主的插画投稿账号，包含部分刺激性题材作品。',
      },
      profile: {
        gender: '',
        region: '日本',
        birthday: '',
        job: '画师',
        pixivUrl: 'https://www.pixiv.net/users/88102944',
        totalFollowUsers: 42,
        totalMypixivUsers: 0,
        totalIllusts: 128,
        totalManga: 14,
        totalMangaSeries: 0,
        totalNovels: 0,
        totalNovelSeries: 0,
        totalBookmarksPublic: 89,
      },
      socials: [
        { key: 'twitter', label: '@kuroha_kagerou', platform: 'X (Twitter)', url: 'https://x.com/kuroha_kagerou' },
      ],
      workspace: [],
      community: {
        artlistCount: 0,
        plazaPostCount: 0,
        followerCount: 0,
        followingCount: 0,
        following: false,
        followedBy: false,
      },
      requestSummary: null,
    },
  };

  function getTabsForPersona(persona) {
    const p = persona.profile;
    const c = persona.community;
    const isSelf = persona.isSelf;
    const isNovelistOnly = p.totalIllusts === 0 && p.totalManga === 0 && p.totalNovels > 0;
    const tabs = [];
    if (!isNovelistOnly) tabs.push({ key: 'ILLUST', label: '插画', count: p.totalIllusts });
    if (p.totalManga > 0) tabs.push({ key: 'MANGA', label: '漫画', count: p.totalManga });
    if (p.totalMangaSeries > 0) tabs.push({ key: 'MANGA_SERIES', label: '漫画系列', count: p.totalMangaSeries });
    if (p.totalNovels > 0) tabs.push({ key: 'NOVEL', label: '小说', count: p.totalNovels });
    if (p.totalNovelSeries > 0) tabs.push({ key: 'NOVEL_SERIES', label: '小说系列', count: p.totalNovelSeries });
    tabs.push({ key: 'COLLECTION', label: '收藏', count: p.totalBookmarksPublic });
    if (c.artlistCount > 0 || isSelf) tabs.push({ key: 'ARTLIST', label: '画单', count: c.artlistCount });
    if (c.plazaPostCount > 0 || isSelf) tabs.push({ key: 'PLAZA', label: '广场', count: c.plazaPostCount });
    if (persona.user.isAcceptRequest) tabs.push({ key: 'REQUEST', label: '约稿中', count: persona.requestSummary?.count || 0 });
    tabs.push({ key: 'INFO', label: '资料', count: null });
    return tabs;
  }

  function formatCompact(num) {
    if (num == null) return '0';
    if (num >= 10000) return `${(num / 1000).toFixed(1)}k`;
    if (num >= 1000) return num.toLocaleString('en-US');
    return String(num);
  }

  function formatShortK(num) {
    if (num == null) return '0';
    if (num >= 1000) return `${(num / 1000).toFixed(num >= 10000 ? 0 : 1)}k`;
    return String(num);
  }

  return {
    ATLAS_URL,
    BANNER_DUSK,
    BANNER_BALCONY,
    getTileUrl,
    tileBgStyle,
    ILLUSTS_MAIN,
    MANGA_MAIN,
    MANGA_SERIES,
    NOVELS_MAIN,
    NOVEL_SERIES,
    COLLECTION_ILLUSTS,
    COLLECTION_NOVELS,
    ARTLISTS,
    PLAZA_POSTS,
    REQUEST_PLANS,
    ALL_TAGS_CATALOG,
    FOLDERS_DEFAULT,
    PERSONAS,
    getTabsForPersona,
    formatCompact,
    formatShortK,
  };
})();
