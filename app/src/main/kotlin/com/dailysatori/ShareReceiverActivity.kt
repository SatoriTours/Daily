package com.dailysatori

import com.dailysatori.core.startup.StartupActivity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import com.dailysatori.core.worker.ArticleProcessingScheduler
import com.dailysatori.data.repository.ArticleRepository
import org.koin.android.ext.android.inject

class ShareReceiverActivity : StartupActivity() {
    private val articleRepo: ArticleRepository by inject()
    private val articleProcessingScheduler: ArticleProcessingScheduler by inject()

    override fun onStartupReady(savedInstanceState: Bundle?) {
        handleShareIntent(intent)
        finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!businessReady) return
        handleShareIntent(intent)
        finish()
    }

    private fun handleShareIntent(intent: Intent?) {
        val text = intent?.takeIf { it.action == Intent.ACTION_SEND }
            ?.getStringExtra(Intent.EXTRA_TEXT)
        val url = extractFirstUrl(text)
        val existing = url?.let { articleRepo.findIntakeMatch(it) }
        val message = messageFor(url, existing)
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        openResolvedArticle(url, existing)
    }

    private fun messageFor(url: String?, existing: com.dailysatori.data.repository.ArticleIntakeMatch?): String {
        if (url == null) return shareInvalidUrlToastMessage()
        if (retryExistingArticle(url)) return shareSaveStartedToastMessage()
        if (articleProcessingScheduler.isSavePending(url)) return duplicateProcessingMessage(existing)
        if (existing != null) {
            // Sharing is an explicit save: adopt the record instead of reporting a bare duplicate and
            // never refetch a page that already has a stored body.
            if (existing.inMyArticles) return duplicateIntakeMessage(existing)
            val adopted = articleRepo.adoptIntakeIntoMyArticles(url)
            if (adopted == null) return duplicateIntakeMessage(existing)
            if (!adopted.hasBody && !adopted.isProcessing) articleProcessingScheduler.enqueueRetrySave(url)
            return if (adopted.isProcessing) duplicateProcessingMessage(adopted) else savedToMyArticlesMessage(adopted)
        }
        articleProcessingScheduler.enqueueSave(url)
        return shareSaveStartedToastMessage()
    }

    /**
     * A duplicate already owns a local article, so the user is taken to it instead of being told only
     * that the link exists. New saves stay in the background and never steal focus.
     */
    private fun openResolvedArticle(url: String?, existing: com.dailysatori.data.repository.ArticleIntakeMatch?) {
        if (url == null || existing == null || existing.isProcessing) return
        if (shouldRetryExistingSharedArticle(existing.status)) return
        val target = articleRepo.findIntakeMatch(url) ?: return
        if (!target.hasBody) return
        startActivity(Intent(this, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_OPEN_ARTICLE, target.id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    private fun retryExistingArticle(url: String): Boolean {
        val article = articleRepo.findIntakeArticle(url) ?: return false
        if (!shouldRetryExistingSharedArticle(article.status)) return false
        articleProcessingScheduler.enqueueRetrySave(url)
        return true
    }
}
