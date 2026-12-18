package org.telegram.messenger;

import android.app.Activity;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Base64;
import android.util.TypedValue;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import androidx.core.content.pm.ShortcutManagerCompat;
import androidx.fragment.app.FragmentActivity;

import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.LaunchActivity;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executor;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Manages locally hidden chats guarded behind a fingerprint/biometric vault.
 *
 * Storage separation:
 * 1) Hidden dialog IDs are encrypted at rest with an AndroidKeyStore AES-256-GCM key that does
 *    not require user authentication, so the locked app can still filter lists, badges, search,
 *    notifications, and widgets on cold start before the vault is unlocked.
 * 2) Unlocking the vault requires a separate user-authenticated AndroidKeyStore AES-256-GCM key
 *    bound to BIOMETRIC_STRONG with biometric-enrollment invalidation. If a new fingerprint is
 *    enrolled on the device, the key invalidates and requires the fallback vault PIN (or device
 *    credential if no PIN is configured).
 */
public class HiddenChatsController extends BaseController {

    private static final String PREFS_PREFIX = "hidden_vault_store_";
    private static final String KEY_DATA = "v1_d";
    private static final String KEY_MICRO_DOT = "v1_md";
    private static final String KEY_HAPTIC = "v1_hp";
    private static final String KEY_HIDE_CONTACTS_CALLS = "v1_cc";
    private static final String KEY_MUTE_SERVER = "v1_ms";
    private static final String KEY_PIN_HASH = "v1_ph";
    private static final String KEY_PIN_SALT = "v1_ps";

    private static final String STORE_KEY_ALIAS = "tmessages_hidden_store_v1";
    private static final String GATE_KEY_ALIAS = "tmessages_hidden_gate_v1";
    private static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_IV_LENGTH = 12;
    private static final int GCM_TAG_BITS = 128;

    private static volatile HiddenChatsController[] Instance = new HiddenChatsController[UserConfig.MAX_ACCOUNT_COUNT];

    public static HiddenChatsController getInstance(int num) {
        HiddenChatsController localInstance = Instance[num];
        if (localInstance == null) {
            synchronized (HiddenChatsController.class) {
                localInstance = Instance[num];
                if (localInstance == null) {
                    Instance[num] = localInstance = new HiddenChatsController(num);
                }
            }
        }
        return localInstance;
    }

    public static void lockAllVaults() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            HiddenChatsController controller = Instance[a];
            if (controller != null) {
                controller.onAppPaused();
            }
        }
    }

    public static boolean isAnyVaultUnlocked() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            HiddenChatsController controller = Instance[a];
            if (controller != null && controller.isVaultUnlocked()) {
                return true;
            }
        }
        return false;
    }

    private final Object lock = new Object();
    private volatile Set<Long> hiddenDialogIds = Collections.emptySet();
    private volatile boolean vaultUnlocked = false;
    private volatile boolean microDotEnabled = true;
    private volatile boolean hapticCueEnabled = true;
    private volatile boolean hideContactsAndCallsEnabled = true;
    private volatile boolean muteAndArchiveOnServerEnabled = false;
    private volatile boolean hapticConsumedThisSession = false;
    private volatile int lastKnownHiddenUnreadCount = 0;
    private volatile String pinHash = "";
    private volatile byte[] pinSalt = new byte[0];

    public HiddenChatsController(int num) {
        super(num);
        loadFromPrefs();
    }

    private SharedPreferences getPrefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS_PREFIX + currentAccount, Context.MODE_PRIVATE);
    }

    private void loadFromPrefs() {
        synchronized (lock) {
            try {
                SharedPreferences prefs = getPrefs();
                microDotEnabled = prefs.getBoolean(KEY_MICRO_DOT, true);
                hapticCueEnabled = prefs.getBoolean(KEY_HAPTIC, true);
                hideContactsAndCallsEnabled = prefs.getBoolean(KEY_HIDE_CONTACTS_CALLS, true);
                muteAndArchiveOnServerEnabled = prefs.getBoolean(KEY_MUTE_SERVER, false);
                pinHash = prefs.getString(KEY_PIN_HASH, "");
                String saltB64 = prefs.getString(KEY_PIN_SALT, "");
                pinSalt = TextUtils.isEmpty(saltB64) ? new byte[0] : Base64.decode(saltB64, Base64.NO_WRAP);

                String raw = prefs.getString(KEY_DATA, "");
                if (!TextUtils.isEmpty(raw)) {
                    String decoded = decryptStorePayload(raw);
                    hiddenDialogIds = Collections.unmodifiableSet(parseDialogIds(decoded));
                } else {
                    hiddenDialogIds = Collections.emptySet();
                }
            } catch (Throwable e) {
                FileLog.e(e);
                hiddenDialogIds = Collections.emptySet();
            }
        }
    }

    private void saveHiddenIdsLocked() {
        try {
            String serialized = serializeDialogIds(hiddenDialogIds);
            String encoded = TextUtils.isEmpty(serialized) ? "" : encryptStorePayload(serialized);
            getPrefs().edit().putString(KEY_DATA, encoded).apply();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // ---- Pure serialization & PIN hashing helpers (unit-tested) ----

    public static String serializeDialogIds(@Nullable Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return "";
        }
        ArrayList<Long> sorted = new ArrayList<>();
        for (Long id : ids) {
            if (id != null && id != 0L) {
                sorted.add(id);
            }
        }
        Collections.sort(sorted);
        StringBuilder sb = new StringBuilder();
        long prev = 0L;
        for (int i = 0; i < sorted.size(); i++) {
            long id = sorted.get(i);
            if (i > 0 && id == prev) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(id);
            prev = id;
        }
        return sb.toString();
    }

    public static Set<Long> parseDialogIds(@Nullable String serialized) {
        HashSet<Long> out = new HashSet<>();
        if (serialized == null || serialized.isEmpty()) {
            return out;
        }
        String[] parts = serialized.split(",");
        for (String part : parts) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            try {
                long id = Long.parseLong(trimmed);
                if (id != 0L) {
                    out.add(id);
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    public static String computePinHash(@NonNull String pin, @NonNull byte[] salt) {
        byte[] pinBytes = pin.getBytes(StandardCharsets.UTF_8);
        byte[] combined = new byte[salt.length * 2 + pinBytes.length];
        System.arraycopy(salt, 0, combined, 0, salt.length);
        System.arraycopy(pinBytes, 0, combined, salt.length, pinBytes.length);
        System.arraycopy(salt, 0, combined, salt.length + pinBytes.length, salt.length);
        byte[] digest = Utilities.computeSHA256(combined, 0, combined.length);
        return Utilities.bytesToHex(digest);
    }

    // ---- KeyStore at-rest encryption (non-auth key for locked filtering) ----

    private static SecretKey getOrCreateStoreKey() throws Exception {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return null;
        }
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(STORE_KEY_ALIAS)) {
            KeyStore.Entry entry = ks.getEntry(STORE_KEY_ALIAS, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            }
        }
        Locale prev = Locale.getDefault();
        try {
            Locale.setDefault(Locale.ENGLISH);
            KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                    STORE_KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT
            )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build();
            kg.init(spec);
            return kg.generateKey();
        } finally {
            Locale.setDefault(prev);
        }
    }

    private static String encryptStorePayload(String plaintext) {
        try {
            SecretKey key = getOrCreateStoreKey();
            if (key != null) {
                Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
                cipher.init(Cipher.ENCRYPT_MODE, key);
                byte[] iv = cipher.getIV();
                byte[] ct = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
                byte[] combined = new byte[iv.length + ct.length];
                System.arraycopy(iv, 0, combined, 0, iv.length);
                System.arraycopy(ct, 0, combined, iv.length, ct.length);
                return "e1:" + Base64.encodeToString(combined, Base64.NO_WRAP);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return "p1:" + Base64.encodeToString(plaintext.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    private static String decryptStorePayload(String encoded) {
        if (TextUtils.isEmpty(encoded)) {
            return "";
        }
        try {
            if (encoded.startsWith("e1:")) {
                SecretKey key = getOrCreateStoreKey();
                if (key == null) {
                    return "";
                }
                byte[] combined = Base64.decode(encoded.substring(3), Base64.NO_WRAP);
                if (combined.length <= GCM_IV_LENGTH) {
                    return "";
                }
                byte[] iv = Arrays.copyOfRange(combined, 0, GCM_IV_LENGTH);
                byte[] ct = Arrays.copyOfRange(combined, GCM_IV_LENGTH, combined.length);
                Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
                cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
                byte[] pt = cipher.doFinal(ct);
                return new String(pt, StandardCharsets.UTF_8);
            } else if (encoded.startsWith("p1:")) {
                byte[] pt = Base64.decode(encoded.substring(3), Base64.NO_WRAP);
                return new String(pt, StandardCharsets.UTF_8);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return "";
    }

    // ---- Biometric-bound gate key (invalidated on new fingerprint enrollment) ----

    private enum GateKeyStatus {
        READY,
        INVALIDATED,
        UNAVAILABLE
    }

    private static class GateKeyPrep {
        final GateKeyStatus status;
        final Cipher cipher;

        GateKeyPrep(GateKeyStatus status, @Nullable Cipher cipher) {
            this.status = status;
            this.cipher = cipher;
        }
    }

    private static void deleteGateKey() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return;
        }
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(GATE_KEY_ALIAS)) {
                ks.deleteEntry(GATE_KEY_ALIAS);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static SecretKey generateGateKey() throws Exception {
        Locale prev = Locale.getDefault();
        try {
            Locale.setDefault(Locale.ENGLISH);
            KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            KeyGenParameterSpec.Builder builder = new KeyGenParameterSpec.Builder(
                    GATE_KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT
            )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setUserAuthenticationRequired(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                builder.setInvalidatedByBiometricEnrollment(true);
            }
            kg.init(builder.build());
            return kg.generateKey();
        } finally {
            Locale.setDefault(prev);
        }
    }

    private static GateKeyPrep prepareBiometricGateCipher() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return new GateKeyPrep(GateKeyStatus.UNAVAILABLE, null);
        }
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            SecretKey key;
            if (ks.containsAlias(GATE_KEY_ALIAS)) {
                KeyStore.Entry entry = ks.getEntry(GATE_KEY_ALIAS, null);
                key = entry instanceof KeyStore.SecretKeyEntry ? ((KeyStore.SecretKeyEntry) entry).getSecretKey() : generateGateKey();
            } else {
                key = generateGateKey();
            }
            Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key);
            return new GateKeyPrep(GateKeyStatus.READY, cipher);
        } catch (KeyPermanentlyInvalidatedException e) {
            return new GateKeyPrep(GateKeyStatus.INVALIDATED, null);
        } catch (Throwable e) {
            FileLog.e(e);
            return new GateKeyPrep(GateKeyStatus.UNAVAILABLE, null);
        }
    }

    // ---- Queries & State ----

    public boolean isHidden(long dialogId) {
        if (dialogId == 0L) {
            return false;
        }
        Set<Long> ids = hiddenDialogIds;
        return !ids.isEmpty() && ids.contains(dialogId);
    }

    public boolean hasHiddenChats() {
        return !hiddenDialogIds.isEmpty();
    }

    public int getHiddenCount() {
        return hiddenDialogIds.size();
    }

    public Set<Long> getHiddenDialogIdsSnapshot() {
        return hiddenDialogIds;
    }

    public boolean isVaultUnlocked() {
        return vaultUnlocked;
    }

    public boolean isDialogBlockedWhenLocked(long dialogId) {
        return !vaultUnlocked && isHidden(dialogId);
    }

    public boolean isMicroDotEnabled() {
        return microDotEnabled;
    }

    public void setMicroDotEnabled(boolean enabled) {
        if (microDotEnabled == enabled) {
            return;
        }
        microDotEnabled = enabled;
        getPrefs().edit().putBoolean(KEY_MICRO_DOT, enabled).apply();
        getNotificationCenter().postNotificationName(NotificationCenter.hiddenUnreadCounterChanged);
    }

    public boolean isHapticCueEnabled() {
        return hapticCueEnabled;
    }

    public void setHapticCueEnabled(boolean enabled) {
        if (hapticCueEnabled == enabled) {
            return;
        }
        hapticCueEnabled = enabled;
        getPrefs().edit().putBoolean(KEY_HAPTIC, enabled).apply();
    }

    public boolean isHideContactsAndCallsEnabled() {
        return hideContactsAndCallsEnabled;
    }

    public boolean shouldHideContactsAndCalls() {
        return hideContactsAndCallsEnabled && hasHiddenChats();
    }

    public void setHideContactsAndCallsEnabled(boolean enabled) {
        if (hideContactsAndCallsEnabled == enabled) {
            return;
        }
        hideContactsAndCallsEnabled = enabled;
        getPrefs().edit().putBoolean(KEY_HIDE_CONTACTS_CALLS, enabled).apply();
        getContactsController().rebuildContactsSections();
    }

    public boolean isMuteAndArchiveOnServerEnabled() {
        return muteAndArchiveOnServerEnabled;
    }

    public void setMuteAndArchiveOnServerEnabled(boolean enabled) {
        if (muteAndArchiveOnServerEnabled == enabled) {
            return;
        }
        muteAndArchiveOnServerEnabled = enabled;
        getPrefs().edit().putBoolean(KEY_MUTE_SERVER, enabled).apply();
    }

    public boolean hasFallbackPin() {
        return !TextUtils.isEmpty(pinHash) && pinSalt.length > 0;
    }

    public void setFallbackPin(@Nullable String pin) {
        synchronized (lock) {
            if (TextUtils.isEmpty(pin)) {
                pinHash = "";
                pinSalt = new byte[0];
                getPrefs().edit().remove(KEY_PIN_HASH).remove(KEY_PIN_SALT).apply();
            } else {
                byte[] salt = new byte[16];
                new SecureRandom().nextBytes(salt);
                pinSalt = salt;
                pinHash = computePinHash(pin, salt);
                getPrefs().edit()
                        .putString(KEY_PIN_HASH, pinHash)
                        .putString(KEY_PIN_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                        .apply();
            }
        }
    }

    public boolean checkFallbackPin(@Nullable String pin) {
        if (TextUtils.isEmpty(pin) || !hasFallbackPin()) {
            return false;
        }
        return pinHash.equals(computePinHash(pin, pinSalt));
    }

    public int getHiddenUnreadCount() {
        return getMessagesStorage().getHiddenUnreadCount();
    }

    public boolean shouldShowMicroDot() {
        return microDotEnabled && !vaultUnlocked && getHiddenUnreadCount() > 0;
    }

    public void onHiddenUnreadCountUpdated(int newCount) {
        int prev = lastKnownHiddenUnreadCount;
        lastKnownHiddenUnreadCount = newCount;
        AndroidUtilities.runOnUIThread(() -> {
            getNotificationCenter().postNotificationName(NotificationCenter.hiddenUnreadCounterChanged);
            if (newCount > prev && !vaultUnlocked && !ApplicationLoader.mainInterfacePaused) {
                performSubtleHapticTick(null);
            }
        });
    }

    public void maybePerformForegroundHaptic(@Nullable View anchorView) {
        if (!hapticCueEnabled || vaultUnlocked || hapticConsumedThisSession) {
            return;
        }
        if (getHiddenUnreadCount() <= 0) {
            return;
        }
        hapticConsumedThisSession = true;
        performSubtleHapticTick(anchorView);
    }

    private void performSubtleHapticTick(@Nullable View anchorView) {
        if (!hapticCueEnabled) {
            return;
        }
        try {
            if (anchorView != null && anchorView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)) {
                return;
            }
            Vibrator vibrator = (Vibrator) ApplicationLoader.applicationContext.getSystemService(Context.VIBRATOR_SERVICE);
            if (vibrator != null && vibrator.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createOneShot(15, 55));
                } else {
                    vibrator.vibrate(15);
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // ---- Vault Lock / Unlock Lifecycle ----

    public void unlockVault() {
        if (!vaultUnlocked) {
            vaultUnlocked = true;
            AndroidUtilities.runOnUIThread(() -> {
                getNotificationCenter().postNotificationName(NotificationCenter.hiddenVaultStateChanged, true);
                getNotificationCenter().postNotificationName(NotificationCenter.hiddenUnreadCounterChanged);
            });
        }
    }

    public void lockVault() {
        if (vaultUnlocked) {
            vaultUnlocked = false;
            AndroidUtilities.runOnUIThread(() -> {
                getNotificationCenter().postNotificationName(NotificationCenter.hiddenVaultStateChanged, false);
                getNotificationCenter().postNotificationName(NotificationCenter.hiddenUnreadCounterChanged);
            });
        }
    }

    public void onAppPaused() {
        hapticConsumedThisSession = false;
        lockVault();
    }

    // ---- Biometric Authentication Entry Point ----

    public void authenticateAndUnlock(@NonNull BaseFragment parentFragment, @NonNull Runnable onUnlocked) {
        Activity activity = parentFragment.getParentActivity();
        if (!(activity instanceof FragmentActivity)) {
            if (LaunchActivity.instance != null) {
                activity = LaunchActivity.instance;
            } else {
                return;
            }
        }
        final FragmentActivity fragmentActivity = (FragmentActivity) activity;
        final Runnable completeUnlock = () -> {
            unlockVault();
            onUnlocked.run();
        };

        BiometricManager biometricManager = BiometricManager.from(fragmentActivity);
        int strongStatus = biometricManager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG);
        if (strongStatus == BiometricManager.BIOMETRIC_SUCCESS) {
            GateKeyPrep prep = prepareBiometricGateCipher();
            if (prep.status == GateKeyStatus.INVALIDATED) {
                // Device fingerprints changed since vault key was created!
                if (hasFallbackPin()) {
                    showPinDialog(parentFragment, "Fingerprints changed — enter vault PIN", true, () -> {
                        deleteGateKey();
                        completeUnlock.run();
                    });
                } else {
                    authenticateWithDeviceCredentialFallback(fragmentActivity, parentFragment, () -> {
                        deleteGateKey();
                        completeUnlock.run();
                    });
                }
                return;
            }

            Executor executor = ContextCompat.getMainExecutor(fragmentActivity);
            BiometricPrompt prompt = new BiometricPrompt(fragmentActivity, executor, new BiometricPrompt.AuthenticationCallback() {
                @Override
                public void onAuthenticationSucceeded(@NonNull BiometricPrompt.AuthenticationResult result) {
                    if (prep.cipher != null) {
                        try {
                            Cipher authed = result.getCryptoObject() != null ? result.getCryptoObject().getCipher() : prep.cipher;
                            if (authed != null) {
                                authed.doFinal(new byte[]{1});
                            }
                        } catch (Throwable e) {
                            FileLog.e(e);
                            return;
                        }
                    }
                    completeUnlock.run();
                }

                @Override
                public void onAuthenticationError(int errorCode, @NonNull CharSequence errString) {
                    if (errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON && hasFallbackPin()) {
                        showPinDialog(parentFragment, "Verify identity", false, completeUnlock);
                    }
                }

                @Override
                public void onAuthenticationFailed() {
                    // System sheet shows retry feedback automatically.
                }
            });

            BiometricPrompt.PromptInfo.Builder infoBuilder = new BiometricPrompt.PromptInfo.Builder()
                    .setTitle("Verify identity")
                    .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                    .setNegativeButtonText(hasFallbackPin() ? "Use PIN" : LocaleController.getString(R.string.Cancel));

            try {
                if (prep.status == GateKeyStatus.READY && prep.cipher != null) {
                    prompt.authenticate(infoBuilder.build(), new BiometricPrompt.CryptoObject(prep.cipher));
                } else {
                    prompt.authenticate(infoBuilder.build());
                }
            } catch (Throwable e) {
                FileLog.e(e);
                authenticateWithDeviceCredentialFallback(fragmentActivity, parentFragment, completeUnlock);
            }
            return;
        }

        if (hasFallbackPin()) {
            showPinDialog(parentFragment, "Verify identity", false, completeUnlock);
        } else {
            authenticateWithDeviceCredentialFallback(fragmentActivity, parentFragment, completeUnlock);
        }
    }

    private void authenticateWithDeviceCredentialFallback(
            @NonNull FragmentActivity activity,
            @NonNull BaseFragment parentFragment,
            @NonNull Runnable onSuccess
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            int authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG | BiometricManager.Authenticators.DEVICE_CREDENTIAL;
            if (BiometricManager.from(activity).canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS) {
                Executor executor = ContextCompat.getMainExecutor(activity);
                BiometricPrompt prompt = new BiometricPrompt(activity, executor, new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(@NonNull BiometricPrompt.AuthenticationResult result) {
                        onSuccess.run();
                    }
                });
                BiometricPrompt.PromptInfo info = new BiometricPrompt.PromptInfo.Builder()
                        .setTitle("Verify identity")
                        .setAllowedAuthenticators(authenticators)
                        .build();
                try {
                    prompt.authenticate(info);
                    return;
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
        }
        // Device has neither strong biometrics nor lock screen credential: require creating a local PIN.
        showCreatePinDialog(parentFragment, onSuccess);
    }

    public void showPinDialog(
            @NonNull BaseFragment fragment,
            @NonNull String title,
            boolean rebindNotice,
            @NonNull Runnable onSuccess
    ) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(8), AndroidUtilities.dp(24), AndroidUtilities.dp(4));

        if (rebindNotice) {
            TextView msg = new TextView(context);
            msg.setText("New device biometrics were detected. Enter your fallback PIN to re-enable fingerprint unlock.");
            msg.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            msg.setTextColor(Theme.getColor(Theme.key_dialogTextGray3));
            container.addView(msg, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));
        }

        EditTextBoldCursor editText = new EditTextBoldCursor(context);
        editText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        editText.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        editText.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        editText.setHint("Vault PIN");
        editText.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        editText.setSingleLine(true);
        editText.setBackground(Theme.createEditTextDrawable(context, true));
        container.addView(editText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 40));

        TextView errorView = new TextView(context);
        errorView.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
        errorView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        errorView.setVisibility(View.GONE);
        container.addView(errorView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));

        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle(title);
        builder.setView(container);
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        builder.setPositiveButton(LocaleController.getString(R.string.OK), null);
        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(d -> {
            View positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (positive != null) {
                positive.setOnClickListener(v -> {
                    String entered = editText.getText() != null ? editText.getText().toString().trim() : "";
                    if (checkFallbackPin(entered)) {
                        dialog.dismiss();
                        onSuccess.run();
                    } else {
                        errorView.setText("Incorrect PIN");
                        errorView.setVisibility(View.VISIBLE);
                        AndroidUtilities.shakeView(editText);
                    }
                });
            }
            editText.requestFocus();
            AndroidUtilities.showKeyboard(editText);
        });
        fragment.showDialog(dialog);
    }

    public void showCreatePinDialog(@NonNull BaseFragment fragment, @Nullable Runnable onSaved) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(8), AndroidUtilities.dp(24), AndroidUtilities.dp(4));

        TextView msg = new TextView(context);
        msg.setText("Set a 4+ digit fallback PIN used if device fingerprints change or biometric hardware is unavailable.");
        msg.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        msg.setTextColor(Theme.getColor(Theme.key_dialogTextGray3));
        container.addView(msg, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        EditTextBoldCursor editText = new EditTextBoldCursor(context);
        editText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        editText.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        editText.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        editText.setHint("New PIN (4+ digits)");
        editText.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        editText.setSingleLine(true);
        editText.setBackground(Theme.createEditTextDrawable(context, true));
        container.addView(editText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 40));

        TextView errorView = new TextView(context);
        errorView.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
        errorView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        errorView.setVisibility(View.GONE);
        container.addView(errorView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));

        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle(hasFallbackPin() ? "Change Fallback PIN" : "Set Fallback PIN");
        builder.setView(container);
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        if (hasFallbackPin()) {
            builder.setNeutralButton("Clear PIN", (d, w) -> setFallbackPin(null));
        }
        builder.setPositiveButton(LocaleController.getString(R.string.Save), null);
        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(d -> {
            View positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (positive != null) {
                positive.setOnClickListener(v -> {
                    String entered = editText.getText() != null ? editText.getText().toString().trim() : "";
                    if (entered.length() < 4) {
                        errorView.setText("PIN must be at least 4 digits");
                        errorView.setVisibility(View.VISIBLE);
                        AndroidUtilities.shakeView(editText);
                        return;
                    }
                    setFallbackPin(entered);
                    dialog.dismiss();
                    if (onSaved != null) {
                        onSaved.run();
                    }
                });
            }
            editText.requestFocus();
            AndroidUtilities.showKeyboard(editText);
        });
        fragment.showDialog(dialog);
    }

    // ---- Hide / Unhide Operations & Zero-Leak Purge ----

    public void hideDialogs(@NonNull Collection<Long> dialogIds) {
        if (dialogIds.isEmpty()) {
            return;
        }
        ArrayList<Long> newlyHidden = new ArrayList<>();
        synchronized (lock) {
            HashSet<Long> next = new HashSet<>(hiddenDialogIds);
            for (Long id : dialogIds) {
                if (id != null && id != 0L && !DialogObject.isFolderDialogId(id) && next.add(id)) {
                    newlyHidden.add(id);
                }
            }
            if (newlyHidden.isEmpty()) {
                return;
            }
            hiddenDialogIds = Collections.unmodifiableSet(next);
            saveHiddenIdsLocked();
        }
        purgeExternalTraces(newlyHidden);
        if (muteAndArchiveOnServerEnabled) {
            for (long did : newlyHidden) {
                getNotificationsController().muteDialog(did, 0, true);
                getMessagesController().addDialogToFolder(did, 1, 0, 0);
            }
        }
        refreshAllSurfaces();
    }

    public void unhideDialogs(@NonNull Collection<Long> dialogIds) {
        if (dialogIds.isEmpty()) {
            return;
        }
        boolean changed = false;
        synchronized (lock) {
            HashSet<Long> next = new HashSet<>(hiddenDialogIds);
            for (Long id : dialogIds) {
                if (id != null && next.remove(id)) {
                    changed = true;
                }
            }
            if (!changed) {
                return;
            }
            hiddenDialogIds = Collections.unmodifiableSet(next);
            saveHiddenIdsLocked();
        }
        refreshAllSurfaces();
    }

    public void clearOnLogout() {
        synchronized (lock) {
            hiddenDialogIds = Collections.emptySet();
            vaultUnlocked = false;
            lastKnownHiddenUnreadCount = 0;
            hapticConsumedThisSession = false;
            pinHash = "";
            pinSalt = new byte[0];
            getPrefs().edit().clear().apply();
        }
    }

    private void purgeExternalTraces(@NonNull List<Long> newlyHidden) {
        List<String> shortcutIds = new ArrayList<>(newlyHidden.size() * 2);
        for (long did : newlyHidden) {
            getNotificationsController().purgeHiddenDialogNotifications(did);
            getMediaDataController().removePeer(did);
            shortcutIds.add("did3_" + did);
            shortcutIds.add("ndid_" + did);
        }
        try {
            ShortcutManagerCompat.removeDynamicShortcuts(ApplicationLoader.applicationContext, shortcutIds);
        } catch (Throwable e) {
            FileLog.e(e);
        }
        getMediaDataController().buildShortcuts();

        getMessagesStorage().getStorageQueue().postRunnable(() -> {
            for (long did : newlyHidden) {
                try {
                    getMessagesStorage().getDatabase().executeFast("DELETE FROM search_recent WHERE did = " + did).stepThis().dispose();
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
        });
    }

    private void refreshAllSurfaces() {
        AndroidUtilities.runOnUIThread(() -> {
            getMessagesController().sortDialogs(null);
            getMessagesController().getStoriesController().purgeHiddenStories();
            getMessagesController().checkArchiveFolder();
            getMessagesStorage().resetAllUnreadCounters(false);
            getNotificationsController().updateBadge();
            if (hideContactsAndCallsEnabled) {
                getContactsController().rebuildContactsSections();
            }
            getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);
            getNotificationCenter().postNotificationName(NotificationCenter.storiesUpdated);
            getNotificationCenter().postNotificationName(NotificationCenter.hiddenVaultStateChanged, vaultUnlocked);
            getNotificationCenter().postNotificationName(NotificationCenter.hiddenUnreadCounterChanged);
            updateHomeScreenWidgets();
        });
    }

    private void updateHomeScreenWidgets() {
        try {
            Context ctx = ApplicationLoader.applicationContext;
            AppWidgetManager mgr = AppWidgetManager.getInstance(ctx);
            if (mgr == null) {
                return;
            }
            int[] chatIds = mgr.getAppWidgetIds(new ComponentName(ctx, ChatsWidgetProvider.class));
            if (chatIds != null) {
                for (int id : chatIds) {
                    ChatsWidgetProvider.updateWidget(ctx, mgr, id);
                }
            }
            int[] contactIds = mgr.getAppWidgetIds(new ComponentName(ctx, ContactsWidgetProvider.class));
            if (contactIds != null) {
                for (int id : contactIds) {
                    ContactsWidgetProvider.updateWidget(ctx, mgr, id);
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }
}
