package ai.kent.code;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.Executor;

/** Reads one bounded page from private history at a time. */
final class ChatHistoryPanel {
    private static final int PAGE_SIZE = 30;
    private final Activity activity;
    private final ChatJournal journal;
    private final Executor io;
    private final String missionId;
    private final ArrayDeque<String> pages = new ArrayDeque<>();
    private final ChatTimeline timeline;
    private final TextView state;
    private final Button earlier, later;
    private String oldest = "";
    private AlertDialog dialog;

    ChatHistoryPanel(Activity activity, ChatJournal journal, Executor io, String missionId) {
        this.activity = activity;
        this.journal = journal;
        this.io = io;
        this.missionId = missionId;
        timeline = new ChatTimeline(activity, new HashSet<>());
        state = new TextView(activity);
        earlier = new Button(activity);
        later = new Button(activity);
    }

    void open() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.addView(state);
        layout.addView(timeline, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout controls = new LinearLayout(activity);
        earlier.setText("Раньше");
        later.setText("Позже");
        controls.addView(earlier, new LinearLayout.LayoutParams(0, -2, 1));
        controls.addView(later, new LinearLayout.LayoutParams(0, -2, 1));
        layout.addView(controls);
        earlier.setOnClickListener(v -> { pages.push(oldest); load(); });
        later.setOnClickListener(v -> { if (!pages.isEmpty()) pages.pop(); load(); });
        dialog = new AlertDialog.Builder(activity).setTitle(missionId == null ? "История чата" : "Чат задачи")
                .setView(layout).setPositiveButton("Закрыть", null).show();
        dialog.getWindow().setLayout(-1, -1);
        load();
    }

    private void load() {
        earlier.setEnabled(false);
        later.setEnabled(false);
        state.setText("Чтение журнала…");
        String before = pages.isEmpty() ? "" : pages.peek();
        io.execute(() -> {
            List<ChatJournal.Record> records = journal.page(missionId, before, PAGE_SIZE + 1);
            boolean more = records.size() > PAGE_SIZE;
            List<ChatTimeline.Message> messages = new ArrayList<>();
            for (int i = more ? 1 : 0; i < records.size(); i++) {
                ChatJournal.Record row = records.get(i);
                messages.add(new ChatTimeline.Message(row.id, row.title, row.text));
            }
            activity.runOnUiThread(() -> {
                if (activity.isDestroyed() || !dialog.isShowing()) return;
                state.setText(messages.isEmpty() ? "Сохранённых сообщений для этого просмотра нет." : "");
                oldest = messages.isEmpty() ? "" : messages.get(0).id;
                earlier.setEnabled(more);
                later.setEnabled(!pages.isEmpty());
                timeline.setMessages(messages, ChatTimeline.Anchor.latest());
            });
        });
    }
}
