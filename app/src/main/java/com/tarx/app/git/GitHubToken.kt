package com.tarx.app.git

import android.content.Context
import com.tarx.app.data.SecretBox

/** The GitHub token, stored encrypted with the Android Keystore. */
class GitHubToken(context: Context) {
    private val prefs = context.getSharedPreferences("github_cfg", Context.MODE_PRIVATE)

    init {   // a token saved by an older build lives in the old prefs file: move it once
        val old = context.getSharedPreferences("selfpatch_cfg", Context.MODE_PRIVATE)
        if (!prefs.contains("token_enc")) old.getString("token_enc", null)?.let { prefs.edit().putString("token_enc", it).apply() }
    }

    var token: String
        get() = prefs.getString("token_enc", null)?.let { SecretBox.decrypt(it) } ?: ""
        set(v) {
            val t = v.filter { !it.isWhitespace() }
            if (t.isEmpty()) { prefs.edit().remove("token_enc").apply(); return }
            // if the Keystore fails, keep what is stored rather than writing the token in plain text
            runCatching { SecretBox.encrypt(t) }.onSuccess { prefs.edit().putString("token_enc", it).apply() }
        }
}
