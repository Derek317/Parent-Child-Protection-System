package app.family.igguard

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale

data class EvidenceQuery(val text: String = "", val filter: String = "all", val sender: String? = null,
    val savedOnly: Boolean = false, val since: Long = 0, val page: Int = 0,
    val conversationKey:String?=null,val section:String="all",val review:String="all",val direction:String="all",val before:EvidenceCursor?=null)
data class EvidenceCursor(val stamp:Long,val order:Long,val id:String)
data class ConversationSummary(val key:String,val label:String,val account:String,val count:Int,val unreviewed:Int,val latest:Long,val preview:String,val categories:List<String> = emptyList(),val kind:String="unknown",val unidentified:Boolean=false,val contentFree:Boolean=false)
data class PendingEvidence(val id: String, val wire: String, val waitForReceipt: Boolean, val kind:String="urgent")
/** Child: what may not leave the outbox now. Without [only]: message text, scores and alerts about a contact. With it: everything but that event. */
data class OutboxHold(val only:String?=null)
data class SentEntry(val kind:String,val sentAt:Long)
data class CaptureWindow(val tokens:List<String> = emptyList(),val anchor:Long=0,val start:Long=0)
data class RetentionPreview(val retentionDays:Int,val legacyCount:Int,val legacyExpiredCount:Int,
    val expiredCount:Int,val pendingExpiredCount:Int,val preservedCount:Int)

/** Content is encrypted; scopes, opaque IDs, timestamps, reasons and workflow flags remain clear. */
class FamilyEvidence(ctx: Context) : SQLiteOpenHelper(ctx.applicationContext, "family_evidence.db", null, 17), java.io.Closeable {
    companion object {
        private val openLock=Any()
        /** Since the phone started; 0: no failure. Each try rewrites the whole file, so not at every open. */
        @Volatile internal var cleaningFailedAt=0L
        private const val CLEANING_RETRY_MS=600_000L
        private const val DAY=86_400_000L
        private const val PENDING_TTL=3*DAY
        /** What the child queues for the parent waits longer, so that a relay outage of days delays an alert instead of losing it.
         *  The parent's own queue keeps PENDING_TTL: a child refuses a rotation or release older than RELAYED_COMMAND_LIFETIME_MS. */
        private const val CHILD_PENDING_TTL=7*DAY
        @Volatile internal var contentLookups=0
        internal const val SENT_LOG_CAP=200
        private const val SENT_LOG_DAYS=30
        private val SENT_KINDS=setOf("heartbeat","score_report","alert","message","control","unknown")
        /** Longer than any message is met again on the way back through a chat; every sighting starts the time anew. */
        private const val CAPTURE_SEEN_KEEP=180*DAY
        /** Child: where the marks of group titles are kept: with no family, so neither a new one nor the age of handled ids ends them. Only the newest ones stay. */
        private const val GROUP_TITLES="group-titles"
        internal const val GROUP_TITLES_KEPT=5_000
        private const val SEEN_KEEP=2*FamilySecurity.CONTENT_RECORD_WINDOW_MS
    }
    private val app=ctx.applicationContext
    private val privateColumns=listOf("sender","conversation_key","conversation_label","account_label","body","payload")
    // Fetch the duplicate body separately so encrypted 1 MiB events still fit a CursorWindow.
    private val evidenceColumns="scope,id,sender,reason,stamp,payload,saved,help_seen,legacy,conversation_key,conversation_label,account_label,direction,review_state,kind,actionable,capture_order,sort_stamp,sort_order,sender_index,conversation_index"
    private val searchColumns=evidenceColumns.replace("payload","body")
    private fun purpose(scope:String,table:String,id:String,column:String):String = org.json.JSONArray(listOf("archive",scope,table,id,column)).toString()
    private fun seal(scope:String,table:String,id:String,column:String,value:String):String = LocalVault.seal(app,purpose(scope,table,id,column),value)
    private fun open(scope:String,table:String,id:String,column:String,value:String):String = LocalVault.open(app,purpose(scope,table,id,column),value)
    private fun index(scope:String,column:String,value:String):String {
        LocalVault.requireArchiveKeys(app)
        return LocalVault.blindIndex(app,purpose(scope,"index","",column),value)
    }
    private fun Cursor.string(column:String):String = getString(getColumnIndexOrThrow(column))
    private fun Cursor.number(column:String):Long = getLong(getColumnIndexOrThrow(column))
    private fun Cursor.content(column:String):String {
        val value=if(column in setOf("body","payload") && getColumnIndex(column)<0)readableDatabase.rawQuery(
            "SELECT $column FROM evidence WHERE scope=? AND id=?",arrayOf(string("scope"),string("id"))).use {
            contentLookups++;check(it.moveToFirst());it.getString(0)
        } else string(column)
        return open(string("scope"),"evidence",string("id"),column,value)
    }
    private fun protect(scope:String,id:String,values:ContentValues):ContentValues = values.apply {
        put("sender_index",index(scope,"sender",getAsString("sender")))
        put("conversation_index",index(scope,"conversation",getAsString("conversation_key")))
        for(column in privateColumns)put(column,seal(scope,"evidence",id,column,getAsString(column)))
    }
    // Short-lived helpers share a creation/migration gate, not the entire query lifetime.
    // An open database is returned without the gate: a helper inside a transaction must never wait for one that is still opening.
    @Volatile private var opened:SQLiteDatabase?=null
    private fun current():SQLiteDatabase? = opened?.takeIf{it.isOpen && !it.isReadOnly}
    override fun getWritableDatabase():SQLiteDatabase = current() ?: synchronized(openLock){super.getWritableDatabase().also{opened=it}}
    override fun getReadableDatabase():SQLiteDatabase = current() ?: synchronized(openLock){super.getReadableDatabase().also{opened=it}}
    override fun onConfigure(db:SQLiteDatabase) {
        super.onConfigure(db)
        db.rawQuery("PRAGMA secure_delete=ON",null).use{it.moveToFirst()}
    }
    override fun onOpen(db:SQLiteDatabase) {
        super.onOpen(db)
        LocalVault.requireArchiveKeys(app)
        if(cleaningFailedAt.let{it==0L || android.os.SystemClock.elapsedRealtime()-it>=CLEANING_RETRY_MS} && db.rawQuery("SELECT 1 FROM archive_maintenance WHERE pending=1",null).use{it.moveToFirst()}) {
            // The committed marker retries cleanup if migration or compaction is interrupted.
            try {
                checkpoint(db)
                db.execSQL("VACUUM")
                checkpoint(db)
                db.delete("archive_maintenance","pending=1",null);cleaningFailedAt=0L
            } catch(e:android.database.SQLException) {
                // Another connection is reading, or the storage is full: the records stay usable and an open from ten minutes on tries again.
                cleaningFailedAt=android.os.SystemClock.elapsedRealtime()
                android.util.Log.w("IGGuard","Archive cleanup waits for a later open: ${e.javaClass.simpleName}")
            }
        }
    }
    private fun checkpoint(db:SQLiteDatabase) {
        db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)",null).use {
            if(it.moveToFirst() && it.getInt(0)!=0)throw android.database.sqlite.SQLiteException("Archive cleanup is busy")
        }
    }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE evidence(scope TEXT NOT NULL,id TEXT NOT NULL,sender TEXT NOT NULL,reason TEXT NOT NULL,stamp INTEGER NOT NULL,body TEXT NOT NULL,payload TEXT NOT NULL,saved INTEGER NOT NULL DEFAULT 0,help_seen INTEGER NOT NULL DEFAULT 0,legacy INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(scope,id))")
        db.execSQL("CREATE INDEX evidence_time ON evidence(scope,stamp DESC,id DESC)")
        db.execSQL("CREATE INDEX evidence_sender ON evidence(scope,sender,stamp DESC)")
        db.execSQL("CREATE INDEX evidence_advice ON evidence(scope,reason,help_seen,stamp DESC,id DESC)")
        db.execSQL("CREATE INDEX evidence_saved ON evidence(scope,saved,stamp DESC)")
        // Content-free tombstones prevent deleted records being resurrected by a cached relay replay.
        db.execSQL("CREATE TABLE seen(scope TEXT NOT NULL,id TEXT NOT NULL,stored_at INTEGER,PRIMARY KEY(scope,id))")
        db.execSQL("CREATE TABLE outbox(scope TEXT NOT NULL,id TEXT NOT NULL,event_id TEXT NOT NULL,wire TEXT NOT NULL,receipt INTEGER NOT NULL DEFAULT 0,accepted INTEGER NOT NULL DEFAULT 0,attempts INTEGER NOT NULL DEFAULT 0,retry_at INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(scope,id))")
        db.execSQL("CREATE TABLE fragments(scope TEXT NOT NULL,id TEXT NOT NULL,part INTEGER NOT NULL,parts INTEGER NOT NULL,digest TEXT NOT NULL,data TEXT NOT NULL,PRIMARY KEY(scope,id,part))")
        upgradeConversationSchema(db)
        upgradeScreenOrder(db)
        upgradeRelayOutbox(db)
        encryptedSchema(db)
        retentionSchema(db)
        riskSchema(db)
        sentLogSchema(db)
        riskTagsSchema(db)
        riskBlocksSchema(db)
        addColumn(db,"outbox_lifetimes","queued","INTEGER")
        contentFreeSchema(db);scoreArrivalSchema(db)
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if(oldVersion<2)upgradeConversationSchema(db)
        if(oldVersion<3)upgradeScreenOrder(db)
        if(oldVersion<4)upgradeRelayOutbox(db)
        if(oldVersion<5) {
            encryptedSchema(db)
            transformRows(db,"evidence") { c ->
                protect(c.string("scope"),c.string("id"),ContentValues().apply{for(column in privateColumns)put(column,c.string(column))})
            }
            transformRows(db,"fragments") { c ->
                ContentValues().apply{
                    put("data",seal(c.string("scope"),"fragments",c.string("id"),c.number("part").toString(),c.string("data")))
                }
            }
            transformRows(db,"capture_windows") { c ->
                protectWindow(c.string("scope"),c.string("thread"),c.string("tokens"))
            }
            db.execSQL("INSERT INTO archive_maintenance VALUES(1)")
        }
        if(oldVersion<6)retentionSchema(db)
        if(oldVersion<10)riskSchema(db)   // 10: the risk_store(scope,stamp) index for the 14-day cleanup
        if(oldVersion<11)addColumn(db,"seen","stored_at","INTEGER")
        if(oldVersion<12)sentLogSchema(db)
        if(oldVersion<13)riskTagsSchema(db)
        if(oldVersion<14)riskBlocksSchema(db)
        if(oldVersion<15)addColumn(db,"outbox_lifetimes","queued","INTEGER")   // NULL: queued under the 3 days that applied then
        if(oldVersion<16) {
            contentFreeSchema(db)
            db.execSQL("UPDATE risk_tombstones SET label='',up_to=deleted_at")
            db.execSQL("INSERT OR IGNORE INTO archive_maintenance VALUES(1)")   // so the removed labels leave the file as well
        }
        if(oldVersion<17) {
            scoreArrivalSchema(db)
            db.execSQL("UPDATE risk_scores SET received_at=scored_at")   // what is stored keeps the deadline it had
        }
        if(oldVersion<9) {
            // Before schema 9 a thread was keyed by account, label and kind and risk_unknown meant "counted, not stored".
            // From 9 a thread is keyed by its label alone and risk_unknown means "set aside as a group", so nothing carries over.
            if(oldVersion in 7..8) {
                for(table in riskChildTables)db.delete(table,null,null)
                // Counts and results are gone: say so to the parent at the next heartbeat or start.
                LocalVault.preferences(app).edit().remove("scores_last_scored").remove("scores_last_review").putBoolean("scores_report_due",true).commit()
            }
        }
    }
    /** 14: outbox rows know whether they carry content (unknown counts as content), handled message ids get an age, and a deletion keeps no account label. */
    private fun contentFreeSchema(db:SQLiteDatabase) {
        addColumn(db,"outbox","content","INTEGER NOT NULL DEFAULT 1")
        addColumn(db,"capture_seen","stored_at","INTEGER")
        addColumn(db,"risk_tombstones","up_to","INTEGER")
        db.execSQL("CREATE TABLE IF NOT EXISTS risk_deleted(scope TEXT PRIMARY KEY,up_to INTEGER NOT NULL)")
    }
    /** 17: a score is kept from its arrival, so that the list shows every score that sounded. */
    private fun scoreArrivalSchema(db:SQLiteDatabase) = addColumn(db,"risk_scores","received_at","INTEGER NOT NULL DEFAULT 0")
    private fun sentLogSchema(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS sent_log(scope TEXT NOT NULL,kind TEXT NOT NULL,sent_at INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS sent_log_time ON sent_log(scope,sent_at DESC)")
    }
    fun frameWaiting(scope:String,id:String):Boolean = readableDatabase.rawQuery("SELECT 1 FROM outbox WHERE scope=? AND id=? AND accepted=0",arrayOf(scope,id)).use{it.moveToFirst()}
    /** A frame of the child's record [event] that the relay has not answered yet. */
    fun waitingFrame(scope:String,event:String):PendingEvidence? = readableDatabase.rawQuery("SELECT id,wire,receipt,relay_kind FROM outbox WHERE scope=? AND event_id=? AND role='child' AND accepted=0 LIMIT 1",arrayOf(scope,event))
        .use{if(it.moveToFirst())PendingEvidence(it.getString(0),it.getString(1),it.getInt(2)==1,it.getString(3)) else null}
    fun logSent(scope:String,kind:String,now:Long=System.currentTimeMillis()) {
        require(kind in SENT_KINDS)
        val db=writableDatabase;db.beginTransaction()
        try {
            db.execSQL("INSERT INTO sent_log(scope,kind,sent_at) VALUES(?,?,?)",arrayOf(scope,kind,now))
            db.execSQL("DELETE FROM sent_log WHERE scope=? AND rowid NOT IN (SELECT rowid FROM sent_log WHERE scope=? ORDER BY sent_at DESC,rowid DESC LIMIT $SENT_LOG_CAP)",arrayOf(scope,scope))
            db.setTransactionSuccessful()
        }finally{db.endTransaction()}
    }
    fun sentLog(scope:String,limit:Int=50,now:Long=System.currentTimeMillis()):List<SentEntry> = readableDatabase.rawQuery("SELECT kind,sent_at FROM sent_log WHERE scope=? AND sent_at>=? ORDER BY sent_at DESC,rowid DESC LIMIT ?",arrayOf(scope,(now-SENT_LOG_DAYS*DAY).toString(),limit.toString()))
        .use{c->buildList{while(c.moveToNext())add(SentEntry(c.getString(0),c.getLong(1)))}}
    fun clearSentLog(scope:String) { writableDatabase.delete("sent_log","scope=?",arrayOf(scope)) }
    private fun retentionSchema(db:SQLiteDatabase) {
        // NULL marks existing archives for preview and explicit adoption, never first-open erasure.
        db.execSQL("ALTER TABLE evidence ADD COLUMN retention_base INTEGER")
        db.execSQL("ALTER TABLE evidence ADD COLUMN expires INTEGER")
        db.execSQL("ALTER TABLE evidence ADD COLUMN preserved_until INTEGER")
        db.execSQL("ALTER TABLE fragments ADD COLUMN expires INTEGER")
        db.execSQL("CREATE TABLE retention_settings(scope TEXT PRIMARY KEY,days INTEGER NOT NULL)")
        // Content-free event deadlines survive acknowledgments, retries and scope rotation.
        db.execSQL("CREATE TABLE outbox_lifetimes(scope TEXT NOT NULL,id TEXT NOT NULL,expires INTEGER NOT NULL,blocked INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(scope,id))")
        val expiry=System.currentTimeMillis()+PENDING_TTL
        db.execSQL("INSERT INTO outbox_lifetimes(scope,id,expires) SELECT scope,event_id,? FROM outbox GROUP BY scope,event_id",arrayOf(expiry))
        db.execSQL("UPDATE fragments SET expires=?",arrayOf(expiry))
        db.execSQL("CREATE INDEX evidence_expiry ON evidence(scope,expires)")
    }
    private fun retentionDays(scope:String):Int = readableDatabase.rawQuery("SELECT days FROM retention_settings WHERE scope=?",arrayOf(scope)).use{if(it.moveToFirst())it.getInt(0) else 30}
    fun retentionPreview(scope:String,now:Long=System.currentTimeMillis()):RetentionPreview {
        val days=retentionDays(scope)
        return readableDatabase.rawQuery("SELECT COUNT(CASE WHEN expires IS NULL THEN 1 END),COUNT(CASE WHEN expires IS NULL AND stamp<=? THEN 1 END),COUNT(CASE WHEN expires<=? THEN 1 END),COUNT(CASE WHEN preserved_until>? THEN 1 END) FROM evidence WHERE scope=?",
            arrayOf((now-days*DAY).toString(),now.toString(),now.toString(),scope)).use { c ->
            c.moveToFirst()
            val pending=readableDatabase.rawQuery("SELECT COUNT(*) FROM outbox o JOIN outbox_lifetimes l ON l.scope=o.scope AND l.id=o.event_id WHERE o.scope=? AND l.expires<=?",arrayOf(scope,now.toString())).use{it.moveToFirst();it.getInt(0)}
            RetentionPreview(days,c.getInt(0),c.getInt(1),c.getInt(2),pending,c.getInt(3))
        }
    }
    fun applyRetentionToLegacy(scope:String,now:Long=System.currentTimeMillis()):Int {
        val db=writableDatabase
        db.beginTransaction()
        try {
            val count=retentionPreview(scope,now).legacyCount
            db.execSQL("UPDATE evidence SET retention_base=MIN(stamp,?),expires=MIN(stamp,?)+? WHERE scope=? AND expires IS NULL",arrayOf(now,now,retentionDays(scope)*DAY,scope))
            db.setTransactionSuccessful();return count
        }finally{db.endTransaction()}
    }
    fun setRetentionDays(scope:String,days:Int) {
        require(days in 1..30)
        val db=writableDatabase;db.beginTransaction()
        try {
            db.execSQL("INSERT OR REPLACE INTO retention_settings(scope,days) VALUES(?,?)",arrayOf(scope,days))
            db.execSQL("UPDATE evidence SET expires=MIN(expires,retention_base+?) WHERE scope=? AND preserved_until IS NULL",arrayOf(days*DAY,scope))
            db.setTransactionSuccessful()
        }finally{db.endTransaction()}
    }
    fun preserveForReview(scope:String,id:String,now:Long=System.currentTimeMillis()):Boolean {
        val db=writableDatabase
        return db.update("evidence",ContentValues().apply{put("preserved_until",now+90*DAY);put("expires",now+90*DAY)},
            "scope=? AND id=? AND preserved_until IS NULL AND (expires IS NULL OR expires>?)",arrayOf(scope,id,now.toString()))>0
    }
    /** Child: distinct events still waiting for a parent receipt, without [excluded] (heartbeats), and the oldest one's enqueue time. */
    fun receiptWaiting(scope:String,excluded:Set<String>):Pair<Int,Long?> {
        val rows=readableDatabase.rawQuery("SELECT o.event_id,MIN(COALESCE(l.queued,l.expires-$PENDING_TTL)) FROM outbox o JOIN outbox_lifetimes l ON l.scope=o.scope AND l.id=o.event_id WHERE o.scope=? AND o.role='child' AND o.receipt=1 GROUP BY o.event_id",arrayOf(scope)).use{c->
            buildList{while(c.moveToNext())add(c.getString(0) to c.getLong(1))}
        }.filter{it.first !in excluded}
        return rows.size to rows.minOfOrNull{it.second}
    }
    /** When [id] was first queued here (its lifetime started then), or null. */
    fun enqueuedAt(scope:String,id:String):Long? = readableDatabase.rawQuery("SELECT COALESCE(queued,expires-$PENDING_TTL) FROM outbox_lifetimes WHERE scope=? AND id=?",arrayOf(scope,id))
        .use{if(it.moveToFirst())it.getLong(0) else null}
    fun pruneExpired(scope:String,now:Long=System.currentTimeMillis(),pruneSeen:Boolean=false,seenKeep:Long=SEEN_KEEP):Int {
        val db=writableDatabase;db.beginTransaction()
        try {
            // Child: a record that waited for a parent receipt and leaves by its deadline was never confirmed delivered (heartbeats aside).
            val heartbeats=LocalVault.preferences(app).getStringSet(DeliveryHealth.HEARTBEAT_IDS,emptySet()).orEmpty()
            val undelivered=db.rawQuery("SELECT DISTINCT o.event_id FROM outbox o JOIN outbox_lifetimes l ON l.scope=o.scope AND l.id=o.event_id WHERE o.scope=? AND o.role='child' AND o.receipt=1 AND l.expires<=?",arrayOf(scope,now.toString()))
                .use{c->buildList{while(c.moveToNext())add(c.getString(0))}}.any{it !in heartbeats}
            if(undelivered)check(LocalVault.preferences(app).edit().putLong(DeliveryHealth.EXPIRED_AT_MS,now).commit())
            db.execSQL("INSERT OR IGNORE INTO seen(scope,id) SELECT scope,id FROM evidence WHERE scope=? AND expires<=?",arrayOf(scope,now))
            db.execSQL("INSERT OR IGNORE INTO seen(scope,id) SELECT scope,id FROM fragments WHERE scope=? AND expires<=?",arrayOf(scope,now))
            db.execSQL("INSERT OR IGNORE INTO capture_seen(scope,id) SELECT scope,id FROM outbox_lifetimes WHERE scope=? AND expires<=?",arrayOf(scope,now))
            db.execSQL("INSERT OR IGNORE INTO seen(scope,id) SELECT l.scope,l.id FROM outbox_lifetimes l WHERE l.scope=? AND l.expires<=? AND NOT EXISTS(SELECT 1 FROM evidence e WHERE e.scope=l.scope AND e.id=l.id)",arrayOf(scope,now))
            db.execSQL("UPDATE outbox_lifetimes SET expires=MIN(expires,?) WHERE scope=? AND id IN (SELECT id FROM evidence WHERE scope=? AND expires<=? UNION SELECT id FROM fragments WHERE scope=? AND expires<=?)",arrayOf(now,scope,scope,now,scope,now))
            db.execSQL("UPDATE outbox_lifetimes SET blocked=1 WHERE scope=? AND expires<=?",arrayOf(scope,now))
            val evidence=db.delete("evidence","scope=? AND expires<=?",arrayOf(scope,now.toString()))
            val fragments=db.delete("fragments","scope=? AND (expires<=? OR id IN (SELECT id FROM seen WHERE scope=? AND id NOT IN (SELECT id FROM evidence WHERE scope=?)))",arrayOf(scope,now.toString(),scope,scope))
            val outbox=db.delete("outbox","scope=? AND event_id IN (SELECT id FROM outbox_lifetimes WHERE scope=? AND expires<=?)",arrayOf(scope,scope,now.toString()))
            // An expired lifetime row is only a guard while its outbox row exists; the seen tombstone written above keeps replay blocked.
            db.execSQL("DELETE FROM outbox_lifetimes WHERE scope=? AND expires<=? AND NOT EXISTS(SELECT 1 FROM outbox o WHERE o.scope=outbox_lifetimes.scope AND o.event_id=outbox_lifetimes.id) AND EXISTS(SELECT 1 FROM capture_seen c WHERE c.scope=outbox_lifetimes.scope AND c.id=outbox_lifetimes.id)",arrayOf(scope,now))
            val windows=db.delete("capture_windows",if(evidence+fragments+outbox>0)"scope=?" else "scope=? AND updated<=?",
                if(evidence+fragments+outbox>0)arrayOf(scope) else arrayOf(scope,(now-PENDING_TTL).toString()))
            if(pruneSeen) {
                db.execSQL("UPDATE seen SET stored_at=? WHERE scope=? AND stored_at IS NULL",arrayOf(now,scope))
                db.execSQL("DELETE FROM seen WHERE scope=? AND stored_at<? AND NOT EXISTS(SELECT 1 FROM evidence e WHERE e.scope=seen.scope AND e.id=seen.id)",arrayOf(scope,now-seenKeep))
            }
            db.execSQL("UPDATE capture_seen SET stored_at=? WHERE scope=? AND stored_at IS NULL",arrayOf(now,scope))
            db.execSQL("DELETE FROM capture_seen WHERE scope=? AND scope<>'$GROUP_TITLES' AND stored_at<? AND NOT EXISTS(SELECT 1 FROM outbox o WHERE o.scope=capture_seen.scope AND o.event_id=capture_seen.id)",arrayOf(scope,now-CAPTURE_SEEN_KEEP))
            pruneRisk(db,scope,now)
            db.execSQL("DELETE FROM sent_log WHERE scope=? AND sent_at<?",arrayOf(scope,now-SENT_LOG_DAYS*DAY))
            db.setTransactionSuccessful();return evidence+fragments+outbox+windows
        }finally{db.endTransaction()}
    }
    /** Child: forgets the handled message ids of every family but [current], unless records of that family still wait to be sent. Group titles stay. */
    fun forgetOtherCaptures(current:String) {
        val db=writableDatabase;db.beginTransaction()
        try {
            for(table in listOf("capture_seen","seen","outbox_lifetimes"))db.execSQL("DELETE FROM $table WHERE scope NOT IN (?,?) AND scope NOT IN (SELECT scope FROM outbox)",arrayOf(current,GROUP_TITLES))
            db.setTransactionSuccessful()
        }finally{db.endTransaction()}
    }
    /** Child: how long handled ids are kept in both lists. */
    fun pruneChild(scope:String,now:Long):Int = pruneExpired(scope,now,pruneSeen=true,seenKeep=CAPTURE_SEEN_KEEP)
    private fun transformRows(db:SQLiteDatabase,table:String,scope:String?=null,transform:(Cursor)->ContentValues) {
        var after=Long.MIN_VALUE
        while(true) {
            // Close each bounded cursor before changing indexed values or its scope predicate.
            val columns=if(table=="evidence" && scope!=null)evidenceColumns else "*"
            val changes=db.rawQuery("SELECT rowid AS archive_rowid,$columns FROM $table WHERE rowid>?"+
                (if(scope==null)"" else " AND scope=?")+" ORDER BY rowid LIMIT 8",
                if(scope==null)arrayOf(after.toString()) else arrayOf(after.toString(),scope)).use { c ->
                buildList {while(c.moveToNext())add(c.number("archive_rowid") to transform(c))}
            }
            if(changes.isEmpty())return
            for((rowid,values) in changes)db.updateWithOnConflict(table,values,"rowid=?",arrayOf(rowid.toString()),
                if(scope==null)SQLiteDatabase.CONFLICT_ABORT else SQLiteDatabase.CONFLICT_IGNORE)
            after=changes.last().first
        }
    }
    private fun encryptedSchema(db:SQLiteDatabase) {
        LocalVault.initializeArchiveKeys(app)
        db.execSQL("ALTER TABLE evidence ADD COLUMN sender_index TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE evidence ADD COLUMN conversation_index TEXT NOT NULL DEFAULT ''")
        for(name in listOf("evidence_sender","evidence_conversation","evidence_screen_order"))db.execSQL("DROP INDEX IF EXISTS $name")
        db.execSQL("CREATE INDEX evidence_sender ON evidence(scope,sender_index,stamp DESC)")
        db.execSQL("CREATE INDEX evidence_conversation ON evidence(scope,conversation_index,stamp DESC,capture_order DESC,id DESC)")
        db.execSQL("CREATE INDEX evidence_screen_order ON evidence(scope,conversation_index,sort_stamp DESC,sort_order DESC,id DESC)")
        db.execSQL("ALTER TABLE capture_windows ADD COLUMN thread_value TEXT NOT NULL DEFAULT ''")
        db.execSQL("CREATE TABLE archive_maintenance(pending INTEGER PRIMARY KEY)")
    }
    private fun protectWindow(scope:String,thread:String,tokens:String):ContentValues {
        val key=index(scope,"thread",thread)
        return ContentValues().apply {
            put("thread",key);put("thread_value",seal(scope,"capture_windows",key,"thread",thread))
            put("tokens",seal(scope,"capture_windows",key,"tokens",tokens))
        }
    }
    private fun upgradeRelayOutbox(db:SQLiteDatabase) {
        db.execSQL("ALTER TABLE outbox ADD COLUMN role TEXT NOT NULL DEFAULT 'child'")
        db.execSQL("ALTER TABLE outbox ADD COLUMN relay_kind TEXT NOT NULL DEFAULT 'urgent'")
        db.execSQL("ALTER TABLE outbox ADD COLUMN relay_version INTEGER NOT NULL DEFAULT 0")
        db.execSQL("UPDATE outbox SET relay_kind='data' WHERE priority=0")
    }
    private fun upgradeScreenOrder(db:SQLiteDatabase) {
        db.execSQL("ALTER TABLE evidence ADD COLUMN sort_stamp INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE evidence ADD COLUMN sort_order INTEGER NOT NULL DEFAULT 0")
        db.execSQL("UPDATE evidence SET sort_stamp=stamp,sort_order=capture_order")
        db.execSQL("CREATE INDEX evidence_screen_order ON evidence(scope,conversation_key,sort_stamp DESC,sort_order DESC,id DESC)")
        db.execSQL("ALTER TABLE capture_windows ADD COLUMN anchor INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE capture_windows ADD COLUMN start_order INTEGER NOT NULL DEFAULT 0")
    }
    private fun upgradeConversationSchema(db:SQLiteDatabase) {
        for((column,definition) in listOf("conversation_key" to "TEXT NOT NULL DEFAULT ''","conversation_label" to "TEXT NOT NULL DEFAULT ''",
            "account_label" to "TEXT NOT NULL DEFAULT ''","direction" to "TEXT NOT NULL DEFAULT 'unknown'",
            "review_state" to "TEXT NOT NULL DEFAULT 'new'","kind" to "TEXT NOT NULL DEFAULT 'device'","actionable" to "INTEGER NOT NULL DEFAULT 1","capture_order" to "INTEGER NOT NULL DEFAULT 0"))
            db.execSQL("ALTER TABLE evidence ADD COLUMN $column $definition")
        db.execSQL("UPDATE evidence SET conversation_key='legacy:'||sender,conversation_label=sender,kind=CASE WHEN reason IN ('stranger_message','sexual_or_grooming_content') THEN 'message' ELSE 'device' END,actionable=CASE WHEN reason IN ('heartbeat_ok','pairing_verified','test_alert','archive_recovery') THEN 0 ELSE 1 END")
        db.execSQL("CREATE INDEX evidence_conversation ON evidence(scope,conversation_key,stamp DESC,capture_order DESC,id DESC)")
        db.execSQL("CREATE INDEX evidence_review ON evidence(scope,kind,actionable,review_state,stamp DESC)")
        db.execSQL("ALTER TABLE outbox ADD COLUMN priority INTEGER NOT NULL DEFAULT 1")
        db.execSQL("CREATE TABLE capture_seen(scope TEXT NOT NULL,id TEXT NOT NULL,PRIMARY KEY(scope,id))")
        db.execSQL("CREATE TABLE capture_windows(scope TEXT NOT NULL,thread TEXT NOT NULL,tokens TEXT NOT NULL,updated INTEGER NOT NULL,PRIMARY KEY(scope,thread))")
    }

    fun hasSeen(scope: String, id: String): Boolean = readableDatabase.rawQuery(
        "SELECT 1 FROM seen WHERE scope=? AND id=?", arrayOf(scope,id)).use { it.moveToFirst() }

    fun append(scope: String, id: String, alert: JSONObject, legacy: Boolean = false): Boolean {
        require(alert.optString("type")!="captured_message" || ConversationCapture.valid(alert))
        val db = writableDatabase
        db.beginTransaction()
        try {
            val key = ContentValues().apply { put("scope",scope);put("id",id) }
            if (db.insertWithOnConflict("seen",null,key,SQLiteDatabase.CONFLICT_IGNORE) == -1L) return false
            val payload = JSONObject(alert.toString()).put("received_at_ms",System.currentTimeMillis())
            val captured=alert.optString("type")=="captured_message"
            val label=if(captured)alert.optString("conversation_label") else alert.optString("sender","未識別來源")
            val row = ContentValues(key).apply {
                put("sender",label.trim().removePrefix("@").lowercase(Locale.ROOT))
                put("conversation_key",if(captured)alert.getString("conversation_key") else "legacy:"+label.trim().removePrefix("@").lowercase(Locale.ROOT))
                put("conversation_label",label);put("account_label",alert.optString("account_label"))
                // An alert without text can say which side wrote the message; other alerts do not know.
                put("direction",alert.optString("direction").takeIf{captured || alert.optString("text").isEmpty() && it in setOf("incoming","outgoing")} ?: "unknown")
                put("kind",if(captured || alert.optString("reason") in setOf("stranger_message","sexual_or_grooming_content"))"message" else "device")
                put("actionable",if(ConversationCapture.actionable(alert))1 else 0)
                put("capture_order",if(captured)alert.optLong("capture_order") else 0)
                put("reason",alert.optString("reason","other"))
                put("stamp",alert.optLong("ts_ms").takeIf { it > 0 } ?: System.currentTimeMillis())
                put("sort_stamp",if(captured && alert.has("screen_anchor_ms"))alert.getLong("screen_anchor_ms") else getAsLong("stamp"))
                put("sort_order",if(captured && alert.has("screen_order"))alert.getLong("screen_order") else getAsLong("capture_order"))
                put("body",alert.optString("text"));put("payload",payload.toString());put("legacy",if(legacy)1 else 0);put("help_seen",if(legacy)1 else 0)
                if(!legacy) {
                    // Retention runs from the parent's receipt time; the child-supplied stamp (its clock) is for display only.
                    val base=System.currentTimeMillis()
                    put("retention_base",base);put("expires",base+retentionDays(scope)*DAY)
                }
            }
            db.insertOrThrow("evidence",null,protect(scope,id,row))
            db.delete("fragments","scope=? AND id=?",arrayOf(scope,id))
            db.setTransactionSuccessful()
            return true
        } finally { db.endTransaction() }
    }
    private fun decode(c: Cursor,threadOrder:Boolean=false): JSONObject = JSONObject(c.content("payload"))
        .put("_id",c.getString(c.getColumnIndexOrThrow("id")))
        .put("_saved",c.getInt(c.getColumnIndexOrThrow("saved"))==1)
        .put("_legacy_partial",c.getInt(c.getColumnIndexOrThrow("legacy"))==1)
        .put("_conversation_key",c.content("conversation_key"))
        .put("_conversation_label",c.content("conversation_label"))
        .put("_review_state",c.getString(c.getColumnIndexOrThrow("review_state")))
        .put("direction",c.getString(c.getColumnIndexOrThrow("direction")))
        .put("_sort_stamp",c.getLong(c.getColumnIndexOrThrow(if(threadOrder)"sort_stamp" else "stamp")))
        .put("_sort_order",c.getLong(c.getColumnIndexOrThrow(if(threadOrder)"sort_order" else "capture_order")))

    fun find(scope: String,id: String): JSONObject? = readableDatabase.rawQuery(
        "SELECT $evidenceColumns FROM evidence WHERE scope=? AND id=?",arrayOf(scope,id)).use { if(it.moveToFirst())decode(it) else null }

    private fun where(scope: String,q: EvidenceQuery): Pair<String,Array<String>> {
        readableDatabase
        val clauses = mutableListOf("scope=?");val args=mutableListOf(scope)
        if(q.sender!=null){clauses.add("sender_index=?");args.add(index(scope,"sender",q.sender))}
        if(q.conversationKey!=null){clauses.add("conversation_index=?");args.add(index(scope,"conversation",q.conversationKey))}
        q.before?.let { cursor ->
            val stamp=if(q.conversationKey!=null)"sort_stamp" else "stamp"
            val order=if(q.conversationKey!=null)"sort_order" else "capture_order"
            clauses.add("($stamp<? OR ($stamp=? AND ($order<? OR ($order=? AND id<?))))")
            args.addAll(listOf(cursor.stamp.toString(),cursor.stamp.toString(),cursor.order.toString(),cursor.order.toString(),cursor.id))
        }
        when(q.section){
            "conversations"->clauses.add("kind='message'")
            "review"->clauses.add("kind='message' AND actionable=1")
            "device"->clauses.add("kind='device'")
        }
        if(q.review in setOf("new","follow_up","reviewed")){clauses.add("review_state=?");args.add(q.review)}
        if(q.direction in ConversationCapture.directions){clauses.add("direction=?");args.add(q.direction)}
        if(q.savedOnly)clauses.add("saved=1")
        if(q.since>0){clauses.add("stamp>=?");args.add(q.since.toString())}
        when(q.filter){
            "all" -> clauses.add("reason NOT IN ('heartbeat_ok','pairing_verified','test_alert')")
            "high" -> clauses.add("reason='sexual_or_grooming_content'")
            "stranger" -> clauses.add("reason='stranger_message'")
            "followup" -> clauses.add("reason='flagged_contact_follow_up'")
            "device" -> clauses.add("reason IN ('tamper_attempt','heartbeat_ok','pairing_verified','unlock_used','test_alert')")
        }
        return clauses.joinToString(" AND ") to args.toTypedArray()
    }
    private fun matches(c:Cursor,q:EvidenceQuery):Boolean = q.text.isBlank() ||
        c.content("sender").contains(q.text.trim(),ignoreCase=true) || c.content("body").contains(q.text.trim(),ignoreCase=true)
    fun messages(scope: String,q: EvidenceQuery,limit: Int=31): List<JSONObject> {
        val (where,args)=where(scope,q)
        val order=if(q.conversationKey!=null)"sort_stamp DESC,sort_order DESC,id DESC" else "stamp DESC,capture_order DESC,id DESC"
        val offset=q.page.coerceAtLeast(0)*30L;val size=limit.coerceIn(1,61)
        val paging=if(q.text.isBlank())" LIMIT ? OFFSET ?" else ""
        return readableDatabase.rawQuery("SELECT ${if(q.text.isBlank())evidenceColumns else searchColumns} FROM evidence WHERE $where ORDER BY $order$paging",
            if(q.text.isBlank())args+arrayOf(size.toString(),offset.toString()) else args).use { c ->
            buildList {
                var skipped=0L
                while(c.moveToNext())if(matches(c,q)) {
                    if(q.text.isNotBlank() && skipped++<offset)continue
                    add(decode(c,q.conversationKey!=null));if(this.size==size)break
                }
            }
        }
    }
    private data class ConversationGroup(var summary:ConversationSummary,var cursor:EvidenceCursor,var priority:Int)
    fun conversations(scope:String,q:EvidenceQuery):List<ConversationSummary> {
        val (where,args)=where(scope,q)
        if(q.text.isBlank())return readableDatabase.rawQuery("SELECT scope,id,conversation_index,conversation_key,conversation_label,account_label,COUNT(*),SUM(CASE WHEN actionable=1 AND review_state<>'reviewed' THEN 1 ELSE 0 END),MAX(stamp),GROUP_CONCAT(DISTINCT CASE WHEN actionable=1 THEN reason END),MAX(CASE WHEN reason='sexual_or_grooming_content' THEN 2 ELSE 1 END) FROM evidence WHERE $where GROUP BY conversation_index",args).use { c ->
            val ranked=buildList{while(c.moveToNext())add(Triple(c.position,if(q.section=="review")c.getInt(10) else 0,c.getLong(8)))}
                .sortedWith(compareByDescending<Triple<Int,Int,Long>>{it.second}.thenByDescending{it.third})
            fun tied(a:Int,b:Int)=ranked[a].second==ranked[b].second && ranked[a].third==ranked[b].third
            val offset=q.page.coerceAtLeast(0)*30
            var from=minOf(offset,ranked.size);var to=minOf(offset+31,ranked.size)
            if(from<to){while(from>0 && tied(from-1,from))from--;while(to<ranked.size && tied(to,to-1))to++}
            ranked.subList(from,to).map { (position) -> c.moveToPosition(position)
                val last=readableDatabase.rawQuery("SELECT $evidenceColumns FROM evidence WHERE $where AND conversation_index=? ORDER BY sort_stamp DESC,sort_order DESC,id DESC LIMIT 1",args+arrayOf(c.string("conversation_index"))).use {
                    check(it.moveToFirst());val payload=JSONObject(it.content("payload"))
                    Triple(it.content("body"),payload.optString("conversation_kind","unknown"),ConversationCapture.unidentifiedLegacyLabel(payload)) to payload.optBoolean("content_free")
                }
                c.getInt(10) to ConversationSummary(c.content("conversation_key"),c.content("conversation_label"),c.content("account_label"),
                    c.getInt(6),c.getInt(7),c.getLong(8),last.first.first,c.getString(9)?.split(",")?:emptyList(),last.first.second,last.first.third,last.second)
            }.sortedWith(compareByDescending<Pair<Int,ConversationSummary>>{if(q.section=="review")it.first else 0}
                .thenByDescending{it.second.latest}.thenBy{it.second.key}).drop(offset-from).take(31).map{it.second}
        }
        val groups=mutableMapOf<String,ConversationGroup>()
        val comparator=compareBy<EvidenceCursor>{it.stamp}.thenBy{it.order}.thenBy{it.id}
        readableDatabase.rawQuery("SELECT $searchColumns FROM evidence WHERE $where ORDER BY sort_stamp DESC,sort_order DESC,id DESC",args).use { c ->
            while(c.moveToNext())if(matches(c,q)) {
                val key=c.string("conversation_index");val previous=groups[key]
                val position=EvidenceCursor(c.number("sort_stamp"),c.number("sort_order"),c.string("id"))
                val latest=previous==null || comparator.compare(position,previous.cursor)>0
                val payload=if(latest)JSONObject(c.content("payload")) else null
                val actionable=c.number("actionable")==1L;val reason=c.string("reason")
                val old=previous?.summary
                val summary=ConversationSummary(old?.key?:c.content("conversation_key"),old?.label?:c.content("conversation_label"),old?.account?:c.content("account_label"),
                    (old?.count?:0)+1,(old?.unreviewed?:0)+if(actionable && c.string("review_state")!="reviewed")1 else 0,
                    maxOf(old?.latest?:0,c.number("stamp")),if(latest)c.content("body") else old!!.preview,
                    ((old?.categories?:emptyList())+if(actionable)listOf(reason) else emptyList()).distinct(),
                    payload?.optString("conversation_kind","unknown")?:old!!.kind,if(payload!=null)ConversationCapture.unidentifiedLegacyLabel(payload) else old!!.unidentified,
                    payload?.optBoolean("content_free") ?: old!!.contentFree)
                groups[key]=ConversationGroup(summary,if(latest)position else previous!!.cursor,maxOf(previous?.priority?:0,if(reason=="sexual_or_grooming_content")2 else 1))
            }
        }
        return groups.values.sortedWith(compareByDescending<ConversationGroup>{if(q.section=="review")it.priority else 0}
            .thenByDescending{it.summary.latest}.thenBy{it.summary.key}).drop(q.page.coerceAtLeast(0)*30).take(31).map{it.summary}
    }
    fun timeline(scope:String,q:EvidenceQuery,limit:Int=31):List<JSONObject> = messages(scope,q,limit).asReversed()
    fun review(scope:String,id:String,state:String) {
        require(state in setOf("new","follow_up","reviewed"))
        writableDatabase.update("evidence",ContentValues().apply{put("review_state",state)},"scope=? AND id=? AND actionable=1",arrayOf(scope,id))
    }
    fun save(scope: String,id: String,value: Boolean) { writableDatabase.update("evidence",ContentValues().apply{put("saved",if(value)1 else 0)},"scope=? AND id=?",arrayOf(scope,id)) }
    fun nextAdvice(scope: String): JSONObject? = readableDatabase.rawQuery(
        "SELECT $evidenceColumns FROM evidence WHERE scope=? AND reason='sexual_or_grooming_content' AND help_seen=0 ORDER BY stamp DESC,id DESC LIMIT 1",arrayOf(scope)).use { if(it.moveToFirst())decode(it) else null }
    fun acknowledgeAdvice(scope: String) { writableDatabase.execSQL("UPDATE evidence SET help_seen=1 WHERE scope=? AND help_seen=0",arrayOf(scope)) }
    fun deleteArchive(scope: String) {
        val db=writableDatabase;db.beginTransaction()
        try {
            db.execSQL("INSERT OR IGNORE INTO seen(scope,id) SELECT DISTINCT scope,id FROM fragments WHERE scope=?",arrayOf(scope))
            db.execSQL("INSERT OR IGNORE INTO seen(scope,id) SELECT scope,id FROM evidence WHERE scope=?",arrayOf(scope))
            discardPending(scope,"child","data");discardPending(scope,"child","urgent")
            db.delete("evidence","scope=?",arrayOf(scope));db.delete("fragments","scope=?",arrayOf(scope))
            db.delete("capture_windows","scope=?",arrayOf(scope))
            tombstoneScores(db,scope,System.currentTimeMillis())
            for(table in riskTables)db.delete(table,"scope=?",arrayOf(scope))
            db.delete("sent_log","scope=?",arrayOf(scope))
            db.setTransactionSuccessful()
        }
        finally { db.endTransaction() }
    }
    fun deleteMessage(scope: String,id: String) {
        val db=writableDatabase;db.beginTransaction()
        try {
            db.execSQL("INSERT OR IGNORE INTO seen(scope,id) VALUES(?,?)",arrayOf(scope,id))
            db.execSQL("INSERT OR IGNORE INTO capture_seen(scope,id) VALUES(?,?)",arrayOf(scope,id))
            db.execSQL("UPDATE outbox_lifetimes SET blocked=1 WHERE scope=? AND id=?",arrayOf(scope,id))
            for(table in listOf("evidence","fragments"))db.delete(table,"scope=? AND id=?",arrayOf(scope,id))
            db.delete("outbox","scope=? AND event_id=?",arrayOf(scope,id))
            db.delete("capture_windows","scope=?",arrayOf(scope));db.setTransactionSuccessful()
        }finally{db.endTransaction()}
    }
    fun otherArchiveCount(scope: String): Int = readableDatabase.rawQuery(
        "SELECT (SELECT COUNT(*) FROM evidence WHERE scope<>?)+(SELECT COUNT(DISTINCT scope||':'||id) FROM fragments WHERE scope<>?)+(SELECT COUNT(*) FROM risk_store WHERE scope<>?)+(SELECT COUNT(*) FROM risk_scores WHERE scope<>?)",arrayOf(scope,scope,scope,scope)).use{it.moveToFirst();it.getInt(0)}
    /** The parent's own choice when leaving: every family record on this phone, what still waits to be sent, and the names kept with cleared scores.
     *  The "already seen" ids stay: they hold no content and stop old records from being taken again. */
    fun deleteEverything() {
        val db=writableDatabase;db.beginTransaction()
        try {
            deleteOtherArchives("")
            for(table in listOf("outbox","sent_log","risk_tombstones"))db.delete(table,null,null)
            db.setTransactionSuccessful()
        }
        finally { db.endTransaction() }
    }
    fun deleteOtherArchives(scope: String) {
        val db=writableDatabase;db.beginTransaction()
        try {
            val scopes=db.rawQuery("SELECT scope FROM evidence WHERE scope<>? UNION SELECT scope FROM fragments WHERE scope<>? UNION SELECT scope FROM capture_windows WHERE scope<>? UNION SELECT scope FROM outbox WHERE scope<>? AND role='child' AND relay_kind IN ('data','urgent') UNION SELECT scope FROM risk_store WHERE scope<>? UNION SELECT scope FROM risk_threads WHERE scope<>? UNION SELECT scope FROM risk_results WHERE scope<>? UNION SELECT scope FROM risk_unknown WHERE scope<>? UNION SELECT scope FROM risk_authors WHERE scope<>? UNION SELECT scope FROM risk_partial WHERE scope<>? UNION SELECT scope FROM risk_scores WHERE scope<>? UNION SELECT scope FROM risk_state WHERE scope<>?",arrayOf(scope,scope,scope,scope,scope,scope,scope,scope,scope,scope,scope,scope)).use{c->buildList{while(c.moveToNext())add(c.getString(0))}}
            for(old in scopes)deleteArchive(old)
            db.setTransactionSuccessful()
        }
        finally { db.endTransaction() }
    }

    // ---- Scores-only mode (schema 9). Child: risk_store, risk_threads, risk_results, risk_unknown (set-aside group chats), risk_authors, risk_partial (schema 14). Parent: risk_scores, risk_state, risk_tombstones, risk_replay. ----
    private val riskChildTables=listOf("risk_store","risk_threads","risk_results","risk_unknown","risk_authors","risk_partial")
    private val riskParentTables=listOf("risk_scores","risk_state")
    private val riskTables=riskChildTables+riskParentTables
    private fun riskSchema(db:SQLiteDatabase) {
        // Text and labels are sealed like the evidence table; thread identity is a blind index.
        db.execSQL("CREATE TABLE IF NOT EXISTS risk_store(seq INTEGER PRIMARY KEY AUTOINCREMENT,scope TEXT NOT NULL,id TEXT NOT NULL,thread_index TEXT NOT NULL,label TEXT NOT NULL,direction TEXT NOT NULL,body TEXT NOT NULL,stamp INTEGER NOT NULL,sort_stamp INTEGER NOT NULL,sort_order INTEGER NOT NULL,UNIQUE(scope,id))")
        db.execSQL("CREATE INDEX IF NOT EXISTS risk_store_thread ON risk_store(scope,thread_index,sort_stamp DESC,sort_order DESC,id DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS risk_store_stamp ON risk_store(scope,stamp)")
        db.execSQL("CREATE TABLE IF NOT EXISTS risk_threads(scope TEXT NOT NULL,thread_index TEXT NOT NULL,label TEXT NOT NULL,scored_seq INTEGER NOT NULL DEFAULT 0,sent_sig TEXT NOT NULL DEFAULT '',PRIMARY KEY(scope,thread_index))")
        db.execSQL("CREATE TABLE IF NOT EXISTS risk_results(seq INTEGER PRIMARY KEY AUTOINCREMENT,scope TEXT NOT NULL,thread_index TEXT NOT NULL,score REAL,reason TEXT,scored_at INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS risk_results_thread ON risk_results(scope,thread_index,scored_at)")
        // Content-free: which distinct incoming authors an unknown-kind thread has shown (blind indexes only).
        db.execSQL("CREATE TABLE IF NOT EXISTS risk_authors(scope TEXT NOT NULL,thread_index TEXT NOT NULL,author_index TEXT NOT NULL,seen_at INTEGER NOT NULL,PRIMARY KEY(scope,thread_index,author_index))")
        addColumn(db,"risk_store","body_hash","TEXT NOT NULL DEFAULT ''")
        addColumn(db,"risk_store","source","TEXT NOT NULL DEFAULT ''")
        addColumn(db,"risk_store","matched","INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE TABLE IF NOT EXISTS risk_unknown(scope TEXT NOT NULL,thread_index TEXT NOT NULL,seen_at INTEGER NOT NULL,PRIMARY KEY(scope,thread_index))")
        db.execSQL("CREATE TABLE IF NOT EXISTS risk_scores(scope TEXT NOT NULL,label_index TEXT NOT NULL,label TEXT NOT NULL,result TEXT NOT NULL,scored_at INTEGER NOT NULL,first_reached_50 INTEGER,PRIMARY KEY(scope,label_index))")
        // Content-free replay guard: the last 64 report ids per scope survive deleteArchive, like the seen tombstones.
        db.execSQL("CREATE TABLE IF NOT EXISTS risk_replay(seq INTEGER PRIMARY KEY AUTOINCREMENT,scope TEXT NOT NULL,command_id TEXT NOT NULL,UNIQUE(scope,command_id))")
        addColumn(db,"risk_replay","stored_at","INTEGER NOT NULL DEFAULT 0")
        // Per-label deletion tombstones: a deleted score is not resurrected by a resend, and a notified one does not notify again.
        db.execSQL("CREATE TABLE IF NOT EXISTS risk_tombstones(scope TEXT NOT NULL,label_index TEXT NOT NULL,label TEXT NOT NULL,deleted_at INTEGER NOT NULL,notified_at INTEGER,PRIMARY KEY(scope,label_index))")
        db.execSQL("CREATE TABLE IF NOT EXISTS risk_state(scope TEXT PRIMARY KEY,policy_id TEXT,model TEXT NOT NULL,consent TEXT NOT NULL,paused INTEGER NOT NULL,paused_at INTEGER,last_run INTEGER,scored_count INTEGER NOT NULL,unknown_threads INTEGER NOT NULL,sent_at INTEGER NOT NULL,received_at INTEGER NOT NULL)")
        addColumn(db,"risk_state","active","INTEGER NOT NULL DEFAULT 0")
    }
    private fun riskTagsSchema(db:SQLiteDatabase) {
        addColumn(db,"risk_scores","tags","TEXT")
        addColumn(db,"risk_results","tags","TEXT")
    }
    /** Chats are analysed in blocks: which stored messages an analysis has included, and which chats had some it never did. */
    private fun riskBlocksSchema(db:SQLiteDatabase) {
        addColumn(db,"risk_store","analysed","INTEGER NOT NULL DEFAULT 0")
        addColumn(db,"risk_state","partly_read","INTEGER NOT NULL DEFAULT 0")
        // Content-free. pending=1: messages the last run left for the next one; pending=0: messages dropped or cut before they were analysed.
        db.execSQL("CREATE TABLE IF NOT EXISTS risk_partial(scope TEXT NOT NULL,thread_index TEXT NOT NULL,seen_at INTEGER NOT NULL,pending INTEGER NOT NULL,PRIMARY KEY(scope,thread_index))")
    }
    private fun addColumn(db:SQLiteDatabase,table:String,column:String,definition:String) {
        val has=db.rawQuery("PRAGMA table_info($table)",null).use{c->var found=false;while(c.moveToNext())if(c.getString(1)==column)found=true;found}
        if(!has)db.execSQL("ALTER TABLE $table ADD COLUMN $column $definition")
    }
    /**
     * Remembers the deletion of score rows (all of a scope's, or those that arrived at or before [upTo], each up to its own date), by blind index only: the name goes with
     * the score. The index belongs to one family key, so [rotate] turns the rows into one time per family, up to which no score is taken.
     * What the parent deleted also leaves a [deletedMark] in `label`: the child sends a chat's highest score of 14 days, so it sends that one again.
     */
    private fun tombstoneScores(db:SQLiteDatabase,scope:String,now:Long,upTo:Long?=null) {
        db.execSQL("INSERT OR REPLACE INTO risk_tombstones(scope,label_index,label,deleted_at,notified_at,up_to) SELECT scope,label_index,COALESCE((SELECT t.label FROM risk_tombstones t WHERE t.scope=risk_scores.scope AND t.label_index=risk_scores.label_index),''),?,first_reached_50,${if(upTo!=null)"scored_at" else "?"} FROM risk_scores WHERE scope=?"+(if(upTo!=null)" AND received_at<=?" else ""),
            if(upTo!=null)arrayOf(now,scope,upTo) else arrayOf(now,now,scope))
        if(upTo!=null)return
        db.rawQuery("SELECT label_index,result,label FROM risk_scores WHERE scope=?",arrayOf(scope)).use{c->while(c.moveToNext()) {
            val mark=try{JSONObject(open(scope,"risk_scores",c.getString(0),"result",c.getString(1))).optDouble("score").takeUnless{it.isNaN()}?.let{deletedMark(open(scope,"risk_scores",c.getString(0),"label",c.getString(2)),it)}}catch(_:Exception){null}
            if(mark!=null)db.execSQL("UPDATE risk_tombstones SET label=TRIM(label||' '||?) WHERE scope=? AND label_index=?",arrayOf(mark,scope,c.getString(0)))
        }}
    }
    /** A blind index of a chat with its deleted score, of no family: it outlives a key update, where the names' indexes end. Two chats with the same text have the same score, so the name counts too. */
    private fun deletedMark(label:String,score:Double):String = index("deleted-scores","score",scoreName(label)+"|"+score)
    private fun deletedMarks(db:SQLiteDatabase,scope:String,key:String):Set<String> = db.rawQuery("SELECT label FROM risk_tombstones WHERE scope=? AND label_index IN (?,'')",arrayOf(scope,key))
        .use{c->buildSet{while(c.moveToNext())addAll(c.getString(0).split(' '))}}
    private fun scoreLabelKey(scope:String,label:String):String = index(scope,"score_label",scoreName(label))
    private fun scoreName(label:String):String = label.trim().removePrefix("@").lowercase(Locale.ROOT)
    private fun protectScore(scope:String,label:String,result:String):ContentValues {
        val key=scoreLabelKey(scope,label)
        return ContentValues().apply{put("label_index",key);put("label",seal(scope,"risk_scores",key,"label",label));put("result",seal(scope,"risk_scores",key,"result",result))}
    }
    /** Deletes messages older than 14 days; a chat that loses one no analysis had included is remembered as partly read. */
    private fun expireRiskMessages(db:SQLiteDatabase,scope:String,now:Long) {
        val cutoff=(now-RiskLimits.DAYS*DAY).toString()
        db.execSQL("INSERT OR REPLACE INTO risk_partial(scope,thread_index,seen_at,pending) SELECT DISTINCT scope,thread_index,?,0 FROM risk_store WHERE scope=? AND analysed=0 AND stamp<?",arrayOf(now,scope,cutoff))
        db.execSQL("DELETE FROM risk_store WHERE scope=? AND stamp<?",arrayOf(scope,cutoff))
    }
    private fun pruneRisk(db:SQLiteDatabase,scope:String,now:Long) {
        val cutoff=(now-RiskLimits.DAYS*DAY).toString()
        expireRiskMessages(db,scope,now)
        db.execSQL("DELETE FROM risk_partial WHERE scope=? AND seen_at<?",arrayOf(scope,cutoff))
        db.execSQL("DELETE FROM risk_results WHERE scope=? AND scored_at<?",arrayOf(scope,cutoff))
        db.execSQL("DELETE FROM risk_unknown WHERE scope=? AND seen_at<?",arrayOf(scope,cutoff))
        db.execSQL("DELETE FROM risk_authors WHERE scope=? AND seen_at<?",arrayOf(scope,cutoff))
        db.execSQL("DELETE FROM risk_threads WHERE scope=? AND thread_index NOT IN (SELECT thread_index FROM risk_store WHERE scope=?) AND thread_index NOT IN (SELECT thread_index FROM risk_results WHERE scope=?)",arrayOf(scope,scope,scope))
        // Parent copies expire on the archive's clock, counted from their arrival.
        val retention=(now-retentionDays(scope)*DAY).toString()
        tombstoneScores(db,scope,now,now-retentionDays(scope)*DAY)
        db.execSQL("DELETE FROM risk_scores WHERE scope=? AND received_at<=?",arrayOf(scope,retention))
        db.execSQL("DELETE FROM risk_tombstones WHERE scope=? AND deleted_at<?",arrayOf(scope,(now-30*DAY).toString()))
        db.execSQL("DELETE FROM risk_deleted WHERE scope=? AND up_to<?",arrayOf(scope,(now-60*DAY).toString()))
        db.execSQL("DELETE FROM risk_replay WHERE scope=? AND stored_at<?",arrayOf(scope,(now-RiskLimits.REPLAY_KEEP_MS).toString()))
        db.execSQL("DELETE FROM risk_state WHERE scope=? AND received_at<=?",arrayOf(scope,retention))
    }
    /** Child: content-free marker so a re-read message is neither stored nor alerted twice. True when [id] is new. */
    fun captured(scope:String,id:String,now:Long=System.currentTimeMillis()):Boolean = readableDatabase.rawQuery("SELECT 1 FROM capture_seen WHERE scope=? AND id=?",arrayOf(scope,id)).use{it.moveToFirst()}
        .also{if(it)writableDatabase.execSQL("UPDATE capture_seen SET stored_at=? WHERE scope=? AND id=? AND (stored_at IS NULL OR stored_at<?)",arrayOf(now,scope,id,now-DAY))}
    /** Child, alerts only: true when the message [sig] was reported within [repeatMs]. Kept as a blind index with the time of the report. */
    fun reported(scope:String,sig:String,now:Long,repeatMs:Long):Boolean {
        val id=reportedId(sig)
        if(repeatMs==Long.MAX_VALUE)return captured(scope,id,now)
        val at=readableDatabase.rawQuery("SELECT stored_at FROM capture_seen WHERE scope=? AND id=?",arrayOf(scope,id)).use{if(it.moveToFirst())it.getLong(0) else return false}
        return now-at in 0 until repeatMs
    }
    fun markReported(scope:String,sig:String,now:Long) {
        writableDatabase.insertWithOnConflict("capture_seen",null,ContentValues().apply{put("scope",scope);put("id",reportedId(sig));put("stored_at",now)},SQLiteDatabase.CONFLICT_REPLACE)
    }
    private fun reportedId(sig:String):String { writableDatabase;return "reported:"+LocalVault.blindIndex(app,"reported",sig) }   // opening the database creates the key
    fun markCaptured(scope:String,id:String,now:Long=System.currentTimeMillis()):Boolean = !captured(scope,id,now) &&
        writableDatabase.insertWithOnConflict("capture_seen",null,ContentValues().apply{put("scope",scope);put("id",id);put("stored_at",now)},SQLiteDatabase.CONFLICT_IGNORE)!=-1L
    /**
     * Child: stores one message of a one-to-one thread (caller's transaction) and enforces [RiskLimits.MESSAGES] per thread and 14 days.
     * [threadKey] is the normalised conversation label. The same message read through two routes is kept once, one to one:
     * a screen row claims at most one notification row with the same direction and text that is not newer than the
     * capture (the newest such row, so an older, distinct "ok" stays) (the notification row is dropped, the screen row's position is kept), and a notification arriving after the
     * screen read is dropped if an unclaimed screen row matches. So "ok","ok" stays two messages.
     */
    class SealedRiskMessage internal constructor(val thread:String,val bodyHash:String,val label:String,val body:String)
    fun sealRiskMessage(scope:String,id:String,threadKey:String,label:String,text:String):SealedRiskMessage = SealedRiskMessage(index(scope,"conversation",threadKey),
        index(scope,"risk_body",text),seal(scope,"risk_store",id,"label",label),seal(scope,"risk_store",id,"body",text))
    fun storeRiskMessage(scope:String,id:String,threadKey:String,label:String,direction:String,text:String,stamp:Long,sortStamp:Long,sortOrder:Long,now:Long,source:String=""):Boolean =
        storeRiskMessage(scope,id,direction,sealRiskMessage(scope,id,threadKey,label,text),stamp,sortStamp,sortOrder,now,source)
    fun storeRiskMessage(scope:String,id:String,direction:String,sealed:SealedRiskMessage,stamp:Long,sortStamp:Long,sortOrder:Long,now:Long,source:String="",tidy:Boolean=true):Boolean {
        require(direction in setOf("incoming","outgoing"))
        val db=writableDatabase;val thread=sealed.thread
        val bodyHash=sealed.bodyHash
        var matched=0;var analysed=0
        if(source=="visible_dm") {
            val claim=db.rawQuery("SELECT seq,analysed FROM risk_store WHERE scope=? AND thread_index=? AND direction=? AND body_hash=? AND source='notification' AND stamp<=? ORDER BY stamp DESC LIMIT 1",
                arrayOf(scope,thread,direction,bodyHash,stamp.toString())).use{if(it.moveToFirst())it.getLong(0) to it.getInt(1) else null}
            if(claim!=null){db.delete("risk_store","seq=?",arrayOf(claim.first.toString()));matched=1;analysed=claim.second}
        } else if(source=="notification") {
            val screenRow=db.rawQuery("SELECT seq FROM risk_store WHERE scope=? AND thread_index=? AND direction=? AND body_hash=? AND source='visible_dm' AND matched=0 AND stamp>=? ORDER BY stamp LIMIT 1",
                arrayOf(scope,thread,direction,bodyHash,stamp.toString())).use{if(it.moveToFirst())it.getLong(0) else null}
            if(screenRow!=null){db.execSQL("UPDATE risk_store SET matched=1 WHERE seq=?",arrayOf(screenRow));return false}
        }
        val row=ContentValues().apply {
            put("scope",scope);put("id",id);put("thread_index",thread);put("direction",direction)
            put("label",sealed.label);put("body",sealed.body)
            put("stamp",stamp);put("sort_stamp",sortStamp);put("sort_order",sortOrder);put("body_hash",bodyHash);put("source",source);put("matched",matched);put("analysed",analysed)
        }
        val inserted=db.insertWithOnConflict("risk_store",null,row,SQLiteDatabase.CONFLICT_IGNORE)!=-1L
        if(inserted && tidy)tidyRiskThread(scope,thread,now)
        return inserted
    }
    /** Child (caller's transaction): the 14 days and [RiskLimits.MESSAGES] per [thread]. An import stores a whole chat with `tidy=false` and calls this once after it. */
    fun tidyRiskThread(scope:String,thread:String,now:Long) {
        val db=writableDatabase
        expireRiskMessages(db,scope,now)
        val beyond="scope=? AND thread_index=? AND seq NOT IN (SELECT seq FROM risk_store WHERE scope=? AND thread_index=? ORDER BY sort_stamp DESC,sort_order DESC,id DESC LIMIT ${RiskLimits.MESSAGES})"
        val args=arrayOf(scope,thread,scope,thread)
        if(db.rawQuery("SELECT 1 FROM risk_store WHERE $beyond AND analysed=0 LIMIT 1",args).use{it.moveToFirst()})noteRiskPartial(scope,thread,now)
        db.delete("risk_store",beyond,args)
    }
    /** Child: true while [threadKey] is marked as looking like a group chat (excluded, within the 14-day window). */
    fun riskExcluded(scope:String,threadKey:String,now:Long):Boolean = readableDatabase.rawQuery("SELECT 1 FROM risk_unknown WHERE scope=? AND thread_index=? AND seen_at>=?",
        arrayOf(scope,index(scope,"conversation",threadKey),(now-RiskLimits.DAYS*DAY).toString())).use{it.moveToFirst()}
    /** Child: remembers that [title] named a group chat, so it is never sent as an account name. A blind index only, also kept when the scoring store is wiped or the family key changes. */
    fun noteGroupTitle(title:String) {
        if(markCaptured(GROUP_TITLES,groupTitleId(title)))writableDatabase.execSQL("DELETE FROM capture_seen WHERE scope=? AND rowid NOT IN (SELECT rowid FROM capture_seen WHERE scope=? ORDER BY stored_at DESC,rowid DESC LIMIT $GROUP_TITLES_KEPT)",arrayOf(GROUP_TITLES,GROUP_TITLES))
    }
    fun isGroupTitle(title:String):Boolean = captured(GROUP_TITLES,groupTitleId(title))
    private fun groupTitleId(title:String)="group:"+index("group","title",title)
    /** Child: records an incoming author of an unknown-kind thread (blind index only) and returns how many distinct ones it has shown. */
    fun noteRiskAuthor(scope:String,threadKey:String,author:String,now:Long):Int {
        val db=writableDatabase;val thread=index(scope,"conversation",threadKey)
        db.insertWithOnConflict("risk_authors",null,ContentValues().apply{put("scope",scope);put("thread_index",thread);put("author_index",index(scope,"risk_author",author));put("seen_at",now)},SQLiteDatabase.CONFLICT_REPLACE)
        return db.rawQuery("SELECT COUNT(*) FROM risk_authors WHERE scope=? AND thread_index=? AND seen_at>=?",arrayOf(scope,thread,(now-RiskLimits.DAYS*DAY).toString())).use{it.moveToFirst();it.getInt(0)}
    }
    /** Child: a notification said that [threadKey] is a one-to-one chat. Blind index only, forgotten 14 days after it was last said. */
    fun noteRiskDirect(scope:String,threadKey:String,now:Long) {
        writableDatabase.insertWithOnConflict("risk_authors",null,ContentValues().apply{put("scope",scope);put("thread_index",index(scope,"direct_thread",threadKey));put("author_index","direct");put("seen_at",now)},SQLiteDatabase.CONFLICT_REPLACE)
    }
    fun riskDirect(scope:String,threadKey:String,now:Long):Boolean = readableDatabase.rawQuery("SELECT 1 FROM risk_authors WHERE scope=? AND thread_index=? AND seen_at>=?",
        arrayOf(scope,index(scope,"direct_thread",threadKey),(now-RiskLimits.DAYS*DAY).toString())).use{it.moveToFirst()}
    /**
     * Child: sets a thread aside as a group chat (a group record, or a second incoming author): marks it first, then deletes
     * what was kept. True if it was not already marked. The marker is a blind index only and expires 14 days after last seen.
     * A label a notification also gave to a one-to-one chat names two chats: only what was read from the screen, which may be
     * the group's, is deleted. What notifications brought of the one-to-one chat stays, with its score; false then.
     */
    fun excludeRiskThread(scope:String,threadKey:String,now:Long):Boolean {
        val db=writableDatabase;val thread=index(scope,"conversation",threadKey)
        val fresh=!riskExcluded(scope,threadKey,now)
        noteRiskUnknown(scope,threadKey,now)
        if(riskDirect(scope,threadKey,now)) {
            db.delete("risk_store","scope=? AND thread_index=? AND source='visible_dm' AND matched=0",arrayOf(scope,thread))
            return false
        }
        forgetRiskThread(scope,threadKey)
        return fresh
    }
    /** Child: deletes what is kept of a chat, its scores too. */
    fun forgetRiskThread(scope:String,threadKey:String) {
        for(table in listOf("risk_store","risk_results","risk_threads","risk_authors","risk_partial"))writableDatabase.delete(table,"scope=? AND thread_index=?",arrayOf(scope,index(scope,"conversation",threadKey)))
    }
    /**
     * Child, import (caller's transaction): a chat whose two people the file does not tell apart. No text is kept and nothing is
     * scored; the parent gets a "needs review" row under [label], dated by its newest message [at], so a repeated import adds nothing.
     */
    fun noteRiskUnclear(scope:String,threadKey:String,label:String,at:Long) {
        val db=writableDatabase;val thread=index(scope,"conversation",threadKey)
        if(db.rawQuery("SELECT 1 FROM risk_results WHERE scope=? AND thread_index=? AND scored_at>=?",arrayOf(scope,thread,at.toString())).use{it.moveToFirst()})return
        db.insertOrThrow("risk_results",null,ContentValues().apply{put("scope",scope);put("thread_index",thread);put("reason","insufficient_context");put("scored_at",at)})
        db.insertWithOnConflict("risk_threads",null,ContentValues().apply{put("scope",scope);put("thread_index",thread);put("label",seal(scope,"risk_threads",thread,"label",label))},SQLiteDatabase.CONFLICT_IGNORE)
    }
    /** Child: marks a thread set aside as a group chat (or refreshes the marker); keeps no text. */
    fun noteRiskUnknown(scope:String,threadKey:String,now:Long) {
        writableDatabase.insertWithOnConflict("risk_unknown",null,ContentValues().apply{put("scope",scope);put("thread_index",index(scope,"conversation",threadKey));put("seen_at",now)},SQLiteDatabase.CONFLICT_REPLACE)
    }
    fun riskUnknownCount(scope:String,now:Long):Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM risk_unknown WHERE scope=? AND seen_at>=?",arrayOf(scope,(now-RiskLimits.DAYS*DAY).toString())).use{it.moveToFirst();it.getInt(0)}
    /** Child: threads with a stored message no analysis has included yet, and the newest such message. */
    fun riskDueThreads(scope:String):List<Pair<String,Long>> = readableDatabase.rawQuery(
        "SELECT thread_index,MAX(seq) FROM risk_store WHERE scope=? AND analysed=0 GROUP BY thread_index ORDER BY MAX(seq)",arrayOf(scope)).use { c ->
        buildList{while(c.moveToNext())add(c.getString(0) to c.getLong(1))}
    }
    /** Child: the next block of a thread to analyse, oldest first (see [RiskBlocks]); empty when every message of it has been included. */
    internal fun riskBlock(scope:String,thread:String,now:Long=System.currentTimeMillis()):List<StoredRiskMessage> {
        val rows=readableDatabase.rawQuery("SELECT seq,analysed FROM risk_store WHERE scope=? AND thread_index=? AND stamp>=? ORDER BY sort_stamp,sort_order,id",
            arrayOf(scope,thread,(now-RiskLimits.DAYS*DAY).toString())).use{c->buildList{while(c.moveToNext())add(c.getLong(0) to (c.getInt(1)==0))}}
        val block=RiskBlocks.next(rows.map{it.second})?.map{rows[it]} ?: return emptyList()
        return block.map { (seq,unread) -> readableDatabase.rawQuery("SELECT id,direction,body FROM risk_store WHERE seq=?",arrayOf(seq.toString())).use { c ->
            if(!c.moveToFirst())return emptyList()   // wiped meanwhile
            StoredRiskMessage(seq,unread,riskMessage(scope,c))
        } }
    }
    private fun riskMessage(scope:String,c:Cursor)=RiskMessage(if(c.getString(1)=="outgoing")"child" else "other",RiskMessages.sanitize(open(scope,"risk_store",c.getString(0),"body",c.getString(2))))
    /** Child: some messages of this chat ([thread] is its blind index) were left out of the analysis for good. */
    private fun noteRiskPartial(scope:String,thread:String,now:Long) {
        writableDatabase.insertWithOnConflict("risk_partial",null,ContentValues().apply{put("scope",scope);put("thread_index",thread);put("seen_at",now);put("pending",0)},SQLiteDatabase.CONFLICT_REPLACE)
    }
    /** Child, import: the chat keyed [threadKey] had more recent messages in the file than are kept. */
    fun noteRiskCut(scope:String,threadKey:String,now:Long)=noteRiskPartial(scope,index(scope,"conversation",threadKey),now)
    /** Child, at the end of a run: the chats that still have messages waiting for the next one. */
    fun setRiskBacklog(scope:String,now:Long) {
        val db=writableDatabase;db.beginTransaction()
        try {
            db.delete("risk_partial","scope=? AND pending=1",arrayOf(scope))
            db.execSQL("INSERT OR IGNORE INTO risk_partial(scope,thread_index,seen_at,pending) SELECT DISTINCT scope,thread_index,?,1 FROM risk_store WHERE scope=? AND analysed=0",arrayOf(now,scope))
            db.setTransactionSuccessful()
        }finally{db.endTransaction()}
    }
    /** Child: how many chats have messages that were not analysed, for good or until the next run. */
    fun riskPartialCount(scope:String,now:Long):Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM risk_partial WHERE scope=? AND seen_at>=?",arrayOf(scope,(now-RiskLimits.DAYS*DAY).toString())).use{it.moveToFirst();it.getInt(0)}
    /** Child: the newest [limit] messages of a thread, oldest first. */
    internal fun riskThreadMessages(scope:String,thread:String,limit:Int=RiskModelSpec.WINDOW,now:Long=System.currentTimeMillis()):List<RiskMessage> = readableDatabase.rawQuery(
        "SELECT id,direction,body FROM risk_store WHERE scope=? AND thread_index=? AND stamp>=? ORDER BY sort_stamp DESC,sort_order DESC,id DESC LIMIT ?",arrayOf(scope,thread,(now-RiskLimits.DAYS*DAY).toString(),limit.toString())).use { c ->
        buildList{while(c.moveToNext())add(riskMessage(scope,c))}
    }.asReversed()
    /**
     * Child: records the result of one block. False (nothing written) if the thread's messages are gone, e.g. after a wipe. [included]
     * are the messages the analysis covered (all up to [seq] when null); [partial] says that some of them were never really read.
     */
    fun saveRiskResult(scope:String,thread:String,seq:Long,score:Double?,reason:String?,now:Long,tags:Set<String> = emptySet(),included:List<Long>?=null,partial:Boolean=false):Boolean {
        require((score==null)==(reason!=null))
        val db=writableDatabase;db.beginTransaction()
        try {
            val label=db.rawQuery("SELECT id,label FROM risk_store WHERE scope=? AND thread_index=? ORDER BY seq DESC LIMIT 1",arrayOf(scope,thread)).use {
                if(!it.moveToFirst()){return false}
                open(scope,"risk_store",it.getString(0),"label",it.getString(1))
            }
            db.insertOrThrow("risk_results",null,ContentValues().apply{put("scope",scope);put("thread_index",thread);if(score!=null)put("score",score) else putNull("score");if(reason!=null)put("reason",reason) else putNull("reason");put("scored_at",now)
                if(tags.isEmpty())putNull("tags") else put("tags",seal(scope,"risk_results",thread,"tags",JSONArray(tags.toList()).toString()))})
            db.execSQL("DELETE FROM risk_results WHERE scope=? AND thread_index=? AND scored_at<?",arrayOf(scope,thread,(now-RiskLimits.DAYS*DAY).toString()))
            db.insertWithOnConflict("risk_threads",null,ContentValues().apply{put("scope",scope);put("thread_index",thread);put("label",seal(scope,"risk_threads",thread,"label",label));put("scored_seq",seq)},SQLiteDatabase.CONFLICT_IGNORE)
            db.execSQL("UPDATE risk_threads SET scored_seq=?,label=? WHERE scope=? AND thread_index=?",arrayOf(seq,seal(scope,"risk_threads",thread,"label",label),scope,thread))
            db.execSQL("UPDATE risk_store SET analysed=1 WHERE scope=? AND thread_index=? AND "+(included?.joinToString(",","seq IN (",")") ?: "seq<=$seq"),arrayOf(scope,thread))
            if(partial)noteRiskPartial(scope,thread,now)
            db.setTransactionSuccessful();return true
        }finally{db.endTransaction()}
    }
    /** Child: one report row per thread with a result in the last 14 days: highest score seen, time of the latest run. */
    internal fun riskReportRows(scope:String,now:Long):List<RiskReportRow> {
        val cutoff=(now-RiskLimits.DAYS*DAY).toString()
        val byThread=linkedMapOf<String,MutableList<Triple<Double?,String?,Long>>>()
        val tagsByThread=mutableMapOf<String,MutableList<Pair<Long,String>>>()
        readableDatabase.rawQuery("SELECT thread_index,score,reason,scored_at,tags FROM risk_results WHERE scope=? AND scored_at>=? ORDER BY thread_index,scored_at,seq",arrayOf(scope,cutoff)).use { c ->
            while(c.moveToNext()) {
                byThread.getOrPut(c.getString(0)){mutableListOf()}.add(Triple(if(c.isNull(1))null else c.getDouble(1),c.getString(2),c.getLong(3)))
                if(!c.isNull(4))JSONArray(open(scope,"risk_results",c.getString(0),"tags",c.getString(4))).let{t->tagsByThread.getOrPut(c.getString(0)){mutableListOf()}.addAll((0 until t.length()).map{c.getLong(3) to t.getString(it)})}
            }
        }
        val named=readableDatabase.rawQuery("SELECT DISTINCT thread_index FROM risk_store WHERE scope=? AND (source<>'visible_dm' OR matched=1)",arrayOf(scope)).use{c->buildSet{while(c.moveToNext())add(c.getString(0))}}
        return readableDatabase.rawQuery("SELECT thread_index,label,sent_sig FROM risk_threads WHERE scope=?",arrayOf(scope)).use { c ->
            buildList {
                while(c.moveToNext()) {
                    val results=byThread[c.getString(0)]?:continue
                    val best=results.mapNotNull{it.first}.maxOrNull();val latest=results.last()
                    val reason=if(best!=null)null else latest.second
                    val tags=tagsByThread[c.getString(0)].orEmpty()
                    val row=RiskReportRow(c.getString(0),open(scope,"risk_threads",c.getString(0),"label",c.getString(1)),best,reason,latest.third,tags=tags.map{it.second}.toSet(),screenOnly=c.getString(0) !in named)
                    add(row.copy(changed=!row.isSent(c.getString(2)),sent=row.asSent(c.getString(2),tags)))
                }
            }
        }.sortedBy{it.scoredAt}
    }
    /** Child: the next report carries every row again. What was sent stays readable behind a "!" ([RiskReportRow.asSent]): the parent still has it. */
    internal fun resetRiskSent(scope:String) { writableDatabase.execSQL("UPDATE risk_threads SET sent_sig='!'||sent_sig WHERE scope=? AND sent_sig<>'' AND sent_sig NOT LIKE '!%'",arrayOf(scope)) }
    /** Child: [rows] are (thread, signature as sent); a row changed since keeps a different signature, so it stays due. */
    internal fun markRiskSent(scope:String,rows:List<Pair<String,String>>) {
        val db=writableDatabase;db.beginTransaction()
        try{for((thread,sig) in rows)db.execSQL("UPDATE risk_threads SET sent_sig=? WHERE scope=? AND thread_index=?",arrayOf(sig,scope,thread));db.setTransactionSuccessful()}finally{db.endTransaction()}
    }
    /** Child: removes every stored message, result and unknown-thread marker in every scope. */
    fun wipeRisk() {
        val db=writableDatabase;db.beginTransaction()
        try{for(table in riskChildTables)db.delete(table,null,null);db.setTransactionSuccessful()}finally{db.endTransaction()}
    }

    /**
     * Parent: stores a validated report. Returns how many conversations reached a score of 50 for the first time in 14 days,
     * or -1 if the report id was already stored (a replay: nothing changed).
     */
    internal fun storeScoresReport(scope:String,report:ParsedScoresReport,receivedAt:Long):Int {
        val db=writableDatabase;db.beginTransaction()
        try {
            // A report id already stored is a replay (relay redelivery or a stale queued copy): change nothing.
            val fresh=db.insertWithOnConflict("risk_replay",null,ContentValues().apply{put("scope",scope);put("command_id",report.commandId);put("stored_at",receivedAt)},SQLiteDatabase.CONFLICT_IGNORE)!=-1L
            if(!fresh){db.setTransactionSuccessful();return -1}
            // Ids are kept 30 days (see pruneRisk), capped per scope.
            db.execSQL("DELETE FROM risk_replay WHERE scope=? AND seq NOT IN (SELECT seq FROM risk_replay WHERE scope=? ORDER BY seq DESC LIMIT 5000)",arrayOf(scope,scope))
            var reached=0
            val deletedUpTo=db.rawQuery("SELECT up_to FROM risk_deleted WHERE scope=?",arrayOf(scope)).use{if(it.moveToFirst())it.getLong(0) else 0L}
            for(row in report.conversations) {
                if(row.scoredAt<=deletedUpTo)continue
                val key=scoreLabelKey(scope,row.label)
                var keptFrom=receivedAt
                val old=db.rawQuery("SELECT scored_at,first_reached_50,result,received_at FROM risk_scores WHERE scope=? AND label_index=?",arrayOf(scope,key)).use{if(it.moveToFirst()){keptFrom=it.getLong(3);Triple(it.getLong(0),if(it.isNull(1))null else it.getLong(1),it.getString(2))} else null}
                // The child's own dates are compared, unless its clock was ahead when the stored score arrived and is right now: then the time of that arrival counts.
                val before=old?.let{o->
                    val dated=try{JSONObject(open(scope,"risk_scores",key,"result",o.third)).optLong("dated",o.first)}catch(_:Exception){o.first}
                    if(row.scoredAt>receivedAt+RiskLimits.STATE_ORDER_SLACK_MS || dated<=o.first+RiskLimits.STATE_ORDER_SLACK_MS)dated else o.first}
                if(before!=null && row.scoredAt<before)continue
                val had=old?.let{try{JSONObject(open(scope,"risk_scores",key,"result",it.third))}catch(_:Exception){null}}
                // Every report has the chat's highest score of 14 days, so a lower one is normally an older one. Its date cannot say so if the child's clock was ahead for one of the two, by [RiskLimits.REPORT_FUTURE_MS] at most.
                val ahead=RiskLimits.STATE_ORDER_SLACK_MS
                if(had!=null && receivedAt-old.first<RiskLimits.DAYS*DAY && (row.score ?: -1.0)<had.optDouble("score",-1.0)) {
                    val dated=had.optLong("dated",old.first)
                    if(row.scoredAt<dated || row.scoredAt>receivedAt+ahead && dated<=old.first+ahead && row.scoredAt<=dated+RiskLimits.REPORT_FUTURE_MS)continue
                }
                val tomb=db.rawQuery("SELECT COALESCE(up_to,deleted_at),notified_at FROM risk_tombstones WHERE scope=? AND label_index=?",arrayOf(scope,key)).use{if(it.moveToFirst())it.getLong(0) to (if(it.isNull(1))null else it.getLong(1)) else null}
                if(tomb!=null && row.scoredAt<=tomb.first)continue
                // Compared as the child dated it, stored no later than it arrived: a score dated ahead hides no later one.
                val at=minOf(row.scoredAt,receivedAt)
                var first=old?.second ?: tomb?.second
                val deleted=row.score!=null && deletedMark(row.label,row.score) in deletedMarks(db,scope,key)
                if(row.score!=null && !deleted && row.score>=50.0 && (first==null || first<at-RiskLimits.DAYS*DAY)){first=at;reached++}
                val result=JSONObject().put("score",row.score.takeUnless{deleted} ?: JSONObject.NULL).put("review_reason",(if(deleted)RiskScoreRow.DELETED else row.reviewReason) ?: JSONObject.NULL).put("screen_only",row.screenOnly).put("dated",row.scoredAt).toString()
                val values=protectScore(scope,row.label,result).apply{put("scope",scope);put("scored_at",at)
                    // The same result sent once more is not kept any longer.
                    put("received_at",if(had!=null && had.optLong("dated",old.first)==row.scoredAt)keptFrom else receivedAt);if(first!=null)put("first_reached_50",first) else putNull("first_reached_50")
                    if(row.tags.isEmpty())putNull("tags") else put("tags",seal(scope,"risk_scores",key,"tags",JSONArray(row.tags.toList()).toString()))}
                db.insertWithOnConflict("risk_scores",null,values,SQLiteDatabase.CONFLICT_REPLACE)
            }
            // A bounded table: an authenticated but misbehaving child cannot grow the parent database without limit.
            db.execSQL("DELETE FROM risk_scores WHERE scope=? AND label_index NOT IN (SELECT label_index FROM risk_scores WHERE scope=? ORDER BY scored_at DESC LIMIT 2000)",arrayOf(scope,scope))
            val s=report.state
            // State follows the child's send time, not arrival order, so a relay cannot hand over an older state after a newer one.
            // The stored time is clamped to arrival, so a clock that was ahead does not block later states; a report sent less than
            // STATE_ORDER_SLACK_MS before the stored one still applies (small clock corrections, skew between the phones). The stored
            // time never goes down, so the slack cannot be chained to bring back an older state step by step.
            val storedSent=db.rawQuery("SELECT sent_at FROM risk_state WHERE scope=? AND received_at>=?",arrayOf(scope,childPairedAt().toString())).use{if(it.moveToFirst())it.getLong(0) else null}
            if(storedSent==null || report.sentAt>storedSent-RiskLimits.STATE_ORDER_SLACK_MS) db.insertWithOnConflict("risk_state",null,ContentValues().apply {
                put("scope",scope);if(s.policyId!=null)put("policy_id",s.policyId) else putNull("policy_id")
                put("model",s.model);put("consent",s.consent);put("paused",if(s.paused)1 else 0)
                if(s.pausedAt!=null)put("paused_at",s.pausedAt) else putNull("paused_at")
                if(s.lastRun!=null)put("last_run",s.lastRun) else putNull("last_run")
                put("scored_count",s.scoredCount);put("unknown_threads",s.unknownThreads);put("partly_read",s.partlyRead);put("active",if(s.active)1 else 0);put("sent_at",maxOf(storedSent ?: 0L,minOf(report.sentAt,receivedAt)));put("received_at",receivedAt)
            },SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful();return reached
        }finally{db.endTransaction()}
    }
    /** Parent: true if the scores report [commandId] was stored here (its id is kept in risk_replay). */
    fun scoresReportStored(scope:String,commandId:String):Boolean = readableDatabase.rawQuery("SELECT 1 FROM risk_replay WHERE scope=? AND command_id=?",arrayOf(scope,commandId)).use{it.moveToFirst()}
    /** Parent: conversation scores for [scope], newest first, hiding rows older than the retention setting. */
    fun riskScores(scope:String,now:Long=System.currentTimeMillis()):List<RiskScoreRow> = readableDatabase.rawQuery(
        "SELECT label_index,label,result,scored_at,tags FROM risk_scores WHERE scope=? AND received_at>? ORDER BY scored_at DESC,label_index",arrayOf(scope,(now-retentionDays(scope)*DAY).toString())).use { c ->
        buildList {
            while(c.moveToNext()) {
                val key=c.getString(0);val result=JSONObject(open(scope,"risk_scores",key,"result",c.getString(2)))
                add(RiskScoreRow(open(scope,"risk_scores",key,"label",c.getString(1)),if(result.isNull("score"))null else result.getDouble("score"),
                    if(result.isNull("review_reason"))null else result.getString("review_reason"),c.getLong(3),
                    // Older versions left the labels sealed for the previous family at a key change: that row then has no labels. Label and result stay strict.
                    if(c.isNull(4))emptySet() else try{JSONArray(open(scope,"risk_scores",key,"tags",c.getString(4))).let{t->(0 until t.length()).map{t.getString(it)}.toSet()}}catch(_:Exception){emptySet()},result.optBoolean("screen_only")))
            }
        }
    }
    private fun childPairedAt():Long = LocalVault.preferences(app).getLong(GuardEngine.SCORES_PAIRED_AT_MS,0L)
    /** Parent: the child's last reported state, or null if none has arrived since that phone was paired or it has expired. */
    fun scoresModeState(scope:String,now:Long=System.currentTimeMillis()):ScoresModeState? = readableDatabase.rawQuery(
        "SELECT policy_id,model,consent,paused,paused_at,last_run,scored_count,unknown_threads,sent_at,received_at,active,partly_read FROM risk_state WHERE scope=? AND received_at>? AND received_at>=?",
        arrayOf(scope,(now-retentionDays(scope)*DAY).toString(),childPairedAt().toString())).use { c ->
        if(!c.moveToFirst())null else ScoresModeState(if(c.isNull(0))null else c.getString(0),c.getString(1),c.getString(2),c.getInt(3)==1,
            if(c.isNull(4))null else c.getLong(4),if(c.isNull(5))null else c.getLong(5),c.getInt(6),c.getInt(7),c.getLong(8),c.getLong(9),now-c.getLong(9)>RiskLimits.STALE_REPORT_MS,c.getInt(10)==1,c.getInt(11))
    }
    /**
     * Child: discards queued data and urgent events for which [carriesText] is true of any of their frames; every other
     * pending record (tamper, unlock, pairing, heartbeat, control) is kept. Same tombstoning as [discardPending].
     */
    fun discardPendingMatching(scope:String,carriesText:(String)->Boolean):Int = discardPendingMatching(scope,"child",carriesText)
    /** The same for the parent's queued commands ([role] "parent"). */
    fun discardPendingMatching(scope:String,role:String,matches:(String)->Boolean):Int {
        val db=writableDatabase;db.beginTransaction()
        try {
            val events=db.rawQuery("SELECT event_id,wire FROM outbox WHERE scope=? AND role=? AND relay_kind IN (${if(role=="parent")"'control'" else "'data','urgent'"})",arrayOf(scope,role)).use { c ->
                buildSet{while(c.moveToNext())if(matches(c.getString(1)))add(c.getString(0))}
            }
            for(event in events) {
                db.execSQL("INSERT OR IGNORE INTO capture_seen(scope,id) VALUES(?,?)",arrayOf(scope,event))
                db.execSQL("INSERT OR IGNORE INTO seen(scope,id) VALUES(?,?)",arrayOf(scope,event))
                db.execSQL("UPDATE outbox_lifetimes SET blocked=1 WHERE scope=? AND id=?",arrayOf(scope,event))
                db.execSQL("DELETE FROM fragments WHERE scope=? AND id=?",arrayOf(scope,event))
                db.delete("outbox","scope=? AND event_id=?",arrayOf(scope,event))
            }
            if(events.isNotEmpty())db.delete("capture_windows","scope=?",arrayOf(scope))
            db.setTransactionSuccessful();return events.size
        }finally{db.endTransaction()}
    }
    /** [content]: the record holds message text, scores or an alert about a contact. [dueNow]: goes out at the next chance whatever older records wait for. */
    fun enqueue(scope: String,id: String,wire: String,role:String="child",kind:String="urgent",content:Boolean=true,dueNow:Boolean=false) {
        require(role in setOf("parent","child") && kind in setOf("data","urgent","receipt","control"))
        val db=writableDatabase
        db.beginTransaction()
        try {
        val event=id.substringBeforeLast(':',id)
        if(kind in setOf("data","urgent") && hasSeen(scope,event) && find(scope,event)==null){db.setTransactionSuccessful();return}
        val now=System.currentTimeMillis()
        repairClock(scope,now)
        db.execSQL("INSERT OR IGNORE INTO outbox_lifetimes(scope,id,expires,queued) VALUES(?,?,?,?)",arrayOf(scope,event,now+(if(role=="child")CHILD_PENDING_TTL else PENDING_TTL),now))
        val expired=db.rawQuery("SELECT 1 FROM outbox_lifetimes WHERE scope=? AND id=? AND (expires<=? OR blocked=1)",arrayOf(scope,event,now.toString())).use{it.moveToFirst()}
        if(expired){db.setTransactionSuccessful();return}
        val retry=if(dueNow)0L to 0 else db.rawQuery("SELECT retry_at,attempts FROM outbox WHERE scope=? AND role=? AND relay_kind=? AND relay_version=1 AND accepted=0 AND attempts>0 ORDER BY retry_at LIMIT 1",arrayOf(scope,role,kind)).use{if(it.moveToFirst())it.getLong(0) to it.getInt(1) else 0L to 0}
        db.insertWithOnConflict("outbox",null,ContentValues().apply{put("scope",scope);put("id",id);put("event_id",id.substringBeforeLast(':',id));put("wire",wire);put("retry_at",retry.first);put("attempts",retry.second);put("role",role);put("relay_kind",kind);put("relay_version",1);put("content",if(content)1 else 0)},SQLiteDatabase.CONFLICT_IGNORE)
        db.setTransactionSuccessful()
        }finally{db.endTransaction()}
    }
    fun enqueueBatch(scope: String,frames: List<Pair<String,String>>,waitForReceipt: Boolean = false,role:String="child",kind:String="urgent",content:Boolean=true,dueNow:Boolean=false) {
        require(frames.isNotEmpty() && frames.all { it.first.isNotBlank() && it.second.toByteArray(Charsets.UTF_8).size < 4096 })
        val db=writableDatabase;db.beginTransaction()
        try {
            for((id,wire) in frames){
                enqueue(scope,id,wire,role,kind,content,dueNow)
                if(waitForReceipt)db.execSQL("UPDATE outbox SET receipt=1 WHERE scope=? AND id=?",arrayOf(scope,id))
            }
            db.setTransactionSuccessful()
        }
        finally { db.endTransaction() }
    }
    /** [event] is not sent after [end]. */
    fun expireBy(scope:String,event:String,end:Long) { writableDatabase.execSQL("UPDATE outbox_lifetimes SET expires=MIN(expires,?) WHERE scope=? AND id=?",arrayOf(end,scope,event)) }
    fun enqueueCaptured(scope:String,id:String,frames:List<Pair<String,String>>,waitForReceipt:Boolean,priority:Int):Boolean {
        val db=writableDatabase;db.beginTransaction()
        try {
            if(hasSeen(scope,id) && find(scope,id)==null){db.setTransactionSuccessful();return false}
            if(!markCaptured(scope,id)){db.setTransactionSuccessful();return false}
            enqueueBatch(scope,frames,waitForReceipt,kind=if(priority>0)"urgent" else "data")
            db.execSQL("UPDATE outbox SET priority=? WHERE scope=? AND event_id=?",arrayOf(priority.coerceIn(0,3),scope,id))
            db.setTransactionSuccessful();return true
        } finally {db.endTransaction()}
    }
    fun captureWindowState(scope:String,thread:String):CaptureWindow {
        val db=readableDatabase
        val key=index(scope,"thread",thread)
        return db.rawQuery("SELECT tokens,anchor,start_order FROM capture_windows WHERE scope=? AND thread=?",arrayOf(scope,key)).use {
            if(!it.moveToFirst())CaptureWindow() else CaptureWindow(org.json.JSONArray(open(scope,"capture_windows",key,"tokens",it.getString(0))).let{a->(0 until a.length()).map{n->a.getString(n)}},it.getLong(1),it.getLong(2))
        }
    }
    fun setCaptureWindow(scope:String,thread:String,tokens:List<String>,anchor:Long=0,start:Long=0) {
        require(tokens.size<=128)
        writableDatabase.insertWithOnConflict("capture_windows",null,protectWindow(scope,thread,org.json.JSONArray(tokens).toString()).apply{put("scope",scope);put("updated",System.currentTimeMillis());put("anchor",anchor);put("start_order",start)},SQLiteDatabase.CONFLICT_REPLACE)
        writableDatabase.execSQL("DELETE FROM capture_windows WHERE scope=? AND thread NOT IN (SELECT thread FROM capture_windows WHERE scope=? ORDER BY updated DESC,thread LIMIT 32)",arrayOf(scope,scope))
    }
    fun unacceptedEventCount(scope: String,id: String): Int = readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM outbox WHERE scope=? AND event_id=? AND accepted=0",arrayOf(scope,id)).use{it.moveToFirst();it.getInt(0)}
    fun eventAccepted(scope:String,id:String):Boolean = readableDatabase.rawQuery(
        "SELECT COUNT(*),SUM(CASE WHEN accepted=0 THEN 1 ELSE 0 END) FROM outbox WHERE scope=? AND event_id=?",arrayOf(scope,id)).use{it.moveToFirst();it.getInt(0)>0 && it.getInt(1)==0}
    fun eventWires(scope:String,id:String):List<String> = readableDatabase.rawQuery("SELECT wire FROM outbox WHERE scope=? AND event_id=?",arrayOf(scope,id)).use{c->buildList{while(c.moveToNext())add(c.getString(0))}}
    fun hasQueuedEvent(scope:String,id:String):Boolean = readableDatabase.rawQuery(
        "SELECT 1 FROM outbox WHERE scope=? AND event_id=?",arrayOf(scope,id)).use{it.moveToFirst()}
    /** Child: the control records that wait, oldest first. */
    fun queuedControls(scope:String):List<String> = readableDatabase.rawQuery("SELECT event_id,MIN(rowid) AS place FROM outbox WHERE scope=? AND role='child' AND relay_kind='control' GROUP BY event_id ORDER BY place",arrayOf(scope))
        .use{c->buildList{while(c.moveToNext())add(c.getString(0))}}
    /** Child, in the caller's transaction: [frames] of the record [next] take the place of the waiting [event], with its deadline, its next try and its wait for a receipt. */
    fun replaceQueued(scope:String,event:String,next:String,frames:List<Pair<String,String>>) {
        val db=writableDatabase
        val places=db.rawQuery("SELECT rowid FROM outbox WHERE scope=? AND event_id=? ORDER BY rowid",arrayOf(scope,event)).use{c->buildList{while(c.moveToNext())add(c.getLong(0))}}
        check(frames.size in 1..places.size)
        db.execSQL("INSERT INTO outbox_lifetimes(scope,id,expires,queued) SELECT scope,?,expires,queued FROM outbox_lifetimes WHERE scope=? AND id=?",arrayOf(next,scope,event))
        for((place,frame) in places.zip(frames))db.execSQL("UPDATE outbox SET id=?,event_id=?,wire=?,accepted=0,relay_version=1 WHERE rowid=?",arrayOf<Any>(frame.first,next,frame.second,place))
        db.delete("outbox","scope=? AND event_id=?",arrayOf(scope,event))
    }
    /** The scope is the child's own; [hold] is null when nothing is held. */
    private fun mayLeave(hold:OutboxHold?):String = when {
        hold==null -> ""
        hold.only==null -> " AND content=0"
        else -> " AND event_id='${hold.only.filter{it.isLetterOrDigit() || it=='-'}}'"
    }
    fun due(scope: String,now: Long,role:String="child",most:Int=32,hold:OutboxHold?=null): List<PendingEvidence> {
        // now is the caller's retry horizon (including Long.MAX_VALUE in archive/export callers).
        val expiryNow=System.currentTimeMillis()
        fun rows(condition:String,limit:Int)=readableDatabase.rawQuery("SELECT id,wire,receipt,relay_kind FROM outbox WHERE scope=? AND role=? AND retry_at<=? AND EXISTS(SELECT 1 FROM outbox_lifetimes l WHERE l.scope=outbox.scope AND l.id=outbox.event_id AND l.expires>? AND l.blocked=0) AND $condition${mayLeave(hold)} ORDER BY accepted ASC,priority DESC,rowid LIMIT ?",arrayOf(scope,role,now.toString(),expiryNow.toString(),limit.toString())).use { c -> buildList { while(c.moveToNext())add(PendingEvidence(c.getString(0),c.getString(1),c.getInt(2)==1,c.getString(3))) } }
        val high=rows("priority>0",most-8);val context=rows("priority=0",most-high.size)
        return if(context.isEmpty())rows("priority>0",most) else high+context
    }
    /** Whether a waiting record comes from messages; a record that is not known counts as one. */
    fun carriesContent(scope:String,id:String):Boolean = readableDatabase.rawQuery("SELECT content FROM outbox WHERE scope=? AND id=?",arrayOf(scope,id)).use{!it.moveToFirst() || it.getInt(0)!=0}
    fun nextRetry(scope: String,role: String,now: Long,hold:OutboxHold?=null): Long? = readableDatabase.rawQuery("SELECT MIN(retry_at) FROM outbox WHERE scope=? AND role=? AND retry_at>? AND EXISTS(SELECT 1 FROM outbox_lifetimes l WHERE l.scope=outbox.scope AND l.id=outbox.event_id AND l.expires>? AND l.blocked=0)${mayLeave(hold)}",arrayOf(scope,role,now.toString(),now.toString())).use{if(it.moveToFirst() && !it.isNull(0))it.getLong(0) else null}
    fun pendingCount(scope: String): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM outbox WHERE scope=?",arrayOf(scope)).use{it.moveToFirst();it.getInt(0)}
    fun pendingEvent(scope:String,id:String,hold:OutboxHold?=null):Boolean = readableDatabase.rawQuery("SELECT 1 FROM outbox WHERE scope=? AND id=? AND EXISTS(SELECT 1 FROM outbox_lifetimes l WHERE l.scope=outbox.scope AND l.id=outbox.event_id AND l.expires>? AND l.blocked=0)${mayLeave(hold)}",arrayOf(scope,id,System.currentTimeMillis().toString())).use{it.moveToFirst()}
    fun controlConsumed(scope:String,id:String) {
        val db=writableDatabase;db.beginTransaction()
        try{db.execSQL("INSERT OR IGNORE INTO seen(scope,id) VALUES(?,?)",arrayOf(scope,id));db.delete("fragments","scope=? AND id=?",arrayOf(scope,id));db.setTransactionSuccessful()}
        finally{db.endTransaction()}
    }
    fun migrateRelay(scope:String,rewrite:(String)->String) {
        val db=writableDatabase;db.beginTransaction()
        try {
            val rows=db.rawQuery("SELECT id,wire FROM outbox WHERE scope=? AND role='child' AND (relay_version=0 OR (receipt=0 AND relay_kind IN ('urgent','data')))",arrayOf(scope)).use{c->buildList{while(c.moveToNext())add(c.getString(0) to c.getString(1))}}
            for((id,wire) in rows)db.execSQL("UPDATE outbox SET wire=?,receipt=1,accepted=0,attempts=0,retry_at=0,relay_version=1 WHERE scope=? AND id=?",arrayOf(rewrite(wire),scope,id))
            db.setTransactionSuccessful()
        }finally{db.endTransaction()}
    }
    /** No real retry wait is longer than an hour: a later time was set by a clock that has since gone back. Lifetimes stay as they are. */
    fun repairClock(scope:String,now:Long) { writableDatabase.execSQL("UPDATE outbox SET retry_at=0 WHERE scope=? AND retry_at>?",arrayOf(scope,now+3_660_000L)) }
    fun acknowledge(scope: String,id: String) { writableDatabase.delete("outbox","scope=? AND id=?",arrayOf(scope,id)) }
    fun relayAccepted(scope: String,id: String,now: Long) {
        writableDatabase.execSQL("UPDATE outbox SET accepted=1,retry_at=?+MIN(3600000,30000*(1 << MIN(attempts,7))),attempts=attempts+1 WHERE scope=? AND id=?",arrayOf(now,scope,id))
    }
    /** The parent is back: alerts the relay took but the parent has not confirmed are due now. At most 32 at a time, and none that is
     *  still in its first 30 s wait, so a parent connection that comes and goes does not resend the whole queue. */
    fun hurryUnconfirmed(scope: String) { writableDatabase.execSQL("UPDATE outbox SET retry_at=0 WHERE rowid IN (SELECT rowid FROM outbox WHERE scope=? AND role='child' AND accepted=1 AND receipt=1 AND relay_kind='urgent' AND attempts>1 AND retry_at>0 ORDER BY priority DESC,rowid LIMIT 32)",arrayOf(scope)) }
    /** [sentAs]: list the event in the Sent log under this kind, together with its removal or not at all, so a repeated receipt adds nothing. */
    fun acknowledgeEvent(scope: String,id: String,sentAs: String?=null) {
        val db=writableDatabase;db.beginTransaction()
        try{sentAs?.let{logSent(scope,it)};db.delete("outbox","scope=? AND event_id=?",arrayOf(scope,id));db.setTransactionSuccessful()}finally{db.endTransaction()}
    }
    fun eventDue(scope: String,id: String,now: Long,hold:OutboxHold?=null): Boolean = readableDatabase.rawQuery("SELECT 1 FROM outbox WHERE scope=? AND event_id=? AND accepted=0 AND retry_at<=? AND EXISTS(SELECT 1 FROM outbox_lifetimes l WHERE l.scope=outbox.scope AND l.id=outbox.event_id AND l.expires>? AND l.blocked=0)${mayLeave(hold)} LIMIT 1",arrayOf(scope,id,now.toString(),System.currentTimeMillis().toString())).use{it.moveToFirst()}
    fun failed(scope: String,id: String,now: Long,role:String="child",kindOnly:String?=null) { writableDatabase.execSQL("UPDATE outbox SET retry_at=?+MIN(900000,30000*(1 << MIN(attempts,5))),attempts=attempts+1 WHERE scope=? AND role=? AND retry_at<=? AND (? IS NULL OR relay_kind=?) AND EXISTS(SELECT 1 FROM outbox WHERE scope=? AND id=?)",arrayOf(now,scope,role,now,kindOnly,kindOnly,scope,id)) }
    /** The relay refused this one record for good: back off it alone, never the alerts queued behind it. */
    fun refusedAsExpired(scope: String,id: String,now: Long) { writableDatabase.execSQL("UPDATE outbox SET retry_at=?+900000,attempts=attempts+1,relay_version=2 WHERE scope=? AND id=?",arrayOf(now,scope,id)) }
    /** The relay is reachable again: what it has not taken yet is due now, except ordinary conversation context (its mailbox may be full) and records it refused for good. */
    fun relayReachable(scope: String) { writableDatabase.execSQL("UPDATE outbox SET retry_at=0 WHERE scope=? AND accepted=0 AND relay_version=1 AND relay_kind<>'data'",arrayOf(scope)) }
    // A manual first attempt must never cancel an issued backoff or a parent-receipt wait.
    fun retryNow(scope: String) { writableDatabase.execSQL("UPDATE outbox SET retry_at=0 WHERE scope=? AND accepted=0 AND attempts=0",arrayOf(scope)) }
    fun discardPending(scope:String) { discardPendingRows(scope,null,null) }
    fun discardPending(scope:String,role:String) { discardPendingRows(scope,role,null) }
    fun discardPending(scope:String,role:String,kind:String) { discardPendingRows(scope,role,kind) }
    private fun discardPendingRows(scope:String,role:String?,kind:String?) {
        require(role==null || role in setOf("parent","child"))
        require(kind==null || kind in setOf("data","urgent","receipt","control"))
        val db=writableDatabase;db.beginTransaction()
        try {
            val where="scope=?"+(if(role==null)"" else " AND role=?")+(if(kind==null)"" else " AND relay_kind=?")
            val args=(listOf(scope)+listOfNotNull(role,kind)).toTypedArray()
            db.execSQL("INSERT OR IGNORE INTO capture_seen(scope,id) SELECT scope,event_id FROM outbox WHERE $where",args)
            db.execSQL("INSERT OR IGNORE INTO seen(scope,id) SELECT scope,event_id FROM outbox WHERE $where AND relay_kind IN ('data','urgent')",args)
            db.execSQL("UPDATE outbox_lifetimes SET blocked=1 WHERE scope=? AND id IN (SELECT event_id FROM outbox WHERE $where)",arrayOf(scope)+args)
            db.execSQL("DELETE FROM fragments WHERE scope=? AND id IN (SELECT event_id FROM outbox WHERE $where)",arrayOf(scope)+args)
            db.delete("outbox",where,args)
            db.delete("capture_windows","scope=?",arrayOf(scope));db.setTransactionSuccessful()
        }finally{db.endTransaction()}
    }
    fun rotate(old: String,new: String,rekey: (String)->String) {
        if(old==new)return
        val db=writableDatabase;db.beginTransaction()
        try {
            val pending=db.rawQuery("SELECT id,wire,receipt,event_id,priority,role,relay_kind,MIN(relay_version,1),content FROM outbox WHERE scope=? AND role='child'",arrayOf(old)).use { c -> buildList {
                while(c.moveToNext())add(ContentValues().apply{put("scope",new);put("id",c.getString(0));put("wire",rekey(c.getString(1)));put("attempts",0);put("retry_at",0);put("receipt",c.getInt(2));put("accepted",0);put("event_id",c.getString(3));put("priority",c.getInt(4));put("role",c.getString(5));put("relay_kind",c.getString(6));put("relay_version",c.getInt(7));put("content",c.getInt(8))})
            } }
            for(row in pending)db.insertWithOnConflict("outbox",null,row,SQLiteDatabase.CONFLICT_IGNORE)
            db.execSQL("INSERT OR IGNORE INTO outbox_lifetimes(scope,id,expires,blocked,queued) SELECT ?,id,expires,blocked,queued FROM outbox_lifetimes WHERE scope=?",arrayOf(new,old))
            db.execSQL("UPDATE outbox_lifetimes SET expires=MIN(expires,COALESCE((SELECT expires FROM outbox_lifetimes old WHERE old.scope=? AND old.id=outbox_lifetimes.id),expires)),blocked=MAX(blocked,COALESCE((SELECT blocked FROM outbox_lifetimes old WHERE old.scope=? AND old.id=outbox_lifetimes.id),blocked)) WHERE scope=?",arrayOf(old,old,new))
            // A family can return to an earlier scope: the newest choice counts, not what that scope had.
            db.execSQL("INSERT OR REPLACE INTO retention_settings(scope,days) SELECT ?,days FROM retention_settings WHERE scope=?",arrayOf(new,old))
            db.delete("retention_settings","scope=?",arrayOf(old))
            db.delete("outbox","scope=? AND role='child'",arrayOf(old))
            // Authenticate with the old scope before moving any row; failures roll back the move.
            transformRows(db,"evidence",old) { c ->
                protect(new,c.string("id"),ContentValues().apply{for(column in privateColumns)put(column,c.content(column))}).apply{put("scope",new)}
            }
            transformRows(db,"fragments",old) { c ->
                val id=c.string("id");val part=c.number("part").toString()
                val data=open(old,"fragments",id,part,c.string("data"))
                ContentValues().apply{put("scope",new);put("data",seal(new,"fragments",id,part,data))}
            }
            transformRows(db,"capture_windows",old) { c ->
                val key=c.string("thread")
                val thread=open(old,"capture_windows",key,"thread",c.string("thread_value"))
                val tokens=open(old,"capture_windows",key,"tokens",c.string("tokens"))
                protectWindow(new,thread,tokens).apply{put("scope",new)}
            }
            // The child-side scoring store is wiped, never moved, when the family key changes.
            for(table in riskChildTables)db.delete(table,"scope=?",arrayOf(old))
            transformRows(db,"risk_scores",old) { c ->
                val key=c.string("label_index")
                val label=open(old,"risk_scores",key,"label",c.string("label"))
                val result=open(old,"risk_scores",key,"result",c.string("result"))
                val tags=if(c.isNull(c.getColumnIndexOrThrow("tags")))null else try{open(old,"risk_scores",key,"tags",c.string("tags"))}catch(_:Exception){null}
                protectScore(new,label,result).apply{put("scope",new)
                    if(tags==null)putNull("tags") else put("tags",seal(new,"risk_scores",getAsString("label_index"),"tags",tags))}
            }
            db.execSQL("INSERT OR REPLACE INTO risk_deleted(scope,up_to) SELECT ?,latest FROM (SELECT MAX(up_to) AS latest FROM (SELECT up_to FROM risk_tombstones WHERE scope=? UNION ALL SELECT up_to FROM risk_deleted WHERE scope IN (?,?))) WHERE latest IS NOT NULL",arrayOf(new,old,old,new))
            // The marks of deleted scores go on: a report that waited through the key update may still hold one.
            val marks=db.rawQuery("SELECT label FROM risk_tombstones WHERE scope IN (?,?) AND label<>''",arrayOf(old,new)).use{c->buildSet{while(c.moveToNext())addAll(c.getString(0).split(' '))}}
            if(marks.isNotEmpty())db.execSQL("INSERT OR REPLACE INTO risk_tombstones(scope,label_index,label,deleted_at,up_to) SELECT ?,'',?,MAX(deleted_at),MAX(COALESCE(up_to,deleted_at)) FROM risk_tombstones WHERE scope IN (?,?)",arrayOf(new,marks.joinToString(" "),old,new))
            for(table in listOf("risk_tombstones","risk_deleted"))db.delete(table,"scope=?",arrayOf(old))
            db.execSQL("UPDATE OR IGNORE risk_state SET scope=? WHERE scope=?",arrayOf(new,old))
            db.execSQL("UPDATE OR IGNORE risk_replay SET scope=? WHERE scope=?",arrayOf(new,old))
            db.delete("risk_replay","scope=?",arrayOf(old))
            db.execSQL("UPDATE sent_log SET scope=? WHERE scope=?",arrayOf(new,old))
            for(table in riskParentTables)db.delete(table,"scope=?",arrayOf(old))
            for(table in listOf("seen","capture_seen")){
                db.execSQL("UPDATE OR IGNORE $table SET scope=? WHERE scope=?",arrayOf(new,old))
            }
            for(table in listOf("evidence","seen","fragments","capture_seen","capture_windows"))db.delete(table,"scope=?",arrayOf(old))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    /** The stored parts of [id], once their completed record was refused. The id is not marked seen. */
    fun discardFragments(scope: String, id: String) { writableDatabase.delete("fragments","scope=? AND id=?",arrayOf(scope,id)) }
    fun incompleteCount(scope: String): Int = readableDatabase.rawQuery("SELECT COUNT(DISTINCT id) FROM fragments WHERE scope=?",arrayOf(scope)).use{it.moveToFirst();it.getInt(0)}
    fun hasFragment(scope:String,id:String,part:Int,digest:String):Boolean = readableDatabase.rawQuery("SELECT 1 FROM fragments WHERE scope=? AND id=? AND part=? AND digest=?",arrayOf(scope,id,part.toString(),digest)).use{it.moveToFirst()}

    /** Parts remain durable until append() atomically stores the completed event and tombstone. */
    fun fragment(scope: String,part: JSONObject): JSONObject? {
        val id=part.optString("event_id");val index=part.optInt("part",-1);val count=part.optInt("parts")
        val digest=part.optString("digest");val encoded=part.optString("data")
        if(!id.matches(Regex("[A-Za-z0-9:_-]{1,160}")) || count !in 2..1024 || index !in 0 until count ||
            !digest.matches(Regex("[a-f0-9]{64}")) || encoded.length !in 1..1368)return null
        if(hasSeen(scope,id))return find(scope,id)
        val bytes=try{Base64.decode(encoded,Base64.NO_WRAP)}catch(_:Exception){return null}
        if(bytes.isEmpty() || bytes.size>1024 || (index<count-1 && bytes.size!=1024))return null
        val db=writableDatabase;db.beginTransaction()
        try {
            if(hasSeen(scope,id)){db.setTransactionSuccessful();return find(scope,id)}
            db.rawQuery("SELECT parts,digest FROM fragments WHERE scope=? AND id=? LIMIT 1",arrayOf(scope,id)).use {
                if(it.moveToFirst() && (it.getInt(0)!=count || it.getString(1)!=digest))return null
            }
            db.rawQuery("SELECT data FROM fragments WHERE scope=? AND id=? AND part=?",arrayOf(scope,id,index.toString())).use {
                if(it.moveToFirst() && open(scope,"fragments",id,index.toString(),it.getString(0))!=encoded)return null
            }
            // Bound incomplete authenticated input; completed evidence is not subject to this cap.
            val incomplete=incompleteCount(scope)
            if(incomplete>=100 && !db.rawQuery("SELECT 1 FROM fragments WHERE scope=? AND id=?",arrayOf(scope,id)).use{it.moveToFirst()})return null
            val expiry=db.rawQuery("SELECT MIN(expires) FROM fragments WHERE scope=? AND id=?",arrayOf(scope,id)).use{it.moveToFirst();if(it.isNull(0))System.currentTimeMillis()+CHILD_PENDING_TTL else it.getLong(0)}
            if(expiry<=System.currentTimeMillis()) {
                db.execSQL("INSERT OR IGNORE INTO seen(scope,id) VALUES(?,?)",arrayOf(scope,id))
                db.delete("fragments","scope=? AND id=?",arrayOf(scope,id));db.setTransactionSuccessful();return null
            }
            db.insertWithOnConflict("fragments",null,ContentValues().apply{put("scope",scope);put("id",id);put("part",index);put("parts",count);put("digest",digest);put("data",seal(scope,"fragments",id,index.toString(),encoded));put("expires",expiry)},SQLiteDatabase.CONFLICT_IGNORE)
            var result: JSONObject?=null
            db.rawQuery("SELECT part,data FROM fragments WHERE scope=? AND id=? ORDER BY part",arrayOf(scope,id)).use { c ->
                if(c.count==count){
                    val out=ByteArrayOutputStream()
                    while(c.moveToNext())out.write(Base64.decode(open(scope,"fragments",id,c.getInt(0).toString(),c.getString(1)),Base64.NO_WRAP))
                    val all=out.toByteArray()
                    if(AlertFrames.digest(all)==digest) {
                        val json=try{JSONObject(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(all)).toString())}catch(_:Exception){null}
                        if(json!=null && json.optString("type") in ConversationCapture.contentTypes && json.optString("event_id")==id &&
                            (json.optString("type")!="captured_message" || ConversationCapture.valid(json)))result=json
                    }
                }
            }
            db.setTransactionSuccessful();return result
        } finally { db.endTransaction() }
    }
}

/** Bound encrypted relay frames, preserving Unicode by splitting serialized UTF-8 bytes. */
object AlertFrames {
    fun digest(bytes: ByteArray): String=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it.toInt() and 255)}
    fun split(alert: JSONObject): List<JSONObject> {
        require(alert.optString("type") in ConversationCapture.contentTypes)
        val raw=alert.toString().toByteArray(Charsets.UTF_8)
        require(raw.size<=1024*1024){"Captured alert exceeds the 1 MiB transport safety bound"}
        if(raw.size<=1800)return listOf(alert)
        val count=(raw.size+1023)/1024;val digest=digest(raw)
        return (0 until count).map { index -> JSONObject().put("type","alert_fragment").put("event_id",alert.getString("event_id"))
            .put("part",index).put("parts",count).put("digest",digest).put("receipt_requested",alert.optBoolean("receipt_requested"))
            .put("data",Base64.encodeToString(raw.copyOfRange(index*1024,minOf(raw.size,(index+1)*1024)),Base64.NO_WRAP)) }
    }
    /** The record that [split] cut into [parts], in any order; null when one is missing or does not fit. */
    fun join(parts: List<JSONObject>): JSONObject? = try {
        val sorted=parts.sortedBy{it.getInt("part")};val raw=ByteArrayOutputStream()
        require(sorted.isNotEmpty() && sorted.map{it.getInt("part")}==(0 until sorted[0].getInt("parts")).toList())
        for(part in sorted)raw.write(Base64.decode(part.getString("data"),Base64.NO_WRAP))
        require(digest(raw.toByteArray())==sorted[0].getString("digest"))
        JSONObject(raw.toString("UTF-8"))
    } catch(_:Exception){null}
}
