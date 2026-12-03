package com.ewert.prayer;

import android.app.Activity;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Private, fingerprint-locked, encrypted store.
 *
 * A random 256-bit data key encrypts the private entries (AES-GCM). That data key is itself
 * encrypted by a key that lives in the Android Keystore (hardware-backed where the phone has it),
 * can never be exported, and can only be used right after a successful strong-biometric
 * (fingerprint) check. Adding a new fingerprint permanently invalidates it. Files are kept in
 * the app's no-backup folder, so they are never included in Google or Drive backups.
 */
class Vault {
    interface Listener {
        void onUnlocked(String json);
        void onError(String message, boolean invalidated, boolean cancelled);
    }

    private static final String ALIAS = "pj_private_v1";
    private final Activity act;
    private final File keyFile, dataFile;
    private byte[] dek; // data key: only in memory while unlocked
    private CancellationSignal cancel;

    Vault(Activity act) {
        this.act = act;
        File dir = act.getNoBackupFilesDir();
        keyFile = new File(dir, "private.key");
        dataFile = new File(dir, "private.bin");
    }

    boolean isSetUp() { return keyFile.exists(); }
    boolean isUnlocked() { return dek != null; }

    /** 0 = ready, 1 = no fingerprint enrolled, 2 = no fingerprint hardware/unsupported. */
    int biometricStatus() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                BiometricManager bm = act.getSystemService(BiometricManager.class);
                int r = bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG);
                if (r == BiometricManager.BIOMETRIC_SUCCESS) return 0;
                if (r == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED) return 1;
                return 2;
            } else if (Build.VERSION.SDK_INT >= 29) {
                BiometricManager bm = act.getSystemService(BiometricManager.class);
                int r = bm.canAuthenticate();
                if (r == BiometricManager.BIOMETRIC_SUCCESS) return 0;
                if (r == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED) return 1;
                return 2;
            }
            return 0;
        } catch (Exception e) { return 2; }
    }

    private SecretKey keystoreKey(boolean create) throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) return (SecretKey) ks.getKey(ALIAS, null);
        if (!create) return null;
        KeyGenParameterSpec.Builder b = new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                .setInvalidatedByBiometricEnrollment(true);
        if (Build.VERSION.SDK_INT >= 30) b.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG);
        else b.setUserAuthenticationValidityDurationSeconds(-1);
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(b.build());
        return kg.generateKey();
    }

    /** Shows the fingerprint prompt; on success the data key is unwrapped (or created) and entries decrypted. */
    void unlock(final Listener l) {
        try {
            final boolean setup = !isSetUp();
            if (setup) { deleteKey(); dataFile.delete(); }
            SecretKey k = keystoreKey(true);
            final Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            final byte[] wrapped;
            if (setup) {
                c.init(Cipher.ENCRYPT_MODE, k);
                wrapped = null;
            } else {
                byte[] all = read(keyFile);
                ByteBuffer bb = ByteBuffer.wrap(all);
                byte[] iv = new byte[bb.get()];
                bb.get(iv);
                wrapped = new byte[bb.remaining()];
                bb.get(wrapped);
                c.init(Cipher.DECRYPT_MODE, k, new GCMParameterSpec(128, iv));
            }
            BiometricPrompt.Builder pb = new BiometricPrompt.Builder(act)
                    .setTitle("Private prayer")
                    .setSubtitle(setup ? "Set up your private area with your fingerprint" : "Unlock with your fingerprint")
                    .setNegativeButton("Cancel", act.getMainExecutor(), (d, w) -> l.onError("Cancelled", false, true));
            if (Build.VERSION.SDK_INT >= 30) pb.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG);
            cancel = new CancellationSignal();
            pb.build().authenticate(new BiometricPrompt.CryptoObject(c), cancel, act.getMainExecutor(),
                    new BiometricPrompt.AuthenticationCallback() {
                        @Override
                        public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) {
                            try {
                                Cipher ok = r.getCryptoObject().getCipher();
                                if (setup) {
                                    byte[] fresh = new byte[32];
                                    new SecureRandom().nextBytes(fresh);
                                    byte[] w = ok.doFinal(fresh);
                                    byte[] iv = ok.getIV();
                                    ByteBuffer out = ByteBuffer.allocate(1 + iv.length + w.length);
                                    out.put((byte) iv.length).put(iv).put(w);
                                    write(keyFile, out.array());
                                    dek = fresh;
                                    save("{\"v\":1,\"entries\":[]}");
                                } else {
                                    dek = ok.doFinal(wrapped);
                                }
                                l.onUnlocked(load());
                            } catch (Exception e) {
                                lock();
                                l.onError("Could not open the private area: " + e.getMessage(), false, false);
                            }
                        }

                        @Override
                        public void onAuthenticationError(int code, CharSequence msg) {
                            boolean cancelled = code == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED || code == BiometricPrompt.BIOMETRIC_ERROR_CANCELED;
                            l.onError(String.valueOf(msg), false, cancelled);
                        }
                    });
        } catch (KeyPermanentlyInvalidatedException e) {
            l.onError("Your phone's fingerprints changed, so for your protection the private area's lock was permanently sealed.", true, false);
        } catch (Exception e) {
            l.onError("Could not start the fingerprint check: " + e.getMessage(), false, false);
        }
    }

    private String load() throws Exception {
        if (!dataFile.exists()) return "{\"v\":1,\"entries\":[]}";
        byte[] all = read(dataFile);
        ByteBuffer bb = ByteBuffer.wrap(all);
        byte[] iv = new byte[bb.get()];
        bb.get(iv);
        byte[] ct = new byte[bb.remaining()];
        bb.get(ct);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(dek, "AES"), new GCMParameterSpec(128, iv));
        return new String(c.doFinal(ct), StandardCharsets.UTF_8);
    }

    /** Encrypts and stores the entries. Only works while unlocked. */
    boolean save(String json) {
        if (dek == null) return false;
        try {
            byte[] iv = new byte[12];
            new SecureRandom().nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(dek, "AES"), new GCMParameterSpec(128, iv));
            byte[] ct = c.doFinal(json.getBytes(StandardCharsets.UTF_8));
            ByteBuffer out = ByteBuffer.allocate(1 + iv.length + ct.length);
            out.put((byte) iv.length).put(iv).put(ct);
            write(dataFile, out.array());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    void lock() {
        if (cancel != null) { try { cancel.cancel(); } catch (Exception ignored) { } cancel = null; }
        if (dek != null) { Arrays.fill(dek, (byte) 0); dek = null; }
    }

    /** Erases everything in the private area and its key. */
    void reset() {
        lock();
        wipe(dataFile);
        wipe(keyFile);
        deleteKey();
    }

    private void deleteKey() {
        try { KeyStore ks = KeyStore.getInstance("AndroidKeyStore"); ks.load(null); ks.deleteEntry(ALIAS); } catch (Exception ignored) { }
    }

    private static void wipe(File f) {
        try {
            if (f.exists()) {
                byte[] z = new byte[(int) f.length()];
                try (FileOutputStream o = new FileOutputStream(f)) { o.write(z); o.getFD().sync(); }
            }
        } catch (Exception ignored) { }
        f.delete();
    }

    private static byte[] read(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int off = 0, n;
            while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
            return b;
        }
    }

    private static void write(File f, byte[] data) throws Exception {
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(data); o.getFD().sync(); }
        if (!tmp.renameTo(f)) throw new Exception("could not save");
    }
}
