package ceui.pixiv.ui.muted;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import ceui.lisa.helper.SafePattern;
import ceui.lisa.models.TagsBean;
import dregex.Regex;

/**
 * 两条标签规则会不会打架 / 会不会被用户看成重复。
 *
 * <p>为什么是 Java 而不是 Kotlin：判定本体不碰任何 Android API，而本机没有 kotlinc，只有 GraalVM
 * 的 javac。写成 Java 才能在本机用真实 jar 跑通判定表（{@code TagRuleConflictProbe}），而不是交一份
 * 「写完没验证」的 Kotlin。调用方是 Kotlin（{@code MutedTagsFeedFragment} 等），静态方法直接调。
 *
 * <p>分两层，顺序不能换：
 * <ol>
 *   <li><b>真实对抗</b>（{@link Level#HITS_EACH_OTHER}）：口径与
 *       {@code IllustNovelFilter.matchesMutedTags} 逐字相同——正则规则套在对方名字拼出的
 *       {@code *#name,} 串上 {@code find()}。这里说「会打架」就一定会打架。</li>
 *   <li><b>语义重叠</b>（{@link Level#SHARED_TOPIC}）：名字互为子串。这不是判定会打架，是用户直觉上的
 *       「这两条是同一个话题」。只作提示。</li>
 * </ol>
 *
 * <p>dregex 只在「双方都是正则、且互相都没命中对方名字」时上场，判两条正则语言的交集。依据是它
 * README 的 Not supported 一节：<b>dregex 只做整串匹配</b>（原话 "the engine matches only against
 * the full input string"），而线上判定是 {@code find()} 子串命中，所以喂给它的每一侧都要包成
 * {@code .*(X).*} 才对得上口径。包一层会让开头的内联 flag（{@code (?i)}）不再位于串首而编译失败，
 * 这时退回不包装的整串判交——它是 find 判交的子集（能整串同时命中，就必然都能 find 到），
 * 只漏报不误报，正好当降级用。
 *
 * <p>文本侧不经过 dregex：文本 vs 文本走 {@code String.contains}，正则 vs 文本走 {@link Pattern}
 * 的 {@code find()}——那就是线上判定本身。计划书里提过的 {@code Pattern.quote()} + dregex 判文本，
 * 在这里没有位置，因为它能回答的问题 Java 的 {@code find()} 已经答了。
 */
public final class TagRuleConflict {

    private TagRuleConflict() {
    }

    /** 重叠层级。没有层级 = 两条规则互不相干。 */
    public enum Level {
        /** 会命中同一批作品，必须只留一条。 */
        HITS_EACH_OTHER,
        /** 话题上重叠，但按现行判定不一定打架——交给用户自己判断。 */
        SHARED_TOPIC
    }

    /** 冲突弹窗的两颗按钮各留哪一边。左（NEUTRAL）一定是「主动」那一格，右（POSITIVE）是它的反面。 */
    public enum Keep {
        /** 留下这次新加的那条，删掉对面那条。 */
        INCOMING,
        /** 留下对面那条，放弃这次新加的。 */
        EXISTING
    }

    /** 一条待写入的规则与既有规则的重叠，带上两边各属哪个名单。 */
    public static final class Hit {
        public final TagsBean incoming;
        public final TagsBean existing;
        public final Level level;
        public final boolean incomingAllow;
        public final boolean existingAllow;

        Hit(TagsBean incoming, TagsBean existing, Level level,
            boolean incomingAllow, boolean existingAllow) {
            this.incoming = incoming;
            this.existing = existing;
            this.level = level;
            this.incomingAllow = incomingAllow;
            this.existingAllow = existingAllow;
        }

        /** 同一个名单里 → 弹窗说「重复」；跨名单 → 说「冲突」。 */
        public boolean sameList() {
            return incomingAllow == existingAllow;
        }

        @Override
        public String toString() {
            return "Hit{" + (incomingAllow ? "allow" : "block") + ":" + nameOf(incoming)
                    + " vs " + (existingAllow ? "allow" : "block") + ":" + nameOf(existing)
                    + " -> " + level + (sameList() ? " (same list)" : " (cross list)") + "}";
        }
    }

    /**
     * 是不是同一条记录。
     *
     * <p>{@code name} 与 {@code filter_mode} 都相同就算——这正是 {@code MutedTagsFeedFragment}
     * 现有的去重口径。同名单里的「同一条」不是冲突，是「已经在了」，走原有 toast。
     */
    public static boolean isSameRule(TagsBean a, TagsBean b) {
        if (a == null || b == null) {
            return false;
        }
        return a.getFilter_mode() == b.getFilter_mode()
                && nameOf(a).equalsIgnoreCase(nameOf(b));
    }

    /** 两条规则的重叠层级；{@code null} = 不重叠。 */
    public static Level level(TagsBean a, TagsBean b) {
        String an = nameOf(a);
        String bn = nameOf(b);
        if (an.isEmpty() || bn.isEmpty()) {
            return null;
        }
        boolean aRegex = isRegex(a);
        boolean bRegex = isRegex(b);

        // 第一层：真实对抗。
        //
        // 双方都是正则时先让 dregex 判语言交集（精确），判不出来再退回「拿对方的名字当串试命中」
        // （近似）。反过来先试命中会多出无谓的误报：A 能命中 B 的语法文本，不等于 B 能命中它自己
        // 的名字——正则不一定匹配自己的源码串。
        if (aRegex && bRegex) {
            Boolean intersects = regexIntersects(an, bn);
            if (intersects == null) {
                // dregex 不认的语法（锚点、反向引用、懒惰量词……）判不出来，退回近似。
                if (hitsName(an, bn) || hitsName(bn, an)) {
                    return Level.HITS_EACH_OTHER;
                }
            } else if (intersects) {
                return Level.HITS_EACH_OTHER;
            }
            // 精确判出不相交就往下走文本层，不再猜。
        } else if (aRegex || bRegex) {
            // 一方是文本规则。两种判法都「等价于」find，但等价的是不同的问题：
            //
            //   find(正则, 文本名)                  = 「这条正则会命中这条标签名」
            //   dregex(正则包 .*, 文本名精确整名)   = 「存在某个含该标签名的作品，这条正则也会命中它」
            //
            // 后者的语言包装（. 连换行都吃）会比前者宽:.*战记 与 罗小黑 在「罗小黑战记」这种
            // 别的标签上相遇，而这两条规则根本不会命中同一个标签名。那是另一码事——作品层面
            // 的相遇由白名单的短路放行负责，不该拿来当「规则冲突」报给用户。
            //
            // 所以要的是前者，而它 Java 一行就能答，dregex 在这里没有位置。
            if (aRegex && hitsName(an, bn)) {
                return Level.HITS_EACH_OTHER;
            }
            if (bRegex && hitsName(bn, an)) {
                return Level.HITS_EACH_OTHER;
            }
        }

        // 第二层：语义重叠。相同串互相包含，所以不必再单独判相等。
        if (containsIgnoreCase(an, bn) || containsIgnoreCase(bn, an)) {
            return Level.SHARED_TOPIC;
        }
        return null;
    }

    /**
     * 新增（或批量新增）之前该提示的全部重叠。
     *
     * <p>两组比较，调用方只调这一个方法：
     * <ol>
     *   <li>每条 vs 另一边的全部规则——跨类。两边同时存在就是用户自己没想清楚，要问一句。</li>
     *   <li>每条 vs 本名单的全部规则——同类重复。</li>
     * </ol>
     *
     * <p><b>本批内部不参与裁决</b>（计划书 §2.5.5 第 3 行原本要求比起本批彼此）：这个弹窗的
     * 每个按钮都是「留哪一边」，而本批两条都还没入库，没有哪一边是「原有」。硬要比，只能问出
     * 一个「你这两条哪个算原有的」——用户答不上来。而且它们写进去后各自独立判定、互不覆盖，
     * 留着不会有功能问题，用户回头在列表页一眼就能看见并自行删掉。
     *
     * <p>同类比较跳过 {@link #isSameRule}：完全相同的记录不是冲突，是「已经在了」，调用方本来
     * 就该走原有 toast。<b>跨类不跳过</b>——黑名单一条「罗小黑」、白名单一条「罗小黑」，
     * name 与 filter_mode 一模一样，但它们分属两边，正是最该先问清楚的那种。
     *
     * @param incoming      本次要写入的规则，null 与空名字会被跳过
     * @param incomingAllow 这批规则落在哪个名单
     * @param blockTags     现有黑名单，可为 null
     * @param allowTags     现有白名单，可为 null
     */
    public static List<Hit> findIncomingConflicts(List<TagsBean> incoming, boolean incomingAllow,
                                                  List<TagsBean> blockTags, List<TagsBean> allowTags) {
        if (incoming == null || incoming.isEmpty()) {
            return Collections.emptyList();
        }
        List<TagsBean> same = incomingAllow ? allowTags : blockTags;
        List<TagsBean> other = incomingAllow ? blockTags : allowTags;
        List<TagsBean> samePool = same == null ? Collections.emptyList() : same;
        List<TagsBean> otherPool = other == null ? Collections.emptyList() : other;

        List<Hit> out = new ArrayList<>();
        for (int i = 0; i < incoming.size(); i++) {
            TagsBean one = incoming.get(i);
            if (one == null || nameOf(one).isEmpty()) {
                continue;
            }
            for (TagsBean e : otherPool) {
                Level level = level(one, e);
                if (level != null) {
                    out.add(new Hit(one, e, level, incomingAllow, !incomingAllow));
                }
            }
            for (TagsBean e : samePool) {
                if (isSameRule(one, e)) {
                    continue;
                }
                Level level = level(one, e);
                if (level != null) {
                    out.add(new Hit(one, e, level, incomingAllow, incomingAllow));
                }
            }
        }
        return out;
    }

    /**
     * 改名前的重叠判定：把「改名后的新规则」当成 incoming 走一遍 §2.5，
     * 但<b>把改名前的自己从名单里摘掉</b>。
     *
     * <p>不摘掉会怎样：白名单里已有 {@code 罗小黑}，你把它改成 {@code 罗小黑TV版}。
     * {@code 罗小黑} 与 {@code 罗小黑TV版} 互为子串，判定会报一条「与本名单的 罗小黑 重叠」
     * ——而那条正是你正在改的这一行。用户看到「留新增 / 保留原有」，保留原有等于放弃改名，
     * 保留新增等于自己覆盖自己，两条路都不对。
     *
     * <p>只摘掉<b>同名单里与旧规则完全相同（{@link #isSameRule}：名字同、模式同）</b>的那一条，
     * 不按引用比较——调用方手里的 {@link TagsBean} 可能是从缓存拷贝出来的副本，引用相等靠不住。
     * 模式也要对上：白名单里若同时存在 {@code 罗小黑}（文本）与 {@code 罗小黑}（正则），
     * 改文本那条时不该把正则那条一起摘掉，它跟新名字仍然可能重叠。
     *
     * @param oldBean   改名前的规则
     * @param newBean   改名后的规则
     * @param allow     这条规则在哪个名单
     * @param blockTags 现有黑名单
     * @param allowTags 现有白名单
     */
    public static List<Hit> findRenameConflicts(TagsBean oldBean, TagsBean newBean, boolean allow,
                                                List<TagsBean> blockTags, List<TagsBean> allowTags) {
        if (newBean == null) {
            return Collections.emptyList();
        }
        List<TagsBean> same = withoutSelf(oldBean, allow ? allowTags : blockTags);
        List<TagsBean> other = allow ? blockTags : allowTags;
        // findIncomingConflicts 内部还会按 allow 再挑一次同名单 / 对面，这里只需把「摘掉自己」
        // 的那份放对位置：allow 时同名单是 allowTags，反之是 blockTags。
        return findIncomingConflicts(
                Collections.singletonList(newBean),
                allow,
                allow ? other : same,
                allow ? same : other
        );
    }

    /** 从名单里摘掉 oldBean 自己（见 {@link #isSameRule}）；oldBean 为 null 或名字为空时原样返回。 */
    private static List<TagsBean> withoutSelf(TagsBean oldBean, List<TagsBean> pool) {
        if (pool == null || pool.isEmpty()) {
            return Collections.emptyList();
        }
        if (oldBean == null || nameOf(oldBean).isEmpty()) {
            return pool;
        }
        List<TagsBean> out = new ArrayList<>(pool.size());
        for (TagsBean bean : pool) {
            if (bean != null && isSameRule(oldBean, bean)) {
                continue;
            }
            out.add(bean);
        }
        return out;
    }

    /**
     * 冲突弹窗左（NEUTRAL）按钮留哪一边。
     *
     * <p>同名单重复时左是「保留新增」（{@link Keep#INCOMING}）。跨类时左永远是「保留黑名单」，
     * 而黑名单这次可能是新加的那条（加的是黑名单），也可能是对面那条（加的是白名单）——
     * 所以左按钮的 <b>Keep 值</b> 随方向翻转，只有文案是固定的。
     */
    public static Keep leftKeep(boolean incomingAllow, boolean sameList) {
        if (sameList) {
            return Keep.INCOMING;
        }
        return incomingAllow ? Keep.EXISTING : Keep.INCOMING;
    }

    /** 这条正则会不会命中这条标签名。拼串口径与 {@code matchesMutedTags} 相同。 */
    private static boolean hitsName(String regex, String otherName) {
        Pattern pattern = SafePattern.of(regex);
        return pattern != null && pattern.matcher("*#" + otherName + ",").find();
    }

    /**
     * 两条正则语言的 {@code find()} 交集是否非空——即「是否存在某个标签串，两条规则都会命中」。
     *
     * <p>必须<b>同批</b>编译：dregex README 的集合运算示例就是一次 {@code Regex.compile(List)}
     * 再按索引互运算；各自单独 compile 之后无法互相运算。
     *
     * <p>包 {@code .*(X).*} 对齐 find 语义；内联 flag 等只允许出现在串首的写法包不得（README：
     * 内联 flag 只支持写在 pattern 开头），编译失败就退回不包装的整串判交——整串同时命中必然
     * 也 find 得到，所以那是 find 判交的子集，只会漏报、不会误报。
     *
     * <p>返回 {@code null} 表示「dregex 判不出来」（两侧语法都不被支持），由调用方决定怎么退。
     *
     * <p>口径差一点：dregex 的 {@code .} 连换行也吃（README 说它总是多行模式），而 Java 的默认
     * {@code .} 不含行终止符。标签串 {@code *#a,*#b,} 里不会有换行，这个差只影响人为构造的串。
     */
    static Boolean regexIntersects(String a, String b) {
        Boolean strict = intersect(".*(" + a + ").*", ".*(" + b + ").*");
        if (strict != null) {
            return strict;
        }
        return intersect(a, b);
    }

    /** 判交；任一侧编译不过（dregex 遇到不支持的语法会抛 {@code InvalidRegexException}）返回 null。 */
    private static Boolean intersect(String a, String b) {
        try {
            List<Regex> pair = Regex.compile(Arrays.asList(a, b));
            return pair.get(0).doIntersect(pair.get(1));
        } catch (RuntimeException e) {
            // InvalidRegexException：规则里有 dregex 不认的语法（锚点、反向引用、懒惰量词……）。
            // 判不出来就不判，不猜也不炸——外层还有两层文本判定兜着。
            return null;
        }
    }

    private static String nameOf(TagsBean bean) {
        if (bean == null || bean.getName() == null) {
            return "";
        }
        return bean.getName().trim();
    }

    private static boolean isRegex(TagsBean bean) {
        return bean != null && bean.getFilter_mode() == 1;
    }

    private static boolean containsIgnoreCase(String haystack, String needle) {
        return haystack.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
    }

    /** 名字（诊断与文案用，已 trim）。 */
    public static String displayName(TagsBean bean) {
        return nameOf(bean);
    }

    /** 这条规则是不是正则模式——弹窗正文要在名字后面标个小角标。 */
    public static boolean isRegexRule(TagsBean bean) {
        return isRegex(bean);
    }
}
