package io.flutter.plugins.localauth;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.security.keystore.UserNotAuthenticatedException;
import android.util.Base64;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.FragmentActivity;

import java.security.KeyStore;
import java.util.concurrent.Executor;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

/**
 * Implements compliance requirement 4.8: biometric authentication must be backed by a
 * cryptographic operation against a key held in the Android Keystore / TEE, rather than a
 * plain boolean returned by an authentication API.
 *
 * Mirrors the four steps from your manager's screenshots:
 *   1. generateKeyIfNeeded() -> creates the Keystore key, locked to biometric auth
 *   2. getLockedCipher()     -> prepares the cipher, expected to be inert until unlocked
 *   3. authenticate()        -> shows the real BiometricPrompt tied to that cipher
 *   4. onAuthenticationSucceeded -> uses the unlocked cipher, which is the actual proof
 */
public class CryptoAuthHelper {

    private static final String KEY_ALIAS = "ekyc_biometric_key";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String TRANSFORMATION =
            KeyProperties.KEY_ALGORITHM_AES + "/" +
            KeyProperties.BLOCK_MODE_GCM + "/" +
            KeyProperties.ENCRYPTION_PADDING_NONE;

    /** Callback shape returned to the plugin, then serialized back to Dart. */
    public interface ResultCallback {
        void onResult(boolean success, String encryptedTokenBase64, String error);
    }

    private final FragmentActivity activity;

    public CryptoAuthHelper(FragmentActivity activity) {
        this.activity = activity;
    }

    /** Step 1 — generate the key once. Safe to call every launch; no-op if it exists. */
    private void generateKeyIfNeeded() throws Exception {
        KeyStore keyStore = KeyStore.getInstance(ANDROID_KEYSTORE);
        keyStore.load(null);
        if (keyStore.containsAlias(KEY_ALIAS)) {
            return;
        }

        KeyGenerator keyGenerator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);

        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(true) // the core of requirement 4.8
                .setInvalidatedByBiometricEnrollment(true) // new fingerprint -> key dies
                .build();

        keyGenerator.init(spec);
        keyGenerator.generateKey();
    }

    /** Step 2 — prepare the (locked) cipher. */
    private Cipher getLockedCipher() throws Exception {
        generateKeyIfNeeded();
        KeyStore keyStore = KeyStore.getInstance(ANDROID_KEYSTORE);
        keyStore.load(null);
        SecretKey key = (SecretKey) keyStore.getKey(KEY_ALIAS, null);

        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        try {
            cipher.init(Cipher.ENCRYPT_MODE, key);
            // rare: a valid auth window already existed
        } catch (UserNotAuthenticatedException e) {
            // expected: cipher exists but is inert until BiometricPrompt unlocks it
        }
        return cipher;
    }

    /**
     * Steps 3 & 4 — launches the real prompt bound to the cipher, and on success proves the
     * unlock was real by using the returned cipher to encrypt a session-scoped payload.
     */
    public void authenticate(
            String title,
            String subtitle,
            String negativeButtonText,
            byte[] sessionPayload,
            ResultCallback callback) {

        Cipher cipher;
        try {
            cipher = getLockedCipher();
        } catch (Exception e) {
            callback.onResult(false, null, "Could not prepare the Keystore cipher: " + e.getMessage());
            return;
        }

        Executor executor = ContextCompat.getMainExecutor(activity);

        BiometricPrompt biometricPrompt = new BiometricPrompt(
                activity,
                executor,
                new BiometricPrompt.AuthenticationCallback() {

                    @Override
                    public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                        BiometricPrompt.CryptoObject cryptoObject = result.getCryptoObject();
                        Cipher unlockedCipher = cryptoObject != null ? cryptoObject.getCipher() : null;

                        if (unlockedCipher == null) {
                            callback.onResult(false, null, "No crypto object returned");
                            return;
                        }
                        try {
                            // The one line that actually proves the unlock was real.
                            // If this was forged, doFinal() throws here - no way around it.
                            byte[] encrypted = unlockedCipher.doFinal(sessionPayload);
                            String encoded = Base64.encodeToString(encrypted, Base64.NO_WRAP);
                            callback.onResult(true, encoded, null);
                        } catch (Exception e) {
                            callback.onResult(false, null, "Cryptographic proof failed: " + e.getMessage());
                        }
                    }

                    @Override
                    public void onAuthenticationError(int errorCode, CharSequence errString) {
                        callback.onResult(false, null, errorCode + ": " + errString);
                    }

                    @Override
                    public void onAuthenticationFailed() {
                        // A single failed attempt (e.g. wrong finger) - prompt stays open,
                        // don't call the callback yet.
                    }
                });

        BiometricPrompt.PromptInfo promptInfo = new BiometricPrompt.PromptInfo.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setNegativeButtonText(negativeButtonText)
                .build();

        biometricPrompt.authenticate(promptInfo, new BiometricPrompt.CryptoObject(cipher));
    }
}
