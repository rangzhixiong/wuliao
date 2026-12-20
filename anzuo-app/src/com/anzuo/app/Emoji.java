package com.anzuo.app;

/**
 * 表情：全部用系统自带的 Unicode emoji，不打包图片、不联网、不占体积。
 *
 * 为什么不打包图片：这个应用一条连接上一帧一帧地传，emoji 走的是普通的
 * UTF-8 文本，签名、落盘、重发全都沿用消息本来的通道，一行协议都不用改。
 * 换成图片就得给每个表情算哈希、分块、续传——为了一个笑脸不值得。
 *
 * 唯一的代价：显示成什么样取决于对面的系统字体。这在去中心化的场景里是
 * 可以接受的——至少内容不会丢，也不会因为版本不同而「对方看不到」。
 *
 * 纯逻辑，不碰 Android，可以在桌面上单测。
 */
public class Emoji {

    /** 分组名。面板顶部一行切换用 */
    public static final String[] NAMES = {"常用", "手势", "心情", "其他"};

    private static final String[][] GROUPS = {
            {
                    "😀", "😄", "😁", "😆", "😅", "😂", "🤣", "🙂",
                    "😉", "😊", "😍", "🥰", "😘", "😜", "🤪", "🤔",
                    "😐", "😑", "🙄", "😏", "😥", "😮", "😪", "😴",
                    "😌", "😔", "😕", "🙃", "😲", "😭", "😤", "🥺",
                    "😡", "😱", "😳", "🤯", "🤫", "🥳", "😇", "🤗"
            },
            {
                    "👍", "👎", "👌", "✌\uFE0F", "🤞", "🤟", "🤘", "🤙",
                    "👈", "👉", "👆", "👇", "☝\uFE0F", "✋\uFE0F", "🤚", "🖐\uFE0F",
                    "🖖", "👋", "🤝", "🙏", "💪", "👏", "🙌", "👐",
                    "🤲", "☺\uFE0F", "🤏", "🙇", "💁", "🙅", "🙆", "🤷",
                    "🤦", "🤳", "💅", "👀", "👁\uFE0F", "🧠", "🫡", "🤌"
            },
            {
                    "❤\uFE0F", "🧡", "💛", "💚", "💙", "💜", "🖤", "🤍",
                    "💔", "❣\uFE0F", "💕", "💞", "💓", "💗", "💖", "💘",
                    "💝", "💟", "✨", "⭐", "🌟", "🔥", "💯", "🎉",
                    "🎊", "🎁", "🌈", "☀\uFE0F", "🌙", "☁\uFE0F", "⚡", "❄\uFE0F",
                    "🍀", "🌸", "🌺", "🌻", "🌹", "🌊", "🍁", "🎈"
            },
            {
                    "😺", "😸", "😹", "😻", "😼", "😽", "🙀", "😿",
                    "🐶", "🐱", "🐭", "🐹", "🐰", "🦊", "🐻", "🐼",
                    "🐨", "🐯", "🦁", "🐮", "🐷", "🐸", "🐵", "🐔",
                    "🍎", "🍊", "🍉", "🍓", "🍑", "🍒", "🥑", "🍕",
                    "🍔", "🍟", "🍜", "🍚", "🍰", "☕", "🍺", "🥤"
            }
    };

    public static int groupCount() {
        return GROUPS.length;
    }

    public static String[] group(int i) {
        if (i < 0 || i >= GROUPS.length) return GROUPS[0];
        return GROUPS[i];
    }

    public static String name(int i) {
        if (i < 0 || i >= NAMES.length) return NAMES[0];
        return NAMES[i];
    }

    /**
     * 这条消息是不是「只有表情」——只有表情的气泡要放大显示，
     * 否则一个 😀 混在 14sp 的字堆里根本看不清。
     *
     * 允许夹空格与零宽连接符；最多 12 个，超过就当普通文字，
     * 免得一长串表情被撑成一行巨型气球。
     */
    public static boolean isEmojiOnly(String s) {
        if (s == null) return false;
        String v = s.trim();
        if (v.isEmpty()) return false;
        int n = 0;
        for (int i = 0; i < v.length(); ) {
            int cp = v.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == ' ') continue;
            if (cp == 0xFE0F || cp == 0x200D || cp == 0x20E3) continue;   // 变体选择符 / 零宽 / 键帽
            if (cp >= 0x1F3FB && cp <= 0x1F3FF) continue;                // 肤色修饰
            if (!isEmojiCp(cp)) return false;
            if (++n > 12) return false;
        }
        return n > 0;
    }

    /** 数一下有几个表情（代理对按一个算） */
    public static int count(String s) {
        if (s == null) return 0;
        int n = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == ' ' || cp == 0xFE0F || cp == 0x200D) continue;
            if (isEmojiCp(cp)) n++;
        }
        return n;
    }

    /** 粗略的「这个码点是可以单独当表情用的」判断，覆盖常用区块 */
    static boolean isEmojiCp(int cp) {
        return (cp >= 0x1F300 && cp <= 0x1FAFF)
                || (cp >= 0x1F000 && cp <= 0x1F0FF)
                || (cp >= 0x1F900 && cp <= 0x1F9FF)
                || (cp >= 0x2600 && cp <= 0x27BF)
                || (cp >= 0x2B00 && cp <= 0x2BFF)
                || (cp >= 0x2190 && cp <= 0x21FF)
                || (cp >= 0x2900 && cp <= 0x297F)
                || (cp >= 0x25AA && cp <= 0x25FE)
                || cp == 0x00A9 || cp == 0x00AE || cp == 0x2122 || cp == 0x2139
                || cp == 0x203C || cp == 0x2049 || cp == 0x3030 || cp == 0x303D
                || cp == 0x3297 || cp == 0x3299;
    }

    /** 气泡里该用多大字号 */
    public static float bubbleSp(String body) {
        if (!isEmojiOnly(body)) return 14.5f;
        int n = count(body);
        if (n <= 1) return 34f;
        if (n <= 3) return 28f;
        return 22f;
    }
}
