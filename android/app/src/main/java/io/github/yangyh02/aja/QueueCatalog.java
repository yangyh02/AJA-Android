package io.github.yangyh02.aja;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Persist task keys, never UI positions. The engine only receives individual tasks. */
final class QueueCatalog {
    static final String[] KEYS = {"mail", "friends", "trial", "scan", "hunt", "front", "arena",
            "cycle", "flip", "dream", "wish", "chase", "idle_rewards", "daily_rewards"};
    static final String[] NAMES = {"邮件", "好友列表", "女神试炼", "角色识别", "狩猎悬赏", "结社战线",
            "普通竞技场", "推图", "翻翻乐", "迷梦之域", "愿望单", "迷梦追猎", "挂机奖励", "每日任务"};
    static final int DAILY = 0, WEEKLY = 1, PUSH = 2, ROSTER = 3;
    static final String[] GROUPS = {"日常", "周常", "推图", "角色识别"};
    static final int[][] ITEMS = {{1,0,9,6,2,5,4,10,12,13},{8,11},{7},{3}};
    // Only used in the editor. Never put this marker in saved settings or the engine queue.
    static final int DAILY_ROW = -2;

    static long gameDay(long nowMillis) {
        return nowMillis / 86_400_000L;  // UTC midnight, independent of local timezone
    }

    static ArrayList<Integer> onOpen(String saved, long savedDay, long day, boolean active) {
        if (active || savedDay == day) return restore(saved);
        ArrayList<Integer> jobs = new ArrayList<>();
        for (int id : ITEMS[DAILY]) jobs.add(id);
        jobs.add(ITEMS[PUSH][0]);
        return jobs;
    }

    static void scanFirst(List<Integer> jobs) {
        int scan = ITEMS[ROSTER][0];
        jobs.remove(Integer.valueOf(scan));
        jobs.add(0, scan);
    }

    static ArrayList<Integer> restore(String saved) {
        ArrayList<Integer> jobs = new ArrayList<>();
        for (String key : saved.split(",")) {
            if ("normal".equals(key) || "phantom".equals(key)) key="cycle";
            for (int i=0; i<KEYS.length; i++)
                if (KEYS[i].equals(key) && !jobs.contains(i)) jobs.add(i);
        }
        // Older queues could interleave daily items with other tasks.
        // Gather them at the first daily item without changing their relative order.
        expand(jobs, rows(jobs), selection(jobs, DAILY_ROW));
        return jobs;
    }

    private static boolean isDaily(int id) {
        for (int item : ITEMS[DAILY]) if (item == id) return true;
        return false;
    }

    static ArrayList<Integer> rows(List<Integer> jobs) {
        ArrayList<Integer> rows = new ArrayList<>();
        for (int id : jobs) {
            if (!isDaily(id)) rows.add(id);
            else if (!rows.contains(DAILY_ROW)) rows.add(DAILY_ROW);
        }
        return rows;
    }

    static ArrayList<Integer> selection(List<Integer> jobs, int single) {
        ArrayList<Integer> chosen = new ArrayList<>();
        for (int id : jobs) {
            if (single == -1 || single == id || (single == DAILY_ROW && isDaily(id))) chosen.add(id);
        }
        return chosen;
    }

    private static void expand(List<Integer> jobs, List<Integer> rows, List<Integer> daily) {
        jobs.clear();
        for (int id : rows) {
            if (id == DAILY_ROW) jobs.addAll(daily);
            else jobs.add(id);
        }
    }

    // A daily child moves only within its group; a row moves the entire group.
    static void moveItem(List<Integer> jobs, int id, int delta) {
        ArrayList<Integer> rows = rows(jobs), daily = selection(jobs, DAILY_ROW);
        List<Integer> items = isDaily(id) ? daily : rows;
        int from = items.indexOf(id), to = from + delta;
        if (from < 0 || to < 0 || to >= items.size()) return;
        if (delta == 0) items.remove(from);
        else Collections.swap(items, from, to);
        expand(jobs, rows, daily);
    }

    static int count(List<Integer> jobs, int group) {
        int n=0;
        for (int id : ITEMS[group]) if (jobs.contains(id)) n++;
        return n;
    }

    private static void insertBeforePush(List<Integer> jobs, int id) {
        int at = jobs.indexOf(ITEMS[PUSH][0]);
        jobs.add(at < 0 ? jobs.size() : at, id);
    }

    // Weekly entries are independent. Keep the user's insertion order even
    // when they select chase before flip, and leave other tasks untouched.
    static void toggleItem(List<Integer> jobs, int id) {
        if (isDaily(id)) {
            int[] ids = ITEMS[DAILY];
            boolean[] selected = new boolean[ids.length];
            for (int i = 0; i < ids.length; i++)
                selected[i] = jobs.contains(ids[i]) != (ids[i] == id);
            applyDaily(jobs, selected);
            return;
        }
        if (jobs.remove(Integer.valueOf(id))) return;
        insertBeforePush(jobs, id);
    }

    // Only daily tasks have a bulk action. Preserve manual order on edits.
    static void applyDaily(List<Integer> jobs, boolean[] selected) {
        ArrayList<Integer> rows = rows(jobs), daily = selection(jobs, DAILY_ROW);
        if (!rows.contains(DAILY_ROW)) insertBeforePush(rows, DAILY_ROW);
        int[] ids=ITEMS[DAILY];
        for (int i=0; i<ids.length; i++)
            if (!selected[i]) daily.remove(Integer.valueOf(ids[i]));
        for (int i=0; i<ids.length; i++) {
            if (!selected[i] || daily.contains(ids[i])) continue;
            int at=daily.size();
            for (int j=i+1; j<ids.length; j++) {
                int next=daily.indexOf(ids[j]);
                if (next>=0) { at=next; break; }
            }
            daily.add(at,ids[i]);
        }
        expand(jobs, rows, daily);
    }
}
