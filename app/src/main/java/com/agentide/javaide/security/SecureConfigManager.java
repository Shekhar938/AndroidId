package com.agentide.javaide.security;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.security.crypto.EncryptedSharedPreferences;
import androidx.security.crypto.MasterKey;
import java.io.IOException;
import java.security.GeneralSecurityException;

public class SecureConfigManager {
    private static final String PREFS_NAME = "agent_secure_vault.enc";
    private static final String KEY_GEMINI_API = "gemini_api_key";
    private SharedPreferences prefs;

    public SecureConfigManager(Context context) {
        try {
            MasterKey masterKey = new MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build();

            prefs = EncryptedSharedPreferences.create(
                    context,
                    PREFS_NAME,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            );
        } catch (GeneralSecurityException | IOException e) {
            e.printStackTrace();
        }
    }

    public void saveApiKey(String key) {
        if (prefs != null && key != null) {
            prefs.edit().putString(KEY_GEMINI_API, key.trim()).apply();
        }
    }

    public String getApiKey() {
        return prefs != null ? prefs.getString(KEY_GEMINI_API, null) : null;
    }

    public boolean hasApiKey() {
        String key = getApiKey();
        return key != null && !key.trim().isEmpty();
    }
}
