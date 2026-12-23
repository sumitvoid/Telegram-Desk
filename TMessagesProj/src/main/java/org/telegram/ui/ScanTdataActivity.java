package org.telegram.ui;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Process;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import me.zhanghai.android.libarchive.Archive;
import me.zhanghai.android.libarchive.ArchiveEntry;
import me.zhanghai.android.libarchive.ArchiveException;

import org.telegram.PhoneFormat.PhoneFormat;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLoader;
import org.telegram.messenger.R;
import org.telegram.messenger.TdataImporter;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBarMenuSubItem;
import org.telegram.ui.ActionBar.ActionBarPopupWindow;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RadialProgressView;
import org.telegram.ui.Components.RecyclerListView;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class ScanTdataActivity extends BaseFragment {

    public interface OnAccountSelectedListener {
        void onAccountSelected(TdataImporter.TdataCredentials creds, TLRPC.User user);
    }

    private enum AccountStatus {
        UNKNOWN,
        CLEAN,    // green ring
        TEMP,     // yellow ring
        SPAM,     // red ring
        FROZEN    // white ring
    }

    private static class ScannedAccount {
        final String label;
        final TdataImporter.TdataCredentials creds;
        final TLRPC.User user;
        final Bitmap avatar;
        final String countryFlag;
        final String callingCode;
        final AccountStatus status;
        final String searchBlob;

        ScannedAccount(String label, TdataImporter.TdataCredentials creds, TLRPC.User user,
                       Bitmap avatar, String countryFlag, String callingCode, AccountStatus status) {
            this.label = label;
            this.creds = creds;
            this.user = user;
            this.avatar = avatar;
            this.countryFlag = countryFlag;
            this.callingCode = callingCode;
            this.status = status;

            String name = UserObject.getUserName(user);
            String uname = UserObject.getPublicUsername(user);
            String phone = user.phone != null ? user.phone : "";
            this.searchBlob = (
                    (name != null ? name : "") + " " +
                    (uname != null ? "@" + uname : "") + " " +
                    phone + " +" + phone + " " +
                    creds.userId
            ).toLowerCase(Locale.US);
        }
    }

    private static class DecryptedCandidate {
        final String label;
        final TdataImporter.TdataCredentials creds;

        DecryptedCandidate(String label, TdataImporter.TdataCredentials creds) {
            this.label = label;
            this.creds = creds;
        }
    }

    private static class CountryInfo {
        final String code;
        final String iso;
        final String flag;

        CountryInfo(String code, String iso, String flag) {
            this.code = code;
            this.iso = iso;
            this.flag = flag;
        }
    }

    private static final long MAX_ENTRY_BYTES = 2L * 1024L * 1024L;

    private final Uri archiveUri;
    private final String archiveName;
    private final OnAccountSelectedListener listener;

    private final ArrayList<ScannedAccount> allAccounts = new ArrayList<>();
    private final ArrayList<ScannedAccount> filteredAccounts = new ArrayList<>();
    private final Set<Long> selectedUserIds = new LinkedHashSet<>();
    private final ArrayList<CountryInfo> countries = new ArrayList<>();

    private LinearLayout headerContainer;
    private ImageView backButton;
    private TextView titleView;
    private ImageView settingsButton;
    private TextView statsLineView;
    private TextView progressLineView;
    private EditText searchField;
    private ImageView searchClearButton;
    private RecyclerListView listView;
    private AccountsAdapter adapter;
    private TextView emptyView;
    private FrameLayout loaderFab;
    private RadialProgressView loaderSpinner;
    private ActionBarPopupWindow settingsPopup;

    private String currentQuery = "";
    private volatile boolean cancelled;
    private volatile boolean loggedIn;
    private volatile boolean scanning;
    private volatile boolean cleaning;
    private int totalFound;
    private int totalChecked;
    private int totalActive;
    private int totalInactive;
    private String displayArchiveName = "archive";
    private File tempArchiveFile;
    private ExecutorService workerExecutor;

    public ScanTdataActivity(int targetAccountSlot, Uri archiveUri, String archiveName, OnAccountSelectedListener listener) {
        super();
        this.currentAccount = targetAccountSlot;
        this.archiveUri = archiveUri;
        this.archiveName = archiveName;
        this.listener = listener;
    }

    @Override
    public View createView(Context context) {
        loadCountries(context);
        displayArchiveName = queryDisplayName(context, archiveUri);

        // Seamless home-style header: hide the default separate ActionBar completely
        actionBar.setAddToContainer(false);
        actionBar.setVisibility(View.GONE);

        FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        fragmentView = root;

        LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        root.addView(content, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        // Unified Top Header (Home-style)
        headerContainer = new LinearLayout(context) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int topPad = (AndroidUtilities.isTablet() ? 0 : AndroidUtilities.statusBarHeight) + AndroidUtilities.dp(10);
                if (getPaddingTop() != topPad) {
                    setPadding(0, topPad, 0, AndroidUtilities.dp(8));
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            }
        };
        headerContainer.setOrientation(LinearLayout.VERTICAL);
        headerContainer.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));

        LinearLayout topRow = new LinearLayout(context);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        topRow.setPadding(AndroidUtilities.dp(6), 0, AndroidUtilities.dp(8), AndroidUtilities.dp(2));

        backButton = new ImageView(context);
        backButton.setImageResource(R.drawable.ic_ab_back);
        backButton.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText), PorterDuff.Mode.SRC_IN));
        backButton.setScaleType(ImageView.ScaleType.CENTER);
        backButton.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector), 1));
        backButton.setOnClickListener(v -> {
            if (!selectedUserIds.isEmpty()) {
                clearSelection();
            } else {
                finishFragment();
            }
        });
        topRow.addView(backButton, LayoutHelper.createLinear(40, 40, Gravity.CENTER_VERTICAL, 0, 0, 4, 0));

        titleView = new TextView(context);
        titleView.setText("TData Scanner");
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 21);
        titleView.setTypeface(AndroidUtilities.getTypeface("fonts/rmedium.ttf"));
        titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        topRow.addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL));

        settingsButton = new ImageView(context);
        settingsButton.setImageResource(R.drawable.msg_settings);
        settingsButton.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText), PorterDuff.Mode.SRC_IN));
        settingsButton.setScaleType(ImageView.ScaleType.CENTER);
        settingsButton.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector), 1));
        settingsButton.setContentDescription("Settings");
        settingsButton.setOnClickListener(v -> showSettingsMenu(v));
        topRow.addView(settingsButton, LayoutHelper.createLinear(40, 40, Gravity.CENTER_VERTICAL));

        headerContainer.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        LinearLayout statsCol = new LinearLayout(context);
        statsCol.setOrientation(LinearLayout.VERTICAL);
        statsCol.setPadding(AndroidUtilities.dp(18), AndroidUtilities.dp(2), AndroidUtilities.dp(18), AndroidUtilities.dp(10));

        statsLineView = new TextView(context);
        statsLineView.setText("0 active • 0 inactive");
        statsLineView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        statsLineView.setTypeface(AndroidUtilities.getTypeface("fonts/rmedium.ttf"));
        statsLineView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText));
        statsCol.addView(statsLineView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 1));

        progressLineView = new TextView(context);
        progressLineView.setText("Preparing archive...");
        progressLineView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        progressLineView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        statsCol.addView(progressLineView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        headerContainer.addView(statsCol, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Native-style rounded search bar below stats
        LinearLayout searchWrap = new LinearLayout(context);
        searchWrap.setOrientation(LinearLayout.HORIZONTAL);
        searchWrap.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable searchBg = new GradientDrawable();
        searchBg.setShape(GradientDrawable.RECTANGLE);
        searchBg.setCornerRadius(AndroidUtilities.dp(22));
        searchBg.setColor(Theme.getColor(Theme.key_windowBackgroundGray));
        searchWrap.setBackground(searchBg);
        searchWrap.setPadding(AndroidUtilities.dp(14), 0, AndroidUtilities.dp(8), 0);

        ImageView searchIcon = new ImageView(context);
        searchIcon.setImageResource(R.drawable.msg_search);
        searchIcon.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText), PorterDuff.Mode.SRC_IN));
        searchWrap.addView(searchIcon, LayoutHelper.createLinear(20, 20, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

        searchField = new EditText(context);
        searchField.setHint("Search name, @username, or number");
        searchField.setBackground(null);
        searchField.setSingleLine(true);
        searchField.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        searchField.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        searchField.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText));
        searchField.setPadding(0, AndroidUtilities.dp(9), 0, AndroidUtilities.dp(9));
        searchField.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override
            public void afterTextChanged(Editable s) {
                currentQuery = s != null ? s.toString().trim().toLowerCase(Locale.US) : "";
                searchClearButton.setVisibility(currentQuery.isEmpty() ? View.GONE : View.VISIBLE);
                applyFilter(true);
            }
        });
        searchWrap.addView(searchField, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL));

        searchClearButton = new ImageView(context);
        searchClearButton.setImageResource(R.drawable.msg_clear_input);
        searchClearButton.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText), PorterDuff.Mode.SRC_IN));
        searchClearButton.setScaleType(ImageView.ScaleType.CENTER);
        searchClearButton.setVisibility(View.GONE);
        searchClearButton.setOnClickListener(v -> searchField.setText(""));
        searchWrap.addView(searchClearButton, LayoutHelper.createLinear(32, 32, Gravity.CENTER_VERTICAL));

        headerContainer.addView(searchWrap, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 42, 14, 0, 14, 2));
        content.addView(headerContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        View divider = new View(context);
        divider.setBackgroundColor(Theme.getColor(Theme.key_divider));
        content.addView(divider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1));

        // Account list
        FrameLayout listContainer = new FrameLayout(context);
        content.addView(listContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setHasFixedSize(true);
        listView.setVerticalScrollBarEnabled(true);
        listView.setClipToPadding(false);
        listView.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(6), AndroidUtilities.dp(10), AndroidUtilities.dp(88));
        listView.setItemAnimator(null);
        adapter = new AccountsAdapter(context);
        listView.setAdapter(adapter);

        listView.setOnItemClickListener((view, position) -> {
            if (position < 0 || position >= filteredAccounts.size() || loggedIn || cleaning) {
                return;
            }
            ScannedAccount acc = filteredAccounts.get(position);
            if (!selectedUserIds.isEmpty()) {
                toggleSelection(acc.creds.userId, position);
            } else {
                completeSingleLogin(acc);
            }
        });

        listView.setOnItemLongClickListener((view, position) -> {
            if (position < 0 || position >= filteredAccounts.size() || loggedIn || cleaning) {
                return false;
            }
            ScannedAccount acc = filteredAccounts.get(position);
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            toggleSelection(acc.creds.userId, position);
            return true;
        });

        listContainer.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        emptyView = new TextView(context);
        emptyView.setText("Reading archive...");
        emptyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        emptyView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(24), AndroidUtilities.dp(24), AndroidUtilities.dp(24));
        listContainer.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        // Bottom-right blue circular loader FAB
        loaderFab = new FrameLayout(context);
        GradientDrawable fabBg = new GradientDrawable();
        fabBg.setShape(GradientDrawable.OVAL);
        fabBg.setColor(Theme.getColor(Theme.key_chats_actionBackground));
        loaderFab.setBackground(fabBg);
        loaderFab.setElevation(AndroidUtilities.dp(4));

        loaderSpinner = new RadialProgressView(context);
        loaderSpinner.setSize(AndroidUtilities.dp(26));
        loaderSpinner.setStrokeWidth(2.6f);
        loaderSpinner.setProgressColor(Color.WHITE);
        loaderFab.addView(loaderSpinner, LayoutHelper.createFrame(32, 32, Gravity.CENTER));
        root.addView(loaderFab, LayoutHelper.createFrame(56, 56, Gravity.RIGHT | Gravity.BOTTOM, 0, 0, 16, 16));

        // Dedicated background executor — NEVER blocks Utilities.globalQueue or UI thread!
        workerExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(() -> {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {
                }
                r.run();
            }, "tdata-scanner-bg");
            t.setDaemon(true);
            return t;
        });

        startScan(context.getApplicationContext(), displayArchiveName);
        return fragmentView;
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (!selectedUserIds.isEmpty()) {
            if (invoked) {
                clearSelection();
            }
            return false;
        }
        return super.onBackPressed(invoked);
    }

    private void applyFilter(boolean refreshAll) {
        filteredAccounts.clear();
        if (currentQuery.isEmpty()) {
            filteredAccounts.addAll(allAccounts);
        } else {
            for (ScannedAccount acc : allAccounts) {
                if (acc.searchBlob.contains(currentQuery)) {
                    filteredAccounts.add(acc);
                }
            }
        }
        if (refreshAll && adapter != null) {
            adapter.notifyDataSetChanged();
        }
        if (emptyView != null) {
            if (filteredAccounts.isEmpty()) {
                emptyView.setVisibility(View.VISIBLE);
                if (!currentQuery.isEmpty() && !allAccounts.isEmpty()) {
                    emptyView.setText("No accounts match \"" + currentQuery + "\"");
                }
            } else {
                emptyView.setVisibility(View.GONE);
            }
        }
    }

    private void toggleSelection(long userId, int position) {
        if (selectedUserIds.contains(userId)) {
            selectedUserIds.remove(userId);
        } else {
            selectedUserIds.add(userId);
        }
        adapter.notifyItemChanged(position);
        updateHeaderText();
    }

    private void clearSelection() {
        selectedUserIds.clear();
        adapter.notifyDataSetChanged();
        updateHeaderText();
    }

    private void updateHeaderText() {
        if (titleView != null) {
            int sel = selectedUserIds.size();
            titleView.setText(sel > 0 ? (sel + " selected") : "TData Scanner");
        }
        if (statsLineView != null) {
            statsLineView.setText(totalActive + " active • " + totalInactive + " inactive");
        }
        if (progressLineView != null && totalFound > 0) {
            String verb = scanning ? "scanning" : "scanned";
            progressLineView.setText(totalChecked + " / " + totalFound + " " + verb);
        }
    }

    private ArrayList<ScannedAccount> getSelectedAccounts() {
        ArrayList<ScannedAccount> list = new ArrayList<>();
        for (ScannedAccount acc : allAccounts) {
            if (selectedUserIds.contains(acc.creds.userId)) {
                list.add(acc);
            }
        }
        return list;
    }

    private void showSettingsMenu(View anchor) {
        Context context = getParentActivity();
        if (context == null || anchor == null) {
            return;
        }
        if (settingsPopup != null && settingsPopup.isShowing()) {
            settingsPopup.dismiss();
            settingsPopup = null;
            return;
        }

        ActionBarPopupWindow.ActionBarPopupWindowLayout popupLayout = new ActionBarPopupWindow.ActionBarPopupWindowLayout(context);
        popupLayout.setFitItems(true);
        int textColor = Theme.getColor(Theme.key_actionBarDefaultSubmenuItem);
        int iconColor = Theme.getColor(Theme.key_actionBarDefaultSubmenuItemIcon);
        int selectorColor = Theme.getColor(Theme.key_listSelector);

        ActionBarMenuSubItem clearChatsItem = new ActionBarMenuSubItem(context, true, true);
        clearChatsItem.setTextAndIcon("Clear Chats", R.drawable.msg_delete);
        clearChatsItem.setColors(textColor, iconColor);
        clearChatsItem.setSelectorColor(selectorColor);
        clearChatsItem.setMinimumWidth(AndroidUtilities.dp(196));
        clearChatsItem.setOnClickListener(v -> {
            if (settingsPopup != null) {
                settingsPopup.dismiss();
            }
            ArrayList<ScannedAccount> selected = getSelectedAccounts();
            if (selected.isEmpty()) {
                Toast.makeText(context, "Long-press an account to select it first", Toast.LENGTH_SHORT).show();
                return;
            }
            confirmAndCleanChats(selected);
        });
        popupLayout.addView(clearChatsItem, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));

        settingsPopup = new ActionBarPopupWindow(popupLayout, LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT);
        settingsPopup.setPauseNotifications(true);
        settingsPopup.setDismissAnimationDuration(220);
        settingsPopup.setOutsideTouchable(true);
        settingsPopup.setClippingEnabled(true);
        settingsPopup.setAnimationStyle(R.style.PopupContextAnimation);
        settingsPopup.setFocusable(true);
        popupLayout.measure(
                View.MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(1000), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(1000), View.MeasureSpec.AT_MOST)
        );
        settingsPopup.setInputMethodMode(ActionBarPopupWindow.INPUT_METHOD_NOT_NEEDED);
        settingsPopup.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED);
        settingsPopup.getContentView().setFocusableInTouchMode(true);
        settingsPopup.showAsDropDown(anchor, -(popupLayout.getMeasuredWidth() - anchor.getWidth()) + AndroidUtilities.dp(6), -AndroidUtilities.dp(6));
    }

    private void completeSingleLogin(ScannedAccount acc) {
        cancelled = true;
        loggedIn = true;
        hideLoader();
        if (listener != null) {
            finishFragment(false);
            listener.onAccountSelected(acc.creds, acc.user);
        } else {
            finishFragment();
        }
    }

    private void confirmAndCleanChats(ArrayList<ScannedAccount> targets) {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        int count = targets.size();
        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle("Clear Chats");
        builder.setMessage("Clear all chats and leave all groups/channels for " + count + " selected account" + (count == 1 ? "" : "s") + "?");
        builder.setPositiveButton("Clear", (dialog, which) -> runCleanChats(targets));
        builder.setNegativeButton("Cancel", null);
        showDialog(builder.create());
    }

    private void runCleanChats(ArrayList<ScannedAccount> targets) {
        Context context = getParentActivity();
        if (context == null || workerExecutor == null) {
            return;
        }
        cancelled = true;
        cleaning = true;
        showLoader();

        AlertDialog progressDialog = new AlertDialog(context, AlertDialog.ALERT_TYPE_SPINNER);
        progressDialog.setMessage("Clearing chats (0/" + targets.size() + ")...");
        progressDialog.setCancelable(false);
        showDialog(progressDialog);

        workerExecutor.execute(() -> {
            int totalCleared = 0;
            int totalLeft = 0;
            int totalErrors = 0;

            for (int i = 0; i < targets.size(); i++) {
                ScannedAccount acc = targets.get(i);
                final int idx = i + 1;
                final String label = UserObject.getUserName(acc.user);
                AndroidUtilities.runOnUIThread(() -> {
                    try {
                        progressDialog.setMessage("Clearing " + idx + "/" + targets.size() + ": " + label);
                    } catch (Exception ignored) {
                    }
                });

                int[] stats = cleanSingleAccount(acc.creds);
                totalCleared += stats[0];
                totalLeft += stats[1];
                totalErrors += stats[2];
            }

            final int fc = totalCleared;
            final int fl = totalLeft;
            final int fe = totalErrors;
            final int fn = targets.size();
            AndroidUtilities.runOnUIThread(() -> {
                cleaning = false;
                hideLoader();
                try {
                    progressDialog.dismiss();
                } catch (Exception ignored) {
                }
                if (getParentActivity() == null) {
                    return;
                }
                String msg = "Cleared " + fc + " chat(s), left " + fl + " group/channel(s) across " + fn + " account(s).";
                if (fe > 0) {
                    msg += "\n(" + fe + " skipped due to errors or flood wait)";
                }
                AlertDialog.Builder res = new AlertDialog.Builder(getParentActivity());
                res.setTitle("Clear Chats Complete");
                res.setMessage(msg);
                res.setPositiveButton("OK", null);
                showDialog(res.create());
            });
        });
    }

    private int[] cleanSingleAccount(TdataImporter.TdataCredentials creds) {
        int cleared = 0;
        int leftGroups = 0;
        int errors = 0;

        if (UserConfig.getInstance(currentAccount).isClientActivated()) {
            return new int[]{0, 0, 1};
        }
        ConnectionsManager cm = ConnectionsManager.getInstance(currentAccount);
        cm.native_setAuthKey(currentAccount, creds.dcId, creds.authKey, creds.authKeyId, creds.userId);

        int offsetDate = 0;
        int offsetId = 0;
        TLRPC.InputPeer offsetPeer = new TLRPC.TL_inputPeerEmpty();
        Set<Long> seenPeers = new LinkedHashSet<>();

        for (int page = 0; page < 20; page++) {
            TLRPC.TL_messages_getDialogs req = new TLRPC.TL_messages_getDialogs();
            req.offset_date = offsetDate;
            req.offset_id = offsetId;
            req.offset_peer = offsetPeer;
            req.limit = 100;
            req.hash = 0;

            TLObject resp = sendSync(cm, req, 10).obj;
            if (!(resp instanceof TLRPC.messages_Dialogs)) {
                if (page == 0) errors++;
                break;
            }
            TLRPC.messages_Dialogs dlgResp = (TLRPC.messages_Dialogs) resp;
            if (dlgResp.dialogs == null || dlgResp.dialogs.isEmpty()) {
                break;
            }

            Map<Long, TLRPC.User> usersMap = new HashMap<>();
            if (dlgResp.users != null) {
                for (TLRPC.User u : dlgResp.users) usersMap.put(u.id, u);
            }
            Map<Long, TLRPC.Chat> chatsMap = new HashMap<>();
            if (dlgResp.chats != null) {
                for (TLRPC.Chat c : dlgResp.chats) chatsMap.put(c.id, c);
            }
            Map<Integer, TLRPC.Message> msgsMap = new HashMap<>();
            if (dlgResp.messages != null) {
                for (TLRPC.Message m : dlgResp.messages) msgsMap.put(m.id, m);
            }

            TLRPC.InputPeer lastPeer = null;
            int lastMsgId = 0;
            int lastMsgDate = 0;

            for (TLRPC.Dialog dialog : dlgResp.dialogs) {
                if (dialog == null || dialog.peer == null) continue;
                TLRPC.Peer p = dialog.peer;
                if (p.channel_id != 0) {
                    TLRPC.Chat chat = chatsMap.get(p.channel_id);
                    if (chat == null) continue;
                    TLRPC.TL_inputPeerChannel ip = new TLRPC.TL_inputPeerChannel();
                    ip.channel_id = chat.id;
                    ip.access_hash = chat.access_hash;
                    lastPeer = ip;
                    lastMsgId = dialog.top_message;
                    TLRPC.Message m = msgsMap.get(dialog.top_message);
                    if (m != null) lastMsgDate = m.date;
                    if (!seenPeers.add(-1000000000000L - chat.id)) continue;

                    TLRPC.TL_channels_leaveChannel leave = new TLRPC.TL_channels_leaveChannel();
                    TLRPC.TL_inputChannel ic = new TLRPC.TL_inputChannel();
                    ic.channel_id = chat.id;
                    ic.access_hash = chat.access_hash;
                    leave.channel = ic;
                    if (sendSync(cm, leave, 6).obj != null) leftGroups++; else errors++;
                } else if (p.chat_id != 0) {
                    TLRPC.TL_inputPeerChat ip = new TLRPC.TL_inputPeerChat();
                    ip.chat_id = p.chat_id;
                    lastPeer = ip;
                    lastMsgId = dialog.top_message;
                    TLRPC.Message m = msgsMap.get(dialog.top_message);
                    if (m != null) lastMsgDate = m.date;
                    if (!seenPeers.add(-p.chat_id)) continue;

                    TLRPC.TL_messages_deleteChatUser leave = new TLRPC.TL_messages_deleteChatUser();
                    leave.chat_id = p.chat_id;
                    leave.user_id = new TLRPC.TL_inputUserSelf();
                    sendSync(cm, leave, 6);

                    TLRPC.TL_messages_deleteHistory del = new TLRPC.TL_messages_deleteHistory();
                    del.peer = ip;
                    del.max_id = 0;
                    del.just_clear = false;
                    del.revoke = true;
                    sendSync(cm, del, 6);
                    leftGroups++;
                } else if (p.user_id != 0) {
                    TLRPC.User user = usersMap.get(p.user_id);
                    if (user == null) continue;
                    TLRPC.TL_inputPeerUser ip = new TLRPC.TL_inputPeerUser();
                    ip.user_id = user.id;
                    ip.access_hash = user.access_hash;
                    lastPeer = ip;
                    lastMsgId = dialog.top_message;
                    TLRPC.Message m = msgsMap.get(dialog.top_message);
                    if (m != null) lastMsgDate = m.date;
                    if (!seenPeers.add(user.id)) continue;

                    TLRPC.TL_messages_deleteHistory del = new TLRPC.TL_messages_deleteHistory();
                    del.peer = ip;
                    del.max_id = 0;
                    del.just_clear = false;
                    del.revoke = true;
                    if (sendSync(cm, del, 6).obj != null) cleared++; else errors++;
                }
            }

            if (dlgResp.dialogs.size() < 100 || lastPeer == null) break;
            offsetPeer = lastPeer;
            offsetId = lastMsgId;
            offsetDate = lastMsgDate;
        }
        return new int[]{cleared, leftGroups, errors};
    }

    private static class SyncResult {
        final TLObject obj;
        final TLRPC.TL_error err;

        SyncResult(TLObject obj, TLRPC.TL_error err) {
            this.obj = obj;
            this.err = err;
        }
    }

    private SyncResult sendSync(ConnectionsManager cm, TLObject req, int timeoutSec) {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<TLObject> out = new AtomicReference<>();
        AtomicReference<TLRPC.TL_error> errOut = new AtomicReference<>();
        int reqId = cm.sendRequest(req, (response, error) -> {
            if (error == null && response != null) {
                out.set(response);
            } else if (error != null) {
                errOut.set(error);
            }
            latch.countDown();
        }, ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagWithoutLogin);
        try {
            if (!latch.await(timeoutSec, TimeUnit.SECONDS)) {
                cm.cancelRequest(reqId, true);
            }
        } catch (InterruptedException ignored) {
            cm.cancelRequest(reqId, true);
        }
        return new SyncResult(out.get(), errOut.get());
    }

    private String queryDisplayName(Context context, Uri uri) {
        if (archiveName != null && !archiveName.isEmpty()) {
            return archiveName;
        }
        try (Cursor c = context.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.isEmpty()) return n;
            }
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        return last != null ? last : "archive";
    }

    private void showLoader() {
        if (loaderFab == null) return;
        loaderFab.animate().cancel();
        loaderFab.setVisibility(View.VISIBLE);
        loaderFab.setAlpha(1f);
        loaderFab.setScaleX(1f);
        loaderFab.setScaleY(1f);
    }

    private void hideLoader() {
        if (loaderFab == null) return;
        loaderFab.animate()
                .alpha(0f)
                .scaleX(0.4f)
                .scaleY(0.4f)
                .setDuration(220)
                .withEndAction(() -> {
                    if (loaderFab != null) {
                        loaderFab.setVisibility(View.GONE);
                    }
                })
                .start();
    }

    private void showEmptyError(String message) {
        AndroidUtilities.runOnUIThread(() -> {
            scanning = false;
            hideLoader();
            if (progressLineView != null) {
                progressLineView.setText(message);
            }
            if (emptyView != null && allAccounts.isEmpty()) {
                emptyView.setVisibility(View.VISIBLE);
                emptyView.setText(message);
            }
        });
    }

    private void startScan(Context appContext, String displayArchive) {
        if (workerExecutor == null) return;
        scanning = true;
        workerExecutor.execute(() -> {
            try {
                File tmp = copyUriToCache(appContext, archiveUri);
                tempArchiveFile = tmp;
                if (cancelled) return;

                Map<String, Map<String, byte[]>> candidatesMap = extractWithLibArchive(tmp);
                deleteTempArchive();
                if (cancelled) return;

                if (candidatesMap.isEmpty()) {
                    showEmptyError("No tdata folders found in " + displayArchive);
                    return;
                }

                // Fast in-memory decryption upfront
                ArrayList<DecryptedCandidate> decrypted = new ArrayList<>();
                int preFailed = 0;
                for (Map.Entry<String, Map<String, byte[]>> entry : candidatesMap.entrySet()) {
                    if (cancelled) return;
                    try {
                        TdataImporter.TdataCredentials creds = TdataImporter.readFromMap(entry.getValue(), "");
                        decrypted.add(new DecryptedCandidate(entry.getKey(), creds));
                    } catch (Exception e) {
                        preFailed++;
                    }
                }

                final int total = candidatesMap.size();
                int active = 0;
                int inactive = preFailed;
                int checked = preFailed;
                totalFound = total;

                final int initInactive = inactive;
                final int initChecked = checked;
                AndroidUtilities.runOnUIThread(() -> {
                    totalInactive = initInactive;
                    totalChecked = initChecked;
                    updateHeaderText();
                });

                ConnectionsManager cm = ConnectionsManager.getInstance(currentAccount);

                for (DecryptedCandidate dc : decrypted) {
                    if (cancelled) break;

                    ScannedAccount item = verifySingleAccount(cm, dc);
                    checked++;

                    final int curChecked = checked;
                    if (item == null) {
                        inactive++;
                        final int curInactive = inactive;
                        AndroidUtilities.runOnUIThread(() -> {
                            if (cancelled) return;
                            totalChecked = curChecked;
                            totalInactive = curInactive;
                            updateHeaderText();
                        });
                    } else {
                        active++;
                        final int curActive = active;
                        final int curInactive = inactive;
                        AndroidUtilities.runOnUIThread(() -> {
                            if (cancelled) return;
                            totalChecked = curChecked;
                            totalActive = curActive;
                            totalInactive = curInactive;
                            updateHeaderText();
                            allAccounts.add(item);
                            if (currentQuery.isEmpty() || item.searchBlob.contains(currentQuery)) {
                                if (emptyView != null) {
                                    emptyView.setVisibility(View.GONE);
                                }
                                int pos = filteredAccounts.size();
                                filteredAccounts.add(item);
                                adapter.notifyItemInserted(pos);
                            }
                        });
                    }
                }

                scanning = false;
                final int finalActive = active;
                final int finalInactive = inactive;
                final int finalChecked = checked;
                AndroidUtilities.runOnUIThread(() -> {
                    if (!cleaning) hideLoader();
                    if (cancelled) return;
                    totalActive = finalActive;
                    totalInactive = finalInactive;
                    totalChecked = finalChecked;
                    updateHeaderText();
                    if (finalActive == 0 && emptyView != null) {
                        emptyView.setVisibility(View.VISIBLE);
                        emptyView.setText("No active Telegram accounts found.");
                    }
                });
            } catch (Exception e) {
                FileLog.e(e);
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                showEmptyError("Scan error: " + msg);
            } finally {
                deleteTempArchive();
            }
        });
    }

    private static boolean isPermanentAuthError(TLRPC.TL_error err) {
        if (err == null || err.text == null) return false;
        String t = err.text.toUpperCase(Locale.US);
        return t.contains("AUTH_KEY_UNREGISTERED")
                || t.contains("AUTH_KEY_DUPLICATED")
                || t.contains("SESSION_REVOKED")
                || t.contains("SESSION_EXPIRED")
                || t.contains("USER_DEACTIVATED");
    }

    private ScannedAccount verifySingleAccount(ConnectionsManager cm, DecryptedCandidate dc) {
        // Safety guard: never overwrite an already logged-in account slot during scanning
        if (UserConfig.getInstance(currentAccount).isClientActivated()) {
            return null;
        }

        SyncResult res = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (cancelled) return null;
            cm.native_setAuthKey(currentAccount, dc.creds.dcId, dc.creds.authKey, dc.creds.authKeyId, dc.creds.userId);
            cm.setAppPaused(false, false);
            cm.checkConnection();

            TLRPC.TL_users_getUsers req = new TLRPC.TL_users_getUsers();
            req.id.add(new TLRPC.TL_inputUserSelf());
            res = sendSync(cm, req, 12);

            if (res.obj instanceof org.telegram.tgnet.Vector) {
                break;
            }
            if (isPermanentAuthError(res.err)) {
                return null;
            }
            if (isFrozenError(res.err)) {
                return null;
            }
            // Transient timeout/DC-switch drop: brief pause then retry once
            try {
                Thread.sleep(350);
            } catch (InterruptedException ignored) {
                return null;
            }
        }
        if (cancelled || res == null || !(res.obj instanceof org.telegram.tgnet.Vector)) {
            return null;
        }
        org.telegram.tgnet.Vector<?> vec = (org.telegram.tgnet.Vector<?>) res.obj;
        if (vec.objects.isEmpty() || !(vec.objects.get(0) instanceof TLRPC.User)) {
            return null;
        }
        TLRPC.User user = (TLRPC.User) vec.objects.get(0);
        if (user.deleted) {
            return null;
        }

        Bitmap avatar = fetchAccountAvatar(cm, dc.creds, user);
        AccountStatus status = cancelled ? AccountStatus.UNKNOWN : checkAccountStatus(cm, user);

        CountryInfo country = resolveCountry(user.phone);
        String flag = country != null ? country.flag : "";
        String code = country != null ? "+" + country.code : "";
        return new ScannedAccount(dc.label, dc.creds, user, avatar, flag, code, status);
    }

    private AccountStatus checkAccountStatus(ConnectionsManager cm, TLRPC.User user) {
        TLRPC.TL_contacts_resolveUsername resolve = new TLRPC.TL_contacts_resolveUsername();
        resolve.username = "SpamBot";
        SyncResult rRes = sendSync(cm, resolve, 5);
        if (isFrozenError(rRes.err)) return AccountStatus.FROZEN;
        if (!(rRes.obj instanceof TLRPC.TL_contacts_resolvedPeer)) {
            return user.restricted ? AccountStatus.SPAM : AccountStatus.UNKNOWN;
        }
        TLRPC.TL_contacts_resolvedPeer resolved = (TLRPC.TL_contacts_resolvedPeer) rRes.obj;
        if (resolved.users == null || resolved.users.isEmpty()) {
            return AccountStatus.UNKNOWN;
        }
        TLRPC.User spamBot = resolved.users.get(0);
        TLRPC.TL_inputPeerUser botPeer = new TLRPC.TL_inputPeerUser();
        botPeer.user_id = spamBot.id;
        botPeer.access_hash = spamBot.access_hash;

        // Snapshot latest incoming message ID before sending /start so we only read the fresh reply
        int prevTopInMsgId = 0;
        TLRPC.TL_messages_getHistory preHist = new TLRPC.TL_messages_getHistory();
        preHist.peer = botPeer;
        preHist.limit = 1;
        SyncResult preRes = sendSync(cm, preHist, 3);
        if (isFrozenError(preRes.err)) return AccountStatus.FROZEN;
        if (preRes.obj instanceof TLRPC.messages_Messages) {
            TLRPC.messages_Messages mm = (TLRPC.messages_Messages) preRes.obj;
            if (mm.messages != null) {
                for (TLRPC.Message m : mm.messages) {
                    if (m != null && m.id > prevTopInMsgId) {
                        prevTopInMsgId = m.id;
                    }
                }
            }
        }

        // Send "/start" to @SpamBot
        TLRPC.TL_messages_sendMessage send = new TLRPC.TL_messages_sendMessage();
        send.peer = botPeer;
        send.message = "/start";
        send.random_id = Utilities.random.nextLong();
        SyncResult sRes = sendSync(cm, send, 5);
        if (isFrozenError(sRes.err)) return AccountStatus.FROZEN;
        if (sRes.err != null && sRes.err.text != null && sRes.err.text.toUpperCase(Locale.US).contains("PEER_FLOOD")) {
            return AccountStatus.SPAM;
        }

        // Poll for fresh @SpamBot reply (3 tries: 650ms, 850ms, 1100ms)
        int[] delays = new int[]{650, 850, 1100};
        String fallbackReply = null;
        for (int delay : delays) {
            if (cancelled) return AccountStatus.UNKNOWN;
            try {
                Thread.sleep(delay);
            } catch (InterruptedException ignored) {
                return AccountStatus.UNKNOWN;
            }
            TLRPC.TL_messages_getHistory hist = new TLRPC.TL_messages_getHistory();
            hist.peer = botPeer;
            hist.limit = 3;
            SyncResult hRes = sendSync(cm, hist, 4);
            if (isFrozenError(hRes.err)) return AccountStatus.FROZEN;
            if (hRes.obj instanceof TLRPC.messages_Messages) {
                TLRPC.messages_Messages mm = (TLRPC.messages_Messages) hRes.obj;
                if (mm.messages != null) {
                    for (TLRPC.Message msg : mm.messages) {
                        if (msg != null && !msg.out && msg.message != null && !msg.message.isEmpty()) {
                            if (msg.id > prevTopInMsgId) {
                                return classifySpambotReply(msg.message);
                            }
                            if (fallbackReply == null) {
                                fallbackReply = msg.message;
                            }
                        }
                    }
                }
            }
        }
        if (fallbackReply != null) {
            return classifySpambotReply(fallbackReply);
        }
        return user.restricted ? AccountStatus.SPAM : AccountStatus.UNKNOWN;
    }

    private static boolean isFrozenError(TLRPC.TL_error err) {
        return err != null && err.text != null && err.text.toUpperCase(Locale.US).contains("FROZEN");
    }

    private static AccountStatus classifySpambotReply(String text) {
        String low = text.toLowerCase(Locale.US);
        if (low.contains("frozen")) return AccountStatus.FROZEN;
        if (low.contains("no limits are currently applied") || low.contains("free as a bird")) return AccountStatus.CLEAN;
        if (low.contains("limited until") || low.contains("automatically removed") || low.contains("temporary") || low.contains("until ")) return AccountStatus.TEMP;
        if (low.contains("limit") || low.contains("spam") || low.contains("blocked") || low.contains("restricted") || low.contains("unfortunately") || low.contains("harsh")) return AccountStatus.SPAM;
        return AccountStatus.UNKNOWN;
    }

    private Bitmap fetchAccountAvatar(ConnectionsManager cm, TdataImporter.TdataCredentials creds, TLRPC.User user) {
        if (user == null || user.photo == null) return null;
        Bitmap fallback = null;
        if (user.photo.stripped_thumb != null && user.photo.stripped_thumb.length > 0) {
            try {
                fallback = ImageLoader.getStrippedPhotoBitmap(user.photo.stripped_thumb, "b");
            } catch (Throwable ignored) {
            }
        }
        if (!(user.photo instanceof TLRPC.TL_userProfilePhoto) || user.photo.photo_id == 0) {
            return fallback;
        }
        if (user.photo.dc_id != 0 && user.photo.dc_id != creds.dcId) {
            return fallback;
        }

        TLRPC.TL_inputPeerPhotoFileLocation loc = new TLRPC.TL_inputPeerPhotoFileLocation();
        loc.peer = new TLRPC.TL_inputPeerSelf();
        loc.photo_id = user.photo.photo_id;
        loc.big = false;

        TLRPC.TL_upload_getFile req = new TLRPC.TL_upload_getFile();
        req.location = loc;
        req.offset = 0;
        req.limit = 65536;

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Bitmap> photoRef = new AtomicReference<>();

        int reqId = cm.sendRequest(req, (response, error) -> {
            if (error == null && response instanceof TLRPC.TL_upload_file) {
                TLRPC.TL_upload_file file = (TLRPC.TL_upload_file) response;
                if (file.bytes != null && file.bytes.buffer != null) {
                    try {
                        ByteBuffer dup = file.bytes.buffer.duplicate();
                        dup.rewind();
                        byte[] arr = new byte[dup.remaining()];
                        dup.get(arr);
                        Bitmap bmp = BitmapFactory.decodeByteArray(arr, 0, arr.length);
                        if (bmp != null) photoRef.set(bmp);
                    } catch (Throwable ignored) {
                    }
                }
            }
            latch.countDown();
        }, ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagWithoutLogin | ConnectionsManager.RequestFlagForceDownload);

        try {
            if (!latch.await(1500, TimeUnit.MILLISECONDS)) {
                cm.cancelRequest(reqId, true);
            }
        } catch (InterruptedException ignored) {
            cm.cancelRequest(reqId, true);
        }

        Bitmap downloaded = photoRef.get();
        return downloaded != null ? downloaded : fallback;
    }

    private File copyUriToCache(Context context, Uri uri) throws IOException {
        File out = File.createTempFile("tdata_scan_", ".bin", context.getCacheDir());
        try (InputStream is = context.getContentResolver().openInputStream(uri);
             FileOutputStream fos = new FileOutputStream(out)) {
            if (is == null) throw new IOException("Cannot open selected archive");
            byte[] buf = new byte[32768];
            int n;
            while ((n = is.read(buf)) != -1) {
                if (cancelled) throw new IOException("Scan cancelled");
                fos.write(buf, 0, n);
            }
        }
        return out;
    }

    private Map<String, Map<String, byte[]>> extractWithLibArchive(File archiveFile) throws IOException {
        Map<String, Map<String, byte[]>> grouped = new HashMap<>();
        long archive = 0;
        try {
            archive = Archive.readNew();
            Archive.readSupportFilterAll(archive);
            Archive.readSupportFormatAll(archive);
            Archive.readOpenFileName(archive, archiveFile.getAbsolutePath().getBytes(StandardCharsets.UTF_8), 32768);

            ByteBuffer buf = ByteBuffer.allocateDirect(32768);
            byte[] chunk = new byte[32768];

            while (!cancelled) {
                long entry = Archive.readNextHeader(archive);
                if (entry == 0) break;
                int fileType = ArchiveEntry.filetype(entry) & ArchiveEntry.AE_IFMT;
                if (fileType == ArchiveEntry.AE_IFDIR) continue;
                String path = ArchiveEntry.pathnameUtf8(entry);
                if (path == null || path.isEmpty()) {
                    byte[] rawPath = ArchiveEntry.pathname(entry);
                    if (rawPath != null) path = new String(rawPath, StandardCharsets.UTF_8);
                }
                if (path == null || path.isEmpty()) continue;
                String norm = normalizePath(path);
                if (!shouldKeepTdataFile(norm)) continue;
                long entrySize = ArchiveEntry.size(entry);
                if (entrySize > MAX_ENTRY_BYTES) continue;

                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                long total = 0;
                boolean tooBig = false;
                while (!cancelled) {
                    buf.clear();
                    Archive.readData(archive, buf);
                    int n = buf.position();
                    if (n <= 0) break;
                    total += n;
                    if (total > MAX_ENTRY_BYTES) {
                        tooBig = true;
                        break;
                    }
                    buf.flip();
                    buf.get(chunk, 0, n);
                    baos.write(chunk, 0, n);
                }
                if (!tooBig && total > 0) {
                    addGroupedFile(grouped, norm, baos.toByteArray());
                }
            }
        } catch (ArchiveException e) {
            throw new IOException("Unable to read archive: " + (e.getMessage() != null ? e.getMessage() : "unsupported or corrupted"), e);
        } finally {
            if (archive != 0) {
                try { Archive.readClose(archive); } catch (Throwable ignored) {}
                try { Archive.readFree(archive); } catch (Throwable ignored) {}
            }
        }
        return filterValidTdataDirs(grouped);
    }

    private static String normalizePath(String path) {
        String p = path.replace('\\', '/');
        while (p.startsWith("./")) p = p.substring(2);
        while (p.startsWith("/")) p = p.substring(1);
        return p;
    }

    private static boolean shouldKeepTdataFile(String normPath) {
        int slash = normPath.lastIndexOf('/');
        String fileName = slash >= 0 ? normPath.substring(slash + 1) : normPath;
        if (fileName.isEmpty()) return false;
        if ("key_datas".equals(fileName) || "key_data".equals(fileName)) return true;
        int len = fileName.length();
        if (len == 16 || len == 17) {
            for (int i = 0; i < 16; i++) {
                char c = fileName.charAt(i);
                boolean hex = (c >= '0' && c <= '9') || (c >= 'A' && c <= 'F') || (c >= 'a' && c <= 'f');
                if (!hex) return false;
            }
            if (len == 17) {
                char tail = fileName.charAt(16);
                return tail == 's' || tail == '0' || tail == '1';
            }
            return true;
        }
        return false;
    }

    private static void addGroupedFile(Map<String, Map<String, byte[]>> grouped, String normPath, byte[] data) {
        int slash = normPath.lastIndexOf('/');
        String dir = slash >= 0 ? normPath.substring(0, slash) : "";
        String fileName = slash >= 0 ? normPath.substring(slash + 1) : normPath;
        Map<String, byte[]> map = grouped.get(dir);
        if (map == null) {
            map = new HashMap<>();
            grouped.put(dir, map);
        }
        map.put(fileName, data);
    }

    private static Map<String, Map<String, byte[]>> filterValidTdataDirs(Map<String, Map<String, byte[]>> grouped) {
        List<String> keys = new ArrayList<>();
        for (Map.Entry<String, Map<String, byte[]>> e : grouped.entrySet()) {
            Map<String, byte[]> files = e.getValue();
            if (files.containsKey("key_datas") || files.containsKey("key_data")) {
                keys.add(e.getKey());
            }
        }
        Collections.sort(keys, Comparator.naturalOrder());
        Map<String, Map<String, byte[]>> result = new LinkedHashMap<>();
        for (String k : keys) result.put(k, grouped.get(k));
        return result;
    }

    private void loadCountries(Context context) {
        countries.clear();
        try (InputStream is = context.getAssets().open("countries.txt");
             BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                String[] parts = line.trim().split(";");
                if (parts.length >= 2 && !parts[0].isEmpty() && parts[1].length() == 2) {
                    countries.add(new CountryInfo(parts[0], parts[1].toUpperCase(Locale.US), isoToFlag(parts[1])));
                }
            }
            Collections.sort(countries, (a, b) -> {
                int lenCmp = Integer.compare(b.code.length(), a.code.length());
                if (lenCmp != 0) return lenCmp;
                boolean aPref = ("1".equals(a.code) && "US".equals(a.iso)) || ("7".equals(a.code) && "RU".equals(a.iso));
                boolean bPref = ("1".equals(b.code) && "US".equals(b.iso)) || ("7".equals(b.code) && "RU".equals(b.iso));
                if (aPref != bPref) return aPref ? -1 : 1;
                return a.iso.compareTo(b.iso);
            });
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private CountryInfo resolveCountry(String phone) {
        if (phone == null || phone.isEmpty()) return null;
        String digits = phone.replaceAll("[^0-9]", "");
        for (CountryInfo ci : countries) {
            if (digits.startsWith(ci.code)) return ci;
        }
        return null;
    }

    private static String isoToFlag(String iso) {
        if (iso == null || iso.length() != 2) return "";
        String upper = iso.toUpperCase(Locale.US);
        int first = Character.codePointAt(upper, 0) - 'A' + 0x1F1E6;
        int second = Character.codePointAt(upper, 1) - 'A' + 0x1F1E6;
        return new String(Character.toChars(first)) + new String(Character.toChars(second));
    }

    private void deleteTempArchive() {
        File f = tempArchiveFile;
        tempArchiveFile = null;
        if (f != null && f.exists()) {
            try { f.delete(); } catch (Exception ignored) {}
        }
    }

    @Override
    public void onFragmentDestroy() {
        cancelled = true;
        ExecutorService exec = workerExecutor;
        workerExecutor = null;
        if (exec != null) exec.shutdownNow();
        deleteTempArchive();
        // NEVER call native cleanup synchronously on the UI thread!
        if (!loggedIn && !UserConfig.getInstance(currentAccount).isClientActivated()) {
            final int account = currentAccount;
            Thread cleanupThread = new Thread(() -> {
                try {
                    if (!UserConfig.getInstance(account).isClientActivated()) {
                        ConnectionsManager.getInstance(account).cleanup(true);
                    }
                } catch (Exception ignored) {
                }
            }, "tdata-cleanup");
            cleanupThread.setDaemon(true);
            cleanupThread.start();
        }
        super.onFragmentDestroy();
    }

    private class AccountsAdapter extends RecyclerListView.SelectionAdapter {
        private final Context context;

        AccountsAdapter(Context context) {
            this.context = context;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return true;
        }

        @Override
        public int getItemCount() {
            return filteredAccounts.size();
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            AccountRowView view = new AccountRowView(context);
            view.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            AccountRowView row = (AccountRowView) holder.itemView;
            ScannedAccount acc = filteredAccounts.get(position);
            boolean isSelected = selectedUserIds.contains(acc.creds.userId);
            row.bind(acc, isSelected);
            if (row.getTag() == null || !row.getTag().equals(acc.creds.userId)) {
                row.setTag(acc.creds.userId);
                row.setAlpha(0f);
                row.setTranslationY(AndroidUtilities.dp(14));
                row.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(200)
                        .setInterpolator(new DecelerateInterpolator())
                        .start();
            }
        }
    }

    private static class CircularAvatarView extends View {
        private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint outerEdgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path clipPath = new Path();
        private final RectF bounds = new RectF();
        private Bitmap bitmap;
        private AvatarDrawable fallback;
        private int ringColor;
        private boolean isFrozenRing;

        CircularAvatarView(Context context) {
            super(context);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(AndroidUtilities.dp(2.3f));
            outerEdgePaint.setStyle(Paint.Style.STROKE);
            outerEdgePaint.setStrokeWidth(AndroidUtilities.dp(0.75f));
            outerEdgePaint.setColor(0xFF90A4AE);
        }

        void setData(Bitmap bmp, AvatarDrawable drawable, int ringColor, boolean isFrozenRing) {
            this.bitmap = bmp;
            this.fallback = drawable;
            this.ringColor = ringColor;
            this.isFrozenRing = isFrozenRing;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            float cx = w / 2f;
            float cy = h / 2f;
            float maxR = Math.min(w, h) / 2f;
            float ringStroke = AndroidUtilities.dp(2.3f);
            float gap = AndroidUtilities.dp(2.0f);
            float avatarR = maxR - ringStroke - gap;

            if (ringColor != 0) {
                float ringR = maxR - ringStroke / 2f - AndroidUtilities.dp(0.6f);
                if (isFrozenRing) {
                    canvas.drawCircle(cx, cy, ringR + ringStroke / 2f, outerEdgePaint);
                }
                ringPaint.setColor(ringColor);
                canvas.drawCircle(cx, cy, ringR, ringPaint);
                if (isFrozenRing) {
                    canvas.drawCircle(cx, cy, ringR - ringStroke / 2f, outerEdgePaint);
                }
            }

            if (avatarR <= 0) return;
            int left = Math.round(cx - avatarR);
            int top = Math.round(cy - avatarR);
            int right = Math.round(cx + avatarR);
            int bottom = Math.round(cy + avatarR);

            if (bitmap != null && !bitmap.isRecycled()) {
                canvas.save();
                clipPath.reset();
                clipPath.addCircle(cx, cy, avatarR, Path.Direction.CW);
                canvas.clipPath(clipPath);
                float diameter = avatarR * 2f;
                float scale = Math.max(diameter / bitmap.getWidth(), diameter / bitmap.getHeight());
                float dw = bitmap.getWidth() * scale;
                float dh = bitmap.getHeight() * scale;
                bounds.set(cx - dw / 2f, cy - dh / 2f, cx + dw / 2f, cy + dh / 2f);
                canvas.drawBitmap(bitmap, null, bounds, bitmapPaint);
                canvas.restore();
            } else if (fallback != null) {
                fallback.setBounds(left, top, right, bottom);
                fallback.draw(canvas);
            }
        }
    }

    private static class AccountRowView extends LinearLayout {
        private final CircularAvatarView avatarView;
        private final ImageView checkBadge;
        private final TextView nameView;
        private final ImageView premiumView;
        private final TextView subView;
        private final TextView flagPillView;
        private final GradientDrawable selectedBg = new GradientDrawable();
        private final AvatarDrawable reusableAvatar = new AvatarDrawable();

        AccountRowView(Context context) {
            super(context);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(10), AndroidUtilities.dp(12), AndroidUtilities.dp(10));

            selectedBg.setShape(GradientDrawable.RECTANGLE);
            selectedBg.setCornerRadius(AndroidUtilities.dp(12));
            selectedBg.setColor(Theme.multAlpha(Theme.getColor(Theme.key_featuredStickers_addButton), 0.12f));
            selectedBg.setStroke(AndroidUtilities.dp(1.4f), Theme.multAlpha(Theme.getColor(Theme.key_featuredStickers_addButton), 0.75f));

            FrameLayout avatarWrap = new FrameLayout(context);
            avatarView = new CircularAvatarView(context);
            avatarWrap.addView(avatarView, LayoutHelper.createFrame(54, 54, Gravity.CENTER));

            checkBadge = new ImageView(context);
            checkBadge.setImageResource(R.drawable.ic_ab_done);
            checkBadge.setColorFilter(new PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN));
            checkBadge.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            checkBadge.setPadding(AndroidUtilities.dp(3), AndroidUtilities.dp(3), AndroidUtilities.dp(3), AndroidUtilities.dp(3));
            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setShape(GradientDrawable.OVAL);
            badgeBg.setColor(Theme.getColor(Theme.key_chats_actionBackground));
            badgeBg.setStroke(AndroidUtilities.dp(1.5f), Theme.getColor(Theme.key_windowBackgroundWhite));
            checkBadge.setBackground(badgeBg);
            checkBadge.setVisibility(View.GONE);
            avatarWrap.addView(checkBadge, LayoutHelper.createFrame(20, 20, Gravity.RIGHT | Gravity.BOTTOM));

            addView(avatarWrap, LayoutHelper.createLinear(54, 54, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

            LinearLayout textCol = new LinearLayout(context);
            textCol.setOrientation(VERTICAL);
            textCol.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout nameRow = new LinearLayout(context);
            nameRow.setOrientation(HORIZONTAL);
            nameRow.setGravity(Gravity.CENTER_VERTICAL);

            nameView = new TextView(context);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
            nameView.setTypeface(AndroidUtilities.getTypeface("fonts/rmedium.ttf"));
            nameView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            nameRow.addView(nameView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));

            premiumView = new ImageView(context);
            premiumView.setImageResource(R.drawable.premium_status);
            premiumView.setColorFilter(new PorterDuffColorFilter(0xFF4CA3F6, PorterDuff.Mode.SRC_IN));
            premiumView.setVisibility(View.GONE);
            nameRow.addView(premiumView, LayoutHelper.createLinear(16, 16, Gravity.CENTER_VERTICAL, 5, 0, 0, 0));

            textCol.addView(nameRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 2));

            subView = new TextView(context);
            subView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            subView.setSingleLine(true);
            subView.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(subView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            addView(textCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

            flagPillView = new TextView(context);
            flagPillView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            flagPillView.setTypeface(AndroidUtilities.getTypeface("fonts/rmedium.ttf"));
            flagPillView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            flagPillView.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(5), AndroidUtilities.dp(10), AndroidUtilities.dp(5));
            GradientDrawable pillBg = new GradientDrawable();
            pillBg.setShape(GradientDrawable.RECTANGLE);
            pillBg.setCornerRadius(AndroidUtilities.dp(14));
            pillBg.setColor(Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText), 0.14f));
            flagPillView.setBackground(pillBg);
            addView(flagPillView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
        }

        void bind(ScannedAccount acc, boolean selected) {
            setBackground(selected ? selectedBg : null);
            checkBadge.setVisibility(selected ? View.VISIBLE : View.GONE);

            int ringColor = 0;
            switch (acc.status) {
                case CLEAN:  ringColor = 0xFF2ECC71; break; // Green
                case TEMP:   ringColor = 0xFFFBC02D; break; // Yellow
                case SPAM:   ringColor = 0xFFE53935; break; // Red
                case FROZEN: ringColor = 0xFFFFFFFF; break; // White
                default:     ringColor = 0;          break;
            }
            reusableAvatar.setInfo(acc.user);
            avatarView.setData(acc.avatar, reusableAvatar, ringColor, acc.status == AccountStatus.FROZEN);

            String displayName = UserObject.getUserName(acc.user);
            nameView.setText(displayName != null && !displayName.isEmpty() ? displayName : ("ID " + acc.creds.userId));
            premiumView.setVisibility(acc.user.premium ? View.VISIBLE : View.GONE);

            String username = UserObject.getPublicUsername(acc.user);
            if (username != null && !username.isEmpty()) {
                subView.setText("@" + username);
                subView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText));
            } else if (acc.user.phone != null && !acc.user.phone.isEmpty()) {
                String formatted = PhoneFormat.getInstance().format("+" + acc.user.phone);
                subView.setText(formatted != null && !formatted.isEmpty() ? formatted : ("+" + acc.user.phone));
                subView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            } else {
                subView.setText("ID " + acc.creds.userId);
                subView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            }

            if (!acc.callingCode.isEmpty()) {
                String text = (!acc.countryFlag.isEmpty() ? acc.countryFlag + " " : "") + acc.callingCode;
                CharSequence withEmoji = Emoji.replaceEmoji(text, flagPillView.getPaint().getFontMetricsInt(), false);
                flagPillView.setText(withEmoji);
                flagPillView.setVisibility(View.VISIBLE);
            } else {
                flagPillView.setVisibility(View.GONE);
            }
        }
    }
}
