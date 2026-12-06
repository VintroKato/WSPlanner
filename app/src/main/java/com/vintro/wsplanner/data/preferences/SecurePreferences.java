package com.vintro.wsplanner.data.preferences;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;

import androidx.annotation.Nullable;

import com.vintro.wsplanner.utils.Logger;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.ProviderException;
import java.security.UnrecoverableKeyException;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

// lightweight hardware-backed encrypted shared preferences using android keystore (aes-256-gcm)
public class SecurePreferences implements SharedPreferences {

    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "wsplanner_master_key";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String FORMAT_V1_PREFIX = "v1:";
    private static final String HEALTH_CHECK_KEY = "__wsplanner_keystore_probe__";
    private static final String HEALTH_CHECK_PAYLOAD = "wsplanner_keystore_probe";
    private static final int GCM_IV_LENGTH = 12;
    private static final int GCM_TAG_LENGTH_BITS = 128;
    private static final int GCM_TAG_LENGTH_BYTES = GCM_TAG_LENGTH_BITS / 8;
    private static final int MIN_CIPHERTEXT_LENGTH = GCM_IV_LENGTH + GCM_TAG_LENGTH_BYTES;
    private static final long KEYSTORE_RETRY_DELAY_MS = 50L;

    private static final Object KEYSTORE_LOCK = new Object();
    private static final Object INSTANCES_LOCK = new Object();
    private static final Set<SecurePreferences> LIVE_INSTANCES =
            Collections.newSetFromMap(new WeakHashMap<>());

    private static final KeyProvider ANDROID_KEYSTORE_PROVIDER = new AndroidKeyStoreKeyProvider();

    private final SharedPreferences delegate;
    private final KeyProvider keyProvider;
    private final Object keyLock;
    private final Object writeLock = new Object();
    private final Map<String, CachedEntry> decryptedCache = new ConcurrentHashMap<>();
    private final Map<OnSharedPreferenceChangeListener, OnSharedPreferenceChangeListener> listenerWrappers =
            new IdentityHashMap<>();

    private volatile SecretKey cachedSecretKey;

    // abstraction over android keystore for production resilience and jvm unit testing
    interface KeyProvider {
        @Nullable
        SecretKey loadExistingKey() throws GeneralSecurityException, IOException;

        SecretKey generateKey() throws GeneralSecurityException, IOException;

        void deleteKey() throws GeneralSecurityException, IOException;

        default Cipher createCipher() throws GeneralSecurityException {
            return Cipher.getInstance(TRANSFORMATION);
        }
    }

    private static final class CachedEntry {
        final String encrypted;
        final String decrypted;

        CachedEntry(String encrypted, String decrypted) {
            this.encrypted = encrypted;
            this.decrypted = decrypted;
        }
    }

    private static final class AndroidKeyStoreKeyProvider implements KeyProvider {
        @Nullable
        @Override
        public SecretKey loadExistingKey() throws GeneralSecurityException, IOException {
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    KeyStore keyStore = KeyStore.getInstance(ANDROID_KEYSTORE);
                    keyStore.load(null);
                    if (!keyStore.containsAlias(KEY_ALIAS)) {
                        Logger.d("SecurePreferences.loadExistingKey", "Master key alias '" + KEY_ALIAS + "' not present in AndroidKeyStore");
                        return null;
                    }
                    java.security.Key loaded = keyStore.getKey(KEY_ALIAS, null);
                    if (loaded == null) {
                        Logger.w("SecurePreferences.loadExistingKey", "Keystore contains alias '" + KEY_ALIAS + "' but getKey returned null");
                        return null;
                    }
                    if (!(loaded instanceof SecretKey)) {
                        Logger.e("SecurePreferences.loadExistingKey", "Keystore entry for alias '" + KEY_ALIAS + "' has unexpected type: " + loaded.getClass().getSimpleName());
                        return null;
                    }
                    return (SecretKey) loaded;
                } catch (UnrecoverableKeyException e) {
                    Logger.e("SecurePreferences.loadExistingKey", "Master key in AndroidKeyStore is unrecoverable: " + Logger.formatException(e));
                    throw e;
                } catch (KeyStoreException | ProviderException | IOException e) {
                    if (attempt == 0) {
                        Logger.w("SecurePreferences.loadExistingKey", "Transient Keystore error loading key, retrying once: " + Logger.formatException(e));
                        sleepQuietly(KEYSTORE_RETRY_DELAY_MS);
                        continue;
                    }
                    Logger.e("SecurePreferences.loadExistingKey", "Failed to load master key after retry: " + Logger.formatException(e));
                    throw e;
                }
            }
            return null;
        }

        @Override
        public SecretKey generateKey() throws GeneralSecurityException, IOException {
            KeyStore keyStore = KeyStore.getInstance(ANDROID_KEYSTORE);
            keyStore.load(null);
            if (keyStore.containsAlias(KEY_ALIAS)) {
                try {
                    java.security.Key existing = keyStore.getKey(KEY_ALIAS, null);
                    if (existing instanceof SecretKey) {
                        return (SecretKey) existing;
                    }
                } catch (UnrecoverableKeyException e) {
                    Logger.w("SecurePreferences.generateKey", "Existing alias is unrecoverable while storage is empty; recreating key");
                }
                try {
                    keyStore.deleteEntry(KEY_ALIAS);
                } catch (Exception deleteErr) {
                    Logger.w("SecurePreferences.generateKey", "Could not delete stale key alias before regeneration: " + Logger.formatException(deleteErr));
                }
            }

            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    KeyGenerator keyGenerator = KeyGenerator.getInstance(
                            KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
                    KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                            KEY_ALIAS,
                            KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256)
                            .setRandomizedEncryptionRequired(true)
                            .build();
                    keyGenerator.init(spec);
                    SecretKey generated = keyGenerator.generateKey();
                    Logger.i("SecurePreferences.generateKey", "Generated new hardware-backed AES-256 master key in AndroidKeyStore");
                    return generated;
                } catch (ProviderException e) {
                    if (attempt == 0) {
                        Logger.w("SecurePreferences.generateKey", "Transient ProviderException during key generation, cleaning alias and retrying once: " + Logger.formatException(e));
                        try {
                            KeyStore cleanupStore = KeyStore.getInstance(ANDROID_KEYSTORE);
                            cleanupStore.load(null);
                            if (cleanupStore.containsAlias(KEY_ALIAS)) {
                                cleanupStore.deleteEntry(KEY_ALIAS);
                            }
                        } catch (Exception cleanupErr) {
                            Logger.w("SecurePreferences.generateKey", "Could not clean up alias during retry: " + Logger.formatException(cleanupErr));
                        }
                        sleepQuietly(KEYSTORE_RETRY_DELAY_MS);
                        continue;
                    }
                    Logger.e("SecurePreferences.generateKey", "Master key generation failed after retry: " + Logger.formatException(e));
                    throw e;
                }
            }
            throw new ProviderException("Failed to generate AES-256 master key in AndroidKeyStore");
        }

        @Override
        public void deleteKey() throws GeneralSecurityException, IOException {
            KeyStore keyStore = KeyStore.getInstance(ANDROID_KEYSTORE);
            keyStore.load(null);
            if (keyStore.containsAlias(KEY_ALIAS)) {
                keyStore.deleteEntry(KEY_ALIAS);
                Logger.i("SecurePreferences.deleteMasterKey", "Deleted AndroidKeyStore master key alias");
            }
        }
    }

    private SecurePreferences(SharedPreferences delegate, KeyProvider keyProvider, Object keyLock, boolean trackGlobally) {
        this.delegate = delegate;
        this.keyProvider = keyProvider;
        this.keyLock = keyLock;
        if (trackGlobally) {
            synchronized (INSTANCES_LOCK) {
                LIVE_INSTANCES.add(this);
            }
        }
    }

    // create or return secure preferences instance backed by android keystore
    public static SecurePreferences create(Context context, String name) throws GeneralSecurityException, IOException {
        SharedPreferences delegate = context.getApplicationContext().getSharedPreferences(name, Context.MODE_PRIVATE);
        SecurePreferences prefs = new SecurePreferences(delegate, ANDROID_KEYSTORE_PROVIDER, KEYSTORE_LOCK, true);
        prefs.initializeKeyIfSafe();
        return prefs;
    }

    // package-private factory for unit testing with custom keystore provider
    static SecurePreferences createForTest(SharedPreferences delegate, KeyProvider keyProvider) throws GeneralSecurityException, IOException {
        SecurePreferences prefs = new SecurePreferences(delegate, keyProvider, new Object(), false);
        prefs.initializeKeyIfSafe();
        return prefs;
    }

    // load existing master key or generate one only when no encrypted entries exist on disk
    private void initializeKeyIfSafe() throws GeneralSecurityException, IOException {
        synchronized (keyLock) {
            SecretKey existing = null;
            try {
                existing = keyProvider.loadExistingKey();
            } catch (UnrecoverableKeyException | KeyPermanentlyInvalidatedException e) {
                if (hasStoredEntries()) {
                    cachedSecretKey = null;
                    Logger.e("SecurePreferences.initializeKeyIfSafe", "Master key is unrecoverable while encrypted entries exist on disk: " + Logger.formatException(e));
                    return;
                }
                Logger.w("SecurePreferences.initializeKeyIfSafe", "Master key is unrecoverable on empty storage; regenerating fresh key");
            }

            if (existing != null) {
                cachedSecretKey = existing;
                return;
            }

            if (hasStoredEntries()) {
                cachedSecretKey = null;
                Logger.e("SecurePreferences.initializeKeyIfSafe", "Master key is missing while encrypted entries already exist; refusing to silently regenerate key");
                return;
            }

            cachedSecretKey = keyProvider.generateKey();
        }
    }

    private boolean hasStoredEntries() {
        Map<String, ?> all = delegate.getAll();
        return all != null && !all.isEmpty();
    }

    // clear in-memory decrypted secrets for this instance
    public void clearDecryptedCache() {
        decryptedCache.clear();
    }

    // clear cached key handle and decrypted values for this instance
    public void clearInstanceCache() {
        cachedSecretKey = null;
        decryptedCache.clear();
    }

    // clear cached keystore keys and decrypted values across all active instances
    public static void clearKeyCache() {
        Logger.d("SecurePreferences.clearKeyCache", "Clearing cached master key handles and decrypted entries");
        synchronized (INSTANCES_LOCK) {
            for (SecurePreferences instance : LIVE_INSTANCES) {
                if (instance != null) {
                    instance.clearInstanceCache();
                }
            }
        }
    }

    // delete master key alias from keystore so emergency recovery can generate a fresh key
    public static void deleteMasterKey() {
        clearKeyCache();
        synchronized (KEYSTORE_LOCK) {
            try {
                ANDROID_KEYSTORE_PROVIDER.deleteKey();
            } catch (Exception e) {
                Logger.e("SecurePreferences.deleteMasterKey", "Failed to delete AndroidKeyStore key alias: " + Logger.formatException(e));
            }
        }
    }

    // check whether raw delegate preferences contain an entry regardless of decryptability
    public boolean hasRawKey(String key) {
        return delegate.contains(key);
    }

    // verify keystore can actively encrypt and decrypt a probe payload and read stored entries
    public boolean verifyRoundTrip() {
        String encrypted = encryptInternal(HEALTH_CHECK_KEY, HEALTH_CHECK_PAYLOAD, false);
        if (encrypted == null) {
            Logger.e("SecurePreferences.verifyRoundTrip", "Round-trip health check failed during probe encryption");
            return false;
        }
        String decrypted = decrypt(HEALTH_CHECK_KEY, encrypted);
        if (!HEALTH_CHECK_PAYLOAD.equals(decrypted)) {
            Logger.e("SecurePreferences.verifyRoundTrip", "Round-trip health check failed: decrypted probe did not match expected payload");
            return false;
        }

        // detect key mismatch or backup restore corruption when stored entries exist on disk
        Map<String, ?> all = delegate.getAll();
        if (all != null && !all.isEmpty()) {
            int stringEntries = 0;
            int readableEntries = 0;
            for (Map.Entry<String, ?> entry : all.entrySet()) {
                if (entry.getValue() instanceof String) {
                    stringEntries++;
                    if (decrypt(entry.getKey(), (String) entry.getValue()) != null) {
                        readableEntries++;
                    }
                }
            }
            if (stringEntries > 0 && readableEntries == 0) {
                Logger.e("SecurePreferences.verifyRoundTrip", "None of " + stringEntries + " stored encrypted entries could be decrypted");
                return false;
            }
            if (readableEntries < stringEntries) {
                Logger.w("SecurePreferences.verifyRoundTrip", "Partial decryption mismatch: " + readableEntries + "/" + stringEntries + " stored entries readable");
            }
        }
        Logger.d("SecurePreferences.verifyRoundTrip", "Keystore round-trip health check passed");
        return true;
    }

    // upgrade legacy v0 entries without aad into v1 aad-bound ciphertext in place
    public int migrateLegacyEntries() {
        Map<String, ?> all = delegate.getAll();
        if (all == null || all.isEmpty()) {
            return 0;
        }

        Map<String, String> legacyRawEntries = new LinkedHashMap<>();
        for (Map.Entry<String, ?> entry : all.entrySet()) {
            Object val = entry.getValue();
            if (val instanceof String) {
                String raw = (String) val;
                if (!raw.startsWith(FORMAT_V1_PREFIX)) {
                    legacyRawEntries.put(entry.getKey(), raw);
                }
            }
        }
        if (legacyRawEntries.isEmpty()) {
            return 0;
        }

        Map<String, CachedEntry> upgraded = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : legacyRawEntries.entrySet()) {
            String key = entry.getKey();
            String decrypted = decrypt(key, entry.getValue());
            if (decrypted == null) {
                Logger.w("SecurePreferences.migrateLegacyEntries", "Skipping unreadable legacy entry for key '" + key + "'");
                continue;
            }
            String reEncrypted = encryptInternal(key, decrypted, false);
            if (reEncrypted == null) {
                Logger.w("SecurePreferences.migrateLegacyEntries", "Failed to re-encrypt legacy entry for key '" + key + "'");
                continue;
            }
            upgraded.put(key, new CachedEntry(reEncrypted, decrypted));
        }

        if (upgraded.isEmpty()) {
            return 0;
        }

        synchronized (writeLock) {
            Editor target = delegate.edit();
            int migratedCount = 0;
            for (Map.Entry<String, CachedEntry> entry : upgraded.entrySet()) {
                String key = entry.getKey();
                // only replace if delegate still holds the exact legacy ciphertext we read
                String currentRaw = getRawStringSafe(key);
                String expectedLegacy = legacyRawEntries.get(key);
                if (expectedLegacy != null && expectedLegacy.equals(currentRaw)) {
                    target.putString(key, entry.getValue().encrypted);
                    migratedCount++;
                }
            }
            if (migratedCount == 0) {
                return 0;
            }
            if (target.commit()) {
                for (Map.Entry<String, CachedEntry> entry : upgraded.entrySet()) {
                    String currentRaw = getRawStringSafe(entry.getKey());
                    if (entry.getValue().encrypted.equals(currentRaw)) {
                        decryptedCache.put(entry.getKey(), entry.getValue());
                    }
                }
                Logger.i("SecurePreferences.migrateLegacyEntries", "Migrated " + migratedCount + " legacy secure entries to v1 AAD format");
                return migratedCount;
            }
            Logger.w("SecurePreferences.migrateLegacyEntries", "Failed to commit migrated v1 entries");
            return 0;
        }
    }

    // load existing master key without ever generating a new one
    @Nullable
    private SecretKey getExistingKey() throws GeneralSecurityException, IOException {
        SecretKey key = cachedSecretKey;
        if (key != null) {
            return key;
        }
        synchronized (keyLock) {
            if (cachedSecretKey == null) {
                cachedSecretKey = keyProvider.loadExistingKey();
            }
            return cachedSecretKey;
        }
    }

    // load existing key or generate a fresh one strictly when storage has no existing entries
    @Nullable
    private SecretKey getOrCreateKeyForWrite() throws GeneralSecurityException, IOException {
        SecretKey key = getExistingKey();
        if (key != null) {
            return key;
        }
        synchronized (keyLock) {
            if (cachedSecretKey != null) {
                return cachedSecretKey;
            }
            SecretKey loaded = keyProvider.loadExistingKey();
            if (loaded != null) {
                cachedSecretKey = loaded;
                return loaded;
            }
            if (hasStoredEntries()) {
                Logger.e("SecurePreferences.getOrCreateKeyForWrite", "Refusing to regenerate missing master key while encrypted entries exist");
                return null;
            }
            cachedSecretKey = keyProvider.generateKey();
            return cachedSecretKey;
        }
    }

    private static byte[] buildAad(@Nullable String key) {
        String aadSource = FORMAT_V1_PREFIX + (key != null ? key : "");
        return aadSource.getBytes(StandardCharsets.UTF_8);
    }

    // encrypt plaintext using aes-gcm with random iv and key-bound aad
    @Nullable
    private String encryptInternal(@Nullable String key, @Nullable String plainText, boolean allowCreateWhenEmpty) {
        if (plainText == null) return null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                SecretKey secretKey = allowCreateWhenEmpty ? getOrCreateKeyForWrite() : getExistingKey();
                if (secretKey == null) {
                    Logger.e("SecurePreferences.encrypt", "Encryption aborted because master key is unavailable");
                    return null;
                }
                Cipher cipher = keyProvider.createCipher();
                cipher.init(Cipher.ENCRYPT_MODE, secretKey);
                byte[] iv = cipher.getIV();
                if (iv == null || iv.length != GCM_IV_LENGTH) {
                    Logger.e("SecurePreferences.encrypt", "Encryption aborted due to invalid GCM IV length: " + (iv == null ? "null" : iv.length));
                    return null;
                }
                cipher.updateAAD(buildAad(key));
                byte[] cipherText = cipher.doFinal(plainText.getBytes(StandardCharsets.UTF_8));
                if (cipherText == null || cipherText.length < GCM_TAG_LENGTH_BYTES) {
                    Logger.e("SecurePreferences.encrypt", "Encryption produced truncated ciphertext");
                    return null;
                }

                ByteBuffer buffer = ByteBuffer.allocate(iv.length + cipherText.length);
                buffer.put(iv);
                buffer.put(cipherText);
                return FORMAT_V1_PREFIX + Base64.getEncoder().encodeToString(buffer.array());
            } catch (KeyPermanentlyInvalidatedException e) {
                cachedSecretKey = null;
                Logger.e("SecurePreferences.encrypt", "Master key permanently invalidated: " + Logger.formatException(e));
                return null;
            } catch (InvalidKeyException | UnrecoverableKeyException | KeyStoreException | ProviderException | IOException e) {
                cachedSecretKey = null;
                if (attempt == 0) {
                    Logger.w("SecurePreferences.encrypt", "Transient Keystore error encrypting key '" + key + "', retrying once: " + Logger.formatException(e));
                    sleepQuietly(KEYSTORE_RETRY_DELAY_MS);
                    continue;
                }
                Logger.e("SecurePreferences.encrypt", "Encryption failed after retry for key '" + key + "': " + Logger.formatException(e));
                return null;
            } catch (GeneralSecurityException | RuntimeException e) {
                Logger.e("SecurePreferences.encrypt", "Encryption failed for key '" + key + "': " + Logger.formatException(e));
                return null;
            }
        }
        return null;
    }

    // decrypt v1 aad-bound or legacy v0 payload without regenerating a missing key
    @Nullable
    private String decrypt(@Nullable String key, @Nullable String storedValue) {
        if (storedValue == null) return null;

        boolean isV1 = storedValue.startsWith(FORMAT_V1_PREFIX);
        String base64Payload = isV1 ? storedValue.substring(FORMAT_V1_PREFIX.length()) : storedValue;

        byte[] combined;
        try {
            combined = Base64.getDecoder().decode(base64Payload.trim());
        } catch (IllegalArgumentException e) {
            Logger.w("SecurePreferences.decrypt", "Invalid Base64 ciphertext for key '" + key + "'");
            return null;
        }

        if (combined == null || combined.length < MIN_CIPHERTEXT_LENGTH) {
            Logger.w("SecurePreferences.decrypt", "Stored ciphertext for key '" + key + "' is shorter than minimum AES-GCM length (" + (combined == null ? 0 : combined.length) + " bytes)");
            return null;
        }

        ByteBuffer buffer = ByteBuffer.wrap(combined);
        byte[] iv = new byte[GCM_IV_LENGTH];
        buffer.get(iv);
        byte[] cipherText = new byte[buffer.remaining()];
        buffer.get(cipherText);

        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                SecretKey secretKey = getExistingKey();
                if (secretKey == null) {
                    Logger.e("SecurePreferences.decrypt", "Decryption aborted because master key is missing");
                    return null;
                }
                Cipher cipher = keyProvider.createCipher();
                cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));
                if (isV1) {
                    cipher.updateAAD(buildAad(key));
                }
                byte[] plainBytes = cipher.doFinal(cipherText);
                return new String(plainBytes, StandardCharsets.UTF_8);
            } catch (AEADBadTagException e) {
                Logger.w("SecurePreferences.decrypt", "GCM authentication tag verification failed for key '" + key + "'");
                return null;
            } catch (KeyPermanentlyInvalidatedException e) {
                cachedSecretKey = null;
                Logger.e("SecurePreferences.decrypt", "Master key permanently invalidated: " + Logger.formatException(e));
                return null;
            } catch (InvalidKeyException | UnrecoverableKeyException | KeyStoreException | ProviderException | IOException e) {
                cachedSecretKey = null;
                if (attempt == 0) {
                    Logger.w("SecurePreferences.decrypt", "Transient Keystore error decrypting key '" + key + "', retrying once: " + Logger.formatException(e));
                    sleepQuietly(KEYSTORE_RETRY_DELAY_MS);
                    continue;
                }
                Logger.e("SecurePreferences.decrypt", "Decryption failed after retry for key '" + key + "': " + Logger.formatException(e));
                return null;
            } catch (GeneralSecurityException | RuntimeException e) {
                Logger.e("SecurePreferences.decrypt", "Decryption failed for key '" + key + "': " + Logger.formatException(e));
                return null;
            }
        }
        return null;
    }

    @Nullable
    private String getRawStringSafe(String key) {
        try {
            return delegate.getString(key, null);
        } catch (ClassCastException e) {
            Logger.w("SecurePreferences.getRawStringSafe", "Unexpected non-String preference value for key '" + key + "'");
            return null;
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public Map<String, ?> getAll() {
        Map<String, ?> all = delegate.getAll();
        Map<String, Object> result = new HashMap<>();
        if (all == null) {
            return result;
        }
        for (Map.Entry<String, ?> entry : all.entrySet()) {
            String key = entry.getKey();
            Object rawValue = entry.getValue();
            if (rawValue instanceof String) {
                String decrypted = getString(key, null);
                if (decrypted != null) {
                    result.put(key, decrypted);
                } else {
                    Logger.w("SecurePreferences.getAll", "Skipping unreadable encrypted entry for key '" + key + "'");
                }
            } else {
                Logger.w("SecurePreferences.getAll", "Skipping non-String entry for key '" + key + "'");
            }
        }
        return result;
    }

    @Nullable
    @Override
    public String getString(String key, @Nullable String defValue) {
        if (key == null) {
            return defValue;
        }
        String encrypted = getRawStringSafe(key);
        if (encrypted == null) {
            decryptedCache.remove(key);
            return defValue;
        }
        CachedEntry cached = decryptedCache.get(key);
        if (cached != null && encrypted.equals(cached.encrypted)) {
            return cached.decrypted;
        }
        String decrypted = decrypt(key, encrypted);
        if (decrypted != null) {
            decryptedCache.put(key, new CachedEntry(encrypted, decrypted));
            return decrypted;
        }
        decryptedCache.remove(key);
        return defValue;
    }

    @Nullable
    @Override
    public Set<String> getStringSet(String key, @Nullable Set<String> defValues) {
        Logger.e("SecurePreferences.getStringSet", "Unsupported getStringSet called for key '" + key + "'");
        throw new UnsupportedOperationException("StringSet is not supported in SecurePreferences");
    }

    @Override
    public int getInt(String key, int defValue) {
        String val = getString(key, null);
        if (val == null) return defValue;
        try {
            return Integer.parseInt(val);
        } catch (NumberFormatException e) {
            Logger.w("SecurePreferences.getInt", "Stored value for key '" + key + "' is not a valid int");
            return defValue;
        }
    }

    @Override
    public long getLong(String key, long defValue) {
        String val = getString(key, null);
        if (val == null) return defValue;
        try {
            return Long.parseLong(val);
        } catch (NumberFormatException e) {
            Logger.w("SecurePreferences.getLong", "Stored value for key '" + key + "' is not a valid long");
            return defValue;
        }
    }

    @Override
    public float getFloat(String key, float defValue) {
        String val = getString(key, null);
        if (val == null) return defValue;
        try {
            return Float.parseFloat(val);
        } catch (NumberFormatException e) {
            Logger.w("SecurePreferences.getFloat", "Stored value for key '" + key + "' is not a valid float");
            return defValue;
        }
    }

    @Override
    public boolean getBoolean(String key, boolean defValue) {
        String val = getString(key, null);
        if (val == null) return defValue;
        return Boolean.parseBoolean(val);
    }

    @Override
    public boolean contains(String key) {
        return getString(key, null) != null;
    }

    @Override
    public Editor edit() {
        return new SecureEditor();
    }

    @Override
    public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        if (listener == null) {
            return;
        }
        synchronized (listenerWrappers) {
            if (listenerWrappers.containsKey(listener)) {
                return;
            }
            OnSharedPreferenceChangeListener wrapper =
                    (sharedPreferences, key) -> listener.onSharedPreferenceChanged(SecurePreferences.this, key);
            listenerWrappers.put(listener, wrapper);
            delegate.registerOnSharedPreferenceChangeListener(wrapper);
        }
    }

    @Override
    public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        if (listener == null) {
            return;
        }
        synchronized (listenerWrappers) {
            OnSharedPreferenceChangeListener wrapper = listenerWrappers.remove(listener);
            if (wrapper != null) {
                delegate.unregisterOnSharedPreferenceChangeListener(wrapper);
            }
        }
    }

    // atomic editor that stages encrypted changes and updates cache only on commit or apply
    private class SecureEditor implements Editor {
        private final Map<String, CachedEntry> pendingPuts = new LinkedHashMap<>();
        private final Set<String> pendingRemovals = new HashSet<>();
        private boolean clearPending = false;
        private boolean hasWriteFailure = false;

        @Override
        public Editor putString(String key, @Nullable String value) {
            if (key == null) {
                return this;
            }
            if (value == null) {
                pendingPuts.remove(key);
                pendingRemovals.add(key);
            } else {
                String encrypted = encryptInternal(key, value, true);
                if (encrypted != null) {
                    pendingRemovals.remove(key);
                    pendingPuts.put(key, new CachedEntry(encrypted, value));
                } else {
                    hasWriteFailure = true;
                    Logger.e("SecurePreferences.putString", "Failed to encrypt value for key '" + key + "'; aborting edit batch to preserve existing data");
                }
            }
            return this;
        }

        @Override
        public Editor putStringSet(String key, @Nullable Set<String> values) {
            Logger.e("SecurePreferences.putStringSet", "Unsupported putStringSet called for key '" + key + "'");
            throw new UnsupportedOperationException("StringSet is not supported in SecurePreferences");
        }

        @Override
        public Editor putInt(String key, int value) {
            return putString(key, String.valueOf(value));
        }

        @Override
        public Editor putLong(String key, long value) {
            return putString(key, String.valueOf(value));
        }

        @Override
        public Editor putFloat(String key, float value) {
            return putString(key, String.valueOf(value));
        }

        @Override
        public Editor putBoolean(String key, boolean value) {
            return putString(key, String.valueOf(value));
        }

        @Override
        public Editor remove(String key) {
            if (key == null) {
                return this;
            }
            pendingPuts.remove(key);
            pendingRemovals.add(key);
            return this;
        }

        @Override
        public Editor clear() {
            clearPending = true;
            pendingPuts.clear();
            pendingRemovals.clear();
            return this;
        }

        private Editor buildDelegateEditor() {
            Editor target = delegate.edit();
            if (clearPending) {
                target.clear();
            }
            for (String removedKey : pendingRemovals) {
                target.remove(removedKey);
            }
            for (Map.Entry<String, CachedEntry> entry : pendingPuts.entrySet()) {
                target.putString(entry.getKey(), entry.getValue().encrypted);
            }
            return target;
        }

        private void applyPendingToCacheLocked() {
            if (clearPending) {
                decryptedCache.clear();
            }
            for (String removedKey : pendingRemovals) {
                decryptedCache.remove(removedKey);
            }
            for (Map.Entry<String, CachedEntry> entry : pendingPuts.entrySet()) {
                decryptedCache.put(entry.getKey(), entry.getValue());
            }
        }

        @Override
        public boolean commit() {
            synchronized (writeLock) {
                if (hasWriteFailure) {
                    Logger.e("SecurePreferences.commit", "Commit aborted because an encryption error occurred in this edit batch");
                    return false;
                }
                boolean committed = buildDelegateEditor().commit();
                if (committed) {
                    applyPendingToCacheLocked();
                }
                return committed;
            }
        }

        @Override
        public void apply() {
            synchronized (writeLock) {
                if (hasWriteFailure) {
                    Logger.e("SecurePreferences.apply", "Apply aborted because an encryption error occurred in this edit batch");
                    return;
                }
                buildDelegateEditor().apply();
                applyPendingToCacheLocked();
            }
        }
    }
}
