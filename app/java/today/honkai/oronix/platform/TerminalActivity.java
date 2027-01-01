package today.honkai.oronix.platform;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import today.honkai.oronix.display.SystemBarsActivity;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.display.WaylandTaskController;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.widget.UiKit;

/**
 * WebView terminal UI Activity for both shared per-instance terminals and dedicated CLI app
 * terminals ({@code Terminal=true}). All PTY / {@link TermServer} ownership and UI registries live
 * in {@link TerminalSessionManager} so Activity recreation never terminates running CLI processes.
 */
public final class TerminalActivity extends SystemBarsActivity {
    public static final String EXTRA_INSTANCE_ID = "instance_id";
    static final String EXTRA_APP_KEY = "app_key";
    static final String EXTRA_TERM_ID = "term_id";
    private static final String EXTRA_SELECTED_TAB = "selected_tab";
    private static final String STATE_TERM_ID = "dedicated_term_id";

    public static final class DedicatedTerminalInfo {
        public final int termId;
        public final String instanceId;
        public final String appKey;
        public final String title;
        public final int pid;

        public DedicatedTerminalInfo(int termId, String instanceId, String appKey, String title, int pid) {
            this.termId = termId;
            this.instanceId = instanceId != null ? instanceId : "";
            this.appKey = appKey != null ? appKey : "";
            this.title = title != null ? title : "";
            this.pid = pid;
        }
    }

    public static Intent buildDedicatedIntent(Context ctx, String instId, String appKey) {
        int termId = TerminalSessionManager.allocateTermId();
        Intent ti = new Intent(ctx, TerminalActivity.class);
        ti.setData(Uri.parse("oronix-term://app/" + Uri.encode(instId) + "/" + Uri.encode(appKey) + "/" + termId));
        ti.putExtra(EXTRA_INSTANCE_ID, instId);
        ti.putExtra(EXTRA_APP_KEY, appKey);
        ti.putExtra(EXTRA_TERM_ID, termId);
        ti.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
            | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
            | Intent.FLAG_ACTIVITY_NEW_TASK);
        return ti;
    }

    private static boolean isAlive(Activity a) {
        return a != null && !a.isFinishing() && !a.isDestroyed();
    }

    public static List<DedicatedTerminalInfo> listDedicatedTerminals(String instIdFilter) {
        return TerminalSessionManager.listDedicatedTerminals(instIdFilter);
    }

    static int[] dedicatedTerminalPids() {
        return TerminalSessionManager.dedicatedTerminalPids();
    }

    private static boolean moveActivityTaskToFront(Activity fg, Activity target) {
        if (fg == null || !isAlive(target)) return false;
        try {
            ActivityManager am = (ActivityManager) fg.getSystemService(Context.ACTIVITY_SERVICE);
            int tid = target.getTaskId();
            if (am != null && tid > 0) {
                for (ActivityManager.AppTask task : am.getAppTasks()) {
                    ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                    int id = info != null ? info.taskId : -1;
                    if (id == tid) {
                        task.moveToFront();
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static boolean openSharedTerminal(Activity fg, String instId) {
        return showSharedTerminal(fg, instId, TerminalTabsLogic.RESUME_SELECTION);
    }

    public static boolean bringTerminalToFront(Activity fg, String instId, int termId) {
        if (fg == null || fg.isFinishing() || fg.isDestroyed()) return false;
        if (termId > 0) {
            TerminalSessionManager.DedicatedLaunchTarget found =
                TerminalSessionManager.findDedicatedForBringToFront(termId);
            if (found == null) return false;
            if (found.ownerTermId == 0) return showSharedTerminal(fg, found.instanceId, termId);
            int selected = termId == found.ownerTermId ? 0 : termId;
            if (found.aliveActivity instanceof TerminalActivity) {
                TerminalActivity terminal = (TerminalActivity) found.aliveActivity;
                terminal.runOnUiThread(() -> {
                    if (isAlive(terminal)) terminal.selectTab(selected);
                });
            }
            if (found.aliveActivity == fg) return true;
            if (found.aliveActivity != null && moveActivityTaskToFront(fg, found.aliveActivity)) return true;
            try {
                Intent i = new Intent(fg, TerminalActivity.class);
                if (found.intentData != null) i.setData(found.intentData);
                i.putExtra(EXTRA_INSTANCE_ID, found.instanceId);
                i.putExtra(EXTRA_APP_KEY, found.appKey);
                i.putExtra(EXTRA_TERM_ID, found.ownerTermId);
                i.putExtra(EXTRA_SELECTED_TAB, selected);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
                WaylandTaskController.startActivityOnCallerDisplay(fg, i);
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
        return showSharedTerminal(fg, instId, 0);
    }

    private static boolean showSharedTerminal(Activity fg, String instId, int selected) {
        if (!isAlive(fg) || instId == null || instId.isEmpty()) return false;
        Activity shared = TerminalSessionManager.findAliveSharedActivity(instId);
        if (shared != null) {
            if (shared instanceof TerminalActivity && selected != TerminalTabsLogic.RESUME_SELECTION) {
                TerminalActivity terminal = (TerminalActivity) shared;
                terminal.runOnUiThread(() -> { if (isAlive(terminal)) terminal.selectTab(selected); });
            }
            if (shared == fg) return true;
            if (shared.getTaskId() != fg.getTaskId() && moveActivityTaskToFront(fg, shared)) return true;
        }
        try {
            Intent i = new Intent(fg, TerminalActivity.class);
            i.putExtra(EXTRA_INSTANCE_ID, instId);
            i.putExtra(EXTRA_SELECTED_TAB, selected);
            if (shared != null) i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            fg.startActivity(i);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static void closeSharedTerminalUi(String instId) {
        TerminalSessionManager.closeSharedTerminalUi(instId);
    }

    public static boolean closeDedicatedTerminal(int termId) {
        return TerminalSessionManager.closeDedicatedTerminal(termId);
    }

    private final Map<Integer, ShellTab> shellTabs = new LinkedHashMap<>();
    private TerminalTabsLogic tabs;
    private LinearLayout tabRow;
    private TextView addTabButton;
    private android.widget.FrameLayout terminalHost;
    private WebView primaryWebView;
    private String primaryStatus;
    private Instance terminalInstance;
    private WebView webView;
    private TerminalRecordingBar recordingBar;

    private final class ShellTab {
        final int id;
        final WebView view;
        TerminalSessionManager.DedicatedTerminalUi ui;
        volatile boolean closed;
        String status = I18n.t(S.term_connecting);

        ShellTab(int id) {
            this.id = id;
            view = createTerminalWebView();
        }
    }
    private TextView statusView;
    private LinearLayout sigkillBannerHost;
    private TextView ctrlBtn;
    private boolean ctrlSticky;

    private int dedicatedTermId;
    private TerminalSessionManager.DedicatedTerminalUi dedicatedUi;
    private TerminalSessionManager.SharedTerminalUi sharedUi;
    private String instanceId;
    private String appKey;

    @SuppressWarnings("deprecation")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTheme(R.style.Theme_Oronix_Dark);
        Window w = getWindow();
        if (w != null) {
            w.setStatusBarColor(0xFF161B22);
            w.setNavigationBarColor(0xFF161B22);
            if (Build.VERSION.SDK_INT >= 30) {
                w.getDecorView().post(() -> {
                    WindowInsetsController c = w.getInsetsController();
                    if (c != null) {
                        c.setSystemBarsAppearance(0,
                            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                    }
                });
            }
        }

        instanceId = getIntent() != null ? getIntent().getStringExtra(EXTRA_INSTANCE_ID) : null;
        appKey = getIntent() != null ? getIntent().getStringExtra(EXTRA_APP_KEY) : null;
        Instance inst = InstanceStore.find(this, instanceId);
        if (inst == null) {
            Toast.makeText(this, I18n.t(S.common_instance_not_found), Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        terminalInstance = inst;
        AppCatalog.LinuxApp app = (appKey != null && !appKey.isEmpty()) ? AppCatalog.findApp(inst, appKey) : null;
        if (app != null) {
            dedicatedTermId = resolveDedicatedTermId(savedInstanceState);
            WaylandServer.applyOrientation(this, inst.effectiveAppOrientation(app.key), false);
        }
        // A task-list request targets a tab once. Recreation resumes the latest selection.
        int requested = savedInstanceState == null && getIntent() != null
            ? getIntent().getIntExtra(EXTRA_SELECTED_TAB, TerminalTabsLogic.RESUME_SELECTION)
            : TerminalTabsLogic.RESUME_SELECTION;
        tabs = TerminalSessionManager.restoreTabs(inst.id, dedicatedTermId, requested);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0D1117);
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets ins = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime() | WindowInsets.Type.displayCutout());
                v.setPadding(ins.left, ins.top, ins.right, ins.bottom);
                return WindowInsets.CONSUMED;
            });
        } else {
            root.setFitsSystemWindows(true);
        }

        root.addView(buildTabBar(app != null ? app.name : inst.name), new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        sigkillBannerHost = new LinearLayout(this);
        sigkillBannerHost.setOrientation(LinearLayout.VERTICAL);
        sigkillBannerHost.setVisibility(View.GONE);
        root.addView(sigkillBannerHost, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        terminalHost = new android.widget.FrameLayout(this);
        primaryWebView = createTerminalWebView();
        webView = primaryWebView;
        terminalHost.addView(primaryWebView, new android.widget.FrameLayout.LayoutParams(-1, -1));
        root.addView(terminalHost, new LinearLayout.LayoutParams(-1, 0, 1f));

        recordingBar = new TerminalRecordingBar(this, inst.id, () -> webView, buildExtraKeysBar());
        root.addView(recordingBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);

        if (app != null) {
            Bitmap icon = AppCatalog.getCachedIcon(this, inst, app);
            if (icon == null) icon = AppCatalog.makeMonogram(app.name, 128);
            applyTaskDescription(app.name, icon);
            dedicatedUi = createDedicatedUi(dedicatedTermId);
            Uri intentData = getIntent() != null ? getIntent().getData() : null;
            if (!TerminalSessionManager.attachOrStartDedicated(this, dedicatedTermId, inst, app, intentData, dedicatedUi)) {
                dedicatedUi = null;
                finish();
                return;
            }
        } else {
            sharedUi = createSharedUi(inst.id);
            TerminalSessionManager.registerSharedUi(sharedUi);
            LinuxService.ensureTerminal(this, inst.id, url -> {
                if (isFinishing() || isDestroyed()) return;
                if (url == null) {
                    setPrimaryStatus(I18n.t(S.term_start_failed));
                    Toast.makeText(this, I18n.t(S.term_err_open_session), Toast.LENGTH_SHORT).show();
                } else {
                    setPrimaryStatus(inst.id);
                    loadTerminalUrl(url);
                }
            });
        }
        for (int id : tabs.ids()) {
            if (id == 0) continue;
            ShellTab tab = createShellTab(id);
            if (!TerminalSessionManager.reattachShell(inst.id, dedicatedTermId, tab.ui)) removeShellTab(id);
        }
        selectTab(tabs.selectedId());
    }

    private WebView createTerminalWebView() {
        WebView view = new WebView(this);
        view.setBackgroundColor(0xFF0D1117);
        WebSettings ws = view.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(false);
        ws.setAllowFileAccess(false);
        ws.setCacheMode(WebSettings.LOAD_NO_CACHE);
        view.setWebViewClient(new WebViewClient() {
            @Override public void onPageStarted(WebView started, String url, Bitmap favicon) {
                if (recordingBar != null) recordingBar.cancelFor(started);
            }

            @Override public void onPageFinished(WebView finished, String url) {
                if (finished == webView) {
                    finished.requestFocus();
                    finished.evaluateJavascript("window.setCtrlSticky && window.setCtrlSticky(" + ctrlSticky + ")", null);
                }
            }
        });
        return view;
    }

    private void setPrimaryStatus(String status) {
        primaryStatus = status;
        if (tabs.selectedId() == 0) showStatus(status);
    }

    private void showStatus(String status) {
        statusView.setText(status);
        statusView.setTooltipText(status);
    }

    private LinearLayout buildTabBar(String primaryLabel) {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBaselineAligned(false);
        bar.setBackgroundColor(0xFF161B22);

        ImageView back = new ImageView(this);
        back.setImageResource(R.drawable.ic_back);
        back.setImageTintList(ColorStateList.valueOf(0xFFE6EDF3));
        back.setContentDescription(I18n.t(S.common_back));
        back.setPadding(dp(13), dp(13), dp(13), dp(13));
        back.setBackground(UiKit.rippleCircle(this, 0xFF30363D));
        back.setOnClickListener(v -> finish());
        back.setFocusable(false);
        bar.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));

        // The main tab doubles as the title. Only the tabs scroll, not the actions.
        HorizontalScrollView tabScroll = new HorizontalScrollView(this);
        tabScroll.setHorizontalScrollBarEnabled(false);
        tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.addView(createTab(0, primaryLabel));
        tabScroll.addView(tabRow);
        tabScroll.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> revealSelectedTab());
        bar.addView(tabScroll, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        statusView = UiKit.text(this, "", 12f, 0xFF8B949E, UiKit.SANS);
        UiKit.ellipsizeSingle(statusView);
        statusView.setMaxWidth(dp(112));
        statusView.setPadding(dp(8), 0, 0, 0);
        statusView.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(statusView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)));

        addTabButton = UiKit.text(this, "+", 24f, 0xFFE6EDF3, UiKit.SANS);
        addTabButton.setGravity(Gravity.CENTER);
        addTabButton.setContentDescription(I18n.t(S.term_new_tab));
        addTabButton.setBackground(UiKit.rippleCircle(this, 0xFF30363D));
        addTabButton.setOnClickListener(v -> {
            int id = TerminalSessionManager.allocateTermId();
            if (!tabs.add(id)) return;
            ShellTab tab = createShellTab(id);
            if (!TerminalSessionManager.attachOrStartDedicated(this, dedicatedTermId, terminalInstance, null, null, tab.ui)) {
                removeShellTab(id);
            }
            selectTab(tabs.selectedId());
        });
        bar.addView(addTabButton, new LinearLayout.LayoutParams(dp(48), dp(48)));
        return bar;
    }

    private LinearLayout createTab(int id, String label) {
        LinearLayout item = new LinearLayout(this);
        item.setTag(id);
        item.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = UiKit.text(this, label, 14f, 0xFFE6EDF3, UiKit.SANS_MED);
        UiKit.ellipsizeSingle(name);
        name.setTooltipText(label);
        name.setMinWidth(dp(48));
        name.setMaxWidth(dp(180));
        name.setMinHeight(dp(48));
        name.setGravity(Gravity.CENTER);
        name.setPadding(dp(10), 0, dp(10), 0);
        name.setOnClickListener(v -> selectTab(id));
        item.addView(name);
        if (id > 0) {
            TextView close = UiKit.text(this, "×", 20f, 0xFFE6EDF3, UiKit.SANS);
            close.setGravity(Gravity.CENTER);
            close.setContentDescription(I18n.t(S.term_close_tab, label));
            close.setOnClickListener(v -> UiKit.styledConfirmDialog(this, new UiKit.Palette(true),
                I18n.t(S.term_close_tab, label), I18n.t(S.term_close_tab_message),
                I18n.t(S.common_ok), true, () -> TerminalSessionManager.closeDedicatedTerminal(id)));
            item.addView(close, new LinearLayout.LayoutParams(dp(48), dp(48)));
        }
        return item;
    }

    private void revealSelectedTab() {
        View item = tabRow.findViewWithTag(tabs.selectedId());
        if (item != null && item.isLaidOut()) item.requestRectangleOnScreen(
            new android.graphics.Rect(0, 0, item.getWidth(), item.getHeight()), true);
    }

    private void updateTabBar() {
        int count = tabRow.getChildCount();
        for (int i = 0; i < count; i++) {
            View item = tabRow.getChildAt(i);
            boolean selected = item.getTag().equals(tabs.selectedId());
            item.setSelected(selected);
            item.setBackgroundColor(selected && count > 1 ? 0xFF30363D : Color.TRANSPARENT);
        }
        addTabButton.setEnabled(count < TerminalTabsLogic.MAX_TABS);
        addTabButton.setAlpha(addTabButton.isEnabled() ? 1f : 0.35f);
        revealSelectedTab();
    }

    private void selectTab(int id) {
        if (!tabs.select(id)) return;
        TerminalSessionManager.rememberSelection(instanceId, dedicatedTermId, id);
        if (webView != null) webView.evaluateJavascript("window.setCtrlSticky && window.setCtrlSticky(false)", null);
        ctrlSticky = false;
        if (ctrlBtn != null) ctrlBtn.setBackground(UiKit.rippleRound(this, 0xFF21262D, 0xFF30363D, 8f));
        ShellTab tab = shellTabs.get(id);
        WebView next = tab != null ? tab.view : primaryWebView;
        if (webView != next) recordingBar.cancel();
        webView = next;
        primaryWebView.setVisibility(id == 0 ? View.VISIBLE : View.GONE);
        for (ShellTab other : shellTabs.values()) other.view.setVisibility(other.id == id ? View.VISIBLE : View.GONE);
        showStatus(tab != null ? tab.status : (primaryStatus != null ? primaryStatus : I18n.t(S.term_connecting)));
        webView.requestFocus();
        WebView selectedView = webView;
        selectedView.post(() -> {
            if (!isFinishing() && !isDestroyed() && webView == selectedView) {
                selectedView.evaluateJavascript("window.activateTerminal && window.activateTerminal()", null);
            }
        });
        updateTabBar();
    }

    private ShellTab createShellTab(int id) {
        ShellTab tab = new ShellTab(id);
        shellTabs.put(id, tab);
        tabRow.addView(createTab(id, I18n.t(S.term_shell_tab, id)));
        tab.view.setVisibility(View.GONE);
        terminalHost.addView(tab.view, new android.widget.FrameLayout.LayoutParams(-1, -1));
        tab.ui = new TerminalSessionManager.DedicatedTerminalUi() {
            @Override public int termId() { return id; }
            @Override public Activity activity() { return TerminalActivity.this; }
            @Override public boolean isAlive() {
                return TerminalActivity.isAlive(TerminalActivity.this) && !tab.closed;
            }
            private void update(Runnable action) {
                runOnUiThread(() -> { if (isAlive()) action.run(); });
            }
            @Override public void onReady(String instId, String pageUrl) {
                update(() -> {
                    tab.status = instId;
                    loadTerminalUrl(tab.view, pageUrl);
                    if (tabs.selectedId() == id) showStatus(tab.status);
                });
            }
            @Override public void onStartFailed(String status, String toast) {
                update(() -> {
                    tab.status = status != null ? status : I18n.t(S.term_start_failed);
                    if (tabs.selectedId() == id) showStatus(tab.status);
                    if (toast != null) Toast.makeText(TerminalActivity.this, toast, Toast.LENGTH_SHORT).show();
                });
            }
            @Override public void onExited(ReliabilityMonitor.Incident inc) {
                update(() -> {
                    recordingBar.cancelFor(tab.view);
                    tab.status = I18n.t(S.term_exited);
                    if (tabs.selectedId() == id) showStatus(tab.status);
                    if (inc != null && inc.diagnosis.verdict != ReliabilityLogic.Verdict.USER_STOPPED) showSigkillBanner(inc);
                });
            }
            @Override public void closeFromManager() {
                update(() -> {
                    removeShellTab(id);
                    selectTab(tabs.selectedId());
                });
            }
        };
        return tab;
    }

    private void removeShellTab(int id) {
        ShellTab tab = shellTabs.remove(id);
        if (tab == null) return;
        tab.closed = true;
        recordingBar.cancelFor(tab.view);
        tabs.remove(id);
        tabRow.removeView(tabRow.findViewWithTag(id));
        if (webView == tab.view) webView = null;
        destroyTerminalView(tab.view);
    }

    private static void destroyTerminalView(WebView view) {
        if (view == null) return;
        if (view.getParent() instanceof ViewGroup) ((ViewGroup) view.getParent()).removeView(view);
        view.stopLoading();
        view.loadUrl("about:blank");
        view.onPause();
        view.removeAllViews();
        view.destroy();
    }

    private int resolveDedicatedTermId(Bundle savedInstanceState) {
        if (savedInstanceState != null) {
            int saved = savedInstanceState.getInt(STATE_TERM_ID, 0);
            if (saved > 0) return saved;
        }
        Intent intent = getIntent();
        if (intent != null) {
            int extra = intent.getIntExtra(EXTRA_TERM_ID, 0);
            if (extra > 0) return extra;
            Uri data = intent.getData();
            if (data != null) {
                String last = data.getLastPathSegment();
                if (last != null) {
                    try {
                        int parsed = Integer.parseInt(last);
                        if (parsed > 0) return parsed;
                    } catch (NumberFormatException ignored) {}
                }
            }
        }
        return TerminalSessionManager.allocateTermId();
    }

    private TerminalSessionManager.SharedTerminalUi createSharedUi(String instId) {
        return new TerminalSessionManager.SharedTerminalUi() {
            @Override public String instanceId() { return instId; }
            @Override public Activity activity() { return TerminalActivity.this; }
            @Override public boolean isAlive() { return TerminalActivity.isAlive(TerminalActivity.this); }
            @Override public void closeUi() {
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) finish();
                });
            }
            @Override public void onExited(ReliabilityMonitor.Incident inc) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    recordingBar.cancelFor(primaryWebView);
                    if (inc != null) showSigkillBanner(inc);
                });
            }
        };
    }

    private TerminalSessionManager.DedicatedTerminalUi createDedicatedUi(int tid) {
        return new TerminalSessionManager.DedicatedTerminalUi() {
            @Override public int termId() { return tid; }
            @Override public Activity activity() { return TerminalActivity.this; }
            @Override public boolean isAlive() { return TerminalActivity.isAlive(TerminalActivity.this); }
            @Override public void onReady(String instId, String pageUrl) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    setPrimaryStatus(instId);
                    loadTerminalUrl(pageUrl);
                });
            }
            @Override public void onStartFailed(String statusText, String toastText) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (statusText != null) setPrimaryStatus(statusText);
                    if (toastText != null) Toast.makeText(TerminalActivity.this, toastText, Toast.LENGTH_SHORT).show();
                });
            }
            @Override public void onExited(ReliabilityMonitor.Incident inc) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    recordingBar.cancelFor(primaryWebView);
                    setPrimaryStatus(I18n.t(S.term_exited));
                    if (inc != null && inc.diagnosis.verdict != ReliabilityLogic.Verdict.USER_STOPPED) {
                        showSigkillBanner(inc);
                    }
                });
            }
            @Override public void closeFromManager() {
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) finishAndRemoveTask();
                });
            }
        };
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (dedicatedTermId > 0) outState.putInt(STATE_TERM_ID, dedicatedTermId);
    }

    @SuppressWarnings("deprecation")
    private void applyTaskDescription(String label, Bitmap icon) {
        setTitle(label);
        setTaskDescription(new ActivityManager.TaskDescription(label, icon, 0xFF161B22));
    }

    private void loadTerminalUrl(String baseUrl) {
        loadTerminalUrl(primaryWebView, baseUrl);
    }

    private void loadTerminalUrl(WebView target, String baseUrl) {
        if (target == null || baseUrl == null) return;
        String sep = baseUrl.indexOf('?') >= 0 ? "&" : "?";
        target.loadUrl(baseUrl + sep + "closed=" + Uri.encode(I18n.t(S.term_session_closed)));
    }

    private void showSigkillBanner(ReliabilityMonitor.Incident inc) {
        if (sigkillBannerHost == null || inc == null || isFinishing() || isDestroyed()) return;
        sigkillBannerHost.removeAllViews();

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(UiKit.roundRectStroke(this, 0xFF2B1818, 0xFFF87171, 1f, 12f));
        box.setPadding(dp(12), dp(10), dp(12), dp(10));

        TextView msg = UiKit.text(this, ReliabilityUi.terminalBannerText(inc), 13f, 0xFFFEE2E2, UiKit.SANS_MED);
        box.addView(msg);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout guideBtn = UiKit.tonalButton(this, I18n.t(S.rel_btn_fix_guide), 0,
            0xFF4C1D1D, 0xFFFECACA, 0xFF6B2424);
        guideBtn.setMinimumHeight(dp(32));
        guideBtn.setPadding(dp(12), dp(5), dp(12), dp(5));
        guideBtn.setOnClickListener(v -> ReliabilityUi.showSigkillDialog(
            this, new UiKit.Palette(true), inc, () -> sigkillBannerHost.setVisibility(View.GONE)));
        btns.addView(guideBtn);

        LinearLayout dismissBtn = UiKit.tonalButton(this, I18n.t(S.rel_btn_dismiss), 0,
            0xFF21262D, 0xFF9CA3AF, 0xFF30363D);
        dismissBtn.setMinimumHeight(dp(32));
        dismissBtn.setPadding(dp(12), dp(5), dp(12), dp(5));
        dismissBtn.setOnClickListener(v -> {
            ReliabilityMonitor.acknowledgeIncident(inc.id);
            sigkillBannerHost.setVisibility(View.GONE);
        });
        btns.addView(dismissBtn, UiKit.lpWrap(this, 8, 0, 0, 0));

        box.addView(btns, UiKit.lpMatchWrap(this, 8, 0));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(8), dp(6), dp(8), dp(4));
        sigkillBannerHost.addView(box, lp);
        sigkillBannerHost.setVisibility(View.VISIBLE);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (recordingBar != null) recordingBar.permissionResult(requestCode, grantResults);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (recordingBar != null) recordingBar.resume();
        WaylandServer.setForeground(this, true);
    }

    @Override
    protected void onPause() {
        if (recordingBar != null) recordingBar.pause();
        WaylandServer.setForeground(this, false);
        super.onPause();
    }

    @Override
    protected void onStop() {
        if (recordingBar != null) recordingBar.cancel();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (recordingBar != null) recordingBar.destroy();
        if (dedicatedUi != null && dedicatedTermId > 0) {
            if (isFinishing() && !isChangingConfigurations()) {
                TerminalSessionManager.closeDedicatedTerminal(dedicatedTermId);
            } else {
                TerminalSessionManager.detachDedicatedUi(dedicatedUi);
            }
            dedicatedUi = null;
        }
        if (sharedUi != null) {
            TerminalSessionManager.unregisterSharedUi(sharedUi);
            sharedUi = null;
        }
        for (ShellTab tab : shellTabs.values()) {
            tab.closed = true;
            TerminalSessionManager.detachDedicatedUi(tab.ui);
            destroyTerminalView(tab.view);
        }
        shellTabs.clear();
        destroyTerminalView(primaryWebView);
        primaryWebView = null;
        webView = null;
        super.onDestroy();
    }

    private HorizontalScrollView buildExtraKeysBar() {
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.setBackgroundColor(0xFF161B22);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(6), dp(5), dp(6), dp(5));

        String[][] keys = {
            {"ESC", "\\x1b"}, {"TAB", "\\t"}, {"CTRL", "CTRL"},
            {"C-c", "\\x03"}, {"C-d", "\\x04"}, {"C-l", "\\x0c"},
            {"↑", "\\x1b[A"}, {"↓", "\\x1b[B"}, {"←", "\\x1b[D"}, {"→", "\\x1b[C"},
            {"|", "|"}, {"/", "/"}, {"-", "-"}, {"~", "~"}
        };
        for (String[] k : keys) {
            TextView b = UiKit.text(this, k[0], 12.5f, Color.WHITE, UiKit.SANS_MED);
            b.setGravity(Gravity.CENTER);
            b.setBackground(UiKit.rippleRound(this, 0xFF21262D, 0xFF30363D, 8f));
            b.setPadding(dp(12), dp(7), dp(12), dp(7));
            b.setClickable(true);
            b.setFocusable(false);
            if ("CTRL".equals(k[1])) {
                ctrlBtn = b;
                b.setOnClickListener(v -> {
                    ctrlSticky = !ctrlSticky;
                    ctrlBtn.setBackground(UiKit.rippleRound(this, ctrlSticky ? 0xFF2563EB : 0xFF21262D, 0xFF30363D, 8f));
                    webView.evaluateJavascript("window.setCtrlSticky && window.setCtrlSticky(" + ctrlSticky + ")", null);
                });
            } else {
                String seq = k[1];
                b.setOnClickListener(v -> sendKey(seq));
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(dp(5));
            row.addView(b, lp);
        }
        hsv.addView(row);
        return hsv;
    }

    private void sendKey(String jsEscaped) {
        if (ctrlSticky && jsEscaped.length() == 1) {
            char c = Character.toUpperCase(jsEscaped.charAt(0));
            if (c >= '@' && c <= '_') jsEscaped = String.format("\\x%02x", (int) (c - '@'));
            ctrlSticky = false;
            if (ctrlBtn != null) ctrlBtn.setBackground(UiKit.rippleRound(this, 0xFF21262D, 0xFF30363D, 8f));
        }
        if (webView != null) {
            webView.evaluateJavascript("window.sendKey && window.sendKey('" + jsEscaped + "')", null);
        }
    }

    private int dp(float v) { return UiKit.dp(this, v); }
}
