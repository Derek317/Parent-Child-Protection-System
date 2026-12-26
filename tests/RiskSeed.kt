package app.family.igguard

import android.content.Context
import org.json.JSONObject
import java.util.Locale

/** Puts messages into the child's scoring store the way each edition gets them. */
internal object RiskSeed {
    /**
     * The full edition captures them. The Play edition has no capture: they are stored as an import stores a file's messages, under
     * the import's own permission check. An export knows only one-to-one chats, so any other kind stops the test instead of passing unseen.
     */
    fun store(ctx: Context, messages: List<CapturedText>): List<JSONObject> {
        if (BuildConfig.CAPTURE_SERVICES) return GuardEngine.captureMessages(ctx, messages)
        messages.forEach { require(it.conversationKind == "direct" && it.direction in setOf("incoming", "outgoing")) { "needs capture" } }
        if (!InstagramImport.allowed(ctx)) return emptyList()
        val scope = GuardEngine.getChannelTopic(ctx); val now = System.currentTimeMillis()
        FamilyEvidence(ctx).use { db ->
            val sql = db.writableDatabase
            sql.beginTransaction()
            try {
                messages.forEachIndexed { i, m ->
                    db.storeRiskMessage(scope, "import:${m.sourceKey}", m.conversation.trim().removePrefix("@").lowercase(Locale.ROOT), m.conversation, m.direction, m.text,
                        m.messageTime, m.messageTime, i.toLong(), now)
                }
                sql.setTransactionSuccessful()
            } finally { sql.endTransaction() }
        }
        return emptyList()
    }
}
