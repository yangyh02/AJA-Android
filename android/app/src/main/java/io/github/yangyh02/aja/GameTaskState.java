package io.github.yangyh02.aja;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Diagnostic only. Expects complete, untruncated, package-filtered activity output. */
final class GameTaskState {
    final String className, state;
    final int taskId;
    private GameTaskState(String name, String status, int task) {
        className = name; state = status; taskId = task;
    }
    private static final Pattern DISPLAY = Pattern.compile("Display #(\\d+) \\(activities from top to bottom\\):");
    private static final Pattern TASK = Pattern.compile("\\* Task\\{[0-9a-fA-F]+ #([1-9]\\d*)(?: [^}]*)?\\}");
    private static final Pattern HISTORY = Pattern.compile("(?:\\* )?Hist +#\\d+: (ActivityRecord\\{[0-9a-fA-F]+ u\\d+ ([\\w.]+)/(\\.?[a-zA-Z_$][\\w$]*(?:\\.[a-zA-Z_$][\\w$]*)*) t([1-9]\\d*)\\})");
    private static final Pattern STATE = Pattern.compile("(?:mState|state)=([A-Z_]+)(?: .*)?");
    private static final Pattern COUNT = Pattern.compile(" sz=(\\d+)(?= |\\})");
    private static final Pattern TOP = Pattern.compile("(?:topResumedActivity|mResumedActivity|Resumed)[:=] *(ActivityRecord\\{[^}]+\\})");

    static GameTaskState parse(String dump, int displayId, String pkg) {
        if (displayId <= 0 || dump == null || dump.length() > 524288
                || !("com.lilithgame.igame.android.cn".equals(pkg) || "com.farlightgames.igame.gp".equals(pkg))) return null;
        boolean inside = false, seen = false, inRecord = false;
        int task = -1, taskIndent = -1, recordIndent = -1, childCount = -1;
        String record = null, top = null, activity = null, status = null;
        for (String raw : dump.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            int indent = raw.indexOf(line);
            if (line.startsWith("Display #")) {
                Matcher header = DISPLAY.matcher(line);
                if (indent != 0 || !header.matches()) return null;
                inside = header.group(1).equals(Integer.toString(displayId));
                if (inside && seen) return null;
                seen |= inside;
                continue;
            }
            if (!inside) continue;
            if (indent == 0) { inside = false; continue; }
            if (line.startsWith("* Task")) {
                Matcher h = TASK.matcher(line);
                if (task != -1 || !h.matches()) return null;
                try {
                    task = Integer.parseInt(h.group(1));
                    Matcher count = COUNT.matcher(line);
                    if (count.find()) {
                        childCount = Integer.parseInt(count.group(1));
                        if (count.find() || childCount <= 0) return null;
                    } else if (line.contains(" sz=")) return null;
                }
                catch (NumberFormatException invalid) { return null; }
                taskIndent = indent;
                continue;
            }
            if (line.startsWith("* Hist") || line.startsWith("Hist ")) {
                Matcher h = HISTORY.matcher(line);
                if (record != null || task < 1 || indent <= taskIndent || line.length() > 768 || !h.matches()
                        || !pkg.equals(h.group(2)) || !h.group(4).equals(Integer.toString(task))) return null;
                // Package filtering may have omitted a different activity at the top.
                if (childCount > 0 && !line.contains("#" + (childCount-1) + ": ")) return null;
                record = h.group(1);
                activity = h.group(3);
                if (activity.startsWith(".")) activity = pkg + activity;
                if (activity.indexOf('.') < 0 || activity.length() > 512) return null;
                recordIndent = indent;
                inRecord = true;
                continue;
            }
            if (line.startsWith("* ActivityRecord{") || line.startsWith("ActivityRecord{")) return null;
            if (indent <= recordIndent) inRecord = false;
            Matcher t = TOP.matcher(line);
            if (t.matches()) {
                if (top != null && !top.equals(t.group(1))) return null;
                top = t.group(1);
            } else if (line.startsWith("topResumedActivity=ActivityRecord")
                    || line.startsWith("mResumedActivity: ActivityRecord")
                    || line.startsWith("Resumed: ActivityRecord")) return null;
            if (!inRecord) continue;
            if (line.startsWith("packageName=") && !(line + " ").startsWith("packageName=" + pkg + " ")) return null;
            if (line.startsWith("state=") || line.startsWith("mState=")) {
                Matcher s = STATE.matcher(line);
                if (status != null || !s.matches() || line.contains(" state=") || line.contains(" mState=")) return null;
                status = s.group(1);
            }
            if (line.startsWith("finishing=true") || line.contains(" finishing=true")) return null;
        }
        if (record == null || (top != null && (!top.equals(record) || !"RESUMED".equals(status)))) return null;
        if (!"PAUSED".equals(status) && !"RESUMED".equals(status) && !"STOPPED".equals(status)) status = "UNKNOWN";
        return new GameTaskState(activity, status, task);
    }

    // AOSP emits a task header for every matching history item with -p. This
    // summary is informational only. It never exposes a task ID or permits input.
    private static final Pattern SECTION = Pattern.compile("Display\\s*#(\\d+)\\b[^\\r\\n]*:");
    private static final Pattern ITEM = Pattern.compile(
            "(?:\\*\\s*)?Hist\\s*#\\d+\\s*:\\s*ActivityRecord\\{[\\da-fA-F]+\\s+u\\d+\\s+"
            + "([\\w.]+)/(\\.?[a-zA-Z_$][\\w$]*(?:\\.[a-zA-Z_$][\\w$]*)*)"
            + "\\s+t([1-9]\\d{0,9})\\s*\\}");
    private static final Pattern SIGNAL = Pattern.compile(
            "(?:^|\\s)(mVisible|reportedDrawn|firstWindowDrawn)=(true|false)(?=\\s|$)");
    private static final Pattern LIFE = Pattern.compile(
            "(?:state|mState)=(INITIALIZING|STARTED|RESUMED|PAUSING|PAUSED|STOPPING|STOPPED|"
            + "RESTARTING_PROCESS|FINISHING|DESTROYING|DESTROYED)(?=\\s|$)");

    private static final class Page {
        String name, state = "UNKNOWN", visible = "?", drawn = "?", first = "?";
        final int indent;
        boolean discard;
        Page(String component, int level) {
            int dot = component.lastIndexOf('.');
            name = component.substring(dot + 1);
            indent = level;
        }

        void detail(String line, String pkg) {
            if (line.startsWith("packageName=") && !(line + " ").startsWith("packageName=" + pkg + " "))
                discard = true;
            if (line.startsWith("state=") || line.startsWith("mState=")) {
                Matcher life = LIFE.matcher(line);
                if (life.lookingAt()) {
                    if (!state.equals("UNKNOWN") && !state.equals(life.group(1))) discard = true;
                    state = life.group(1);
                }
                if (line.contains(" finishing=true")) discard = true;
            }
            if (line.startsWith("finishing=true")) discard = true;
            if (!line.startsWith("mVisibleRequested=") && !line.startsWith("mVisible=")
                    && !line.startsWith("startingData=") && !line.startsWith("firstWindowDrawn=")
                    && !line.startsWith("reportedDrawn=")) return;
            Matcher fields = SIGNAL.matcher(line);
            while (fields.find()) {
                String value = fields.group(2).equals("true") ? "是" : "否";
                switch (fields.group(1)) {
                    case "mVisible": visible = value; break;
                    case "reportedDrawn": drawn = value; break;
                    case "firstWindowDrawn": first = value; break;
                }
            }
        }
        String summary() {
            return name + " · " + state + " · 可见 " + visible + " · 首帧 " + first + " · 报告绘制 " + drawn;
        }
    }

    static String diagnostic(String dump, int displayId, String pkg) {
        if (displayId <= 0 || !("com.lilithgame.igame.android.cn".equals(pkg)
                || "com.farlightgames.igame.gp".equals(pkg))) return "屏号或游戏无效";
        if (dump == null || dump.trim().isEmpty()) return "系统未返回页面信息";
        if (dump.length() > 524288) return "页面诊断超出长度限制";
        java.util.ArrayList<Page> pages = new java.util.ArrayList<>();
        boolean inside = false, found = false;
        int base = -1, histories = 0;
        String currentTask = null;
        Page page = null;
        for (String raw : dump.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            int indent = raw.indexOf(line);
            if (line.startsWith("Display #") || line.startsWith("Display#")) {
                Matcher header = SECTION.matcher(line);
                inside = header.matches() && header.group(1).equals(Integer.toString(displayId));
                if (inside && found) return "目标屏记录重复，无法确认";
                found |= inside;
                base = indent;
                currentTask = null;
                page = null;
                continue;
            }
            if (!inside) continue;
            if (indent <= base) { inside = false; continue; }
            if (line.startsWith("* Task{") || line.startsWith("Task{")) {
                page = null;
                Matcher task = TASK.matcher(line.startsWith("* ") ? line : "* " + line);
                currentTask = task.matches() ? task.group(1) : null;
                continue;
            }
            if (line.startsWith("* Hist") || line.startsWith("Hist ") || line.startsWith("Hist#")) {
                page = null;
                if (line.length() > 768 || !line.contains(" " + pkg + "/")) continue;
                histories++;
                Matcher item = ITEM.matcher(line);
                if (!item.matches() || !pkg.equals(item.group(1))
                        || (currentTask != null && !currentTask.equals(item.group(3)))) continue;
                if (item.group(2).length() > 512 || item.group(2).indexOf('.') < 0) continue;
                page = new Page(item.group(2), indent);
                pages.add(page);
                continue;
            }
            if (page == null) continue;
            if (indent <= page.indent || line.startsWith("Client:") || line.startsWith("* ")) {
                page = null;
                continue;
            }
            if (line.length() <= 2048) page.detail(line, pkg);
        }
        if (!found) return "未找到目标屏的页面区段";
        if (histories == 0) return "目标屏内未找到所选游戏的历史记录";
        int count = 0, resumed = 0, paused = 0, stopped = 0, visible = 0;
        Page only = null, running = null, shown = null;
        for (Page p : pages) {
            if (p.discard) continue;
            count++;
            only = p;
            if ("RESUMED".equals(p.state)) { running = p; resumed++; }
            if ("PAUSED".equals(p.state)) paused++;
            if ("STOPPED".equals(p.state)) stopped++;
            if ("是".equals(p.visible)) { shown = p; visible++; }
        }
        if (count == 0) return "游戏历史 " + histories + " 条，未解析出有效页面";
        String totals = "游戏历史 " + histories + " 条 · RESUMED " + resumed
                + " · PAUSED " + paused + " · STOPPED " + stopped;
        if (count == 1 && histories == 1) return only.summary();
        if (resumed == 1) return totals + " · 运行记录 " + running.summary();
        if (visible == 1) return totals + " · 可见记录 " + shown.summary();
        return totals + " · 可见 " + visible + " · 未确定唯一页面";
    }
}
