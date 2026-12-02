package ai.kent.code;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.Window;
import android.view.WindowInsets;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.Spinner;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

/** Native Android screens for the chat, missions and workspace tools. */
public final class MainActivity extends Activity implements AgentRuntime.Screen {
    static final int BG = 0xFF0B0B0E;
    static final int PANEL = 0xFF17171D;
    static final int PANEL_2 = 0xFF25252E;
    static final int BLUE = 0xFFFF506D;
    static final int WHITE = 0xFFF3F0F2;
    static final int MUTED = 0xFFAEAAB6;
    static final int GOLD = 0xFFFFBE6F;
    static final int GREEN = 0xFF8CDD9D;
    static final int OUTLINE = 0xFF49313B;
    private static final int PRIMARY = 0xFFAF2544;
    private static final int[] NAV_TABS = {0, 4, 2, 5, 3};
    private static final String[] NAV_LABELS = {"Чат", "Задачи", "Действия", "GitHub", "Настройки"};

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final ExecutorService creditExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService workspaceBrowserExecutor = Executors.newFixedThreadPool(2);
    private final ExecutorService termuxUiExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean stopRequested = new AtomicBoolean(false);
    private SafeWorkspace workspace;
    private WorkspaceZipExporter workspaceZipExporter;
    private WorkspaceExportSession workspaceExport;
    private String workspaceDirectory = "";
    private int workspacePosition;
    private int workspaceOffset;
    private ListView workspaceList;
    private Future<?> workspaceDirectoryTask;
    private Button workspaceExportButton;
    private Button offeredProjectExport;
    private TextView workspaceExportStatus;
    private AlertDialog workspaceExportDialog;
    private boolean resumed;
    private SecureKeyStore secrets;
    private ConnectionPanel connectionPanel;
    private ProjectService projects;
    private DiagnosticsStore diagnostics;
    private TerminalTools terminal;
    private AgentRuntime runtime;
    private Dialog runtimeApprovalDialog;
    private String runtimeApprovalId = "";
    private boolean runtimeWasBusy;
    private String renderedProject = "";
    private volatile boolean foreground;
    private GitHubPanel githubPanel;
    private final android.os.Handler mainHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable refreshMissions = () -> {
        if (foreground && !isFinishing() && !isDestroyed()) refreshMissionPresentation();
    };
    private boolean missionRefreshQueued;
    private TermuxBridge bridge;
    private LocalTermuxBridge localBridge;
    private HeadlessTermux headless;
    private TextView headlessStatusView;
    private Button headlessRefresh;
    private Button headlessConnect;
    private Button headlessPermission;
    private HeadlessTermux.Status headlessStatus;
    private String headlessCheckError = "";
    private Future<?> headlessProbe;
    private int headlessProbeGeneration;
    private boolean headlessChecking;
    private boolean headlessStarting;
    private ScrollView termuxScroll;
    private int termuxScrollY;
    private ChatJournal journal;
    private TokenMeter tokenMeter;
    private MissionStore missionStore;
    private String pendingMissionExportId = "";
    private static final int REQ_MISSION_EXPORT = 743;
    private static final int REQ_MEMORY_EXPORT = 744;
    private static final int REQ_WORKSPACE_EXPORT = 745;
    private static final int REQ_PROJECTS = 746;
    private static final int REQ_TERMUX_HELPER = 751;
    private TextView creditLabel;
    private String creditText = CreditBalance.UNKNOWN_LABEL;
    private int creditGeneration;
    private String creditDetail = "";
    private volatile long lastCreditAttemptMs = 0;
    private volatile boolean creditLoading = false;
    private static final int REQ_JOURNAL_EXPORT = 742;
    private static final int RECENT_CHAT_LIMIT = 120;
    private String lastBridgeResult = "Проверки ещё не запускались.";
    private LinearLayout app;
    private LinearLayout mainArea;
    private View appHeader;
    private View appNavigation;
    private View chatControls;
    private boolean chatTyping;

    private TextView providerLabel;
    private final Button[] navButtons = new Button[NAV_TABS.length];
    private ChatTimeline timeline;
    private WorkspaceEditor fileEditor;
    private int historyGeneration;
    private TextView streamPreview;
    private String streamText = "";
    private String draftScope = "";
    private int draftEnd;
    private ChatTimeline.Anchor chatAnchor = ChatTimeline.Anchor.latest();
    private final Set<String> expandedChat = new HashSet<>();
    private final Set<String> expandedMissions = new HashSet<>();
    private ScrollView missionScroll;
    private ScrollView actionScroll;
    private int missionScrollY;
    private int actionScrollY;
    private String actionMissionId = "";
    private int actionPanel;
    private String chatDraft = "";
    private int draftCursor;
    private EditText composer;
    private TextView runStatus;
    private TextView sessionUsage;
    private Button chatPause;
    private int tab = 0;
    private volatile boolean running = false;
    private final List<ChatTimeline.Message> messages = new ArrayList<>();

    private record RetainedState(WorkspaceExportSession export, String draft, int cursor) {}

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Own the insets so keyboard and system-bar padding are applied once.
            getWindow().setDecorFitsSystemWindows(false);
        }
        try {
            KentLocalData data = KentLocalData.get(this);
            workspace = data.workspace;
            secrets = data.keys;
            journal = data.chat;
            tokenMeter = data.tokens;
            missionStore = data.missions;
            runtime = data.runtime;
            projects = data.projects;
            diagnostics = data.diagnostics;
            terminal = data.terminal;
            headless = data.headless;
            workspaceZipExporter = new WorkspaceZipExporter(workspace);
            bridge = new TermuxBridge(this);
            localBridge = new LocalTermuxBridge(secrets);
        } catch (Exception e) {
            new AlertDialog.Builder(this).setTitle("Ошибка хранилища")
                    .setMessage(e.getMessage()).setPositiveButton("Закрыть", (d, w) -> finish()).show();
            return;
        }
        RetainedState retained = (RetainedState) getLastNonConfigurationInstance();
        if (retained != null) {
            workspaceExport = retained.export;
            chatDraft = retained.draft;
            draftCursor = retained.cursor;
        }
        if (workspaceExport == null) {
            workspaceExport = new WorkspaceExportSession(getApplicationContext(), workspaceZipExporter, secrets, state);
        }

        if (state != null) {
            pendingMissionExportId = state.getString("missionExport", "");
            lastBridgeResult = state.getString("bridgeResult", lastBridgeResult);
            workspaceDirectory = state.getString("workspace_directory", "");
            workspacePosition = state.getInt("workspace_position");
            workspaceOffset = state.getInt("workspace_offset");
            termuxScrollY = state.getInt("termux_scroll");
        }
        fileEditor = new WorkspaceEditor(this, workspace, workspaceBrowserExecutor, this::draw);
        restoreChatUiState(state);
        draw();
        workspaceExport.listen(this::onWorkspaceExportChanged);
        fileEditor.restore();
    }

    @Override protected void onStart() {
        super.onStart();
        foreground = true;
        if (runtime != null) {
            reloadMissionChat();
            runtime.attach(this);
        }
        if (headless != null) headless.setAppVisible(true);
        if (missionStore != null) {
            if (tab == 4) draw();
            else updateChatRunningState();
        }
    }

    @Override protected void onStop() {
        foreground = false;
        if (headless != null) headless.setAppVisible(false);
        if (runtime != null) runtime.detach(this);
        dismissRuntimeApproval();
        super.onStop();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        saveChatUiState(state);
        rememberWorkspacePosition();
        rememberPanelPositions();
        state.putString("missionExport", pendingMissionExportId);
        state.putString("bridgeResult", lastBridgeResult);
        state.putString("workspace_directory", workspaceDirectory);
        state.putInt("workspace_position", workspacePosition);
        state.putInt("workspace_offset", workspaceOffset);
        state.putInt("termux_scroll", termuxScroll == null ? termuxScrollY : termuxScroll.getScrollY());
        state.putInt("mission_scroll", missionScrollY);
        state.putInt("action_scroll", actionScrollY);
        if (workspaceExport != null) workspaceExport.saveState(state);
        super.onSaveInstanceState(state);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        onWorkspaceExportChanged();
        if (termuxPaneVisible() && headless != null) refreshHeadless(false);
    }

    @Override protected void onPause() {
        resumed = false;
        rememberChat();
        if (fileEditor != null) fileEditor.persist();
        super.onPause();
    }

    @Override public Object onRetainNonConfigurationInstance() {
        rememberChat();
        return new RetainedState(workspaceExport, chatDraft, draftCursor);
    }

    private int dp(int x) { return (int)(x * getResources().getDisplayMetrics().density + .5f); }

    private GradientDrawable shape(int fill, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radius));
        g.setStroke(dp(1), OUTLINE);
        return g;
    }

    private RippleDrawable controlBackground(int fill) {
        return new RippleDrawable(android.content.res.ColorStateList.valueOf(0x33FFFFFF), shape(fill, 4), null);
    }

    private LinearLayout vertical() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setLineSpacing(dp(1), 1.02f);
        t.setTypeface(Typeface.SANS_SERIF, bold ? Typeface.BOLD : Typeface.NORMAL);
        return t;
    }

    private Button button(String s, boolean primary) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        b.setTextColor(WHITE);
        b.setMinHeight(dp(44));
        b.setBackgroundTintList(null);
        b.setBackground(controlBackground(primary ? PRIMARY : PANEL_2));
        b.setPadding(dp(8), dp(4), dp(8), dp(4));
        return b;
    }

    private EditText field(String hint, String value) {
        EditText f = new EditText(this);
        f.setText(value);
        f.setHint(hint);
        f.setHintTextColor(MUTED);
        f.setSingleLine(false);
        f.setTextColor(WHITE);
        f.setTextSize(13);
        f.setTypeface(Typeface.MONOSPACE);
        f.setPadding(dp(9), dp(8), dp(9), dp(8));
        f.setBackground(shape(PANEL, 10));
        return f;
    }

    private void padded(LinearLayout parent, View v, int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(top);
        parent.addView(v, p);
    }

    private void draw() {
        if (termuxScroll != null) termuxScrollY = termuxScroll.getScrollY();
        termuxScroll = null;
        if (!termuxPaneVisible()) {
            headlessStatusView = null;
            headlessRefresh = null;
            headlessConnect = null;
            headlessPermission = null;
        }
        rememberWorkspacePosition();
        rememberPanelPositions();
        if (workspaceDirectoryTask != null) {
            workspaceDirectoryTask.cancel(true);
            workspaceDirectoryTask = null;
        }
        workspaceList = null;
        workspaceExportButton = null;
        offeredProjectExport = null;
        workspaceExportStatus = null;
        rememberChat();
        if (tab != 0 && composer != null && composer.hasFocus()) {
            InputMethodManager input = getSystemService(InputMethodManager.class);
            if (input != null) input.hideSoftInputFromWindow(composer.getWindowToken(), 0);
        }
        if (app == null) createShell();
        updateChrome();
        mainArea.removeAllViews();
        composer = null;
        timeline = null;
        streamPreview = null;
        runStatus = null;
        sessionUsage = null;
        chatPause = null;
        creditLabel = null;
        missionScroll = null;
        actionScroll = null;
        providerLabel.setText(secrets.profile(secrets.provider()).name);
        for (int i = 0; i < NAV_TABS.length; i++) {
            Button item = navButtons[i];
            boolean selected = NAV_TABS[i] == tab;
            item.setBackground(controlBackground(selected ? PRIMARY : PANEL));
            item.setTextColor(selected ? WHITE : MUTED);
            item.setSelected(selected);
        }
        if (tab == 0) drawChat();
        if (tab == 2) {
            drawActions();
            ScrollView scroll = actionScroll;
            if (scroll != null && actionScrollY > 0) scroll.post(() -> scroll.scrollTo(0, actionScrollY));
        }
        if (tab == 3) drawSettings();
        if (tab == 4) {
            drawMissions();
            ScrollView scroll = missionScroll;
            if (missionScrollY > 0) scroll.post(() -> scroll.scrollTo(0, missionScrollY));
        }
        if (tab == 5) {
            if (githubPanel == null) githubPanel = new GitHubPanel(this, secrets, workspace);
            mainArea.addView(githubPanel.view(), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
    }

    private void createShell() {
        app = vertical();
        app.setBackgroundColor(BG);
        app.setFocusableInTouchMode(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            app.setOnApplyWindowInsetsListener((view, windowInsets) -> {
                Insets bars = windowInsets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                Insets ime = windowInsets.getInsets(WindowInsets.Type.ime());
                int bottom = windowInsets.isVisible(WindowInsets.Type.ime())
                        ? Math.max(bars.bottom, ime.bottom) : bars.bottom;
                if (view.getPaddingLeft() != bars.left || view.getPaddingTop() != bars.top
                        || view.getPaddingRight() != bars.right || view.getPaddingBottom() != bottom) {
                    view.setPadding(bars.left, bars.top, bars.right, bottom);
                }
                chatTyping = windowInsets.isVisible(WindowInsets.Type.ime());
                updateChrome();
                return WindowInsets.CONSUMED;
            });
        } else {
            // Before API 30 adjustResize changes the visible frame without publishing IME insets.
            // Compare against the display's usable height; the resized app itself can already be shorter.
            android.graphics.Rect visibleFrame = new android.graphics.Rect();
            android.graphics.Point usableSize = new android.graphics.Point();
            app.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
                app.getWindowVisibleDisplayFrame(visibleFrame);
                getWindowManager().getDefaultDisplay().getSize(usableSize);
                boolean visible = usableSize.y - visibleFrame.bottom > dp(100);
                if (visible != chatTyping) {
                    chatTyping = visible;
                    updateChrome();
                }
            });
        }
        setContentView(app);
        app.requestApplyInsets();
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(12), dp(8), dp(12), dp(7));
        head.setBackgroundColor(PANEL);
        View mark = new View(this);
        mark.setBackgroundColor(BLUE);
        LinearLayout.LayoutParams markSpace = new LinearLayout.LayoutParams(dp(7), dp(7));
        markSpace.rightMargin = dp(8);
        head.addView(mark, markSpace);
        TextView title = text("KENT CODE", 16, WHITE, true);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        head.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        providerLabel = text("", 12, MUTED, false);
        providerLabel.setMaxLines(1);
        providerLabel.setMaxWidth(dp(160));
        providerLabel.setEllipsize(TextUtils.TruncateAt.END);
        providerLabel.setOnClickListener(v -> { tab = 3; draw(); });
        head.addView(providerLabel);
        appHeader = head;
        app.addView(head);

        android.widget.HorizontalScrollView navScroll = new android.widget.HorizontalScrollView(this);
        navScroll.setFillViewport(true);
        navScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout nav = new LinearLayout(this);
        nav.setPadding(dp(5), dp(3), dp(5), dp(4));
        nav.setBackgroundColor(PANEL);
        for (int i = 0; i < NAV_TABS.length; i++) {
            final int selected = NAV_TABS[i];
            Button b = button(NAV_LABELS[i], false);
            navButtons[i] = b;
            b.setTextSize(12);
            b.setMinWidth(dp(47));
            b.setMinimumWidth(dp(47));
            b.setSingleLine();
            b.setPadding(dp(7), 0, dp(7), 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(45), 1);
            lp.setMargins(dp(2), 0, dp(2), 0);
            nav.addView(b, lp);
            b.setOnClickListener(v -> {
                if (tab == selected) return;
                tab = selected;
                draw();
            });
        }
        navScroll.addView(nav);
        appNavigation = navScroll;
        app.addView(navScroll);
        mainArea = vertical();
        LinearLayout.LayoutParams area = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1);
        app.addView(mainArea, area);
    }

    private void updateChrome() {
        int visibility = tab == 0 && chatTyping ? View.GONE : View.VISIBLE;
        if (appHeader != null && appHeader.getVisibility() != visibility) appHeader.setVisibility(visibility);
        if (appNavigation != null && appNavigation.getVisibility() != visibility) appNavigation.setVisibility(visibility);
        if (chatControls != null && chatControls.getVisibility() != visibility) chatControls.setVisibility(visibility);
    }

    @Override public void onBackPressed() {
        if (tab == 2 && actionPanel == 1 && !workspaceDirectory.isEmpty()) {
            openWorkspaceDirectory(parentDirectory(workspaceDirectory));
        } else if (tab != 0) {
            tab = 0;
            draw();
        } else {
            super.onBackPressed();
        }
    }

    private void rememberChat() {
        if (timeline != null) chatAnchor = timeline.anchor();
        if (composer != null) {
            chatDraft = composer.getText().toString();
            draftCursor = Math.max(0, composer.getSelectionStart());
            draftEnd = Math.max(0, composer.getSelectionEnd());
            if (!draftScope.isEmpty()) {
                android.content.SharedPreferences.Editor edit = getSharedPreferences("kent_chat_drafts", MODE_PRIVATE).edit();
                if (chatDraft.isEmpty()) edit.remove(draftScope).remove(draftScope + ".a").remove(draftScope + ".b");
                else {
                    try {
                        edit.putString(draftScope, redactChat(chatDraft)).putInt(draftScope + ".a", draftCursor)
                                .putInt(draftScope + ".b", draftEnd);
                    } catch (IllegalStateException unavailable) {
                        return; // Keep the prior protected draft if local secrets cannot be inspected.
                    }
                }
                edit.apply();
            }
        }
    }

    private void rememberWorkspacePosition() {
        if (workspaceList != null && workspaceList.getChildCount() > 0) {
            workspacePosition = workspaceList.getFirstVisiblePosition();
            workspaceOffset = workspaceList.getChildAt(0).getTop() - workspaceList.getPaddingTop();
        }
    }

    private void rememberPanelPositions() {
        if (missionScroll != null) missionScrollY = missionScroll.getScrollY();
        if (actionScroll != null) actionScrollY = actionScroll.getScrollY();
    }

    private void saveChatUiState(Bundle state) {
        rememberChat();
        state.putBundle("chat.anchor", chatAnchor.asBundle());
        state.putStringArrayList("chat.expanded", new ArrayList<>(expandedChat));
        state.putInt("active.tab", tab);
        state.putInt("actions.panel", actionPanel);
        state.putString("actions.mission", actionMissionId);
    }

    private void restoreChatUiState(Bundle state) {
        if (state == null) return;
        chatAnchor = ChatTimeline.Anchor.fromBundle(state.getBundle("chat.anchor"));
        ArrayList<String> expanded = state.getStringArrayList("chat.expanded");
        if (expanded != null) expandedChat.addAll(expanded);
        tab = state.getInt("active.tab", 0);
        actionPanel = state.getInt("actions.panel", 0);
        actionMissionId = state.getString("actions.mission", "");
        missionScrollY = state.getInt("mission_scroll");
        actionScrollY = state.getInt("action_scroll");
    }

    private void selectDraft() {
        MissionStore.Mission selected = missionStore.selected();
        String scope = selected == null ? "new/" + secrets.developerProject() : selected.id;
        if (scope.equals(draftScope)) return;
        android.content.SharedPreferences prefs = getSharedPreferences("kent_chat_drafts", MODE_PRIVATE);
        chatDraft = prefs.getString(scope, "");
        draftCursor = prefs.getInt(scope + ".a", chatDraft.length());
        draftEnd = prefs.getInt(scope + ".b", draftCursor);
        draftScope = scope;
    }

    void showStreamText(String partial) {
        streamText = partial.length() > 900 ? "…" + partial.substring(partial.length() - 899) : partial;
        if (streamPreview != null) {
            streamPreview.setText(streamText);
            streamPreview.setVisibility(streamText.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    private void drawChat() {
        selectDraft();
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.setPadding(dp(12), dp(5), dp(10), dp(4));
        LinearLayout status = vertical();
        status.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.addView(status, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        runStatus = text("", 12, WHITE, true);
        runStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.addView(runStatus);
        creditLabel = text(creditText, 12, MUTED, false);
        status.addView(creditLabel);
        creditLabel.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("Баланс провайдера")
                .setMessage(creditDetail.isEmpty() ? creditText : creditDetail)
                .setNegativeButton("Закрыть", null)
                .setNeutralButton("На сайте", (dialog, which) -> openCreditSite())
                .setPositiveButton("Обновить", (dialog, which) -> requestCredits(true)).show());
        sessionUsage = text("", 11, MUTED, false);
        sessionUsage.setSingleLine();
        sessionUsage.setEllipsize(TextUtils.TruncateAt.END);
        sessionUsage.setOnClickListener(view -> showSpendDetails());
        status.addView(sessionUsage);
        renderSessionUsage(tokenMeter.snapshot());
        chatPause = button("Пауза", false);
        chatPause.setOnClickListener(v -> {
            MissionStore.Mission mission = missionStore.active();
            if (mission != null) pauseMission(mission);
            else stopRequested.set(true);
            updateChatRunningState();
        });
        statusRow.addView(chatPause, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));
        Button down = button("↓", false);
        down.setContentDescription("Перейти к последнему сообщению");
        down.setMinimumWidth(0);
        down.setMinWidth(0);
        LinearLayout.LayoutParams downParams = new LinearLayout.LayoutParams(dp(44), dp(44));
        downParams.leftMargin = dp(5);
        statusRow.addView(down, downParams);
        down.setOnClickListener(v -> {
            if (timeline != null) timeline.scrollToLatest();
        });
        mainArea.addView(statusRow);
        updateChatRunningState();
        requestCredits(false);

        LinearLayout development = new LinearLayout(this);
        development.setPadding(dp(10), 0, dp(10), dp(4));
        boolean developer = secrets.developerMode();
        ProjectPermissions permissions = new ProjectPermissions(this);
        addControl(development, WorkPolicy.label(permissions.mode(secrets, developer)), developer,
                () -> selectWorkMode(permissions));
        String selectedProject = secrets.developerProject();
        renderedProject = selectedProject;
        addControl(development, developer && !selectedProject.isEmpty() ? selectedProject : "Проекты",
                false, this::openProjects);
        Button projectButton = (Button) development.getChildAt(development.getChildCount() - 1);
        projectButton.setSingleLine(true);
        projectButton.setEllipsize(TextUtils.TruncateAt.START);
        projectButton.setContentDescription(selectedProject.isEmpty() ? "Проекты" : "Проекты · " + selectedProject);
        chatControls = development;
        development.setVisibility(chatTyping ? View.GONE : View.VISIBLE);
        mainArea.addView(development);

        offeredProjectExport = actionButton("Сохранить подготовленный ZIP", workspaceExport::chooseOffered);
        offeredProjectExport.setVisibility(workspaceExport.isOffered() ? View.VISIBLE : View.GONE);
        mainArea.addView(offeredProjectExport);

        timeline = new ChatTimeline(this, expandedChat);
        mainArea.addView(timeline, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        TextView empty = text("Чтобы начать, выберите подключение и модель. Для работы с файлами откройте проект.", 15, MUTED, false);
        empty.setPadding(dp(20), dp(12), dp(20), dp(12));
        empty.setGravity(Gravity.CENTER);
        empty.setOnClickListener(v -> { tab = 3; draw(); });
        mainArea.addView(empty, new LinearLayout.LayoutParams(-1, 0, 1));
        timeline.setEmptyView(empty);
        redrawFeed();

        streamPreview = text("", 13, WHITE, false);
        streamPreview.setPadding(dp(12), dp(3), dp(12), dp(3));
        streamPreview.setGravity(Gravity.BOTTOM);
        streamPreview.setMaxLines(3);
        streamPreview.setContentDescription("Незавершённый ответ модели");
        mainArea.addView(streamPreview);
        showStreamText(streamText);

        LinearLayout sendRow = new LinearLayout(this);
        sendRow.setGravity(Gravity.BOTTOM);
        sendRow.setPadding(dp(9), dp(5), dp(9), dp(7));
        sendRow.setBackgroundColor(PANEL);
        composer = field("Опишите задачу…", chatDraft);
        composer.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        composer.setTypeface(Typeface.SANS_SERIF);
        composer.setTextSize(15);
        composer.setMinimumHeight(dp(48));
        composer.setMaxLines(4);
        composer.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        composer.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        composer.setFilters(new android.text.InputFilter[] { new android.text.InputFilter.LengthFilter(120_000) });
        composer.setSelection(Math.min(draftCursor, composer.length()), Math.min(draftEnd, composer.length()));
        composer.setPadding(dp(11), dp(9), dp(11), dp(9));
        LinearLayout.LayoutParams entry = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        sendRow.addView(composer, entry);
        Button send = button("➤", true);
        send.setContentDescription("Отправить задачу");
        send.setTextSize(17);
        LinearLayout.LayoutParams go = new LinearLayout.LayoutParams(dp(52), dp(48));
        go.leftMargin = dp(6);
        sendRow.addView(send, go);
        send.setOnClickListener(v -> submit());
        mainArea.addView(sendRow);
    }

    private void selectWorkMode(ProjectPermissions permissions) {
        if (taskRunning()) { toast("Сначала приостановите задачу."); return; }
        String[] modes = {WorkPolicy.EXPLAIN, WorkPolicy.PROJECT, WorkPolicy.EXTENDED};
        String[] labels = {"Объяснение · чат и чтение",
                "Работа с проектом · локальные правки и проверки снимка",
                "Расширенная работа · проект, Termux и GitHub"};
        new AlertDialog.Builder(this).setTitle("Права новых задач").setItems(labels, (dialog, index) -> {
            permissions.mode(modes[index]);
            secrets.developerMode(index != 0);
            draw();
        }).setNegativeButton("Закрыть", null)
                .setNeutralButton("Отозвать проверки", (dialog, which) -> {
                    String project = secrets.developerProject();
                    if (project.isEmpty()) { toast("Выберите проект."); return; }
                    permissions.revokeChecks(project);
                    toast("Разрешения на повтор проверок в проекте отозваны.");
                }).show();
    }

    private void updateChatRunningState() {
        if (runStatus == null) return;
        MissionStore.Mission active = missionStore.active();
        MissionStore.Mission shown = active == null ? missionStore.selected() : active;
        String state = shown == null ? "Готов к задачам" : shown.status;
        if (active != null && active.developerMode && !active.phase.isEmpty()) state = active.phase;
        int color = shown == null ? GREEN : missionColor(shown.status);
        if (running && active == null) {
            state = "Выполняется команда Termux";
            color = GOLD;
        }
        if ((running && stopRequested.get()) || (runtime != null && runtime.stopping())) {
            state = "Запрошена остановка";
            color = GOLD;
        }
        runStatus.setText(state);
        runStatus.setTextColor(color);
        if (active != null && MissionStore.APPROVAL.equals(active.runtimeState)) runStatus.setText(active.runtimeState);
        chatPause.setEnabled((running && !stopRequested.get()) || (runtime != null && runtime.busy() && !runtime.stopping()));
        chatPause.setAlpha(chatPause.isEnabled() ? 1f : 0.52f);
    }

    private void renderSessionUsage(TokenMeter.Snapshot usage) {
        if (sessionUsage == null) return;
        MissionStore.Mission active = missionStore.active();
        MissionStore.Mission shown = active == null ? missionStore.selected() : active;
        String total;
        try { total = shown == null ? "нет задач" : BudgetController.taskUsage(secrets,shown.id).label(); }
        catch (RuntimeException invalid) { total = "журнал недоступен"; }
        sessionUsage.setText("Использовано за задачу: " + total);
    }

    private void showSpendDetails() {
        TokenMeter.Snapshot usage = tokenMeter.snapshot();
        String details = sessionUsageText(usage, "\n");
        new AlertDialog.Builder(this).setTitle("Расходы")
                .setMessage(sessionUsage.getText() + "\n\nПоследний запуск\n" +
                        (details.isEmpty() ? "Нет данных" : details))
                .setNeutralButton("За период", (d,w) -> {
                    String[] periods = {"7 дней", "30 дней", "90 дней"};
                    new AlertDialog.Builder(this).setTitle("Расходы выбранного подключения")
                            .setItems(periods,(dialog,i) -> {
                                int days = new int[] {7,30,90}[i];
                                String id = secrets.provider();
                                creditExecutor.submit(() -> {
                                    String value;
                                    try {
                                        value = BudgetController.periodUsage(secrets,id,System.currentTimeMillis() -
                                                java.util.concurrent.TimeUnit.DAYS.toMillis(days)).label();
                                    } catch(RuntimeException e) {value = "журнал недоступен";}
                                    String result = value;
                                    runOnUiThread(() -> {
                                        if (!isDestroyed() && !isFinishing()) new AlertDialog.Builder(this)
                                                .setTitle(secrets.profile(id).name + " · " + periods[i])
                                                .setMessage("По локальным записям: " + result)
                                                .setPositiveButton("Закрыть",null).show();
                                    });
                                });
                            }).show();
                }).setPositiveButton("Закрыть",null).show();
    }

    private static String sessionUsageText(TokenMeter.Snapshot usage, String separator) {
        List<String> lines = new ArrayList<>();
        if (!usage.model.isEmpty()) {
            lines.add((usage.modelReported ? "Модель " : "Запрошена модель ") + usage.model);
        }
        addReportedUsage(lines, "Входные токены", usage.input, usage.inputCalls, usage.calls);
        addReportedUsage(lines, "Выходные токены", usage.output, usage.outputCalls, usage.calls);
        if (usage.inputCalls == 0 && usage.outputCalls == 0) {
            addReportedUsage(lines, "Всего токенов", usage.used, usage.tokenCalls, usage.calls);
        }
        if (usage.lastRequestCost != null) {
            lines.add("Последний запрос " + amount(usage.lastRequestCost));
        }
        if (usage.sessionCost != null) {
            lines.add((usage.costComplete() ? "Запуск " : "Учтённая часть запуска ") + amount(usage.sessionCost));
        }
        return String.join(separator, lines);
    }

    private static void addReportedUsage(List<String> lines, String label, long value, int covered, int total) {
        if (covered > 0) {
            String coverage = covered < total ? " (" + covered + " из " + total + " ответов)" : "";
            lines.add(label + " " + tokens(value) + coverage);
        }
    }

    private static String amount(java.math.BigDecimal value) {
        return value.stripTrailingZeros().toPlainString() + " USD";
    }

    private static String tokens(long count) {
        return String.format(java.util.Locale.US, "%,d", count).replace(',', ' ');
    }

    private void openCreditSite() {
        String kind = secrets.profile(secrets.provider()).kind;
        if (!kind.equals("openrouter") && !kind.equals("ai_flex")) { toast("Для подключения нет кабинета баланса."); return; }
        String url = kind.equals("openrouter") ?
                "https://openrouter.ai/activity" : "https://ai-flex.online/";
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) { toast("Не удалось открыть сайт провайдера"); }
    }

    private void resetCredits() {
        creditGeneration++;
        lastCreditAttemptMs = 0;
        creditLoading = false;
        creditText = CreditBalance.UNKNOWN_LABEL;
        creditDetail = "";
    }

    private void requestCredits(boolean force) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (isDestroyed() || creditLoading ||
                (!force && lastCreditAttemptMs != 0 && now - lastCreditAttemptMs < 120_000)) return;
        lastCreditAttemptMs = now;
        creditLoading = true;
        final String provider = secrets.provider();
        final int generation = creditGeneration;
        if (creditLabel != null) creditLabel.setText("Баланс: проверка…");
        creditExecutor.submit(() -> {
            CreditBalance.Result result;
            try {
                result = CreditBalance.query(secrets.profile(provider).kind, secrets.loadProviderKey(provider));
            } catch (Exception e) {
                result = new CreditBalance.Result(CreditBalance.UNKNOWN_LABEL, false,
                        "Не удалось получить данные аккаунта.");
            }
            final CreditBalance.Result received = result;
            runOnUiThread(() -> {
                if (isDestroyed() || generation != creditGeneration || !provider.equals(secrets.provider())) return;
                creditLoading = false;
                creditText = received.label;
                creditDetail = received.details + "\nПроверено " + java.text.DateFormat.getDateTimeInstance().format(new java.util.Date());
                if (tab == 0 && creditLabel != null) creditLabel.setText(creditText);
            });
        });
    }

    private void addMessage(String who, String message) {
        ChatJournal.Record saved = null;
        if (journal != null) {
            MissionStore.Mission active = missionStore.active();
            try { saved = journal.append(active == null ? "" : active.id, who, message); }
            catch (IOException e) { android.util.Log.w("KENT", "Журнал недоступен", e); }
        }
        if (saved == null) renderChatMessage(new ChatTimeline.Message(who, chatDisplay(message)));
        else renderPersistedMessage(saved);
    }

    void reloadMissionChat() {
        int generation = ++historyGeneration;
        final Set<String> initial = new HashSet<>();
        for (ChatTimeline.Message message : messages) initial.add(message.id);
        workspaceBrowserExecutor.execute(() -> {
            List<ChatJournal.Record> page = journal.recent(RECENT_CHAT_LIMIT);
            runOnUiThread(() -> {
                if (isDestroyed() || generation != historyGeneration) return;
                if (timeline != null) chatAnchor = timeline.anchor();
                List<ChatTimeline.Message> fresh = new ArrayList<>();
                Set<String> seen = new HashSet<>();
                for (ChatJournal.Record record : page) {
                    seen.add(record.id);
                    fresh.add(new ChatTimeline.Message(record.id, record.title, chatDisplay(record.text)));
                }
                for (ChatTimeline.Message message : messages) {
                    if (!initial.contains(message.id) && seen.add(message.id)) fresh.add(message);
                }
                messages.clear();
                messages.addAll(fresh.subList(Math.max(0, fresh.size() - RECENT_CHAT_LIMIT), fresh.size()));
                redrawFeed();
            });
        });
    }

    private void renderPersistedMessage(ChatJournal.Record record) {
        for (ChatTimeline.Message row : messages) if (row.id.equals(record.id)) return;
        renderChatMessage(new ChatTimeline.Message(record.id, record.title, chatDisplay(record.text)));
    }

    private void renderChatMessage(ChatTimeline.Message row) {
        messages.add(row);
        if (messages.size() > RECENT_CHAT_LIMIT) expandedChat.remove(messages.remove(0).id);
        if (timeline != null) {
            ChatTimeline.Anchor position = row.sentByUser() ? ChatTimeline.Anchor.latest() : timeline.anchor();
            timeline.setMessages(messages, position);
        } else if (row.sentByUser()) {
            chatAnchor = ChatTimeline.Anchor.latest();
        }
    }

    private static String chatDisplay(String message) {
        int limit = 24_000;
        if (message.length() <= limit) return message;
        int end = Character.isHighSurrogate(message.charAt(limit - 1)) ? limit - 1 : limit;
        return message.substring(0, end) + "\n[На экране показана часть сообщения. Доступен экспорт журнала.]";
    }

    private void exportJournal() {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        i.putExtra(Intent.EXTRA_TITLE, "KENT-chat-journal.jsonl");
        startActivityForResult(i, REQ_JOURNAL_EXPORT);
    }

    private String[] exportCredentials() {
        try { return secrets.exportSecrets(); }
        catch (IllegalStateException unavailable) {
            runOnUiThread(() -> toast("Не удалось сверить сохранённые ключи. Откройте настройки подключений."));
            return null;
        }
    }

    private void saveJournalTo(Uri target) {
        executor.submit(() -> {
            String[] known = exportCredentials();
            if (known == null) return;
            try (java.io.OutputStream out = getContentResolver().openOutputStream(target, "w")) {
                if (out == null) throw new IOException("Не удалось открыть файл экспорта");
                journal.export(out, known);
                runOnUiThread(() -> toast("Журнал экспортирован."));
            } catch (Exception e) {
                runOnUiThread(() -> toast("Не удалось экспортировать: " + e.getMessage()));
            }
        });
    }

    private void redrawFeed() {
        if (timeline != null) timeline.setMessages(messages, chatAnchor);
    }

    private boolean taskRunning() {
        return running || (runtime != null && runtime.busy()) || missionStore.hasActive();
    }

    private MissionStore.Mission newRoutedMission(String goal, String workspace, boolean developer, boolean start) {
        String id = secrets.provider();
        ModelRouting.Choice choice = ModelRouting.choose(secrets, id, goal, developer || !workspace.isEmpty());
        return missionStore.addRouted(goal, id, choice, workspace, developer, workspace.isEmpty() ? secrets.developerProject() : "", start);
    }

    private String profileKey(String id) throws Exception {
        String key = secrets.loadProviderKey(id);
        if (!key.isEmpty() || !secrets.profile(id).keyOptional()) SecureKeyStore.validateApiKey(key);
        return key;
    }

    private String cleanPrompt(String value) {
        try {
            return redactChat(value.trim());
        } catch (IllegalStateException unavailable) {
            runOnUiThread(() -> toast("Не удалось прочитать защищённые настройки для удаления секретов из текста."));
            return "";
        }
    }

    private String redactChat(String value) {
        String safe = SensitiveData.redact(value);
        for (String secret : secrets.exportSecrets()) safe = SensitiveData.redact(safe, secret);
        return safe;
    }

    private void submit() {
        String prompt = cleanPrompt(composer.getText().toString());
        if (prompt.isEmpty()) return;
        if (taskRunning()) {
            MissionStore.Mission active = missionStore.active();
            if (active == null) { toast("Дождитесь завершения текущей операции."); return; }
            if ("пауза".equalsIgnoreCase(prompt) || "стоп".equalsIgnoreCase(prompt)) {
                runtime.stop("стоп".equalsIgnoreCase(prompt) ? MissionStore.CANCELLED : MissionStore.PAUSED, active.runId);
                composer.setText("");
                return;
            }
            try {
                missionStore.clarify(active.id, prompt);
                composer.setText("");
                addMessage("ТЫ · УТОЧНЕНИЕ " + active.shortId(), prompt);
                toast("Уточнение сохранено. Агент получит его перед следующим шагом.");
            } catch (RuntimeException failure) { toast(failure.getMessage()); }
            return;
        }
        final String key;
        try {
            key = profileKey(secrets.provider());
        } catch (Exception e) {
            toast("Сохраните API-ключ выбранного провайдера в настройках.");
            tab = 3;
            draw();
            return;
        }
        try {
            boolean developer = secrets.developerMode();
            MissionStore.Mission mission = newRoutedMission(prompt, "", developer, true);
            composer.setText("");
            addMessage("ТЫ", prompt);
            launchMission(mission, prompt, key);
        } catch (RuntimeException e) {
            toast("Не удалось сохранить задачу. " + e.getMessage());
        }
    }

    @Override public void runtimeMessage(ChatJournal.Record record) {
        if (foreground && !isDestroyed()) renderPersistedMessage(record);
    }

    @Override public void runtimeStream(String partial) {
        if (foreground && !isDestroyed()) showStreamText(partial);
    }

    @Override public boolean runtimeExport(WorkspaceZipExporter.Archive archive) {
        return foreground && !isDestroyed() && workspaceExport.offer(archive);
    }

    @Override public void runtimeChanged() {
        if (!foreground || isDestroyed() || runtime == null) return;
        boolean busy = runtime.busy();
        if (runtimeWasBusy && !busy) {
            if (tab == 0 && !renderedProject.equals(secrets.developerProject())) draw();
            requestCredits(true);
        }
        runtimeWasBusy = busy;
        AgentRuntime.Approval approval = runtime.approval();
        if (approval == null) dismissRuntimeApproval();
        else if (!approval.id().equals(runtimeApprovalId)) showRuntimeApproval(approval);
        if (tab == 0) {
            updateChatRunningState();
            renderSessionUsage(tokenMeter.snapshot());
        }
        if (missionRefreshQueued || (tab != 4 && tab != 2)) return;
        missionRefreshQueued = true;
        mainHandler.postDelayed(() -> {
            missionRefreshQueued = false;
            refreshMissions.run();
        }, 250L);
    }

    private void launchMission(MissionStore.Mission mission, String prompt, String key) {
        runtime.enqueue(mission, prompt, key);
        updateChatRunningState();
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            android.content.SharedPreferences prefs = getPreferences(MODE_PRIVATE);
            if (!prefs.getBoolean("asked_task_notifications", false)) {
                prefs.edit().putBoolean("asked_task_notifications", true).apply();
                requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 747);
            } else toast("Уведомления отключены. Приостановить задачу можно в KENT.");
        }
    }

    private void requestStop(String status) {
        MissionStore.Mission mission = missionStore.active();
        if (mission != null && runtime != null) runtime.stop(status, mission.runId);
        else stopRequested.set(true);
        updateChatRunningState();
    }

    private void dismissRuntimeApproval() {
        runtimeApprovalId = "";
        if (runtimeApprovalDialog != null) {
            runtimeApprovalDialog.dismiss();
            runtimeApprovalDialog = null;
        }
    }

    private void showRuntimeApproval(AgentRuntime.Approval approval) {
        dismissRuntimeApproval();
        runtimeApprovalId = approval.id();
        String title = approval.title(), detail = approval.detail();
        // The content fills the screen, including on very small displays.
        // Only the preview scrolls; the bottom action bar never scrolls.
        LinearLayout sheet = vertical();
        sheet.setBackgroundColor(BG);
        final int inset = dp(18);
        sheet.setPadding(inset, inset, inset, inset);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            sheet.setOnApplyWindowInsetsListener((view, windowInsets) -> {
                Insets bars = windowInsets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(inset + bars.left, inset + bars.top,
                        inset + bars.right, inset + bars.bottom);
                return windowInsets;
            });
        }

        TextView heading = text("⚠ ПОДТВЕРЖДЕНИЕ ДЕЙСТВИЯ", 18, WHITE, true);
        padded(sheet, heading, 0);
        padded(sheet, text(title, 15, BLUE, true), 10);
        padded(sheet, text("Проверьте действие и его параметры. Разрешение действует один раз.",
                12, MUTED, false), 10);

        android.widget.CheckBox remember = new android.widget.CheckBox(this);
        if (!approval.fingerprint().isEmpty()) {
            remember.setText("Разрешить повтор той же проверки этого снимка до отзыва в профиле работы");
            remember.setTextColor(WHITE);
            sheet.addView(remember);
        }
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(false);
        scroll.setBackground(shape(PANEL, 3));
        TextView preview = text(detail, 12, WHITE, false);
        preview.setTextIsSelectable(true);
        preview.setPadding(dp(12), dp(14), dp(12), dp(14));
        scroll.addView(preview);
        LinearLayout.LayoutParams content = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1);
        content.topMargin = dp(14);
        sheet.addView(scroll, content);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button deny = button("ОТКЛОНИТЬ", false);
        Button allow = button("РАЗРЕШИТЬ", true);
        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, dp(58), 1);
        LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, dp(58), 1);
        right.leftMargin = dp(10);
        actions.addView(deny, left);
        actions.addView(allow, right);
        LinearLayout.LayoutParams actionParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actionParams.topMargin = dp(12);
        sheet.addView(actions, actionParams);

        Dialog dialog = new Dialog(this);
        runtimeApprovalDialog = dialog;
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(sheet);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnCancelListener(d -> runtime.decide(approval.id(), false));
        deny.setOnClickListener(v -> {
            runtime.decide(approval.id(), false);
            dialog.dismiss();
        });
        allow.setOnClickListener(v -> {
            try {
                runtime.decide(approval.id(), true, remember.isChecked());
                dialog.dismiss();
            } catch (IllegalStateException unavailable) {
                remember.setChecked(false);
                toast("Не удалось сохранить разрешение. Проверьте проект и подтвердите отдельный запуск.");
            }
        });
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawableResource(android.R.color.transparent);
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
        }
    }

    private void drawFiles() {
        final String directory = workspaceDirectory;
        LinearLayout header = vertical();
        header.setPadding(dp(12), dp(10), dp(12), dp(8));
        header.addView(text("Рабочая папка", 18, WHITE, true));
        LinearLayout pathRow = new LinearLayout(this);
        pathRow.setGravity(Gravity.CENTER_VERTICAL);
        if (!directory.isEmpty()) {
            Button up = button("←", false);
            up.setContentDescription("На уровень выше");
            LinearLayout.LayoutParams upSize = new LinearLayout.LayoutParams(dp(44), dp(44));
            upSize.rightMargin = dp(8);
            pathRow.addView(up, upSize);
            up.setOnClickListener(v -> openWorkspaceDirectory(parentDirectory(directory)));
        }
        TextView path = text("/" + directory, 13, MUTED, false);
        path.setMaxLines(2);
        path.setEllipsize(TextUtils.TruncateAt.END);
        path.setTextIsSelectable(true);
        LinearLayout folder = vertical();
        folder.setGravity(Gravity.CENTER_VERTICAL);
        folder.setMinimumHeight(dp(44));
        folder.addView(path);
        TextView summary = text("", 11, MUTED, false);
        folder.addView(summary);
        pathRow.addView(folder, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        header.addView(pathRow);
        LinearLayout actions = new LinearLayout(this);
        Button create = button("+ Новый файл", false);
        Button importButton = button("Импорт", false);
        workspaceExportButton = button("Экспорт ZIP", true);
        addWorkspaceAction(actions, create);
        addWorkspaceAction(actions, importButton);
        addWorkspaceAction(actions, workspaceExportButton);
        header.addView(actions);
        workspaceExportStatus = text("", 12, GOLD, false);
        padded(header, workspaceExportStatus, 5);
        updateWorkspaceExportControls();
        create.setOnClickListener(v -> createFile());
        importButton.setOnClickListener(v -> importFile());
        workspaceExportButton.setOnClickListener(v -> workspaceExport.prepare(directory));
        mainArea.addView(header);

        TextView empty = text("Загрузка…", 13, MUTED, false);
        empty.setPadding(dp(12), dp(8), dp(12), dp(12));
        mainArea.addView(empty);
        ListView list = new ListView(this);
        workspaceList = list;
        list.setDivider(new ColorDrawable(Color.TRANSPARENT));
        list.setSelector(new ColorDrawable(Color.argb(40, 255, 78, 103)));
        list.setDrawSelectorOnTop(true);
        list.setDividerHeight(dp(5));
        list.setPadding(dp(12), 0, dp(12), dp(12));
        mainArea.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        list.setEmptyView(empty);
        workspaceDirectoryTask = workspaceBrowserExecutor.submit(() -> {
            try {
                List<WorkspaceZipExporter.Entry> entries = workspaceZipExporter.listDirectory(directory);
                runOnUiThread(() -> {
                    if (workspaceList != list || isDestroyed()) return;
                    empty.setText("В папке нет доступных файлов");
                    list.setAdapter(new WorkspaceFileAdapter(entries));
                    if (workspacePosition < entries.size()) {
                        list.setSelectionFromTop(workspacePosition, workspaceOffset);
                    }
                    list.setOnItemClickListener((parent, view, position, id) -> {
                        WorkspaceZipExporter.Entry entry = entries.get(position);
                        if (entry.directory) openWorkspaceDirectory(entry.relativePath);
                        else previewWorkspaceFile(list, entry);
                    });
                });
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> {
                    if (workspaceList != list || isDestroyed()) return;
                    empty.setText(workspaceBrowserError("Не удалось открыть папку.", e));
                });
                return;
            }
            showWorkspaceDirectorySize(directory, list, summary);
        });
    }

    private void showWorkspaceDirectorySize(String directory, ListView list, TextView summary) {
        try {
            long size = workspaceZipExporter.directorySize(directory);
            runOnUiThread(() -> {
                if (workspaceList == list && !isDestroyed()) {
                    summary.setText("Размер содержимого: " + fileSize(size));
                }
            });
        } catch (IOException | RuntimeException e) {
            runOnUiThread(() -> {
                if (workspaceList == list && !isDestroyed()) summary.setText("Размер содержимого недоступен");
            });
        }
    }

    private void addWorkspaceAction(LinearLayout row, Button action) {
        action.setMinimumWidth(0);
        action.setMinWidth(0);
        action.setPadding(dp(3), dp(4), dp(3), dp(4));
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, dp(48), 1);
        if (row.getChildCount() > 0) size.leftMargin = dp(6);
        row.addView(action, size);
    }

    private void openWorkspaceDirectory(String directory) {
        if (!directory.equals(workspaceDirectory)) {
            workspaceList = null;
            workspacePosition = 0;
            workspaceOffset = 0;
        }
        workspaceDirectory = directory;
        draw();
    }

    private static String parentDirectory(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash);
    }

    private final class WorkspaceFileAdapter extends BaseAdapter {
        private final List<WorkspaceZipExporter.Entry> entries;

        WorkspaceFileAdapter(List<WorkspaceZipExporter.Entry> entries) { this.entries = entries; }
        @Override public int getCount() { return entries.size(); }
        @Override public WorkspaceZipExporter.Entry getItem(int position) { return entries.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View reusable, ViewGroup parent) {
            LinearLayout row;
            if (reusable == null) {
                row = vertical();
                row.setPadding(dp(10), dp(6), dp(10), dp(6));
                row.setMinimumHeight(dp(48));
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackground(shape(PANEL, 3));
                row.addView(text("", 13, WHITE, true));
                row.addView(text("", 11, MUTED, false));
            } else {
                row = (LinearLayout) reusable;
            }
            WorkspaceZipExporter.Entry entry = getItem(position);
            ((TextView) row.getChildAt(0)).setText((entry.directory ? "▸  " : "") + entry.name);
            ((TextView) row.getChildAt(1)).setText(entry.directory ? "Папка" : fileSize(entry.bytes));
            return row;
        }
    }

    private String fileSize(long bytes) {
        return Formatter.formatFileSize(this, bytes);
    }

    private void previewWorkspaceFile(ListView list, WorkspaceZipExporter.Entry entry) {
        if (!list.isEnabled()) return;
        list.setEnabled(false);
        workspaceBrowserExecutor.execute(() -> {
            try {
                byte[] bytes = workspaceZipExporter.readPreview(entry.relativePath);
                String content = new String(bytes, StandardCharsets.UTF_8);
                if (content.indexOf('\0') >= 0 || !Arrays.equals(bytes, content.getBytes(StandardCharsets.UTF_8))) {
                    throw new IOException("Предпросмотр доступен для текста в UTF-8.");
                }
                runOnUiThread(() -> {
                    if (!finishWorkspacePreview(list)) return;
                    editFile(entry.relativePath, content);
                });
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> {
                    if (!finishWorkspacePreview(list)) return;
                    new AlertDialog.Builder(this).setTitle(entry.name)
                            .setMessage(fileSize(entry.bytes) + "\n\n"
                                    + workspaceBrowserError("Предпросмотр недоступен.", e))
                            .setPositiveButton("Закрыть", null).show();
                });
            }
        });
    }

    private boolean finishWorkspacePreview(ListView list) {
        if (workspaceList != list || isFinishing() || isDestroyed()) return false;
        list.setEnabled(true);
        return resumed;
    }

    private static String workspaceBrowserError(String fallback, Exception e) {
        String detail = e.getMessage();
        return detail == null || detail.isEmpty() ? fallback : fallback + "\n" + detail;
    }

    private void updateWorkspaceExportControls() {
        if (offeredProjectExport != null) {
            offeredProjectExport.setVisibility(workspaceExport.isOffered() ? View.VISIBLE : View.GONE);
        }
        if (workspaceExportButton == null || workspaceExport == null) return;
        WorkspaceExportSession.Phase phase = workspaceExport.phase();
        boolean busy = phase != WorkspaceExportSession.Phase.IDLE;
        workspaceExportButton.setEnabled(!busy);
        workspaceExportButton.setAlpha(busy ? 0.55f : 1f);
        workspaceExportStatus.setVisibility(busy ? View.VISIBLE : View.GONE);
        workspaceExportStatus.setText(switch (phase) {
            case PREPARING -> "Подготовка и проверка ZIP…";
            case READY, PICKER_OPEN -> "Выберите место сохранения…";
            case SAVING -> "Сохранение и проверка ZIP…";
            case IDLE -> "";
        });
    }

    private void onWorkspaceExportChanged() {
        updateWorkspaceExportControls();
        if (workspaceExport == null || !resumed || isFinishing() || isDestroyed()) return;
        if (workspaceExport.phase() == WorkspaceExportSession.Phase.READY) {
            if (workspaceExport.isOffered()) return;
            workspaceExport.review(this, () -> {
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("application/zip");
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                intent.putExtra(Intent.EXTRA_TITLE, workspaceExport.openPicker());
                try {
                    startActivityForResult(intent, REQ_WORKSPACE_EXPORT);
                } catch (android.content.ActivityNotFoundException | SecurityException e) {
                    workspaceExport.cancelPicker("Не удалось открыть системное окно сохранения.");
                }
            });
            return;
        }
        WorkspaceExportSession.Result result = workspaceExport.result();
        if (result != null && (workspaceExportDialog == null || !workspaceExportDialog.isShowing())) {
            showWorkspaceExportResult(result);
        }
    }

    private void showWorkspaceExportResult(WorkspaceExportSession.Result result) {
        WorkspaceZipExporter.Archive archive = result.archive;
        String title = archive == null ? "Ошибка экспорта ZIP" : "ZIP сохранён и проверен";
        String message = result.message;
        if (archive != null) {
            String file = message == null || message.isEmpty() ? "" : message + "\n\n";
            message = file + "Файлы: " + archive.fileCount + " из " + archive.availableFileCount
                    + " доступных\nРазмер: " + fileSize(archive.bytes) + " (" + archive.bytes + " байт)"
                    + "\n\nSHA-256\n" + archive.sha256
                    + "\n\nСекреты, служебные данные и символические ссылки пропускаются.";
        }
        ScrollView scroll = new ScrollView(this);
        TextView body = text(message, 13, WHITE, false);
        body.setTextIsSelectable(true);
        body.setPadding(dp(20), dp(10), dp(20), dp(10));
        scroll.addView(body);
        workspaceExportDialog = new AlertDialog.Builder(this).setTitle(title).setView(scroll)
                .setPositiveButton("Закрыть", (d, w) -> workspaceExport.clearResult())
                .setOnCancelListener(d -> workspaceExport.clearResult()).show();
        workspaceExportDialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(BLUE);
    }

    private void createFile() {
        EditText name = field("Например: src/main.py", workspaceDirectory.isEmpty() ? "" : workspaceDirectory + "/");
        name.setSelection(name.length());
        new AlertDialog.Builder(this).setTitle("Новый файл")
                .setView(name).setPositiveButton("Создать", (d, w) -> {
                    String path = name.getText().toString().trim();
                    try {
                        if (!workspace.applyReviewedChange(path, null, "")) throw new IOException("Файл уже существует");
                        draw(); editFile(path, "");
                    } catch (Exception e) { toast(e.getMessage()); }
                }).setNegativeButton("Отмена", null).show();
    }

    private void editFile(String path, String content) {
        fileEditor.open(path, content);
    }

    private void importFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, 100);
    }

    private void openProjects() {
        if (taskRunning()) { toast("Приостановите задачу перед переключением проекта."); return; }
        startActivityForResult(ProjectsActivity.intent(this, secrets.developerProject()), REQ_PROJECTS);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_TERMUX_HELPER) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri destination = data.getData();
                termuxUiExecutor.execute(() -> {
                    try {
                        TermuxSetup.saveHelper(getApplicationContext(), destination);
                        runOnUiThread(() -> toast("Помощник сохранён. Откройте настройку Termux для установки."));
                    } catch (IOException | RuntimeException failure) {
                        runOnUiThread(() -> toast("Сохранение помощника не подтверждено. Выберите другой документ."));
                    }
                });
            }
            return;
        }
        if (requestCode == REQ_PROJECTS) {
            if (resultCode != RESULT_OK || data == null) return;
            String project = data.getStringExtra(ProjectsActivity.EXTRA_DIRECTORY);
            if (project == null) return;
            secrets.developerProject(project);
            ProjectPermissions profiles = new ProjectPermissions(this);
            secrets.developerMode(!WorkPolicy.EXPLAIN.equals(profiles.mode(secrets, true)));
            tab = 0;
            rememberChat();
            if (data.getBooleanExtra(ProjectsActivity.EXTRA_ANALYZE, false)) {
                String analysis = "Изучи выбранный проект. Опиши его структуру, зависимости и конкретные проблемы.";
                selectDraft();
                chatDraft = chatDraft.trim().isEmpty() ? analysis : chatDraft + "\n\n" + analysis;
                draftEnd = draftCursor = chatDraft.length();
                composer = null;
            }
            draw();
            return;
        }
        if (requestCode == REQ_WORKSPACE_EXPORT && workspaceExport != null) {
            if (resultCode != RESULT_OK) workspaceExport.cancelPicker(null);
            else if (data == null || data.getData() == null) {
                workspaceExport.cancelPicker("Система не вернула выбранный документ.");
            } else workspaceExport.saveTo(data.getData());
            return;
        }
        if (requestCode == REQ_JOURNAL_EXPORT) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null)
                saveJournalTo(data.getData());
            return;
        }
        if (requestCode == REQ_MEMORY_EXPORT) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) saveMemory(data.getData());
            return;
        }
        if (requestCode == REQ_MISSION_EXPORT) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null)
                saveMissionReport(data.getData());
            return;
        }
        if (requestCode != 100 || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        workspaceBrowserExecutor.execute(() -> importTextFile(uri));
    }

    private void importTextFile(Uri uri) {
        String name = "import.txt";
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int i = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0) name = cursor.getString(i);
            }
        } catch (Exception ignored) { }
        name = name == null ? "import.txt" : name.replaceAll("[^\\p{L}\\p{N}._-]", "_");
        if (name.trim().isEmpty() || name.equals(".") || name.equals("..")) name = "import.txt";
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            if (input == null) throw new IOException("Не удалось открыть файл");
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = input.read(chunk)) != -1) {
                if (buffer.size() + n > SafeWorkspace.MAX_READ_BYTES) throw new IOException("Файл слишком большой (>120 KB)");
                buffer.write(chunk, 0, n);
            }
            byte[] bytes = buffer.toByteArray();
            String body = new String(bytes, StandardCharsets.UTF_8);
            if (!Arrays.equals(body.getBytes(StandardCharsets.UTF_8), bytes))
                throw new IOException("Импорт поддерживает только текст UTF-8");
            String path = "imports/" + name;
            int suffix = 1;
            while (!workspace.applyReviewedChange(path, null, body)) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Импорт прерван.");
                path = "imports/" + suffix++ + "_" + name;
            }
            String imported = path;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                toast("Импортировано: " + imported);
                if (tab == 2 && actionPanel == 1) openWorkspaceDirectory("imports");
            });
        } catch (Exception e) {
            runOnUiThread(() -> { if (!isDestroyed()) toast("Импорт: " + e.getMessage()); });
        }
    }


    private boolean termuxPaneVisible() {
        return tab == 2 && actionPanel == 2;
    }

    private void drawBridge() {
        boolean opened = headlessStatusView == null;
        ScrollView scroll = new ScrollView(this);
        termuxScroll = scroll;
        LinearLayout content = vertical();
        content.setPadding(dp(12), dp(9), dp(12), dp(15));
        scroll.addView(content);
        mainArea.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        padded(content, text("Termux", 16, WHITE, true), 3);
        headlessStatusView = text("", 13, MUTED, false);
        headlessStatusView.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        padded(content, headlessStatusView, 8);

        LinearLayout connection = new LinearLayout(this);
        headlessRefresh = button("Проверить", false);
        headlessConnect = button("Подключить", true);
        addTermuxControl(connection, headlessRefresh);
        addTermuxControl(connection, headlessConnect);
        headlessRefresh.setOnClickListener(view -> refreshHeadless(false));
        headlessConnect.setOnClickListener(view -> requestHeadlessConnection());
        padded(content, connection, 6);

        Button setup = button("Настроить Termux", false);
        setup.setOnClickListener(view -> showTermuxSetup());
        padded(content, setup, 8);
        headlessPermission = button("Выдать RUN_COMMAND", false);
        headlessPermission.setOnClickListener(view -> {
            if (!bridge.installed()) {
                toast("Android не обнаружил Termux.");
                return;
            }
            requestPermissions(new String[]{TermuxBridge.PERMISSION}, 403);
        });
        padded(content, headlessPermission, 6);

        Button toggle = button(secrets.bridgeEnabled() ? "Отключить мост" : "Включить мост", false);
        padded(content, toggle, 8);
        toggle.setOnClickListener(view -> {
            if (secrets.bridgeEnabled()) {
                secrets.bridgeEnabled(false);
                headless.setAutoStartEnabled(false);
                redrawBridgeAfterSetup();
                return;
            }
            new AlertDialog.Builder(this)
                    .setTitle("Включить мост Termux?")
                    .setMessage("Команды запускаются с правами среды Termux. Запуск команды агентом требует подтверждения.")
                    .setPositiveButton("Включить", (dialog, which) -> {
                        secrets.bridgeEnabled(true);
                        redrawBridgeAfterSetup();
                    })
                    .setNegativeButton("Отмена", null).show();
        });
        if (secrets.bridgeEnabled()) {
            Button autoStart = button(headless.autoStartEnabled()
                    ? "Фоновый запуск моста · включён" : "Разрешить фоновый запуск моста", false);
            padded(content, autoStart, 6);
            autoStart.setOnClickListener(view -> toggleHeadlessAutoStart());
        }

        padded(content, text("Токен локального моста", 14, WHITE, true), 16);
        boolean tokenSaved = localBridge.configured();
        padded(content, text(tokenSaved ? "Токен сохранён на устройстве." : "Токен ещё не задан.",
                12, tokenSaved ? GREEN : GOLD, false), 5);
        EditText tokenInput = field("48 символов токена", "");
        tokenInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        tokenInput.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        tokenInput.setSaveEnabled(false);
        tokenInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        tokenInput.setSingleLine(true);
        padded(content, tokenInput, 5);
        Button saveToken = button("Сохранить токен", false);
        padded(content, saveToken, 6);
        saveToken.setOnClickListener(view -> {
            try {
                String value = tokenInput.getText().toString().trim();
                if (value.isEmpty()) {
                    tokenInput.setError("Вставьте токен из Termux.");
                    return;
                }
                secrets.saveBridgeToken(value);
                tokenInput.setText("");
                toast("Токен сохранён локально");
                redrawBridgeAfterSetup();
            } catch (Exception e) {
                tokenInput.setText("");
                toast("Токен не сохранён. Проверьте формат.");
            }
        });

        padded(content, text("Ручная диагностика", 14, WHITE, true), 16);
        LinearLayout tests = new LinearLayout(this);
        addControl(tests, "Termux · id", false, () -> testBridge(false));
        addControl(tests, "Shizuku · id", false, () -> testBridge(true));
        padded(content, tests, 6);
        padded(content, actionButton("Выполнить свою команду в Termux", this::promptTermuxCommand), 6);
        if (running && !runtime.busy()) {
            padded(content, actionButton("Остановить ожидание", () -> {
                stopRequested.set(true);
                toast("Ожидание остановится. Уже запущенная команда может продолжиться.");
            }), 6);
        }
        TextView result = text(lastBridgeResult, 12, WHITE, false);
        result.setTextIsSelectable(true);
        padded(content, result, 9);

        updateHeadlessView();
        if (termuxScrollY > 0) scroll.post(() -> scroll.scrollTo(0, termuxScrollY));
        if (opened && resumed) refreshHeadless(false);
    }

    private void addTermuxControl(LinearLayout row, Button item) {
        item.setMinimumWidth(0);
        item.setMinWidth(0);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, dp(48), 1);
        if (row.getChildCount() > 0) size.leftMargin = dp(6);
        row.addView(item, size);
    }

    private void redrawBridgeAfterSetup() {
        draw();
        refreshHeadless(false);
    }

    private void refreshHeadless(boolean start) {
        if (isFinishing() || isDestroyed()) return;
        if (headlessStarting && !start && secrets.bridgeEnabled()) return;
        int request = ++headlessProbeGeneration;
        if (headlessProbe != null) headlessProbe.cancel(true);
        headlessChecking = true;
        headlessStarting = start;
        headlessCheckError = "";
        updateHeadlessView();
        headlessProbe = termuxUiExecutor.submit(() -> {
            try {
                HeadlessTermux.Status result = start
                        ? headless.connect(true, Thread.currentThread()::isInterrupted)
                        : headless.check(Thread.currentThread()::isInterrupted);
                runOnUiThread(() -> finishHeadlessCheck(request, result, ""));
            } catch (RuntimeException error) {
                runOnUiThread(() -> finishHeadlessCheck(request, null, "Не удалось проверить Termux."));
            }
        });
    }

    private void finishHeadlessCheck(int request, HeadlessTermux.Status result, String error) {
        if (request != headlessProbeGeneration || isFinishing() || isDestroyed()) return;
        headlessStatus = result;
        headlessCheckError = error;
        headlessChecking = false;
        headlessStarting = false;
        updateHeadlessView();
    }

    private void updateHeadlessView() {
        if (headlessStatusView == null) return;
        String state = "Ожидание проверки Termux.";
        int color = MUTED;
        if (headlessChecking) {
            state = headlessStarting ? "Подключение к мосту Termux…" : "Проверка Termux…";
        } else if (headlessStatus != null) {
            state = headlessStatus.detail + "\nTermux " + (headlessStatus.installed ? "установлен" : "не найден")
                    + "  ·  RUN_COMMAND " + (headlessStatus.runCommandAvailable ? "доступен" : "недоступен")
                    + (headlessStatus.permission ? " (разрешён)" : " (без разрешения)");
            color = headlessStatus.localStatus == LocalTermuxBridge.Health.Status.READY ? GREEN
                    : headlessStatus.officialAvailable() ? MUTED : GOLD;
        } else if (!headlessCheckError.isEmpty()) {
            state = headlessCheckError;
            color = GOLD;
        }
        headlessStatusView.setText(state);
        headlessStatusView.setTextColor(color);
        headlessRefresh.setEnabled(!headlessChecking);
        headlessConnect.setEnabled(!headlessChecking && secrets.bridgeEnabled());
        headlessPermission.setVisibility(bridge.hasPermission() ? View.GONE : View.VISIBLE);
    }

    private void requestHeadlessConnection() {
        if (headless.autoStartEnabled()) {
            refreshHeadless(true);
            return;
        }
        new AlertDialog.Builder(this).setTitle("Запустить локальный мост?")
                .setMessage("При необходимости Kent попросит Termux запустить ~/.kent-bridge/server.py в фоне.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Подключить", (dialog, which) -> refreshHeadless(true)).show();
    }

    private void toggleHeadlessAutoStart() {
        if (headless.autoStartEnabled()) {
            headless.setAutoStartEnabled(false);
            draw();
            return;
        }
        new AlertDialog.Builder(this).setTitle("Разрешить фоновый запуск моста?")
                .setMessage("Если локальный мост остановлен, Kent сможет запустить установленный ~/.kent-bridge/server.py "
                        + "через RUN_COMMAND, пока Kent открыт. Команды агента по-прежнему требуют подтверждения.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Разрешить", (dialog, which) -> {
                    headless.setAutoStartEnabled(true);
                    draw();
                }).show();
    }

    private void showTermuxSetup() {
        LinearLayout content = vertical();
        content.setPadding(dp(14), dp(4), dp(14), dp(12));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        padded(content, text("Сохраните kent_bridge_server.py из этой сборки в Загрузки. В Termux один раз выполните "
                + "termux-setup-storage и разрешите доступ к выбранному файлу. Остановите старый помощник Ctrl+C.", 13, WHITE, false), 4);
        Button saveHelper = button("Сохранить помощник", false);
        saveHelper.setOnClickListener(v -> {
            try {
                startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, "kent_bridge_server.py"), REQ_TERMUX_HELPER);
            } catch (android.content.ActivityNotFoundException unavailable) {
                toast("Системное окно сохранения документов недоступно.");
            }
        });
        content.addView(saveHelper);
        termuxSetupCommand(content, "Скопировать установку",
                "pkg install python && mkdir -p \"$HOME/.kent-bridge\" && "
                + "install -m 600 \"$HOME/storage/downloads/kent_bridge_server.py\" \"$HOME/.kent-bridge/server.py\"");
        padded(content, text("Для фонового запуска включите внешние команды в Termux, затем выдайте "
                + "RUN_COMMAND в Kent. Если Android не покажет запрос, откройте дополнительные разрешения Kent "
                + "в настройках Android.", 13, WHITE, false), 12);
        termuxSetupCommand(content, "Скопировать настройку RUN_COMMAND",
                "mkdir -p \"$HOME/.termux\" &&\n" +
                        "printf '\\nallow-external-apps=true\\n' >> \"$HOME/.termux/termux.properties\" &&\n" +
                        "termux-reload-settings");
        padded(content, text("Запустите мост вручную один раз, чтобы получить токен. "
                + "Если RUN_COMMAND недоступен, повторяйте эту команду при остановке моста.", 13, WHITE, false), 12);
        termuxSetupCommand(content, "Скопировать ручной запуск", "python \"$HOME/.kent-bridge/server.py\"");
        padded(content, text("При первом запуске мост создаёт токен. Прочитайте его в отдельном сеансе Termux "
                + "и вставьте в поле «Токен локального моста». Kent хранит его зашифрованным. "
                + "Вернитесь в Kent и нажмите «Проверить».", 13, WHITE, false), 12);
        termuxSetupCommand(content, "Скопировать команду чтения токена", "cat \"$HOME/.kent-bridge/token\"");
        new AlertDialog.Builder(this).setTitle("Настройка Termux").setView(scroll)
                .setNegativeButton("Закрыть", null)
                .setPositiveButton("Открыть Termux", (dialog, which) -> openTermux()).show();
    }

    private void termuxSetupCommand(LinearLayout content, String buttonLabel, String command) {
        TextView code = text(command, 12, GREEN, false);
        code.setTypeface(Typeface.MONOSPACE);
        code.setTextIsSelectable(true);
        padded(content, code, 5);
        padded(content, actionButton(buttonLabel, () -> {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            if (clipboard == null) {
                toast("Буфер обмена недоступен.");
                return;
            }
            clipboard.setPrimaryClip(ClipData.newPlainText("Команда Termux", command));
            toast("Команда скопирована.");
        }), 4);
    }

    private void openTermux() {
        Intent launch = getPackageManager().getLaunchIntentForPackage("com.termux");
        if (launch != null) {
            try {
                startActivity(launch);
                return;
            } catch (ActivityNotFoundException | SecurityException ignored) { }
        }
        toast("Не удалось открыть Termux. Проверьте, установлено ли приложение.");
    }

    private void promptTermuxCommand() {
        if (taskRunning()) { toast("Приостановите текущую задачу."); return; }
        LinearLayout inputs = vertical();
        inputs.setPadding(dp(16), dp(4), dp(16), dp(10));
        EditText command = field("Команда Termux", "");
        command.setMinLines(2);
        EditText directory = field("Каталог относительно домашней папки", "");
        directory.setSingleLine(true);
        EditText timeout = field("Секунд ожидания", "45");
        timeout.setInputType(InputType.TYPE_CLASS_NUMBER);
        padded(inputs, command, 3);
        padded(inputs, directory, 6);
        padded(inputs, timeout, 6);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Команда Termux")
                .setView(inputs).setNegativeButton("Отмена", null)
                .setPositiveButton("Проверить", null).create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String entered = command.getText().toString();
            if (entered.trim().isEmpty() || entered.length() > 5000) {
                command.setError("Введите команду до 5000 символов");
                return;
            }
            String workdir = directory.getText().toString().trim();
            int seconds;
            try {
                seconds = Integer.parseInt(timeout.getText().toString().trim());
                if (seconds < 1 || seconds > 120) throw new NumberFormatException();
            } catch (NumberFormatException e) {
                timeout.setError("Укажите от 1 до 120 секунд");
                return;
            }
            dialog.dismiss();
            new AlertDialog.Builder(this).setTitle("Запустить команду в Termux?")
                    .setMessage("Каталог: " + (workdir.isEmpty() ? "домашний" : workdir) +
                            "\nОжидание: " + seconds + " с\n\n" + entered)
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Запустить", (confirm, which) -> executeBridge(entered, false, workdir, seconds))
                    .show();
        }));
        dialog.show();
    }

    private void testBridge(boolean adb) {
        executeBridge("id", adb, "", 30);
    }

    private void executeBridge(String command, boolean adb, String directory, int seconds) {
        if (taskRunning()) { toast("Приостановите текущую задачу."); return; }
        if (!secrets.bridgeEnabled()) { toast("Включите мост Termux."); return; }
        running = true;
        stopRequested.set(false);
        lastBridgeResult = adb ? "Проверяется текущий UID Shizuku…" : "Ожидается результат Termux…";
        if (tab == 2) draw();
        executor.submit(() -> {
            String result;
            try {
                HeadlessTermux.Status route = headless.connect(headless.autoStartEnabled(), stopRequested::get);
                if (stopRequested.get()) {
                    result = "Ожидание отменено до отправки команды.";
                } else if (route.localReady()) {
                    result = localBridge.runResult(command, adb, directory, seconds, stopRequested::get).display();
                } else if (route.officialAvailable()) {
                    result = bridge.runResult(command, adb, directory, seconds, stopRequested::get).display();
                } else {
                    result = route.detail;
                }
            } catch (IOException | RuntimeException e) {
                result = "Ошибка моста. " + (e.getMessage() == null ? "Результат недоступен." : e.getMessage());
            }
            final String output = cleanPrompt(result);
            runOnUiThread(() -> {
                running = false;
                lastBridgeResult = output;
                if (isDestroyed()) return;
                updateChatRunningState();
                if (termuxPaneVisible()) redrawBridgeAfterSetup();
            });
        });
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == 747) {
            if (results.length == 0 || results[0] != android.content.pm.PackageManager.PERMISSION_GRANTED)
                toast("Уведомления отключены. Приостановить задачу можно в KENT.");
            return;
        }
        if (requestCode == 403 && bridge != null) {
            toast(bridge.hasPermission() ? "Разрешение Termux получено" :
                    "Не разрешено. Проверь дополнительные разрешения KENT CODE RED в настройках Android.");
            if (termuxPaneVisible()) redrawBridgeAfterSetup();
        }
    }

    private void drawActions() {
        LinearLayout navigation = new LinearLayout(this);
        navigation.setPadding(dp(10), dp(7), dp(10), 0);
        String[] choices = {"Журнал", "Файлы", "Termux", "Диагностика"};
        for (int i = 0; i < choices.length; i++) {
            int selected = i;
            Button item = button(choices[i], actionPanel == selected);
            item.setSelected(actionPanel == selected);
            item.setMinimumWidth(0);
            item.setMinWidth(0);
            item.setPadding(dp(3), 0, dp(3), 0);
            item.setTextSize(12);
            LinearLayout.LayoutParams span = new LinearLayout.LayoutParams(0, dp(44), 1);
            if (i > 0) span.leftMargin = dp(5);
            navigation.addView(item, span);
            item.setOnClickListener(view -> {
                if (selected == 3) DiagnosticsPanel.show(this, diagnostics, terminal::cancel);
                else {
                    actionPanel = selected;
                    draw();
                }
            });
        }
        mainArea.addView(navigation);
        if (actionPanel == 0) drawActionJournal();
        if (actionPanel == 1) drawFiles();
        if (actionPanel == 2) drawBridge();
    }

    private void drawActionJournal() {
        ScrollView scroll = new ScrollView(this);
        actionScroll = scroll;
        LinearLayout content = vertical();
        content.setPadding(dp(12), dp(9), dp(12), dp(15));
        scroll.addView(content);
        mainArea.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        MissionStore.Mission mission = missionStore.find(actionMissionId);
        if (mission == null) mission = missionStore.selected();
        if (mission == null) {
            padded(content, text("Журнал появится после запуска задачи.", 13, MUTED, false), 8);
            return;
        }

        padded(content, text(taskTitle(mission, 140), 16, WHITE, true), 1);
        padded(content, text(mission.status, 12, missionColor(mission.status), true), 3);
        if (mission.compactedEvents > 0) {
            padded(content, text("Действий в сводке: " + mission.compactedEvents, 12, MUTED, false), 4);
        }
        if (mission.events.isEmpty()) {
            padded(content, text("Записей пока нет", 13, MUTED, false), 8);
        }
        for (int i = mission.events.size() - 1; i >= 0; i--) {
            MissionStore.Event event = mission.events.get(i);
            String heading = event.name;
            if (!event.path.isEmpty()) heading += " · " + event.path;
            Button row = button(heading, false);
            row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            padded(content, row, 7);
            String time = android.text.format.DateFormat.getTimeFormat(this).format(new Date(event.time));
            padded(content, text(time + (event.outcome.isEmpty() ? "" : " · " + event.outcome),
                    12, MUTED, false), 2);
            row.setOnClickListener(view -> openActionEntry(event));
        }
    }

    private void openActionEntry(MissionStore.Event event) {
        ScrollView scroll = new ScrollView(this);
        TextView body = text(event.detail.isEmpty() ? event.outcome : event.detail, 14, WHITE, false);
        body.setPadding(dp(16), dp(12), dp(16), dp(12));
        body.setTextIsSelectable(true);
        scroll.addView(body);
        AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle(event.name)
                .setView(scroll).setPositiveButton("Закрыть", null);
        if (!event.patch.isEmpty()) {
            dialog.setNeutralButton("Изменения", (window, which) -> CodeViewer.showDiff(this, event.path,
                    event.patch, event.reason.isEmpty() ? event.detail : event.reason));
        }
        dialog.show();
    }

    private void showCode(String title, String code) {
        ScrollView vertical = new ScrollView(this);
        android.widget.HorizontalScrollView horizontal = new android.widget.HorizontalScrollView(this);
        TextView body = CodeViewer.sourceText(this, CodeViewer.highlight(title, code));
        horizontal.addView(body);
        vertical.addView(horizontal);
        new AlertDialog.Builder(this).setTitle(title).setView(vertical)
                .setPositiveButton("Закрыть", null).show();
    }

    private static String taskTitle(MissionStore.Mission mission, int limit) {
        int end = mission.goal.indexOf('\n');
        String firstLine = (end < 0 ? mission.goal : mission.goal.substring(0, end)).trim();
        if (firstLine.isEmpty()) return "Задача " + mission.shortId();
        return firstLine.length() > limit ? firstLine.substring(0, limit) + "…" : firstLine;
    }

    private static int missionColor(String status) {
        if (MissionStore.DONE.equals(status) || MissionStore.ANSWERED.equals(status)) return GREEN;
        if (MissionStore.RUNNING.equals(status)) return BLUE;
        if (MissionStore.ERROR.equals(status) || MissionStore.REVIEW.equals(status)) return GOLD;
        return MUTED;
    }

    private static String elapsedTime(long milliseconds) {
        long seconds = Math.max(0, milliseconds / 1000);
        if (seconds < 60) return seconds + " с";
        if (seconds < 3600) return (seconds / 60) + " мин " + (seconds % 60) + " с";
        return (seconds / 3600) + " ч " + ((seconds / 60) % 60) + " мин";
    }

    private void drawMissions() {
        missionScroll = new ScrollView(this);
        missionScroll.setFillViewport(true);
        LinearLayout content = vertical();
        content.setPadding(dp(12), dp(9), dp(12), dp(15));
        missionScroll.addView(content);
        mainArea.addView(missionScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        Button create = button("+ Новая задача", true);
        create.setOnClickListener(view -> createMission());
        padded(content, create, 0);

        MissionStore.Mission mission = missionStore.selected();
        if (mission == null) {
            padded(content, text("Создайте задачу или отправьте сообщение в чате.", 14, MUTED, false), 12);
        } else {
            drawMissionCard(content, mission);
            padded(content, text("История задач", 14, WHITE, true), 14);
            for (MissionStore.Mission item : missionStore.list()) {
                Button choose = button(taskTitle(item, 70) + "\n" + item.status, item.id.equals(mission.id));
                choose.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                padded(content, choose, 5);
                choose.setOnClickListener(view -> {
                    missionStore.select(item.id);
                    missionScroll.scrollTo(0, 0);
                    draw();
                });
            }
        }
        padded(content, actionButton("Память агента", this::showMemory), 12);
        padded(content, actionButton("Отчёт о работе агента", this::showQualityReport), 6);
        padded(content, actionButton("KENT LAB", this::showKentLab), 6);
    }

    private void refreshMissionPresentation() {
        if (tab == 4 || (tab == 2 && actionPanel == 0)) draw();
    }

    private Button actionButton(String title, Runnable action) {
        Button control = button(title, false);
        control.setOnClickListener(view -> action.run());
        return control;
    }

    private void drawMissionCard(LinearLayout content, MissionStore.Mission mission) {
        LinearLayout card = vertical();
        card.setPadding(dp(11), dp(10), dp(11), dp(10));
        card.setBackground(shape(PANEL, 4));
        padded(content, card, 8);
        padded(card, text(mission.status, 12, missionColor(mission.status), true), 0);
        padded(card, text(taskTitle(mission, 160), 16, WHITE, true), 4);
        padded(card, text(mission.developerMode ? mission.phase : mission.stage, 14, WHITE, false), 5);
        if (!mission.developerMode && mission.total > 0) {
            padded(card, text(mission.completed + " из " + mission.total + " этапов по отчёту агента",
                    12, MUTED, false), 4);
            ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            bar.setMax(mission.total);
            bar.setProgress(mission.completed);
            bar.setProgressTintList(android.content.res.ColorStateList.valueOf(BLUE));
            padded(card, bar, 2);
        }
        String model = mission.reportedModel.isEmpty() ? mission.model : mission.reportedModel;
        if (model.isEmpty()) model = "Модель неизвестна";
        padded(card, text(model + " · " + elapsedTime(mission.elapsedMillis), 12, MUTED, false), 4);
        if (!mission.error.isEmpty()) {
            padded(card, text(mission.error, 13, GOLD, false), 5);
        }
        LinearLayout controls = new LinearLayout(this);
        boolean active = MissionStore.RUNNING.equals(mission.status);
        boolean anyActive = taskRunning();
        if (active && runtime.busy()) {
            addControl(controls, "Пауза", true, () -> pauseMission(mission));
        }
        if (mission.canResume() && !anyActive) {
            addControl(controls, MissionStore.WAITING.equals(mission.status) ? "Запустить" : "Продолжить",
                    true, () -> confirmResume(mission));
        }
        if (mission.canResume() || (active && runtime.busy())) {
            addControl(controls, "Отменить", false, () -> confirmCancel(mission));
        }
        addControl(controls, "Журнал", false, () -> {
            actionMissionId = mission.id;
            actionPanel = 0;
            actionScroll = null;
            actionScrollY = 0;
            tab = 2;
            draw();
        });
        padded(card, controls, 7);
        if (mission.canMarkVerified() && !anyActive) {
            padded(card, actionButton("Отметить проверенной", () -> confirmVerified(mission)), 5);
        }

        Button expand = button("Подробнее", false);
        padded(card, expand, 5);
        LinearLayout details = vertical();
        padded(card, details, 3);
        if (expandedMissions.contains(mission.id)) populateMissionDetails(details, mission);
        expand.setText(expandedMissions.contains(mission.id) ? "Свернуть" : "Подробнее");
        expand.setOnClickListener(view -> {
            if (expandedMissions.add(mission.id)) {
                populateMissionDetails(details, mission);
                expand.setText("Свернуть");
            } else {
                expandedMissions.remove(mission.id);
                details.removeAllViews();
                expand.setText("Подробнее");
            }
        });
    }

    private void addControl(LinearLayout row, String label, boolean primary, Runnable action) {
        Button control = button(label, primary);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, dp(44), 1);
        if (row.getChildCount() > 0) size.leftMargin = dp(5);
        control.setMinWidth(0);
        control.setMinimumWidth(0);
        control.setPadding(dp(2), 0, dp(2), 0);
        row.addView(control, size);
        control.setOnClickListener(view -> action.run());
    }

    private void populateMissionDetails(LinearLayout details, MissionStore.Mission mission) {
        missionDetail(details, "Задача", mission.goal);
        padded(details, actionButton("Открыть чат задачи", () ->
                new ChatHistoryPanel(this, journal, workspaceBrowserExecutor, mission.id).open()), 5);
        missionDetail(details, "Подключение", mission.provider);
        if (!mission.lastTool.isEmpty()) missionDetail(details, "Последний инструмент", mission.lastTool);
        if (mission.developerMode) {
            missionDetail(details, "Проект", mission.projectId);
            if (!mission.projectId.isEmpty()) missionDetail(details, "Запись в проект",
                    new ProjectPermissions(this).editsAllowed(mission.projectId)
                            ? "Обычные правки разрешены" : "С подтверждением пользователя");
            missionDetail(details, "План", mission.plan);
            StringBuilder phases = new StringBuilder();
            mission.phaseStatus.forEach((phase, value) -> {
                if (phases.length() != 0) phases.append('\n');
                phases.append(phase).append(" · ").append(value);
            });
            missionDetail(details, "Этапы", phases.toString());
        }
        missionDetail(details, "Контрольная точка", mission.summary);
        missionDetail(details, "Следующий этап", mission.next);
        missionDetail(details, "Результат", mission.result);
        missionDetail(details, "Решения", mission.decisions);
        missionDetail(details, "Структура проекта", mission.structure);
        missionDetail(details, "Учёт запросов", "Ответов API: " + mission.calls +
                " · вызовов инструментов: " + mission.tools);
        List<String> usage = new ArrayList<>();
        addReportedUsage(usage, "Входные токены", mission.inputTokens, mission.inputCalls, mission.calls);
        addReportedUsage(usage, "Выходные токены", mission.outputTokens, mission.outputCalls, mission.calls);
        if (mission.inputCalls == 0 && mission.outputCalls == 0) {
            addReportedUsage(usage, "Всего токенов", mission.tokens, mission.tokenCalls, mission.calls);
        }
        if (mission.lastRequestCost != null) {
            usage.add("Последний запрос " + amount(mission.lastRequestCost));
        }
        if (mission.cost != null) {
            String label = mission.costedCalls == mission.calls ? "Расход задачи " : "Учтённая часть расхода ";
            usage.add(label + amount(mission.cost));
        }
        missionDetail(details, "Данные провайдера", String.join("\n", usage));
        if (!mission.changedFiles.isEmpty()) {
            padded(details, text("Изменённые файлы", 13, WHITE, true), 9);
        }
        for (String path : mission.changedFiles) {
            LinearLayout actions = new LinearLayout(this);
            padded(details, text(path, 12, MUTED, false), 7);
            addControl(actions, "Открыть", false, () -> openMissionFile(mission, path));
            addControl(actions, "Изменения", false, () -> showMissionDiff(mission, path));
            padded(details, actions, 4);
        }
        padded(details, actionButton("Экспорт отчёта", () -> exportMission(mission)), 8);
    }

    private void missionDetail(LinearLayout parent, String label, String body) {
        if (body.isEmpty()) return;
        padded(parent, text(label, 12, MUTED, true), 8);
        TextView value = text(body, 13, WHITE, false);
        value.setTextIsSelectable(true);
        padded(parent, value, 2);
    }

    private void createMission() {
        EditText goal = field("Что нужно сделать", "");
        goal.setMinLines(3);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Новая задача")
                .setView(goal)
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Сохранить", null).create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String prompt = cleanPrompt(goal.getText().toString());
            if (prompt.isEmpty()) { goal.setError("Опишите задачу"); return; }
            try {
                boolean developer = secrets.developerMode();
                newRoutedMission(prompt, "", developer, false);
                dialog.dismiss();
                draw();
            } catch (RuntimeException e) { toast(e.getMessage()); }
        }));
        dialog.show();
    }

    private void confirmResume(MissionStore.Mission chosen) {
        if (chosen.fileAction.isEmpty() || !chosen.needsReview()) {
            showResumeConfirmation(chosen);
            return;
        }
        executor.submit(() -> {
            try {
                String current = chosen.fileProject.isEmpty() ? missionWorkspace(chosen).currentText(chosen.filePath)
                        : projects.currentText(chosen.fileProject, chosen.filePath);
                missionStore.reconcileFile(chosen, current);
            } catch (IOException failure) {
                // Inaccessible files retain their unknown result and require review.
            }
            runOnUiThread(() -> { if (!isDestroyed() && foreground) showResumeConfirmation(chosen); });
        });
    }

    private void showResumeConfirmation(MissionStore.Mission chosen) {
        if (taskRunning()) { toast("Дождитесь остановки текущей задачи."); return; }
        MissionStore.Mission current = missionStore.find(chosen.id);
        if (current == null || !current.canResume()) { draw(); return; }
        boolean review = current.needsReview();
        String provider = current.provider;
        String model = current.model;
        String message = "Запрос отправится провайдеру " + provider + " · " + model + ".";
        if (!current.workMode.isEmpty()) message += "\nПрава задачи: " + WorkPolicy.label(current.workMode);
        if (current.attempts > 0) {
            message += "\nБудут использованы исходная задача, контрольная точка и недавние события этой миссии.";
        }
        if (review) {
            message += "\n\nСверьте журнал и изменённые файлы. Подтвердите, что проверили состояние предыдущих действий.";
        }
        new AlertDialog.Builder(this)
                .setTitle(current.attempts == 0 ? "Запустить задачу?" : "Продолжить задачу?")
                .setMessage(message)
                .setNegativeButton("Отмена", null)
                .setPositiveButton(review ? "Проверено, продолжить" : "Запустить", (d, w) -> {
                    if (taskRunning()) return;
                    try {
                        ModelRouting.requireSameAccount(current, secrets.profile(provider), secrets);
                        String key = profileKey(provider);
                        missionWorkspace(current);
                        MissionStore.Mission active = missionStore.resume(current.id, provider, model, review);
                        String prompt = current.attempts == 0 || current.developerMode ? active.goal : current.resumePrompt();
                        addMessage(current.attempts == 0 ? "ТЫ" : "ТЫ · ПРОДОЛЖЕНИЕ",
                                current.attempts == 0 ? active.goal : "Продолжить задачу " + active.shortId());
                        tab = 0;
                        draw();
                        // Require a fresh review of writes after an interrupted or reviewed session.
                        launchMission(active, prompt, key);
                    } catch (Exception e) {
                        toast("Не удалось запустить задачу. " + e.getMessage());
                    }
                }).show();
    }

    private void pauseMission(MissionStore.Mission chosen) {
        MissionStore.Mission active = missionStore.active();
        if (!runtime.busy() || active == null || !chosen.id.equals(active.id)) {
            toast("Задача уже останавливается.");
            return;
        }
        requestStop(MissionStore.PAUSED);
        toast("Остановка запрошена. Состояние сохранится после завершения текущей операции.");
    }

    private void confirmCancel(MissionStore.Mission chosen) {
        new AlertDialog.Builder(this)
                .setTitle("Отменить задачу " + chosen.shortId() + "?")
                .setMessage("Уже выполненные правки и журнал останутся в рабочей области.")
                .setNegativeButton("Назад", null)
                .setPositiveButton("Отменить задачу", (d, w) -> {
                    try {
                        MissionStore.Mission active = missionStore.active();
                        if (active != null && active.id.equals(chosen.id)) {
                            if (runtime.busy()) requestStop(MissionStore.CANCELLED);
                            else toast("Дождитесь завершения остановки.");
                        } else {
                            missionStore.cancel(chosen.id);
                            draw();
                        }
                    } catch (RuntimeException e) { toast(e.getMessage()); }
                }).show();
    }

    private void confirmVerified(MissionStore.Mission chosen) {
        new AlertDialog.Builder(this)
                .setTitle("Результат проверен?")
                .setMessage("Подтвердите после просмотра результата и выполненных правок.")
                .setNegativeButton("Назад", null)
                .setPositiveButton("Подтвердить", (d, w) -> {
                    try {
                        missionStore.markVerified(chosen.id);
                        draw();
                    } catch (RuntimeException e) { toast(e.getMessage()); }
                }).show();
    }

    private SafeWorkspace missionWorkspace(MissionStore.Mission mission) throws IOException {
        return mission.workspaceId.isEmpty() ? workspace : LabWorkspace.open(this, mission.workspaceId);
    }

    private void showMissionDiff(MissionStore.Mission mission, String path) {
        StringBuilder diff = new StringBuilder();
        StringBuilder reasons = new StringBuilder();
        for (MissionStore.Event event : mission.events) {
            if (path.equals(event.path) && !event.patch.isEmpty()) {
                if (diff.length() > 24_000) {
                    diff.append("\nДальнейшие изменения доступны в экспорте задачи.");
                    break;
                }
                if (diff.length() > 0) diff.append('\n');
                diff.append(event.patch);
                if (reasons.length() > 0) reasons.append('\n');
                reasons.append(event.reason.isEmpty() ? event.detail : event.reason);
            }
        }
        CodeViewer.showDiff(this, path, diff.toString(), reasons.toString());
    }

    private void openMissionFile(MissionStore.Mission mission, String path) {
        try { showCode(path, missionWorkspace(mission).readPreview(path)); }
        catch (IOException e) { toast(e.getMessage()); }
    }

    private void exportMission(MissionStore.Mission mission) {
        pendingMissionExportId = mission.id;
        createExport("text/plain", "KENT-task-" + mission.shortId() + ".txt", REQ_MISSION_EXPORT);
    }

    private void saveMissionReport(Uri target) {
        MissionStore.Mission selected = missionStore.find(pendingMissionExportId);
        if (selected == null) { toast("Задача не найдена"); return; }
        executor.submit(() -> {
            String[] known = exportCredentials();
            if (known == null) return;
            try (java.io.OutputStream out = getContentResolver().openOutputStream(target, "w")) {
                if (out == null) throw new IOException("Не удалось открыть документ.");
                out.write(new ExportRedaction(known).text(selected.report()).getBytes(StandardCharsets.UTF_8));
                runOnUiThread(() -> toast("Отчёт задачи сохранён"));
            } catch (IOException e) {
                runOnUiThread(() -> toast("Не удалось сохранить отчёт задачи."));
            }
        });
    }

    private void showMemory() {
        String state = missionStore.loadFailed() ? "\nНе удалось прочитать файл задач. Исходник сохранён в памяти приложения. Доступен экспорт истории чата и настроек." : "";
        new AlertDialog.Builder(this).setTitle("Локальная память")
                .setMessage("Задач: " + missionStore.list().size() + "\nМодель: " + secrets.model() +
                        "\nНа устройстве хранятся чат, задачи, журнал действий и контрольные точки." + state)
                .setNeutralButton("Список задач", (d, w) -> { tab = 4; draw(); })
                .setPositiveButton("Закрыть", null).show();
    }

    private void exportMemory() {
        createExport("application/zip", "KENT-local-memory.zip", REQ_MEMORY_EXPORT);
    }

    private void createExport(String type, String name, int request) {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(type);
        intent.putExtra(Intent.EXTRA_TITLE, name);
        startActivityForResult(intent, request);
    }

    private void saveMemory(Uri target) {
        executor.submit(() -> {
            String[] known = exportCredentials();
            if (known == null) return;
            try (java.io.OutputStream output = getContentResolver().openOutputStream(target, "w")) {
                if (output == null) throw new IOException("Не удалось открыть документ.");
                try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(output)) {
                    zip.putNextEntry(new java.util.zip.ZipEntry("missions.json"));
                    missionStore.exportReadable(zip, known);
                    zip.closeEntry();
                    zip.putNextEntry(new java.util.zip.ZipEntry("chat.jsonl"));
                    journal.export(zip, known);
                    zip.closeEntry();
                    zip.putNextEntry(new java.util.zip.ZipEntry("settings.json"));
                    org.json.JSONObject settings = new org.json.JSONObject()
                            .put("provider", secrets.provider())
                            .put("aiFlexModel", secrets.modelFor("ai_flex"))
                            .put("openRouterModel", secrets.modelFor("openrouter"))
                            .put("autopilot", secrets.autopilotEnabled())
                            .put("bridgeEnabled", secrets.bridgeEnabled());
                    zip.write(new ExportRedaction(known).json(settings).toString().getBytes(StandardCharsets.UTF_8));
                    zip.closeEntry();
                }
                runOnUiThread(() -> toast("Локальная память экспортирована."));
            } catch (Exception e) {
                runOnUiThread(() -> toast("Не удалось экспортировать локальную память."));
            }
        });
    }

    private void confirmClearMemory() {
        if (taskRunning()) { toast("Сначала приостановите выполняющуюся задачу."); return; }
        new AlertDialog.Builder(this).setTitle("Очистить память?")
                .setMessage("История чата, журнал задач и счётчики сессий будут удалены с устройства.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Очистить", (d, w) -> {
                    if (taskRunning()) return;
                    try {
                        missionStore.clear();
                        historyGeneration++;
                        journal.clear();
                        getSharedPreferences("kent_chat_drafts", MODE_PRIVATE).edit().clear().apply();
                        tokenMeter.clear();
                        SecureKeyStore.checked(secrets.ledger.edit().clear());
                        messages.clear();
                        draw();
                        toast("Локальная память очищена.");
                    } catch (Exception e) { toast("Не удалось полностью очистить память."); }
                }).show();
    }

    private void showQualityReport() {
        String report = missionStore.qualityReport();
        new AlertDialog.Builder(this).setTitle("Качество работы агента")
                .setMessage(report)
                .setNegativeButton("Закрыть", null)
                .setPositiveButton("Создать задачу в KENT LAB", (d, w) -> prepareLab(
                        "Проанализируй исходный код KENT CODE по локальному отчёту. Уточни причины, " +
                                "предложи исправления и сценарии проверки.\n\n" + report)).show();
    }

    private void showKentLab() {
        new AlertDialog.Builder(this).setTitle("KENT LAB")
                .setMessage("Создайте отдельную копию исходников из APK. Агент изучит её и предложит правки для проверки.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Создать копию", (d, w) -> prepareLab(
                        "Изучи исходный код KENT CODE. Предложи конкретное улучшение надёжности " +
                                "или производительности, объясни причину и составь план проверки.")).show();
    }

    private void prepareLab(String goal) {
        if (taskRunning()) { toast("Приостановите текущую задачу перед созданием копии."); return; }
        running = true;
        executor.submit(() -> {
            boolean created = false;
            try {
                String id = LabWorkspace.create(getApplicationContext());
                newRoutedMission(SensitiveData.redact(goal), id, false, false);
                created = true;
            } catch (IOException | RuntimeException e) {
                // Show the failure on the UI thread when setup has finished.
            }
            boolean finished = created;
            runOnUiThread(() -> {
                running = false;
                if (isDestroyed()) return;
                if (finished) {
                    tab = 4;
                    draw();
                } else {
                    toast("Не удалось создать копию KENT LAB.");
                    updateChatRunningState();
                }
            });
        });
    }

    private void drawSettings() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout content = vertical();
        content.setPadding(dp(12), dp(9), dp(12), dp(18));
        scroll.addView(content);
        mainArea.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        if (connectionPanel == null) connectionPanel = new ConnectionPanel(this, secrets, this::taskRunning, () -> {
            resetCredits();
            draw();
        });
        ConnectionProfile active = secrets.profile(secrets.provider());
        padded(content, text(active.name, 16, WHITE, true), 0);
        padded(content, text(active.baseUrl + " · " + active.dialect, 13, MUTED, false), 2);
        padded(content, actionButton("Подключения API", connectionPanel::open), 5);
        String modelAction = "pinned".equals(ModelRouting.mode(secrets, active.id))
                ? (secrets.model().isEmpty() ? "Выбрать модель" : "Модели · " + secrets.model()) : "Модели · Автовыбор";
        padded(content, actionButton(modelAction, connectionPanel::activeCatalog), 4);
        CheckBox autopilot = new CheckBox(this);
        autopilot.setText("Автопилот для локальной рабочей папки");
        autopilot.setTextColor(WHITE);
        autopilot.setTextSize(13);
        autopilot.setButtonTintList(android.content.res.ColorStateList.valueOf(BLUE));
        autopilot.setChecked(secrets.autopilotEnabled());
        padded(content, autopilot, 9);
        padded(content, text("В новом запуске автопилот может записывать обычные файлы рабочей папки. " +
                "Удаление, запись после возобновления и изменения KENT LAB требуют подтверждения.",
                12, MUTED, false), 2);

        autopilot.setOnClickListener(v -> {
            if (taskRunning()) {
                autopilot.setChecked(secrets.autopilotEnabled());
                toast("Сначала приостановите текущую задачу.");
            } else secrets.autopilotEnabled(autopilot.isChecked());
        });
        if (active.kind.equals("ai_flex") || active.kind.equals("openrouter"))
            padded(content, actionButton("Баланс на сайте провайдера", this::openCreditSite), 6);
        padded(content, text("Локальные данные", 14, WHITE, true), 16);
        padded(content, actionButton("Память агента", this::showMemory), 5);
        padded(content, actionButton("Экспорт памяти", this::exportMemory), 5);
        padded(content, actionButton("Очистить память задач", this::confirmClearMemory), 5);
        padded(content, actionButton("Посмотреть историю чата", () ->
                new ChatHistoryPanel(this, journal, workspaceBrowserExecutor, null).open()), 5);
        padded(content, actionButton("Экспорт журнала чата", this::exportJournal), 5);
        padded(content, actionButton("Очистить чат", () -> {
            if (taskRunning()) { toast("Сначала приостановите текущую задачу"); return; }
            new AlertDialog.Builder(this).setTitle("Удалить историю чата?")
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Удалить", (dialog, which) -> {
                        if (taskRunning()) { toast("Задача уже выполняется"); return; }
                        try {
                            historyGeneration++;
                            journal.clear();
                            getSharedPreferences("kent_chat_drafts", MODE_PRIVATE).edit().clear().apply();
                            messages.clear();
                            expandedChat.clear();
                            chatAnchor = ChatTimeline.Anchor.latest();
                            chatDraft = "";
                            draftCursor = 0;
                            toast("История чата удалена");
                        } catch (IOException e) { toast("Не удалось очистить журнал"); }
                    }).show();
        }), 5);
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    @Override protected void onDestroy() {
        if (runtime != null) runtime.detach(this);
        dismissRuntimeApproval();
        stopRequested.set(true);
        mainHandler.removeCallbacksAndMessages(null);
        if (githubPanel != null) githubPanel.close();
        if (connectionPanel != null) connectionPanel.close();
        executor.shutdown();
        creditExecutor.shutdownNow();
        workspaceBrowserExecutor.shutdownNow();
        if (headlessProbe != null) headlessProbe.cancel(true);
        termuxUiExecutor.shutdownNow();
        if (workspaceExportDialog != null) workspaceExportDialog.dismiss();
        if (workspaceExport != null) {
            workspaceExport.listen(null);
            if (!isChangingConfigurations()) workspaceExport.close();
        }
        super.onDestroy();
    }
}
