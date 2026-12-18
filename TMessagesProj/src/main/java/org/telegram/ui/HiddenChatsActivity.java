package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FlagSecureReason;
import org.telegram.messenger.HiddenChatsController;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.DialogCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.CheckBox2;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;

/**
 * Fingerprint-guarded vault fragment displaying hidden chats.
 * Always enforces FLAG_SECURE and immediately pops & locks when the vault locks or app backgrounds.
 */
public class HiddenChatsActivity extends BaseFragment implements NotificationCenter.NotificationCenterDelegate {

    private static final int MENU_ADD = 1;
    private static final int MENU_SETTINGS = 2;
    private static final int MENU_LOCK = 3;

    private RecyclerListView listView;
    private VaultDialogsAdapter adapter;
    private LinearLayout emptyView;
    private FlagSecureReason flagSecure;
    private final ArrayList<TLRPC.Dialog> dialogs = new ArrayList<>();

    @Override
    public boolean onFragmentCreate() {
        if (!getHiddenChatsController().isVaultUnlocked()) {
            return false;
        }
        getNotificationCenter().addObserver(this, NotificationCenter.hiddenVaultStateChanged);
        getNotificationCenter().addObserver(this, NotificationCenter.dialogsNeedReload);
        getNotificationCenter().addObserver(this, NotificationCenter.updateInterfaces);
        getNotificationCenter().addObserver(this, NotificationCenter.mainUserInfoChanged);
        getNotificationCenter().addObserver(this, NotificationCenter.encryptedChatUpdated);
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        if (flagSecure != null) {
            flagSecure.detach();
            flagSecure = null;
        }
        getNotificationCenter().removeObserver(this, NotificationCenter.hiddenVaultStateChanged);
        getNotificationCenter().removeObserver(this, NotificationCenter.dialogsNeedReload);
        getNotificationCenter().removeObserver(this, NotificationCenter.updateInterfaces);
        getNotificationCenter().removeObserver(this, NotificationCenter.mainUserInfoChanged);
        getNotificationCenter().removeObserver(this, NotificationCenter.encryptedChatUpdated);
        // Leaving HiddenChatsActivity always locks the vault immediately.
        getHiddenChatsController().lockVault();
        super.onFragmentDestroy();
    }

    @Override
    public View createView(Context context) {
        if (getParentActivity() != null && getParentActivity().getWindow() != null) {
            flagSecure = new FlagSecureReason(getParentActivity().getWindow(), () -> true);
            flagSecure.attach();
        }

        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Hidden Chats");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_ADD) {
                    showAddChatsSheet();
                } else if (id == MENU_SETTINGS) {
                    showVaultSettingsSheet();
                } else if (id == MENU_LOCK) {
                    getHiddenChatsController().lockVault();
                    finishFragment(true);
                }
            }
        });

        ActionBarMenu menu = actionBar.createMenu();
        menu.addItem(MENU_ADD, R.drawable.msg_add).setContentDescription("Add chats");
        menu.addItem(MENU_SETTINGS, R.drawable.msg_settings).setContentDescription("Vault settings");
        menu.addItem(MENU_LOCK, R.drawable.msg_secret).setContentDescription("Lock vault");

        FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(getThemedColor(Theme.key_windowBackgroundWhite));

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(true);
        adapter = new VaultDialogsAdapter(context);
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((view, position) -> {
            if (position < 0 || position >= dialogs.size()) {
                return;
            }
            openDialog(dialogs.get(position));
        });
        listView.setOnItemLongClickListener((view, position) -> {
            if (position < 0 || position >= dialogs.size()) {
                return false;
            }
            showDialogOptions(dialogs.get(position));
            return true;
        });
        root.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        emptyView = new LinearLayout(context);
        emptyView.setOrientation(LinearLayout.VERTICAL);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(dp(36), dp(36), dp(36), dp(36));

        ImageView lockIcon = new ImageView(context);
        lockIcon.setImageResource(R.drawable.msg_secret);
        lockIcon.setColorFilter(new PorterDuffColorFilter(getThemedColor(Theme.key_windowBackgroundWhiteGrayText3), PorterDuff.Mode.MULTIPLY));
        emptyView.addView(lockIcon, LayoutHelper.createLinear(56, 56, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 14));

        TextView emptyTitle = new TextView(context);
        emptyTitle.setText("No hidden chats yet");
        emptyTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        emptyTitle.setTypeface(AndroidUtilities.bold());
        emptyTitle.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText));
        emptyTitle.setGravity(Gravity.CENTER);
        emptyView.addView(emptyTitle, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 8));

        TextView emptySub = new TextView(context);
        emptySub.setText("Hidden chats vanish from chat lists, folders, badges, search, notifications, and widgets. Long-press Settings anytime to return here.");
        emptySub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        emptySub.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText));
        emptySub.setGravity(Gravity.CENTER);
        emptyView.addView(emptySub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 20));

        TextView addButton = new TextView(context);
        addButton.setText("Add Chats to Vault");
        addButton.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        addButton.setTypeface(AndroidUtilities.bold());
        addButton.setTextColor(getThemedColor(Theme.key_featuredStickers_buttonText));
        addButton.setGravity(Gravity.CENTER);
        addButton.setPadding(dp(22), dp(11), dp(22), dp(11));
        addButton.setBackground(Theme.AdaptiveRipple.filledRectByKey(Theme.key_featuredStickers_addButton, 20));
        addButton.setOnClickListener(v -> showAddChatsSheet());
        emptyView.addView(addButton, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));

        root.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        fragmentView = root;
        reloadDialogs();
        return fragmentView;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (!getHiddenChatsController().isVaultUnlocked()) {
            finishFragment(false);
            return;
        }
        if (flagSecure != null) {
            flagSecure.attach();
        }
        reloadDialogs();
    }

    private void reloadDialogs() {
        dialogs.clear();
        dialogs.addAll(getMessagesController().getHiddenDialogs());
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
        if (emptyView != null) {
            emptyView.setVisibility(dialogs.isEmpty() ? View.VISIBLE : View.GONE);
        }
        if (actionBar != null) {
            if (dialogs.isEmpty()) {
                actionBar.setSubtitle("Locked on exit");
            } else {
                actionBar.setSubtitle(dialogs.size() == 1 ? "1 hidden chat · Locked on exit" : dialogs.size() + " hidden chats · Locked on exit");
            }
        }
    }

    private void openDialog(@NonNull TLRPC.Dialog dialog) {
        Bundle args = new Bundle();
        if (DialogObject.isEncryptedDialog(dialog.id)) {
            args.putInt("enc_id", DialogObject.getEncryptedChatId(dialog.id));
        } else if (DialogObject.isUserDialog(dialog.id)) {
            args.putLong("user_id", dialog.id);
        } else {
            args.putLong("chat_id", -dialog.id);
        }
        if (getMessagesController().checkCanOpenChat(args, this)) {
            presentFragment(new ChatActivity(args));
        }
    }

    private void showDialogOptions(@NonNull TLRPC.Dialog dialog) {
        if (getParentActivity() == null) {
            return;
        }
        String name = getDialogTitle(dialog.id);
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle(name);
        builder.setItems(new CharSequence[]{"Open chat", "Unhide chat"}, (d, which) -> {
            if (which == 0) {
                openDialog(dialog);
            } else if (which == 1) {
                getHiddenChatsController().unhideDialogs(Collections.singletonList(dialog.id));
            }
        });
        showDialog(builder.create());
    }

    private String getDialogTitle(long dialogId) {
        if (DialogObject.isEncryptedDialog(dialogId)) {
            TLRPC.EncryptedChat enc = getMessagesController().getEncryptedChat(DialogObject.getEncryptedChatId(dialogId));
            if (enc != null) {
                TLRPC.User user = getMessagesController().getUser(enc.user_id);
                if (user != null) {
                    return UserObject.getUserName(user);
                }
            }
            return "Secret Chat";
        } else if (DialogObject.isUserDialog(dialogId)) {
            TLRPC.User user = getMessagesController().getUser(dialogId);
            if (user != null) {
                return user.self ? LocaleController.getString(R.string.SavedMessages) : UserObject.getUserName(user);
            }
        } else {
            TLRPC.Chat chat = getMessagesController().getChat(-dialogId);
            if (chat != null) {
                return chat.title;
            }
        }
        return "Chat";
    }

    private void showVaultSettingsSheet() {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        HiddenChatsController controller = getHiddenChatsController();
        BottomSheet.Builder builder = new BottomSheet.Builder(context);
        LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, dp(8), 0, dp(12));

        TextView header = new TextView(context);
        header.setText("Hidden Vault Settings");
        header.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        header.setTypeface(AndroidUtilities.bold());
        header.setTextColor(getThemedColor(Theme.key_dialogTextBlack));
        header.setPadding(dp(20), dp(10), dp(20), dp(10));
        content.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextCheckCell microDotCell = new TextCheckCell(context);
        microDotCell.setTextAndValueAndCheck(
                "Title micro-dot cue",
                "Subtle dot next to Telegram logo when hidden chats have unread messages",
                controller.isMicroDotEnabled(),
                true,
                true
        );
        microDotCell.setOnClickListener(v -> {
            boolean next = !controller.isMicroDotEnabled();
            controller.setMicroDotEnabled(next);
            microDotCell.setChecked(next);
        });
        content.addView(microDotCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextCheckCell hapticCell = new TextCheckCell(context);
        hapticCell.setTextAndValueAndCheck(
                "Soft haptic tick cue",
                "Discreet 15ms haptic pulse on app open when hidden chats have unread messages",
                controller.isHapticCueEnabled(),
                true,
                true
        );
        hapticCell.setOnClickListener(v -> {
            boolean next = !controller.isHapticCueEnabled();
            controller.setHapticCueEnabled(next);
            hapticCell.setChecked(next);
        });
        content.addView(hapticCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextCheckCell contactsCell = new TextCheckCell(context);
        contactsCell.setTextAndValueAndCheck(
                "Hide in Contacts & Call Log",
                "Also omit hidden peers from Contacts list, contact search, and call history",
                controller.isHideContactsAndCallsEnabled(),
                true,
                true
        );
        contactsCell.setOnClickListener(v -> {
            boolean next = !controller.isHideContactsAndCallsEnabled();
            controller.setHideContactsAndCallsEnabled(next);
            contactsCell.setChecked(next);
        });
        content.addView(contactsCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextCheckCell serverMuteCell = new TextCheckCell(context);
        serverMuteCell.setTextAndValueAndCheck(
                "Mute & archive on server",
                "When hiding a chat, also mute & archive it on Telegram servers so Desktop/Web stays quiet",
                controller.isMuteAndArchiveOnServerEnabled(),
                true,
                true
        );
        serverMuteCell.setOnClickListener(v -> {
            boolean next = !controller.isMuteAndArchiveOnServerEnabled();
            controller.setMuteAndArchiveOnServerEnabled(next);
            serverMuteCell.setChecked(next);
        });
        content.addView(serverMuteCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextSettingsCell pinCell = new TextSettingsCell(context);
        pinCell.setTextAndValue("Fallback Vault PIN", controller.hasFallbackPin() ? "Enabled" : "Not set", false);
        pinCell.setOnClickListener(v -> {
            controller.showCreatePinDialog(this, () -> {
                pinCell.setTextAndValue("Fallback Vault PIN", controller.hasFallbackPin() ? "Enabled" : "Not set", false);
            });
        });
        content.addView(pinCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        ScrollView scrollView = new ScrollView(context);
        scrollView.addView(content);
        builder.setCustomView(scrollView);
        showDialog(builder.create());
    }

    private void showAddChatsSheet() {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        HiddenChatsController controller = getHiddenChatsController();
        ArrayList<TLRPC.Dialog> candidates = new ArrayList<>();
        ArrayList<TLRPC.Dialog> all = getMessagesController().getAllDialogs();
        for (int i = 0; i < all.size(); i++) {
            TLRPC.Dialog d = all.get(i);
            if (!(d instanceof TLRPC.TL_dialog)) {
                continue;
            }
            if (DialogObject.isFolderDialogId(d.id) || controller.isHidden(d.id)) {
                continue;
            }
            candidates.add(d);
        }

        ArrayList<TLRPC.Dialog> filtered = new ArrayList<>(candidates);
        HashSet<Long> selectedIds = new HashSet<>();

        LinearLayout container = new LinearLayout(context) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int maxHeight = dp(480);
                int mode = MeasureSpec.getMode(heightMeasureSpec);
                int size = MeasureSpec.getSize(heightMeasureSpec);
                int targetHeight = (mode == MeasureSpec.UNSPECIFIED || size <= 0) ? maxHeight : Math.min(size, maxHeight);
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(targetHeight, MeasureSpec.EXACTLY));
            }
        };
        container.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(context);
        title.setText("Hide Chats");
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        title.setTypeface(AndroidUtilities.bold());
        title.setTextColor(getThemedColor(Theme.key_dialogTextBlack));
        title.setPadding(dp(20), dp(14), dp(20), dp(8));
        container.addView(title, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        EditTextBoldCursor searchField = new EditTextBoldCursor(context);
        searchField.setHint("Search chats…");
        searchField.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        searchField.setTextColor(getThemedColor(Theme.key_dialogTextBlack));
        searchField.setHintTextColor(getThemedColor(Theme.key_dialogTextHint));
        searchField.setCursorColor(getThemedColor(Theme.key_windowBackgroundWhiteBlueHeader));
        searchField.setCursorSize(dp(18));
        searchField.setCursorWidth(1.5f);
        searchField.setSingleLine(true);
        searchField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        searchField.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        searchField.setFocusable(true);
        searchField.setFocusableInTouchMode(true);
        searchField.setPadding(dp(14), dp(8), dp(14), dp(8));
        searchField.setBackground(Theme.createRoundRectDrawable(dp(12), getThemedColor(Theme.key_windowBackgroundGray)));
        searchField.setOnClickListener(v -> {
            searchField.requestFocus();
            AndroidUtilities.showKeyboard(searchField);
        });
        searchField.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                AndroidUtilities.hideKeyboard(searchField);
                return true;
            }
            return false;
        });
        container.addView(searchField, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 42, 16, 4, 16, 8));

        TextView actionBtn = new TextView(context);
        actionBtn.setText("Select chats to hide");
        actionBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        actionBtn.setTypeface(AndroidUtilities.bold());
        actionBtn.setGravity(Gravity.CENTER);
        actionBtn.setTextColor(getThemedColor(Theme.key_featuredStickers_buttonText));
        actionBtn.setBackground(Theme.AdaptiveRipple.filledRectByKey(Theme.key_featuredStickers_addButton, 12));
        actionBtn.setAlpha(0.5f);

        Runnable updateBtn = () -> {
            if (selectedIds.isEmpty()) {
                actionBtn.setText("Select chats to hide");
                actionBtn.setAlpha(0.5f);
            } else {
                actionBtn.setText(selectedIds.size() == 1 ? "Hide 1 Chat" : "Hide " + selectedIds.size() + " Chats");
                actionBtn.setAlpha(1.0f);
            }
        };

        RecyclerListView pickerList = new RecyclerListView(context);
        pickerList.setLayoutManager(new LinearLayoutManager(context));
        RecyclerListView.SelectionAdapter pickerAdapter = new RecyclerListView.SelectionAdapter() {
            @Override
            public boolean isEnabled(RecyclerView.ViewHolder holder) {
                return true;
            }

            @Override
            public int getItemCount() {
                return filtered.size();
            }

            @NonNull
            @Override
            public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
                return new RecyclerListView.Holder(new PickerRow(context));
            }

            @Override
            public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
                TLRPC.Dialog d = filtered.get(position);
                ((PickerRow) holder.itemView).bind(d, selectedIds.contains(d.id));
            }
        };
        pickerList.setAdapter(pickerAdapter);
        pickerList.setOnItemClickListener((view, position) -> {
            if (position < 0 || position >= filtered.size()) {
                return;
            }
            long did = filtered.get(position).id;
            boolean nowSelected;
            if (selectedIds.contains(did)) {
                selectedIds.remove(did);
                nowSelected = false;
            } else {
                selectedIds.add(did);
                nowSelected = true;
            }
            if (view instanceof PickerRow) {
                ((PickerRow) view).setChecked(nowSelected, true);
            }
            updateBtn.run();
        });

        searchField.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                String q = s == null ? "" : s.toString().trim().toLowerCase(Locale.getDefault());
                String qNoAt = q.startsWith("@") ? q.substring(1) : q;
                filtered.clear();
                for (int i = 0; i < candidates.size(); i++) {
                    TLRPC.Dialog d = candidates.get(i);
                    if (q.isEmpty() || matchesDialogQuery(d.id, q, qNoAt)) {
                        filtered.add(d);
                    }
                }
                pickerAdapter.notifyDataSetChanged();
            }
        });

        container.addView(pickerList, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));
        container.addView(actionBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 46, 16, 10, 16, 14));

        BottomSheet sheet = new BottomSheet.Builder(context, true)
                .setCustomView(container)
                .create();
        sheet.smoothKeyboardAnimationEnabled = true;
        sheet.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(searchField));
        if (sheet.getWindow() != null) {
            sheet.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        actionBtn.setOnClickListener(v -> {
            if (selectedIds.isEmpty()) {
                return;
            }
            AndroidUtilities.hideKeyboard(searchField);
            sheet.dismiss();
            controller.hideDialogs(selectedIds);
        });
        showDialog(sheet);
    }

    private boolean matchesDialogQuery(long dialogId, String q, String qNoAt) {
        String title = getDialogTitle(dialogId);
        if (title != null && title.toLowerCase(Locale.getDefault()).contains(q)) {
            return true;
        }
        if (DialogObject.isUserDialog(dialogId)) {
            TLRPC.User user = getMessagesController().getUser(dialogId);
            if (user != null) {
                String username = UserObject.getPublicUsername(user);
                if (!TextUtils.isEmpty(username) && username.toLowerCase(Locale.getDefault()).contains(qNoAt)) {
                    return true;
                }
                if (!TextUtils.isEmpty(user.phone) && user.phone.toLowerCase(Locale.getDefault()).contains(qNoAt)) {
                    return true;
                }
            }
        } else if (!DialogObject.isEncryptedDialog(dialogId)) {
            TLRPC.Chat chat = getMessagesController().getChat(-dialogId);
            if (chat != null) {
                String username = ChatObject.getPublicUsername(chat);
                if (!TextUtils.isEmpty(username) && username.toLowerCase(Locale.getDefault()).contains(qNoAt)) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.hiddenVaultStateChanged) {
            if (!getHiddenChatsController().isVaultUnlocked()) {
                removeSelfFromStack(false);
            } else {
                reloadDialogs();
            }
        } else if (id == NotificationCenter.dialogsNeedReload || id == NotificationCenter.mainUserInfoChanged || id == NotificationCenter.encryptedChatUpdated) {
            reloadDialogs();
        } else if (id == NotificationCenter.updateInterfaces) {
            int mask = args.length > 0 && args[0] instanceof Integer ? (Integer) args[0] : 0;
            if (listView != null) {
                int count = listView.getChildCount();
                for (int i = 0; i < count; i++) {
                    View child = listView.getChildAt(i);
                    if (child instanceof DialogCell) {
                        ((DialogCell) child).update(mask);
                    }
                }
            }
        }
    }

    private class VaultDialogsAdapter extends RecyclerListView.SelectionAdapter {
        private final Context context;

        VaultDialogsAdapter(Context context) {
            this.context = context;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return true;
        }

        @Override
        public int getItemCount() {
            return dialogs.size();
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            DialogCell cell = new DialogCell(null, context, false, false, currentAccount, getResourceProvider());
            return new RecyclerListView.Holder(cell);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            DialogCell cell = (DialogCell) holder.itemView;
            TLRPC.Dialog dialog = dialogs.get(position);
            cell.useSeparator = position != dialogs.size() - 1;
            cell.setDialog(dialog, DialogsActivity.DIALOGS_TYPE_DEFAULT, dialog.folder_id);
        }
    }

    private class PickerRow extends FrameLayout {
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable;
        private final TextView titleView;
        private final CheckBox2 checkBox;

        PickerRow(Context context) {
            super(context);
            setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
            setBackground(Theme.getSelectorDrawable(false));

            avatarDrawable = new AvatarDrawable();
            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(dp(20));
            addView(avatarView, LayoutHelper.createFrame(40, 40, Gravity.LEFT | Gravity.CENTER_VERTICAL, 16, 0, 0, 0));

            titleView = new TextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
            titleView.setTextColor(getThemedColor(Theme.key_dialogTextBlack));
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            addView(titleView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.CENTER_VERTICAL, 68, 0, 56, 0));

            checkBox = new CheckBox2(context, 21, getResourceProvider());
            checkBox.setColor(-1, Theme.key_windowBackgroundWhite, Theme.key_checkboxCheck);
            checkBox.setDrawUnchecked(true);
            addView(checkBox, LayoutHelper.createFrame(24, 24, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, 18, 0));
        }

        void bind(@NonNull TLRPC.Dialog dialog, boolean checked) {
            long did = dialog.id;
            titleView.setText(getDialogTitle(did));
            if (DialogObject.isEncryptedDialog(did)) {
                TLRPC.EncryptedChat enc = getMessagesController().getEncryptedChat(DialogObject.getEncryptedChatId(did));
                TLRPC.User user = enc != null ? getMessagesController().getUser(enc.user_id) : null;
                if (user != null) {
                    avatarDrawable.setInfo(currentAccount, user);
                    avatarView.setForUserOrChat(user, avatarDrawable);
                } else {
                    avatarDrawable.setAvatarType(AvatarDrawable.AVATAR_TYPE_ARCHIVED);
                    avatarView.setImageDrawable(avatarDrawable);
                }
            } else if (DialogObject.isUserDialog(did)) {
                TLRPC.User user = getMessagesController().getUser(did);
                if (user != null) {
                    if (user.self) {
                        avatarDrawable.setAvatarType(AvatarDrawable.AVATAR_TYPE_SAVED);
                        avatarView.setImageDrawable(avatarDrawable);
                    } else {
                        avatarDrawable.setInfo(currentAccount, user);
                        avatarView.setForUserOrChat(user, avatarDrawable);
                    }
                }
            } else {
                TLRPC.Chat chat = getMessagesController().getChat(-did);
                if (chat != null) {
                    avatarDrawable.setInfo(currentAccount, chat);
                    avatarView.setForUserOrChat(chat, avatarDrawable);
                }
            }
            checkBox.setChecked(checked, false);
        }

        void setChecked(boolean checked, boolean animated) {
            checkBox.setChecked(checked, animated);
        }
    }
}
