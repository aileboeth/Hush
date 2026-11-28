package com.aileboeth.hush.widget

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Transparent, zero-UI trampoline activity invoked by the static launcher shortcut
 * (`quick_clean_now`). Immediately dispatches rule-based background cleanup on an
 * application-scoped coroutine and finishes in [onCreate] so the user never leaves the desktop.
 */
class QuickCleanShortcutActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HushWidgetUpdater.triggerExternalClean(
            context = applicationContext,
            showStartedToast = true,
        )
        finish()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        finish()
    }
}
