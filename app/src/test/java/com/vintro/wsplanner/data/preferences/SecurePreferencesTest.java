package com.vintro.wsplanner.data.preferences;

import android.content.SharedPreferences;

import androidx.annotation.Nullable;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.ProviderException;
import java.security.SecureRandom;
import java.security.UnrecoverableKeyException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

// unit tests covering encryption, aad, legacy migration, cache safety, and keystore fault handling
public class SecurePreferencesTest {

    @Test
    public void roundTripAllSupportedTypesAndEmptyString() throws Exception {
        InMemorySharedPreferences delegate = new InMemorySharedPreferences();
        FakeKeyProvider keyProvider = new FakeKeyProvider();
        SecurePreferences prefs = SecurePreferences.createForTest(delegate, keyProvider);

        boolean committed = prefs.edit()
                .putString("login", "student@wsp.edu.pl")
                .putString("empty", "")
                .putString("unicode", "Za\u017c\u00f3\u0142\u0107 \u043f\u0440\u0438\u0432\u0435\u0442 \u0456\u0457")
                .putInt("int_val", 42)
                .putLong("long_val", 9876543210L)
                .putFloat("float_val", 3.5f)
                .putBoolean("bool_val", true)
                .commit();

        assertTrue(committed);
        assertTrue(prefs.verifyRoundTrip());

        // delegate must store versioned ciphertext and never plaintext
        String rawLogin = delegate.getString("login", null);
        assertNotNull(rawLogin);
        assertTrue(rawLogin.startsWith("v1:"));
        assertNotEquals("student@wsp.edu.pl", rawLogin);

        prefs.clearDecryptedCache();
        assertEquals("student@wsp.edu.pl", prefs.getString("login", null));
        assertEquals("", prefs.getString("empty", null));
        assertEquals("Za\u017c\u00f3\u0142\u0107 \u043f\u0440\u0438\u0432\u0435\u0442 \u0456\u0457", prefs.getString("unicode", null));
        assertEquals(42, prefs.getInt("int_val", -1));
        assertEquals(9876543210L, prefs.getLong("long_val", -1L));
        assertEquals(3.5f, prefs.getFloat("float_val", -1f), 0.0001f);
        assertTrue(prefs.getBoolean("bool_val", false));
        assertTrue(prefs.contains("empty"));
        assertFalse(prefs.contains("missing"));
    }

    @Test
    public void stringSetOperationsThrowUnsupportedOperationException() throws Exception {
        InMemorySharedPreferences delegate = new InMemorySharedPreferences();
        SecurePreferences prefs = SecurePreferences.createForTest(delegate, new FakeKeyProvider());

        try {
            prefs.getStringSet("roles", Collections.emptySet());
            fail("Expected UnsupportedOperationException for getStringSet");
        } catch (UnsupportedOperationException expected) {
            // expected
        }

        try {
            prefs.edit().putStringSet("roles", Collections.singleton("admin"));
            fail("Expected UnsupportedOperationException for putStringSet");
        } catch (UnsupportedOperationException expected) {
            // expected
        }
        assertTrue(delegate.getAll().isEmpty());
    }

    @Test
    public void changeListenerReceivesSecurePreferencesAndDecryptsValue() throws Exception {
        InMemorySharedPreferences delegate = new InMemorySharedPreferences();
        SecurePreferences prefs = SecurePreferences.createForTest(delegate, new FakeKeyProvider());

        AtomicReference<SharedPreferences> callbackPrefs = new AtomicReference<>();
        AtomicReference<String> callbackValue = new AtomicReference<>();
        AtomicInteger callCount = new AtomicInteger();

        SharedPreferences.OnSharedPreferenceChangeListener listener = (sp, key) -> {
            callCount.incrementAndGet();
            callbackPrefs.set(sp);
            callbackValue.set(sp.getString(key, null));
        };

        prefs.registerOnSharedPreferenceChangeListener(listener);
        // duplicate registration must be ignored
        prefs.registerOnSharedPreferenceChangeListener(listener);

        assertTrue(prefs.edit().putString("login", "jan.kowalski").commit());
        assertEquals(1, callCount.get());
        assertSame(prefs, callbackPrefs.get());
        assertEquals("jan.kowalski", callbackValue.get());

        prefs.unregisterOnSharedPreferenceChangeListener(listener);
        assertTrue(prefs.edit().putString("login", "anna.nowak").commit());
        assertEquals(1, callCount.get());
    }

    @Test
    public void encryptionFailurePreservesExistingValuesAndFailsCommit() throws Exception {
        InMemorySharedPreferences delegate = new InMemorySharedPreferences();
        FakeKeyProvider keyProvider = new FakeKeyProvider();
        SecurePreferences prefs = SecurePreferences.createForTest(delegate, keyProvider);

        assertTrue(prefs.edit()
                .putString("login", "original_login")
                .putString("password", "original_password")
                .commit());

        // simulate persistent keystore failure during writes
        keyProvider.alwaysFailCipher = true;

        boolean committed = prefs.edit()
                .putString("login", "new_login")
                .putString("password", "new_password")
                .commit();
        assertFalse(committed);

        // apply must also abort without erasing previous valid values
        prefs.edit().putString("login", "another_login").apply();

        keyProvider.alwaysFailCipher = false;
        prefs.clearDecryptedCache();
        assertEquals("original_login", prefs.getString("login", null));
        assertEquals("original_password", prefs.getString("password", null));
    }

    @Test
    public void missingKeyWithExistingDataIsNotSilentlyRegenerated() throws Exception {
        InMemorySharedPreferences delegate = new InMemorySharedPreferences();
        FakeKeyProvider keyProvider = new FakeKeyProvider();
        SecurePreferences prefs = SecurePreferences.createForTest(delegate, keyProvider);

        assertTrue(prefs.edit().putString("login", "alice").commit());
        assertEquals(1, keyProvider.generateCount);

        // simulate firmware wiping master key while xml file still holds encrypted credentials
        keyProvider.dropKey();
        SecurePreferences reopened = SecurePreferences.createForTest(delegate, keyProvider);

        assertEquals(1, keyProvider.generateCount);
        assertNull(reopened.getString("login", null));
        assertEquals(1, keyProvider.generateCount);
        assertFalse(reopened.verifyRoundTrip());
        assertEquals(1, keyProvider.generateCount);
        assertTrue(reopened.hasRawKey("login"));
        assertFalse(reopened.contains("login"));

        // writes must also refuse silent regeneration while old encrypted entries remain
        assertFalse(reopened.edit().putString("other", "val").commit());
        assertEquals(1, keyProvider.generateCount);

        // once storage is explicitly cleared, fresh key generation is allowed again
        delegate.edit().clear().commit();
        SecurePreferences recovered = SecurePreferences.createForTest(delegate, keyProvider);
        assertEquals(2, keyProvider.generateCount);
        assertTrue(recovered.verifyRoundTrip());
        assertTrue(recovered.edit().putString("login", "alice_recovered").commit());
        assertEquals("alice_recovered", recovered.getString("login", null));
    }

    @Test
    public void keyMismatchWithExistingDataFailsVerifyRoundTrip() throws Exception {
        InMemorySharedPreferences delegate = new InMemorySharedPreferences();
        FakeKeyProvider keyProvider = new FakeKeyProvider();
        SecurePreferences prefs = SecurePreferences.createForTest(delegate, keyProvider);

        assertTrue(prefs.edit().putString("login", "alice").commit());

        // replace key with a different valid aes-256 key (simulates restored xml from another device)
        keyProvider.rotateToDifferentKey();
        SecurePreferences reopened = SecurePreferences.createForTest(delegate, keyProvider);

        assertFalse(reopened.verifyRoundTrip());
        assertNull(reopened.getString("login", null));
        assertTrue(reopened.hasRawKey("login"));
        assertFalse(reopened.contains("login"));
    }

    @Test
    public void aadPreventsCiphertextSwappingAcrossKeys() throws Exception {
        InMemorySharedPreferences delegate = new InMemorySharedPreferences();
        FakeKeyProvider keyProvider = new FakeKeyProvider();
        SecurePreferences prefs = SecurePreferences.createForTest(delegate, keyProvider);

        assertTrue(prefs.edit()
                .putString("keyA", "secretA")
                .putString("keyB", "secretB")
                .commit());

        String rawA = delegate.getString("keyA", null);
        String rawB = delegate.getString("keyB", null);
        assertNotNull(rawA);
        assertNotNull(rawB);

        // swap raw ciphertexts in underlying xml
        delegate.edit()
                .putString("keyA", rawB)
                .putString("keyB", rawA)
                .commit();

        prefs.clearDecryptedCache();
        assertNull(prefs.getString("keyA", null));
        assertNull(prefs.getString("keyB", null));
    }

    @Test
    public void legacyV0CiphertextReadsCleanlyAndMigratesToV1WithAad() throws Exception {
        InMemorySharedPreferences delegate = new InMemorySharedPreferences();
        FakeKeyProvider keyProvider = new FakeKeyProvider();
        SecurePreferences prefs = SecurePreferences.createForTest(delegate, keyProvider);

        // encrypt using legacy v0 format (no prefix, no aad)
        SecretKey key = keyProvider.loadExistingKey();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);
        cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
        byte[] ct = cipher.doFinal("legacy_password".getBytes(StandardCharsets.UTF_8));
        ByteBuffer buf = ByteBuffer.allocate(iv.length + ct.length);
        buf.put(iv);
        buf.put(ct);
        String legacyRaw = Base64.getEncoder().encodeToString(buf.array());
        assertFalse(legacyRaw.startsWith("v1:"));

        delegate.edit().putString("password", legacyRaw).commit();

        assertEquals("legacy_password", prefs.getString("password", null));
        assertEquals(1, prefs.migrateLegacyEntries());
        assertEquals(0, prefs.migrateLegacyEntries());

        String upgradedRaw = delegate.getString("password", null);
        assertNotNull(upgradedRaw);
        assertTrue(upgradedRaw.startsWith("v1:"));

        prefs.clearDecryptedCache();
        assertEquals("legacy_password", prefs.getString("password", null));

        // verify migrated entry is now bound to its key via aad
        delegate.edit().putString("other_key", upgradedRaw).commit();
        assertNull(prefs.getString("other_key", null));
    }

    @Test
    public void shortCiphertextAndInvalidBase64DoNotClearCachedKey() throws Exception {
        InMemorySharedPreferences delegate = new InMemorySharedPreferences();
        FakeKeyProvider keyProvider = new FakeKeyProvider();
        SecurePreferences prefs = SecurePreferences.createForTest(delegate, keyProvider);

        assertTrue(prefs.edit().putString("valid", "ok").commit());
        int loadsAfterInit = keyProvider.loadCount;

        // 20 bytes is >= 12 (iv) but < 28 (iv + 16-byte gcm tag)
        String tooShort = "v1:" + Base64.getEncoder().encodeToString(new byte[20]);
        delegate.edit()
                .putString("short", tooShort)
                .putString("bad_b64", "v1:not@@@base64!")
                .commit();

        assertEquals("fallback", prefs.getString("short", "fallback"));
        assertEquals("fallback", prefs.getString("bad_b64", "fallback"));
        assertEquals(loadsAfterInit, keyProvider.loadCount);
        assertEquals("ok", prefs.getString("valid", null));
        assertEquals(loadsAfterInit, keyProvider.loadCount);
    }

    @Test
    public void getAllSkipsCorruptedEntriesAndNeverExposesRawCiphertext() throws Exception {
        InMemorySharedPreferences delegate = new InMemorySharedPreferences();
        FakeKeyProvider keyProvider = new FakeKeyProvider();
        SecurePreferences prefs = SecurePreferences.createForTest(delegate, keyProvider);

        assertTrue(prefs.edit().putString("good", "hello").commit());
        delegate.edit()
                .putString("corrupt_b64", "%%%invalid%%%")
                .putString("corrupt_gcm", "v1:" + Base64.getEncoder().encodeToString(new byte[40]))
                .putInt("unexpected_int", 99)
                .commit();

        Map<String, ?> all = prefs.getAll();
        assertEquals(1, all.size());
        assertEquals("hello", all.get("good"));
        assertFalse(all.containsKey("corrupt_b64"));
        assertFalse(all.containsKey("corrupt_gcm"));
        assertFalse(all.containsKey("unexpected_int"));
    }

    @Test
    public void transientProviderExceptionRetriesOnBothEncryptAndDecrypt() throws Exception {
        InMemorySharedPreferences delegate = new InMemorySharedPreferences();
        FakeKeyProvider keyProvider = new FakeKeyProvider();
        SecurePreferences prefs = SecurePreferences.createForTest(delegate, keyProvider);

        // fail once during encrypt -> should recover on single retry
        keyProvider.transientCipherFailuresRemaining = 1;
        assertTrue(prefs.edit().putString("token", "abc-123").commit());
        assertEquals(0, keyProvider.transientCipherFailuresRemaining);

        // fail once during decrypt -> should also recover on single retry
        prefs.clearDecryptedCache();
        keyProvider.transientCipherFailuresRemaining = 1;
        assertEquals("abc-123", prefs.getString("token", null));
        assertEquals(0, keyProvider.transientCipherFailuresRemaining);
    }

    @Test
    public void uncommittedEditsDoNotMutateDecryptedCacheOrDelegate() throws Exception {
        InMemorySharedPreferences delegate = new InMemorySharedPreferences();
        FakeKeyProvider keyProvider = new FakeKeyProvider();
        SecurePreferences prefs = SecurePreferences.createForTest(delegate, keyProvider);

        assertTrue(prefs.edit().putString("login", "alice").commit());
        assertEquals("alice", prefs.getString("login", null));

        // stage remove and clear without calling commit() or apply()
        prefs.edit().remove("login");
        prefs.edit().clear();
        prefs.edit().putString("login", "uncommitted_bob");

        // even if cipher is now failing, cache must still hold committed value without re-decrypting
        keyProvider.alwaysFailCipher = true;
        assertEquals("alice", prefs.getString("login", null));
    }

    @Test
    public void clearInstanceCacheClearsDecryptedSecretsAndKeyHandle() throws Exception {
        InMemorySharedPreferences delegate = new InMemorySharedPreferences();
        FakeKeyProvider keyProvider = new FakeKeyProvider();
        SecurePreferences prefs = SecurePreferences.createForTest(delegate, keyProvider);

        assertTrue(prefs.edit().putString("login", "alice").commit());
        int loadsBeforeClear = keyProvider.loadCount;

        prefs.clearInstanceCache();
        assertEquals("alice", prefs.getString("login", null));
        assertEquals(loadsBeforeClear + 1, keyProvider.loadCount);
    }

    @Test
    public void unrecoverableKeyRegeneratesOnlyWhenStorageIsEmpty() throws Exception {
        // empty storage + unrecoverable orphan alias -> regenerates cleanly
        InMemorySharedPreferences emptyDelegate = new InMemorySharedPreferences();
        FakeKeyProvider emptyKeyProvider = new FakeKeyProvider();
        emptyKeyProvider.throwUnrecoverableOnNextLoad = true;
        SecurePreferences fresh = SecurePreferences.createForTest(emptyDelegate, emptyKeyProvider);
        assertEquals(1, emptyKeyProvider.generateCount);
        assertTrue(fresh.verifyRoundTrip());

        // non-empty storage + persistently unrecoverable key -> refuses silent regeneration and fails health check
        assertTrue(fresh.edit().putString("login", "alice").commit());
        emptyKeyProvider.alwaysThrowUnrecoverable = true;
        SecurePreferences broken = SecurePreferences.createForTest(emptyDelegate, emptyKeyProvider);
        assertEquals(1, emptyKeyProvider.generateCount);
        assertFalse(broken.verifyRoundTrip());
    }

    @Test
    public void nullKeyIsHandledSafelyWithoutNullPointerException() throws Exception {
        InMemorySharedPreferences delegate = new InMemorySharedPreferences();
        SecurePreferences prefs = SecurePreferences.createForTest(delegate, new FakeKeyProvider());

        assertEquals("def", prefs.getString(null, "def"));
        assertFalse(prefs.contains(null));
        assertTrue(prefs.edit().putString(null, "ignored").remove(null).commit());
    }

    // in-memory key provider simulating android keystore behavior and fault injection
    private static final class FakeKeyProvider implements SecurePreferences.KeyProvider {
        private SecretKey currentKey;
        int generateCount = 0;
        int loadCount = 0;
        int transientCipherFailuresRemaining = 0;
        boolean alwaysFailCipher = false;
        boolean throwUnrecoverableOnNextLoad = false;
        boolean alwaysThrowUnrecoverable = false;

        private SecretKey createAes256Key() throws GeneralSecurityException {
            KeyGenerator gen = KeyGenerator.getInstance("AES");
            gen.init(256);
            return gen.generateKey();
        }

        void dropKey() {
            currentKey = null;
        }

        void rotateToDifferentKey() throws GeneralSecurityException {
            currentKey = createAes256Key();
        }

        @Nullable
        @Override
        public SecretKey loadExistingKey() throws GeneralSecurityException {
            loadCount++;
            if (alwaysThrowUnrecoverable) {
                throw new UnrecoverableKeyException("Simulated persistently unrecoverable keystore alias");
            }
            if (throwUnrecoverableOnNextLoad) {
                throwUnrecoverableOnNextLoad = false;
                throw new UnrecoverableKeyException("Simulated unrecoverable keystore alias");
            }
            return currentKey;
        }

        @Override
        public SecretKey generateKey() throws GeneralSecurityException {
            generateCount++;
            currentKey = createAes256Key();
            return currentKey;
        }

        @Override
        public void deleteKey() {
            currentKey = null;
        }

        @Override
        public Cipher createCipher() throws GeneralSecurityException {
            if (alwaysFailCipher) {
                throw new ProviderException("Simulated persistent Keystore failure");
            }
            if (transientCipherFailuresRemaining > 0) {
                transientCipherFailuresRemaining--;
                throw new ProviderException("Simulated transient Keystore failure");
            }
            return Cipher.getInstance("AES/GCM/NoPadding");
        }
    }

    // simple in-memory SharedPreferences implementation for pure jvm unit tests
    private static final class InMemorySharedPreferences implements SharedPreferences {
        private final Map<String, Object> data = new LinkedHashMap<>();
        private final List<OnSharedPreferenceChangeListener> listeners = new ArrayList<>();

        @Override
        public Map<String, ?> getAll() {
            return new HashMap<>(data);
        }

        @Nullable
        @Override
        public String getString(String key, @Nullable String defValue) {
            Object val = data.get(key);
            if (val == null) return defValue;
            return (String) val;
        }

        @Nullable
        @Override
        public Set<String> getStringSet(String key, @Nullable Set<String> defValues) {
            Object val = data.get(key);
            if (val == null) return defValues;
            @SuppressWarnings("unchecked")
            Set<String> set = (Set<String>) val;
            return new HashSet<>(set);
        }

        @Override
        public int getInt(String key, int defValue) {
            Object val = data.get(key);
            return val instanceof Integer ? (Integer) val : defValue;
        }

        @Override
        public long getLong(String key, long defValue) {
            Object val = data.get(key);
            return val instanceof Long ? (Long) val : defValue;
        }

        @Override
        public float getFloat(String key, float defValue) {
            Object val = data.get(key);
            return val instanceof Float ? (Float) val : defValue;
        }

        @Override
        public boolean getBoolean(String key, boolean defValue) {
            Object val = data.get(key);
            return val instanceof Boolean ? (Boolean) val : defValue;
        }

        @Override
        public boolean contains(String key) {
            return data.containsKey(key);
        }

        @Override
        public Editor edit() {
            return new InMemoryEditor();
        }

        @Override
        public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
            if (listener != null && !listeners.contains(listener)) {
                listeners.add(listener);
            }
        }

        @Override
        public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
            listeners.remove(listener);
        }

        private class InMemoryEditor implements Editor {
            private final Map<String, Object> puts = new LinkedHashMap<>();
            private final Set<String> removals = new HashSet<>();
            private boolean clearAll = false;

            @Override
            public Editor putString(String key, @Nullable String value) {
                if (value == null) {
                    return remove(key);
                }
                removals.remove(key);
                puts.put(key, value);
                return this;
            }

            @Override
            public Editor putStringSet(String key, @Nullable Set<String> values) {
                if (values == null) {
                    return remove(key);
                }
                removals.remove(key);
                puts.put(key, new HashSet<>(values));
                return this;
            }

            @Override
            public Editor putInt(String key, int value) {
                removals.remove(key);
                puts.put(key, value);
                return this;
            }

            @Override
            public Editor putLong(String key, long value) {
                removals.remove(key);
                puts.put(key, value);
                return this;
            }

            @Override
            public Editor putFloat(String key, float value) {
                removals.remove(key);
                puts.put(key, value);
                return this;
            }

            @Override
            public Editor putBoolean(String key, boolean value) {
                removals.remove(key);
                puts.put(key, value);
                return this;
            }

            @Override
            public Editor remove(String key) {
                puts.remove(key);
                removals.add(key);
                return this;
            }

            @Override
            public Editor clear() {
                clearAll = true;
                puts.clear();
                removals.clear();
                return this;
            }

            @Override
            public boolean commit() {
                List<String> changedKeys = new ArrayList<>();
                if (clearAll) {
                    changedKeys.addAll(data.keySet());
                    data.clear();
                }
                for (String removed : removals) {
                    if (data.remove(removed) != null && !changedKeys.contains(removed)) {
                        changedKeys.add(removed);
                    }
                }
                for (Map.Entry<String, Object> entry : puts.entrySet()) {
                    data.put(entry.getKey(), entry.getValue());
                    if (!changedKeys.contains(entry.getKey())) {
                        changedKeys.add(entry.getKey());
                    }
                }
                List<OnSharedPreferenceChangeListener> snapshot = new ArrayList<>(listeners);
                for (String key : changedKeys) {
                    for (OnSharedPreferenceChangeListener listener : snapshot) {
                        listener.onSharedPreferenceChanged(InMemorySharedPreferences.this, key);
                    }
                }
                return true;
            }

            @Override
            public void apply() {
                commit();
            }
        }
    }
}
