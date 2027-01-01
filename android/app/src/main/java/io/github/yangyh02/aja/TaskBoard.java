package io.github.yangyh02.aja;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import java.util.ArrayList;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import static io.github.yangyh02.aja.MainActivity.*;
import static io.github.yangyh02.aja.QueueCatalog.*;

/** Local queue editor. A run receives an immutable snapshot after explicit consent. */
final class TaskBoard {
    private static final String[] OPPONENTS = {"第 1 位 · 左侧", "第 2 位 · 中间", "第 3 位 · 右侧", "随机选择"};
    private final MainActivity ui;
    private final SharedPreferences prefs;
    private final ArrayList<Integer> jobs = new ArrayList<>();
    private final ArrayList<View> options = new ArrayList<>();
    private final ArrayList<EditText> numbers = new ArrayList<>();
    private final LinearLayout entries;
    private final TextView count, accessState;
    private final Button clear, access;
    private Button roster;
    private boolean locked;
    private long queueDay;
    private LinearLayout rosterIntro;

    TaskBoard(MainActivity ui, LinearLayout queuePage, LinearLayout options, LinearLayout software) {
        this.ui = ui;
        prefs = ui.getSharedPreferences("task-board", Context.MODE_PRIVATE);
        queueDay = prefs.getLong("queueUtcDay", -1);
        jobs.addAll(QueueCatalog.restore(prefs.getString("queue", "")));
        LinearLayout list = ui.card(queuePage, CREAM);
        LinearLayout heading = row(list);
        count = label(heading, "", 17);
        clear = link(heading, "清空", v -> {
            if (jobs.isEmpty() || locked) return;
            new AlertDialog.Builder(ui).setTitle("清空任务清单？")
                    .setMessage("已保存的任务参数会保留。").setNegativeButton("取消", null)
                    .setPositiveButton("清空", (d, which) -> {
                        if (!locked) { jobs.clear(); redraw(); }
                    }).show();
        });
        if (!prefs.getBoolean("rosterIntroSeen", false) && !CaptureService.running)
            showRosterIntro(list);
        entries = new LinearLayout(ui);
        entries.setOrientation(LinearLayout.VERTICAL);
        list.addView(entries);
        ui.text(list, "点任务名单独运行，用箭头调序。每天北京时间 08:00 后首次打开会恢复日常和推图。", 13, MUTED, false);
        buildGroups(queuePage);
        LinearLayout ready = ui.card(software, CREAM);
        ui.text(ready, "运行准备", 17, INK, true);
        accessState = ui.text(ready, "", 14, GREEN, true);
        ui.text(ready, "先用中文竖屏打开《剑与远征：启程》，完成账号登录。使用虚拟屏时先退出主屏游戏，可在「软件设置」的「运行方式」中开启预览。使用屏幕共享时请切回游戏并保持亮屏。", 14, INK, false);
        access = link(ready, "无障碍设置  ›", v -> ui.explainAccess());
        redraw();
        buildOptions(options);
    }

    // Only reset on opening the dashboard. Never change a running or paused queue.
    void onOpen(boolean busy) {
        long today = QueueCatalog.gameDay(System.currentTimeMillis());
        if (busy || queueDay == today) return;
        ArrayList<Integer> selection = QueueCatalog.onOpen(
                prefs.getString("queue", ""), queueDay, today, CaptureService.running);
        if (CaptureService.running) return;
        jobs.clear();
        jobs.addAll(selection);
        queueDay = today;
        redraw();
    }

    private void showRosterIntro(LinearLayout parent) {
        rosterIntro = new LinearLayout(ui);
        rosterIntro.setOrientation(LinearLayout.VERTICAL);
        rosterIntro.setBackgroundColor(0xffede6c7);
        int inset = ui.dp(10);
        rosterIntro.setPadding(inset, inset, inset, inset);
        parent.addView(rosterIntro);
        LinearLayout head = row(rosterIntro);
        label(head, "先设置角色仓库", 16);
        Button later = link(head, "稍后", v -> rosterIntro.setVisibility(View.GONE));
        options.add(later);
        ui.text(rosterIntro, "仓库默认全部为高练度。低练度角色较少时，建议手动修改。也可把角色识别排在首位，启动清单后自动扫描。", 14, INK, false);
        LinearLayout actions = row(rosterIntro);
        Button manual = ui.button(actions, "手动设置", v -> {
            if (locked || CaptureService.running) return;
            rosterIntro.setVisibility(View.GONE);
            RosterDialog.open(ui);
        });
        ui.tint(manual, GREEN);
        options.add(manual);
        options.add(ui.button(actions, "先识别角色", v -> {
            if (locked || CaptureService.running) return;
            QueueCatalog.scanFirst(jobs);
            rosterIntro.setVisibility(View.GONE);
            redraw();
        }));
        prefs.edit().putBoolean("rosterIntroSeen", true).apply();
    }

    private final Button[] taskSelectors = new Button[KEYS.length];
    private Button dailySelector;
    private TextView dailySummary;
    private LinearLayout dailyDetails;

    private void buildGroups(LinearLayout page) {
        LinearLayout box = ui.card(page, CREAM);
        ui.text(box, "选择任务", 17, INK, true);
        LinearLayout daily = row(box);
        LinearLayout block = groupTitle(daily, DAILY);
        dailySummary = ui.text(block, "", 12, MUTED, false);
        Button edit = link(daily, "展开", null);
        edit.setOnClickListener(v -> {
            if (locked) return;
            boolean open = dailyDetails.getVisibility() != View.VISIBLE;
            dailyDetails.setVisibility(open ? View.VISIBLE : View.GONE);
            edit.setText(open ? "收起" : "展开");
        });
        block.setOnClickListener(v -> edit.performClick());
        dailySelector = link(daily, "全选", v -> {
            if (locked) return;
            boolean[] checked = new boolean[ITEMS[DAILY].length];
            java.util.Arrays.fill(checked, QueueCatalog.count(jobs, DAILY) < checked.length);
            QueueCatalog.applyDaily(jobs, checked);
            redraw();
        });
        options.add(dailySelector);
        dailyDetails = new LinearLayout(ui);
        dailyDetails.setOrientation(LinearLayout.VERTICAL);
        dailyDetails.setVisibility(View.GONE);
        box.addView(dailyDetails);

        divider(box);
        ui.text(box, GROUPS[WEEKLY], 16, INK, true);
        for (int id : ITEMS[WEEKLY]) {
            LinearLayout line = row(box);
            line.setPadding(ui.dp(14), 0, 0, 0);
            label(line, NAMES[id], 15);
            taskButton(line, id);
        }
        divider(box);
        LinearLayout push = row(box);
        ui.text(groupTitle(push, PUSH), "幻灵优先，循环推进", 12, MUTED, false);
        taskButton(push, ITEMS[PUSH][0]);
        divider(box);
        LinearLayout scan = row(box);
        ui.text(groupTitle(scan, ROSTER), "扫描英雄厅堂，更新仓库", 12, MUTED, false);
        taskButton(scan, ITEMS[ROSTER][0]);
        ui.text(box,"角色仓库可在「任务设置」里修改。",13,MUTED,false);
    }

    private LinearLayout groupTitle(LinearLayout line, int group) {
        LinearLayout block = new LinearLayout(ui);
        block.setOrientation(LinearLayout.VERTICAL);
        line.addView(block, new LinearLayout.LayoutParams(0, -2, 1));
        ui.text(block, GROUPS[group], 16, INK, true);
        return block;
    }

    private void divider(LinearLayout box) {
        View divider = new View(ui);
        divider.setBackgroundColor(0x30a67b49);
        box.addView(divider, new LinearLayout.LayoutParams(-1, ui.dp(1)));
    }

    private void taskButton(LinearLayout line, int id) {
        taskSelectors[id] = link(line, "加入", v -> {
            if (locked) return;
            QueueCatalog.toggleItem(jobs, id);
            redraw();
        });
        options.add(taskSelectors[id]);
    }

    private void redrawDaily() {
        dailyDetails.removeAllViews();
        renderRows(dailyDetails, QueueCatalog.selection(jobs, DAILY_ROW));
        for (int id : ITEMS[DAILY]) {
            if (jobs.contains(id)) continue;
            LinearLayout line = row(dailyDetails);
            label(line, "  " + NAMES[id], 14).setTextColor(MUTED);
            Button add = link(line, "加入", v -> {
                if (locked) return;
                QueueCatalog.toggleItem(jobs, id);
                redraw();
            });
            add.setTextColor(GREEN);
            add.setContentDescription("加入" + NAMES[id]);
        }
    }

    private LinearLayout row(LinearLayout parent) {
        LinearLayout row = new LinearLayout(ui);
        row.setGravity(Gravity.CENTER_VERTICAL);
        parent.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return row;
    }

    private TextView label(LinearLayout line, String text, int size) {
        TextView title = ui.text(line, text, size, INK, true);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        return title;
    }

    private Button link(LinearLayout parent, String title, View.OnClickListener click) {
        Button b = new Button(ui, null, android.R.attr.borderlessButtonStyle);
        b.setTextColor(ACCENT);
        b.setText(title);
        b.setTextSize(14);
        b.setMinWidth(ui.dp(44));
        b.setMinimumWidth(ui.dp(44));
        b.setPadding(ui.dp(6), 0, ui.dp(6), 0);
        b.setOnClickListener(click);
        parent.addView(b, new LinearLayout.LayoutParams(-2, ui.dp(48)));
        return b;
    }

    private void move(LinearLayout parent, int job, int delta, String symbol, String action, boolean shown) {
        Button b = link(parent, symbol, v -> {
            if (locked) return;
            QueueCatalog.moveItem(jobs, job, delta);
            redraw();
        });
        b.setTextSize(20);
        b.setContentDescription(action + (job == DAILY_ROW ? "日常" : NAMES[job]));
        if (!shown) b.setVisibility(View.INVISIBLE);
    }

    private void renderRows(LinearLayout parent, ArrayList<Integer> rows) {
        for (int i = 0; i < rows.size(); i++) {
            int job = rows.get(i);
            LinearLayout line = row(parent);
            if (i % 2 == 0) line.setBackgroundColor(0xffffeac3);
            String title = "  " + (i + 1) + "   " + (job == DAILY_ROW ? "日常" : NAMES[job]);
            TextView name = label(line, title, 14);
            if (job == DAILY_ROW) {
                SpannableString hint = new SpannableString("  明细见下方");
                hint.setSpan(new RelativeSizeSpan(.8f), 0, hint.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                hint.setSpan(new ForegroundColorSpan(MUTED), 0, hint.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                name.append(hint);
            }
            name.setMinHeight(ui.dp(46));
            name.setGravity(Gravity.CENTER_VERTICAL);
            name.setOnClickListener(v -> { if (!locked) ui.beginTasks(job); });
            move(line, job, -1, "↑", "上移", i > 0);
            move(line, job, 1, "↓", "下移", i + 1 < rows.size());
            move(line, job, 0, "×", "移除", true);
        }
    }

    private void redraw() {
        entries.removeAllViews();
        ArrayList<Integer> rows = QueueCatalog.rows(jobs);
        count.setText("执行顺序    " + rows.size());
        renderRows(entries, rows);
        redrawDaily();
        int n = QueueCatalog.count(jobs, DAILY);
        boolean all = n == ITEMS[DAILY].length;
        dailySummary.setText(n == 0 ? "好友、邮件等 " + ITEMS[DAILY].length + " 项"
                : "已选 " + n + " / " + ITEMS[DAILY].length + " 项");
        dailySelector.setText(all ? "移除" : "全选");
        dailySelector.setContentDescription(all ? "移除全部日常任务" : "全选日常任务");
        dailySelector.setTextColor(all ? ACCENT : GREEN);
        for (int id = 0; id < taskSelectors.length; id++) {
            Button select = taskSelectors[id];
            if (select == null) continue;
            boolean included = jobs.contains(id);
            String action = included ? "移除" : "加入";
            select.setText(action);
            select.setContentDescription(action + NAMES[id]);
            select.setTextColor(included ? ACCENT : GREEN);
        }
        clear.setEnabled(!jobs.isEmpty());
        clear.setAlpha(jobs.isEmpty() ? .4f : 1);
        ArrayList<String> saved = new ArrayList<>();
        for (int job : jobs) saved.add(KEYS[job]);
        if (jobs.isEmpty()) ui.text(entries, "在下方选择日常、周常、推图或角色识别。", 14, MUTED, false);
        prefs.edit().putString("queue", TextUtils.join(",", saved))
                .putLong("queueUtcDay", queueDay).apply();
    }

    void refresh(boolean active) {
        if (rosterIntro != null && CaptureService.running) rosterIntro.setVisibility(View.GONE);
        if (active != locked) {
            locked = active;
            entries.setAlpha(locked ? .58f : 1);
            dailyDetails.setAlpha(locked ? .58f : 1);
            clear.setEnabled(!locked && !jobs.isEmpty());
            access.setEnabled(!locked);
            roster.setEnabled(!locked);
            for (View option : options) option.setEnabled(!locked);
        }
        boolean enabled = GameAccess.enabled();
        String message = enabled ? "◆  游戏操作服务已连接" : "◇  需要开启 AJA 无障碍服务";
        accessState.setTextColor(enabled ? GREEN : ACCENT);
        accessState.setText(message);
    }

    private void choice(LinearLayout page, String title, String key, String[] names, int[] values, int fallback) {
        ui.text(page, title, 14, INK, true);
        Spinner list = new Spinner(ui);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(ui, android.R.layout.simple_spinner_item, names);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        list.setAdapter(adapter);
        int saved = prefs.getInt(key, fallback);
        for (int i = 0; i < values.length; i++) if (values[i] == saved) list.setSelection(i);
        list.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int i, long id) {
                prefs.edit().putInt(key, values[i]).apply();
            }
            @Override public void onNothingSelected(AdapterView<?> p) { }
        });
        page.addView(list, new LinearLayout.LayoutParams(-1, ui.dp(48)));
        options.add(list);
    }

    private void toggle(LinearLayout page, String title, String key, boolean fallback) {
        Switch item = new Switch(ui);
        item.setText(title);
        item.setTextSize(14);
        item.setTextColor(INK);
        item.setChecked(prefs.getBoolean(key, fallback));
        item.setThumbTintList(new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_checked},new int[]{}}, new int[]{GREEN, MUTED}));
        item.setTrackTintList(ColorStateList.valueOf(0xffd4bc94));
        item.setOnCheckedChangeListener((v, flag) -> prefs.edit().putBoolean(key, flag).apply());
        page.addView(item, new LinearLayout.LayoutParams(-1, ui.dp(48)));
        options.add(item);
    }

    private void number(LinearLayout box, String title, String key, int max) {
        LinearLayout line = row(box);
        label(line, title, 14);
        EditText value = new EditText(ui);
        value.setInputType(InputType.TYPE_CLASS_NUMBER);
        value.setFilters(new InputFilter[]{new InputFilter.LengthFilter(3)});
        value.setTextColor(INK);
        value.setTextSize(16);
        value.setGravity(Gravity.CENTER);
        int min = key.equals("dream_count") || key.equals("chase_count") ? 1 : 0;
        value.setText(Integer.toString(prefs.getInt(key, key.equals("dream_count") ? 5 : min)));
        value.setSelectAllOnFocus(true);
        value.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (s.length() == 0) {
                    value.setError("请填写整数，范围为 " + min + " 到 " + max);
                    return;
                }
                int n;
                try { n = Integer.parseInt(s.toString()); }
                catch (NumberFormatException e) { n = -1; }
                if (n < min || n > max) {
                    value.setError("请输入 " + min + " 到 " + max + " 之间的整数");
                    return;
                }
                value.setError(null);
                prefs.edit().putInt(key, n).apply();
            }
        });
        line.addView(value, new LinearLayout.LayoutParams(ui.dp(80), ui.dp(52)));
        numbers.add(value);
        options.add(value);
    }

    private void buildOptions(LinearLayout page) {
        LinearLayout halo = ui.card(page, CREAM);
        ui.text(halo, "光环助手", 18, INK, true);
        String[] speeds = new String[15];
        int[] multipliers = new int[15];
        for (int i = 0; i < 15; i++) {
            multipliers[i] = i+1;
            speeds[i] = (i+1) + " 倍";
        }
        choice(halo, "游戏倍速", "halo_speed", speeds, multipliers, 15);
        ui.text(halo, "检测到光环助手时自动设置并隐藏图标。未检测到时正常运行。", 13, MUTED, false);
        LinearLayout wish = ui.card(page, CREAM);
        ui.text(wish, "愿望单", 18, INK, true);
        ui.text(wish, "自动交付并领取阶段奖励。缺少物品时按 10 倍生产一轮，原料按约 20% 加工。", 13, MUTED, false);
        LinearLayout heroes = ui.card(page, CREAM);
        ui.text(heroes, "角色仓库", 18, INK, true);
        ui.text(heroes, "默认全部为高练度。若只有少数角色练度不足，建议直接手动修改。", 14, INK, false);
        roster = ui.button(row(heroes), "查看与修改练度", v -> RosterDialog.open(ui));
        LinearLayout push = ui.card(page, CREAM);
        ui.text(push, "推图", 18, INK, true);
        choice(push, "连续失败几次后换阵", "failures", new String[]{"1 次","2 次","3 次"}, new int[]{1,2,3}, 2);
        toggle(push, "跳过手动战斗阵容", "skip_manual", true);
        ui.text(push, "优先幻灵挑战，和普通挑战轮流推进。只剩一个入口时继续该挑战，两边通关后自动结束。", 13, MUTED, false);
        LinearLayout hunt = ui.card(page, CREAM);
        ui.text(hunt, "公会玩法", 18, INK, true);
        number(hunt, "悬赏最低等级", "hunt_level", 999);
        number(hunt, "保留搜寻次数", "hunt_keep", 24);
        ui.text(hunt, "等级填 0 不限等级。保留次数填 0 全部用完，填 24 不搜寻。结社战线直接扫荡。", 13, MUTED, false);
        LinearLayout arena = ui.card(page, CREAM);
        ui.text(arena, "普通竞技场", 18, INK, true);
        choice(arena, "选择挑战对手", "arena_opponent", OPPONENTS, new int[]{1,2,3,0}, 1);
        LinearLayout dream = ui.card(page, CREAM);
        ui.text(dream, "迷梦之域", 18, INK, true);
        number(dream, "挑战次数", "dream_count", 100);
        ui.text(dream, "可跳过时自动跳过。次数不足时自动确认购买，不消耗钻石。", 13, MUTED, false);
        LinearLayout chase = ui.card(page, CREAM);
        ui.text(chase, "迷梦追猎", 18, INK, true);
        number(chase, "五连追猎轮数", "chase_count", 100);
        ui.text(chase, "每轮追猎 5 个首领，自动跳过战斗。次数不足时自动确认购买，不消耗钻石。", 13, MUTED, false);
        LinearLayout flip = ui.card(page, CREAM);
        ui.text(flip, "翻翻乐", 18, INK, true);
        choice(flip, "魂石种族许愿", "flip_race",
                new String[]{"不要耀光","不要蛮血","不要绿裔","不要亡灵","放弃事件"}, new int[]{0,1,2,3,4}, 4);
        ui.text(flip, "持续翻牌直到秘钥用完。遇到未支持的事件时暂停。", 13, MUTED, false);
        LinearLayout trial = ui.card(page, CREAM);
        ui.text(trial, "女神试炼", 18, INK, true);
        toggle(trial, "允许消耗精致徽记", "trial_refined", false);
        ui.text(trial, "有一键碾压时先碾压领奖，再按推图设置选阵和换阵。扫荡默认只用普通徽记。", 13, MUTED, false);
        ui.text(page, "参数保存在本机，下一次启动清单时生效。", 13, MUTED, false);
    }

    String summary(int single) {
        java.util.List<Integer> selection = QueueCatalog.selection(jobs, single);
        ArrayList<String> labels = new ArrayList<>();
        for (int job : selection) labels.add(NAMES[job]);
        String s = (single == -1 ? "" : "只执行 · ") + TextUtils.join(" → ", labels);
        if (selection.contains(3)) s += "\n角色识别会更新仓库。少数角色练度不足时，建议手动修改。";
        if (selection.contains(12)) s += "\n挂机奖励仅使用免费次数，最多三次。";
        if (selection.contains(11)) s += "\n五连追猎 " + prefs.getInt("chase_count", 1) + " 轮，次数不足时自动确认购买，不消耗钻石。";
        if (selection.contains(9)) s += "\n迷梦之域挑战 " + prefs.getInt("dream_count", 5) + " 场，次数不足时自动确认购买，不消耗钻石。";
        if (selection.contains(2) && prefs.getBoolean("trial_refined", false)) s += "\n女神试炼允许使用精致徽记。";
        if (selection.contains(4)) {
            int keep = prefs.getInt("hunt_keep", 0);
            s += "\n狩猎悬赏" + (keep == 0 ? "会用完搜寻次数。" : keep == 24 ? "不搜寻。" : "会保留 " + keep + " 次搜寻。");
        }
        for (int job : selection) if ("cycle".equals(KEYS[job])) {
            s += "\n推图会循环进行，两个挑战入口都消失后结束。";
            break;
        }
        return s;
    }

    EditText invalidNumber() {
        for (EditText value : numbers) {
            if (value.getError() != null || value.getText().length() == 0) return value;
        }
        return null;
    }

    String snapshot(int single) {
        java.util.List<Integer> selection = QueueCatalog.selection(jobs, single);
        if (selection.isEmpty()) return null;
        JSONArray keys = new JSONArray();
        for (int job : selection) keys.put(KEYS[job]);
        try {
            return new JSONObject().put("queue", keys)
                    .put("failures", prefs.getInt("failures", 2))
                    .put("skip_manual", prefs.getBoolean("skip_manual", true))
                    .put("force_sweep", true)
                    .put("arena_opponent", prefs.getInt("arena_opponent", 1))
                    .put("halo_speed", prefs.getInt("halo_speed", 15))
                    .put("chase_count", prefs.getInt("chase_count", 1))
                    .put("dream_count", prefs.getInt("dream_count", 5))
                    .put("flip_race", prefs.getInt("flip_race", 4))
                    .put("trial_refined", prefs.getBoolean("trial_refined", false))
                    .put("hunt_level", prefs.getInt("hunt_level", 0))
                    .put("hunt_keep", prefs.getInt("hunt_keep", 0)).toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }
}
