package ceui.lisa.helper;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 用户手写正则规则的编译缓存与容错。
 *
 * <p>吸引子：{@code matchesMutedTags} 原本是裸的 {@code Pattern.compile(bean.getName())}，
 * 跑在 feeds mapper 的热路径上（每条作品都要过一遍、在 {@code Dispatchers.Default} 里）。
 * 用户存下一条手误的半截正则（{@code [} / {@code 罗小黑(}）之后，<b>每一次判定都会重新
 * parse 一次并抛 {@link PatternSyntaxException}</b> —— 列表直接炸成错误态，甚至崩进程。
 *
 * <p>这里只做两件事，都不依赖 Android API（方便在裸 JVM 单测里覆盖）：
 * <ul>
 *   <li>编译结果按 pattern 串缓存，热路径退化成一次 Map 读；</li>
 *   <li>编译失败存哨兵，对外返回 {@code null} 表示「这条规则不生效」——绝不抛。</li>
 * </ul>
 *
 * <p>日志由调用方在 {@code onFirstFailure} 里记：同一条坏串只会回调一次，不给热路径刷屏。
 *
 * <p>注意：坏规则<b>依旧允许写进库</b>。列表里看得见、开关在、能自己删——比「输入被吞掉」好。
 */
public final class SafePattern {

    private SafePattern() {
    }

    /**
     * 「这条串已经证明编译不过」的占位。
     *
     * <p>它只做 Map 里的标记，<b>永远只按引用相等判断，绝不交给调用方去匹配</b>——
     * 空正则 {@code Pattern.compile("")} 的 {@code find()} 对任何串都返回 true，
     * 真拿它去判定会把所有作品都放过（或全屏蔽），所以出口一律转成 {@code null}。
     */
    private static final Pattern BROKEN = Pattern.compile("");

    private static final Map<String, Pattern> sCache = new ConcurrentHashMap<>();

    /**
     * 编译一条用户规则；非法正则返回 {@code null}（= 这条不生效），绝不抛。
     *
     * <p>不回调 {@code onFirstFailure} 的简版，给「失败与否不影响后续行为」的调用方用。
     */
    public static Pattern of(String regex) {
        return of(regex, null);
    }

    /**
     * 同 {@link #of(String)}，但首次遇到某条非法正则时回调一次 {@code onFirstFailure}。
     *
     * @param onFirstFailure 只在同一条坏串第一次编译失败时被调用；可以为 {@code null}
     */
    public static Pattern of(String regex, Consumer<PatternSyntaxException> onFirstFailure) {
        if (regex == null || regex.isEmpty()) {
            return null;
        }
        Pattern cached = sCache.get(regex);
        if (cached != null) {
            return cached == BROKEN ? null : cached;
        }
        try {
            Pattern compiled = Pattern.compile(regex);
            Pattern previous = sCache.putIfAbsent(regex, compiled);
            // 并发下另一线程先写入了同一条规则（编译结果等价），用它即可。
            Pattern winner = previous == null ? compiled : previous;
            return winner == BROKEN ? null : winner;
        } catch (PatternSyntaxException e) {
            // putIfAbsent 的返回值证明「是不是第一个踩雷的线程」，回调因此天然只触发一次。
            boolean first = sCache.putIfAbsent(regex, BROKEN) == null;
            if (first && onFirstFailure != null) {
                onFirstFailure.accept(e);
            }
            return null;
        }
    }

    /** 清空缓存。只给单测与「规则编辑器改了实现」这类场景用，热路径不要调。 */
    public static void clearCache() {
        sCache.clear();
    }
}
