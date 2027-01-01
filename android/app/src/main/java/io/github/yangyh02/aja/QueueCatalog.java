package io.github.yangyh02.aja;

import java.util.ArrayList;
import java.util.List;

/** Persist task keys, never UI positions. The engine only receives individual tasks. */
final class QueueCatalog {
    static final String[] KEYS = {"mail", "friends", "trial", "scan", "hunt", "front", "arena",
            "cycle", "flip", "dream", "wish", "chase", "idle_rewards", "daily_rewards"};
    static final String[] NAMES = {"邮件", "好友列表", "女神试炼", "角色识别", "狩猎悬赏", "结社战线",
            "普通竞技场", "推图", "翻翻乐", "迷梦之域", "愿望单", "迷梦追猎", "挂机奖励", "每日任务"};
    static final String[] GROUPS = {"日常", "周常", "推图", "角色识别"};
    static final int[][] ITEMS = {{1,0,9,6,2,5,4,10,12,13},{8,11},{7},{3}};

    static long gameDay(long nowMillis) {
        return nowMillis / 86_400_000L;  // UTC midnight, independent of local timezone
    }

    static ArrayList<Integer> onOpen(String saved, long savedDay, long day, boolean active) {
        if (active || savedDay == day) return restore(saved);
        ArrayList<Integer> jobs = new ArrayList<>();
        for (int id : ITEMS[0]) jobs.add(id);
        jobs.add(ITEMS[2][0]);
        return jobs;
    }

    static void scanFirst(List<Integer> jobs) {
        int scan = ITEMS[3][0];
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
        return jobs;
    }

    static int count(List<Integer> jobs, int group) {
        int n=0;
        for (int id : ITEMS[group]) if (jobs.contains(id)) n++;
        return n;
    }

    // Place a newly selected group ahead of a looping push. Preserve manual
    // ordering of retained items when editing an existing selection.
    static void apply(List<Integer> jobs, int group, boolean[] selected) {
        int[] ids=ITEMS[group];
        for (int i=0; i<ids.length; i++)
            if (!selected[i]) jobs.remove(Integer.valueOf(ids[i]));
        for (int i=0; i<ids.length; i++) {
            if (!selected[i] || jobs.contains(ids[i])) continue;
            int at=jobs.indexOf(7);
            if (at < 0) at=jobs.size();
            for (int j=i+1; j<ids.length; j++) {
                int next=jobs.indexOf(ids[j]);
                if (next>=0) { at=next; break; }
            }
            jobs.add(at,ids[i]);
        }
    }
}
