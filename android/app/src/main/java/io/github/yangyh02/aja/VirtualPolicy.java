package io.github.yangyh02.aja;

/** Only the two supported games and an explicitly chosen non-default display. */
final class VirtualPolicy {
    static final int WIDTH = 720, HEIGHT = 1280, DPI = 320;
    static final String CN = "com.lilithgame.igame.android.cn";
    static final String GLOBAL = "com.farlightgames.igame.gp";
    static boolean game(String pkg) { return CN.equals(pkg) || GLOBAL.equals(pkg); }
    static boolean matches(String expected, CharSequence actual) {
        return actual != null && game(actual.toString())
                && (expected == null || expected.contentEquals(actual));
    }

    static String[] launch(int id, String pkg, String activity, boolean info) {
        if (id <= 0 || !game(pkg) || activity == null || activity.length() > 512
                || !activity.matches("[A-Za-z_$][A-Za-z0-9_$]*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*)+"))
            throw new IllegalArgumentException("游戏启动入口无效");
        // Use the actual launcher activity (including activity-alias), not a second
        // implicit resolution under a different UID. Components can have a Unity
        // or SDK class name outside the application package.
        return new String[]{"/system/bin/cmd", "activity", "start-activity",
                "--user", "current", "--display", Integer.toString(id),
                "-a", "android.intent.action.MAIN", "-c",
                info ? "android.intent.category.INFO" : "android.intent.category.LAUNCHER",
                "-n", pkg + "/" + activity};
    }

    static String[] input(int id, int x, int y, int u, int v, int ms) {
        if (id <= 0 || x < 0 || x >= WIDTH || u < 0 || u >= WIDTH ||
                y < 0 || y >= HEIGHT || v < 0 || v >= HEIGHT || ms < 0 || ms > 3000)
            throw new IllegalArgumentException();
        String target = Integer.toString(id);
        if (ms == 0)
            return new String[]{"/system/bin/input", "-d", target, "tap", ""+x, ""+y};
        return new String[]{"/system/bin/input", "-d", target, "swipe",
                ""+x, ""+y, ""+u, ""+v, ""+ms};
    }
}
