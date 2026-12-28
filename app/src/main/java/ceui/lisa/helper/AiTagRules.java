package ceui.lisa.helper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 「用 AI 标签辅助识别 AI 作品」的规则表与匹配（issue #1252 需求 1）。
 *
 * <p>官方 {@code ai_type == 2} 仍是唯一权威标记，但有些作者只打 AI 相关标签、不打官方标识，
 * 「屏蔽 AI」就会漏掉它们。这里把「标签命中」做成 AI 判定的**第二个来源**：判定入口统一收在
 * {@link IllustNovelFilter#isAiWork(ceui.pixiv.api.model.Illust)} /
 * {@link IllustNovelFilter#isAiWork(ceui.loxia.Novel)}，命中标签与官方标记完全同等——参与
 * 屏蔽、仅看 AI、打码，不另立一套口径。
 *
 * <p>规则分两类，两类都能逐条停用：
 * <ul>
 *   <li>内置：[#BUILTIN_TAGS] 编译期固定，只能停用、不能删除；</li>
 *   <li>自定义：用户自己加的标签，可停用也可删除。</li>
 * </ul>
 * 停用集合（{@code aiTagDisabledTags}）两类共用一份：保存时已保证自定义标签不与内置标签撞名，
 * 所以同一个集合里不会出现「同一个词既是内置又自定义」的歧义。
 *
 * <p>匹配口径是**精确等值**（忽略大小写与首尾空白），不做子串匹配：标签是作者手写的短词，
 * 子串命中会把「AI生成作品集」以外的正常标签也吞进来，误伤的代价比漏判高得多。
 *
 * <p>纯静态、不读设置，方便裸 JVM 单测——读 {@code Shaft.sSettings} 的便捷版在
 * {@link IllustNovelFilter} 里。见 AiTagRulesTest。
 */
public final class AiTagRules {

    /**
     * 内置标签清单（取自 issue #1252，顺序即设置 sheet 里的展示顺序）。
     *
     * <p>清单只增不改：往里加条目对老用户是「默认启用」的新规则（不需要迁移），删条目则会让
     * 老用户的停用集合里留下永远匹配不到的词——无害，但没必要。
     */
    private static final String[] BUILTIN_TAGS = {
            "ai生成",
            "ai生成作品",
            "ai作画",
            "aiイラスト",
            "aigenerated",
            "ai-generated",
            "ai_generated",
            "aiassisted",
            "ai-assisted",
            "ai_assisted",
            "ai辅助",
            "aiアシスト",
            "aiアシスタンス",
            "ai+ps",
            "aiart",
            "aiartwork",
            "aigirl",
            "ai作品",
            "ai生成イラスト",
            "ai画像",
            "ai绘画",
            "novelai",
            "novelaidiffusion",
            "stablediffusion",
    };

    private static final List<String> BUILTIN_LIST =
            Collections.unmodifiableList(Arrays.asList(BUILTIN_TAGS));

    /** 规范化后的内置标签集合，逐条匹配时 O(1) 查表。 */
    private static final Set<String> BUILTIN_KEYS;

    static {
        Set<String> keys = new HashSet<>();
        for (String tag : BUILTIN_TAGS) {
            keys.add(normalize(tag));
        }
        BUILTIN_KEYS = Collections.unmodifiableSet(keys);
    }

    /** 默认规则（未停用、无自定义）的零分配快路径快照。 */
    private static final RuleSnapshot DEFAULT_SNAPSHOT =
            new RuleSnapshot(Collections.emptySet(), Collections.emptySet(), BUILTIN_KEYS);

    /** 最近一次解析出的 (disabled, userTags) 合并查找表，避免瀑布流每张卡每条标签线性扫描。 */
    private static volatile RuleSnapshot sCachedSnapshot = DEFAULT_SNAPSHOT;

    private AiTagRules() {
    }

    /** 内置标签（不可变，按展示顺序）。 */
    public static List<String> builtinTags() {
        return BUILTIN_LIST;
    }

    /**
     * 比较用的规范形式：去掉首尾空白 + 转小写。
     *
     * <p>用 {@link Locale#ROOT} 而不是默认 Locale：土耳其语等语言里 {@code "I".toLowerCase()}
     * 会变成无点的 {@code ı}，那会让「AI」这类标签在部分系统语言下突然匹配不上。
     * 绝大多数 Pixiv 标签已无首尾空白且不含大写字母，快路径直接返回原串，零分配。
     */
    public static String normalize(String tag) {
        if (tag == null) {
            return "";
        }
        int len = tag.length();
        if (len == 0) {
            return "";
        }
        if (tag.charAt(0) > ' ' && tag.charAt(len - 1) > ' ') {
            boolean alreadyNormalized = true;
            for (int i = 0; i < len; i++) {
                char c = tag.charAt(i);
                if ((c >= 'A' && c <= 'Z')
                        || (c >= 0x80 && (Character.isUpperCase(c)
                        || Character.isTitleCase(c)
                        || Character.isSurrogate(c)
                        || c == '\u0130'))) {
                    alreadyNormalized = false;
                    break;
                }
            }
            if (alreadyNormalized) {
                return tag;
            }
        }
        return tag.trim().toLowerCase(Locale.ROOT);
    }

    /** 该标签是不是内置标签（忽略大小写与首尾空白）。 */
    public static boolean isBuiltinTag(String tag) {
        return BUILTIN_KEYS.contains(normalize(tag));
    }

    /**
     * 单条标签是否命中 AI 规则。
     *
     * @param disabled 已停用的标签（内置 / 自定义混装，比较时各自规范化）
     * @param userTags 用户自定义标签
     */
    public static boolean isAiTag(String tagName, Set<String> disabled, Set<String> userTags) {
        String key = normalize(tagName);
        if (key.isEmpty()) {
            return false;
        }
        return resolveSnapshot(disabled, userTags).activeKeys.contains(key);
    }

    /** 一组标签里只要有一条命中就算 AI 作品；空列表 / null 一律不算。 */
    public static boolean hasAiTag(List<String> tagNames, Set<String> disabled, Set<String> userTags) {
        if (tagNames == null || tagNames.isEmpty()) {
            return false;
        }
        Set<String> activeKeys = resolveSnapshot(disabled, userTags).activeKeys;
        if (activeKeys.isEmpty()) {
            return false;
        }
        for (int i = 0, n = tagNames.size(); i < n; i++) {
            String key = normalize(tagNames.get(i));
            if (!key.isEmpty() && activeKeys.contains(key)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 直接遍历 {@link ceui.loxia.Tag} 列表判断 AI 标签，避免调用方每张卡先分配一次 {@code getTagNames()} 列表。
     */
    public static boolean hasAiTagInTags(
            List<ceui.loxia.Tag> tags, Set<String> disabled, Set<String> userTags) {
        if (tags == null || tags.isEmpty()) {
            return false;
        }
        Set<String> activeKeys = resolveSnapshot(disabled, userTags).activeKeys;
        if (activeKeys.isEmpty()) {
            return false;
        }
        for (int i = 0, n = tags.size(); i < n; i++) {
            ceui.loxia.Tag tag = tags.get(i);
            if (tag == null) {
                continue;
            }
            String key = normalize(tag.getName());
            if (!key.isEmpty() && activeKeys.contains(key)) {
                return true;
            }
        }
        return false;
    }

    private static RuleSnapshot resolveSnapshot(Set<String> disabled, Set<String> userTags) {
        boolean disabledEmpty = disabled == null || disabled.isEmpty();
        boolean userEmpty = userTags == null || userTags.isEmpty();
        if (disabledEmpty && userEmpty) {
            return DEFAULT_SNAPSHOT;
        }
        RuleSnapshot cached = sCachedSnapshot;
        if (cached.matches(disabled, userTags)) {
            return cached;
        }
        Set<String> disabledCopy = disabledEmpty
                ? Collections.emptySet()
                : Collections.unmodifiableSet(new HashSet<>(disabled));
        Set<String> userCopy = userEmpty
                ? Collections.emptySet()
                : Collections.unmodifiableSet(new HashSet<>(userTags));
        Set<String> disabledNormalized = disabledCopy.isEmpty()
                ? Collections.emptySet()
                : normalizeAll(disabledCopy);
        Set<String> active = new HashSet<>(BUILTIN_KEYS.size() + userCopy.size());
        for (String key : BUILTIN_KEYS) {
            if (!disabledNormalized.contains(key)) {
                active.add(key);
            }
        }
        for (String tag : userCopy) {
            String key = normalize(tag);
            if (!key.isEmpty() && !disabledNormalized.contains(key)) {
                active.add(key);
            }
        }
        RuleSnapshot next = new RuleSnapshot(disabledCopy, userCopy, Collections.unmodifiableSet(active));
        sCachedSnapshot = next;
        return next;
    }

    private static Set<String> normalizeAll(Set<String> tags) {
        Set<String> out = new HashSet<>(tags.size());
        for (String tag : tags) {
            String key = normalize(tag);
            if (!key.isEmpty()) {
                out.add(key);
            }
        }
        return out;
    }

    private static final class RuleSnapshot {
        final Set<String> disabled;
        final Set<String> userTags;
        final Set<String> activeKeys;

        RuleSnapshot(Set<String> disabled, Set<String> userTags, Set<String> activeKeys) {
            this.disabled = disabled;
            this.userTags = userTags;
            this.activeKeys = activeKeys;
        }

        boolean matches(Set<String> otherDisabled, Set<String> otherUserTags) {
            return setEquals(disabled, otherDisabled) && setEquals(userTags, otherUserTags);
        }

        private static boolean setEquals(Set<String> cached, Set<String> other) {
            if (other == null || other.isEmpty()) {
                return cached.isEmpty();
            }
            return cached.size() == other.size() && cached.equals(other);
        }
    }

    /**
     * 是否还有任何一条规则处于启用状态。
     *
     * <p>规则全关时标签匹配没有任何意义，调用方据此早退——
     * {@link IllustNovelFilter#isAiWork(boolean, List)} 就是拿它挡在逐条规范化比较之前。
     *
     * <p>停用集合是 Set，不会有重复条目，所以它比内置总数少时，必然还有内置没被停用——这一支
     * 是 O(1)，绝大多数用户都走这里。真的停用满 24 条以上才去逐条数。
     *
     * <p>口径与设置页的摘要一致：内置启用数 + 自定义启用数都为 0 时才返回 false。
     */
    public static boolean hasEnabledRule(Set<String> disabled, Set<String> userTags) {
        if (disabled == null || disabled.isEmpty()) {
            return true;
        }
        if (disabled.size() < BUILTIN_KEYS.size()) {
            return true;
        }
        int builtinDisabled = 0;
        for (String tag : disabled) {
            if (BUILTIN_KEYS.contains(normalize(tag))) {
                builtinDisabled++;
            }
        }
        if (builtinDisabled < BUILTIN_KEYS.size()) {
            return true;
        }
        if (userTags == null || userTags.isEmpty()) {
            return false;
        }
        for (String tag : userTags) {
            if (!containsNormalized(disabled, normalize(tag))) {
                return true;
            }
        }
        return false;
    }

    /** 集合里是否已有这个标签（忽略大小写与首尾空白），用于保存时的去重。 */
    public static boolean containsTag(Iterable<String> tags, String tag) {
        return containsNormalized(tags, normalize(tag));
    }

    /** 当前仍启用的内置标签数量（停用集合里可能有已下线的历史词，不能直接用总数相减）。 */
    public static int enabledBuiltinCount(Set<String> disabled) {
        return enabledCount(BUILTIN_LIST, disabled);
    }

    /** 一组标签里当前「启用」的条数：不在停用集合里的都算。 */
    public static int enabledCount(Iterable<String> tags, Set<String> disabled) {
        if (tags == null) {
            return 0;
        }
        int count = 0;
        for (String tag : tags) {
            if (!containsNormalized(disabled, normalize(tag))) {
                count++;
            }
        }
        return count;
    }

    /** 规则集合里的有效条目（去掉 null / 空白），按传入顺序返回，供界面展示。 */
    public static List<String> sanitized(Iterable<String> tags) {
        List<String> out = new ArrayList<>();
        if (tags == null) {
            return out;
        }
        for (String tag : tags) {
            if (tag == null) {
                continue;
            }
            String trimmed = tag.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    private static boolean containsNormalized(Iterable<String> tags, String key) {
        if (tags == null || key.isEmpty()) {
            return false;
        }
        for (String tag : tags) {
            if (key.equals(normalize(tag))) {
                return true;
            }
        }
        return false;
    }
}
