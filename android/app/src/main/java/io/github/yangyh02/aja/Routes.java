package io.github.yangyh02.aja;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/** Read-only directions. A route is never a list of touch coordinates. */
public final class Routes {
    private final Map<String, Map<String, String>> graph = new LinkedHashMap<>();

    public void add(String from, String button, String to) {
        if (!graph.containsKey(from)) graph.put(from, new LinkedHashMap<>());
        graph.get(from).put(button, to);
    }

    public String describe(String from, String goal) {
        if (from.isEmpty()) return "识别出当前场景后，这里会显示参考路径。";
        if (from.equals(goal)) return "已在目标场景";
        // A lineup is shared across both challenge types. There is no mode
        // evidence in a single still frame to determine which one is underneath.
        if (from.equals("通关阵容")) return "请先退出通关阵容，再识别实际挑战类型。";
        ArrayDeque<String> queue = new ArrayDeque<>();
        Map<String, String> paths = new HashMap<>();
        queue.add(from);
        paths.put(from, "");
        while (!queue.isEmpty()) {
            String here = queue.removeFirst();
            if (!graph.containsKey(here)) continue;
            for (Map.Entry<String,String> edge : graph.get(here).entrySet()) {
                String next = edge.getValue();
                if (paths.containsKey(next)) continue;
                if (next.equals("英雄厅堂") && !goal.equals(next)) continue;
                String prefix = paths.get(here);
                String path = prefix + (prefix.isEmpty() ? "" : "   →   ") + edge.getKey();
                if (next.equals(goal)) return path;
                paths.put(next, path);
                queue.addLast(next);
            }
        }
        return "当前场景暂无可用路径，请在画面切换后重新识别。";
    }
}
