package io.github.yangyh02.aja;

import android.app.AlertDialog;
import android.app.Dialog;
import android.util.AtomicFile;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import static io.github.yangyh02.aja.MainActivity.*;

/** Manual roster and automated recognition use the same per-app file. */
final class RosterDialog {
    private static final String[] LEVELS = {"未拥有", "低", "高"};
    private static final String[] TITLES = {"未拥有", "低练度", "高练度"};
    private static final int[] COLORS = {ACCENT, MUTED, GREEN};
    private final MainActivity ui;
    private final ArrayList<Hero> heroes = new ArrayList<>();
    private final ArrayList<Hero> visible = new ArrayList<>();
    private final LinkedHashMap<String,String> levels = new LinkedHashMap<>();
    private final AtomicFile file;
    private byte[] original;
    private Spinner race, job;
    private CheckBox common;
    private TextView status;
    private ListView list;
    private final Rows rows = new Rows();

    private static final class Hero {
        final String id, name, race, job;
        final boolean common;
        Hero(JSONObject entry) throws JSONException {
            id = entry.getString("id");
            name = entry.getString("name");
            race = entry.getString("race");
            job = entry.getString("job");
            common = entry.optBoolean("common");
        }
    }

    private RosterDialog(MainActivity ui) {
        this.ui = ui;
        file = new AtomicFile(new File(ui.getFilesDir(), "warehouse_heroes.txt"));
    }

    static void open(MainActivity ui) {
        if (CaptureService.running) return;
        RosterDialog dialog = new RosterDialog(ui);
        try {
            dialog.load();
            dialog.show();
        } catch (IOException | JSONException e) {
            Toast.makeText(ui, "暂时无法读取角色仓库，请检查角色数据。", Toast.LENGTH_LONG).show();
        }
    }

    private byte[] contents() throws IOException {
        try { return file.readFully(); }
        catch (FileNotFoundException e) {
            if (file.getBaseFile().exists()) throw e;
            return new byte[0];
        }
    }

    private void load() throws IOException, JSONException {
        StringBuilder src = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                ui.getAssets().open("heroes.json"), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) src.append(line);
        }
        JSONArray entries = new JSONArray(src.toString());
        for (int i = 0; i < entries.length(); i++) {
            Hero h = new Hero(entries.getJSONObject(i));
            heroes.add(h);
            levels.put(h.id, "高");
        }
        if (heroes.isEmpty()) throw new IOException("没有角色资料");
        original = contents();
        for (String line : new String(original, StandardCharsets.UTF_8).replace("\ufeff","").split("\n")) {
            String[] fields = line.trim().split(",", 2);
            if (fields.length == 2 && Arrays.asList(LEVELS).contains(fields[1])) levels.put(fields[0], fields[1]);
        }
    }

    private void save(Dialog dialog) {
        if (CaptureService.running) {
            status.setText("请先停止任务，再修改仓库。");
            return;
        }
        try {
            if (!Arrays.equals(original, contents())) {
                status.setText("仓库已更新，请重新打开。");
                return;
            }
            StringBuilder text = new StringBuilder();
            for (Map.Entry<String, String> e : levels.entrySet()) {
                text.append(e.getKey()).append(',').append(e.getValue()).append('\n');
            }
            FileOutputStream out = file.startWrite();
            try {
                out.write(text.toString().getBytes(StandardCharsets.UTF_8));
                file.finishWrite(out);
            } catch (IOException e) {
                file.failWrite(out);
                throw e;
            }
            dialog.dismiss();
            Toast.makeText(ui, "角色仓库已保存", Toast.LENGTH_SHORT).show();
        } catch (IOException e) {
            status.setText("保存失败，请检查存储空间后重试。");
        }
    }

    private void show() {
        Dialog dialog = new Dialog(ui);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(false);
        LinearLayout root = new LinearLayout(ui);
        root.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(12));
        root.setBackgroundColor(CREAM);
        root.setOrientation(LinearLayout.VERTICAL);
        ui.text(root, "角色仓库", 20, INK, true);
        ui.text(root, "点击角色修改练度。巅峰+ 及以上选择高练度。", 13, MUTED, false);
        LinearLayout filters = new LinearLayout(ui);
        root.addView(filters);
        race = filter(filters, true);
        job = filter(filters, false);
        LinearLayout tools = new LinearLayout(ui);
        tools.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(tools);
        common = new CheckBox(ui);
        common.setText("推图常用");
        common.setTextColor(INK);
        common.setOnCheckedChangeListener((v, enabled) -> refresh());
        tools.addView(common, new LinearLayout.LayoutParams(0, -2, 1));
        ui.button(tools, "全体设置", v -> choose(null));
        status = ui.text(root, "", 13, ACCENT, true);
        list = new ListView(ui);
        list.setAdapter(rows);
        list.setOnItemClickListener((parent, view, pos, id) -> choose(visible.get(pos)));
        root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout footer = new LinearLayout(ui);
        root.addView(footer);
        ui.button(footer, "取消", v -> dialog.dismiss());
        ui.button(footer, "保存修改", v -> save(dialog));
        dialog.setContentView(root);
        dialog.show();
        dialog.getWindow().setLayout((int) (ui.getResources().getDisplayMetrics().widthPixels * .96),
                (int) (ui.getResources().getDisplayMetrics().heightPixels * .88));
        refresh();
    }

    private Spinner filter(LinearLayout filters, boolean races) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        names.add(races ? "全部种族" : "全部职业");
        for (Hero h : heroes) names.add(races ? h.race : h.job);
        Spinner spin = new Spinner(ui);
        ArrayAdapter<String> options = new ArrayAdapter<>(ui, android.R.layout.simple_spinner_item,
                new ArrayList<>(names));
        options.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spin.setAdapter(options);
        spin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> p, View v, int i, long id) { refresh(); }
            public void onNothingSelected(AdapterView<?> p) { }
        });
        filters.addView(spin, new LinearLayout.LayoutParams(0, ui.dp(46), 1));
        return spin;
    }

    private int rank(Hero h) {
        return Arrays.asList(LEVELS).indexOf(levels.get(h.id));
    }

    private void choose(Hero h) {
        new AlertDialog.Builder(ui)
                .setTitle(h == null ? "设置全体角色，含筛选外的角色" : h.name)
                .setSingleChoiceItems(TITLES, h == null ? -1 : rank(h), (dialog, i) -> {
                    if (h == null) {
                        for (Hero hero : heroes) levels.put(hero.id, LEVELS[i]);
                    } else {
                        levels.put(h.id, LEVELS[i]);
                    }
                    dialog.dismiss();
                    refresh();
                }).setNegativeButton("返回", null).show();
    }

    private void refresh() {
        if (list == null) return;
        visible.clear();
        int[] totals = new int[3];
        for (Hero h : heroes) {
            if (race.getSelectedItemPosition() > 0 && !h.race.equals(race.getSelectedItem())) continue;
            if (job.getSelectedItemPosition() > 0 && !h.job.equals(job.getSelectedItem())) continue;
            if (common.isChecked() && !h.common) continue;
            visible.add(h);
            totals[rank(h)]++;
        }
        visible.sort(Comparator.comparingInt(this::rank));
        rows.notifyDataSetChanged();
        status.setText(visible.isEmpty() ? "没有符合条件的角色" :
                "未拥有 " + totals[0] + "    低练度 " + totals[1] + "    高练度 " + totals[2]);
    }

    private final class Rows extends BaseAdapter {
        public int getCount() { return visible.size(); }
        public Hero getItem(int i) { return visible.get(i); }
        public long getItemId(int i) { return i; }
        public View getView(int i, View convert, ViewGroup parent) {
            LinearLayout row = (LinearLayout) convert;
            if (row == null) {
                row = new LinearLayout(ui);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinimumHeight(ui.dp(56));
                TextView name = ui.text(row, "", 15, INK, true);
                name.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
                ui.text(row, "", 13, MUTED, false);
                ui.text(row, "", 14, INK, true);
            }
            Hero h = getItem(i);
            int level = rank(h);
            ((TextView) row.getChildAt(0)).setText(h.name);
            ((TextView) row.getChildAt(1)).setText(h.race + " " + h.job + "    ");
            TextView label = (TextView) row.getChildAt(2);
            label.setText(TITLES[level] + "  ›");
            label.setTextColor(COLORS[level]);
            return row;
        }
    }
}
