package app.family.igguard

import android.database.sqlite.SQLiteDatabase
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A store of an earlier version ends up with exactly the tables, columns and indexes of a new one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SchemaUpgradeTest : UploadTestBase() {
    /** What version 6.1 creates (schema 13), read from a store it made. Never adapt it to the present code. */
    private val released = """
        CREATE TABLE evidence(scope TEXT NOT NULL,id TEXT NOT NULL,sender TEXT NOT NULL,reason TEXT NOT NULL,stamp INTEGER NOT NULL,body TEXT NOT NULL,payload TEXT NOT NULL,saved INTEGER NOT NULL DEFAULT 0,help_seen INTEGER NOT NULL DEFAULT 0,legacy INTEGER NOT NULL DEFAULT 0, conversation_key TEXT NOT NULL DEFAULT '', conversation_label TEXT NOT NULL DEFAULT '', account_label TEXT NOT NULL DEFAULT '', direction TEXT NOT NULL DEFAULT 'unknown', review_state TEXT NOT NULL DEFAULT 'new', kind TEXT NOT NULL DEFAULT 'device', actionable INTEGER NOT NULL DEFAULT 1, capture_order INTEGER NOT NULL DEFAULT 0, sort_stamp INTEGER NOT NULL DEFAULT 0, sort_order INTEGER NOT NULL DEFAULT 0, sender_index TEXT NOT NULL DEFAULT '', conversation_index TEXT NOT NULL DEFAULT '', retention_base INTEGER, expires INTEGER, preserved_until INTEGER,PRIMARY KEY(scope,id));
        CREATE INDEX evidence_time ON evidence(scope,stamp DESC,id DESC);
        CREATE INDEX evidence_advice ON evidence(scope,reason,help_seen,stamp DESC,id DESC);
        CREATE INDEX evidence_saved ON evidence(scope,saved,stamp DESC);
        CREATE TABLE seen(scope TEXT NOT NULL,id TEXT NOT NULL,stored_at INTEGER,PRIMARY KEY(scope,id));
        CREATE TABLE outbox(scope TEXT NOT NULL,id TEXT NOT NULL,event_id TEXT NOT NULL,wire TEXT NOT NULL,receipt INTEGER NOT NULL DEFAULT 0,accepted INTEGER NOT NULL DEFAULT 0,attempts INTEGER NOT NULL DEFAULT 0,retry_at INTEGER NOT NULL DEFAULT 0, priority INTEGER NOT NULL DEFAULT 1, role TEXT NOT NULL DEFAULT 'child', relay_kind TEXT NOT NULL DEFAULT 'urgent', relay_version INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(scope,id));
        CREATE TABLE fragments(scope TEXT NOT NULL,id TEXT NOT NULL,part INTEGER NOT NULL,parts INTEGER NOT NULL,digest TEXT NOT NULL,data TEXT NOT NULL, expires INTEGER,PRIMARY KEY(scope,id,part));
        CREATE INDEX evidence_review ON evidence(scope,kind,actionable,review_state,stamp DESC);
        CREATE TABLE capture_seen(scope TEXT NOT NULL,id TEXT NOT NULL,PRIMARY KEY(scope,id));
        CREATE TABLE capture_windows(scope TEXT NOT NULL,thread TEXT NOT NULL,tokens TEXT NOT NULL,updated INTEGER NOT NULL, anchor INTEGER NOT NULL DEFAULT 0, start_order INTEGER NOT NULL DEFAULT 0, thread_value TEXT NOT NULL DEFAULT '',PRIMARY KEY(scope,thread));
        CREATE INDEX evidence_sender ON evidence(scope,sender_index,stamp DESC);
        CREATE INDEX evidence_conversation ON evidence(scope,conversation_index,stamp DESC,capture_order DESC,id DESC);
        CREATE INDEX evidence_screen_order ON evidence(scope,conversation_index,sort_stamp DESC,sort_order DESC,id DESC);
        CREATE TABLE archive_maintenance(pending INTEGER PRIMARY KEY);
        CREATE TABLE retention_settings(scope TEXT PRIMARY KEY,days INTEGER NOT NULL);
        CREATE TABLE outbox_lifetimes(scope TEXT NOT NULL,id TEXT NOT NULL,expires INTEGER NOT NULL,blocked INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(scope,id));
        CREATE INDEX evidence_expiry ON evidence(scope,expires);
        CREATE TABLE risk_store(seq INTEGER PRIMARY KEY AUTOINCREMENT,scope TEXT NOT NULL,id TEXT NOT NULL,thread_index TEXT NOT NULL,label TEXT NOT NULL,direction TEXT NOT NULL,body TEXT NOT NULL,stamp INTEGER NOT NULL,sort_stamp INTEGER NOT NULL,sort_order INTEGER NOT NULL, body_hash TEXT NOT NULL DEFAULT '', source TEXT NOT NULL DEFAULT '', matched INTEGER NOT NULL DEFAULT 0,UNIQUE(scope,id));
        CREATE INDEX risk_store_thread ON risk_store(scope,thread_index,sort_stamp DESC,sort_order DESC,id DESC);
        CREATE INDEX risk_store_stamp ON risk_store(scope,stamp);
        CREATE TABLE risk_threads(scope TEXT NOT NULL,thread_index TEXT NOT NULL,label TEXT NOT NULL,scored_seq INTEGER NOT NULL DEFAULT 0,sent_sig TEXT NOT NULL DEFAULT '',PRIMARY KEY(scope,thread_index));
        CREATE TABLE risk_results(seq INTEGER PRIMARY KEY AUTOINCREMENT,scope TEXT NOT NULL,thread_index TEXT NOT NULL,score REAL,reason TEXT,scored_at INTEGER NOT NULL, tags TEXT);
        CREATE INDEX risk_results_thread ON risk_results(scope,thread_index,scored_at);
        CREATE TABLE risk_authors(scope TEXT NOT NULL,thread_index TEXT NOT NULL,author_index TEXT NOT NULL,seen_at INTEGER NOT NULL,PRIMARY KEY(scope,thread_index,author_index));
        CREATE TABLE risk_unknown(scope TEXT NOT NULL,thread_index TEXT NOT NULL,seen_at INTEGER NOT NULL,PRIMARY KEY(scope,thread_index));
        CREATE TABLE risk_scores(scope TEXT NOT NULL,label_index TEXT NOT NULL,label TEXT NOT NULL,result TEXT NOT NULL,scored_at INTEGER NOT NULL,first_reached_50 INTEGER, tags TEXT,PRIMARY KEY(scope,label_index));
        CREATE TABLE risk_replay(seq INTEGER PRIMARY KEY AUTOINCREMENT,scope TEXT NOT NULL,command_id TEXT NOT NULL, stored_at INTEGER NOT NULL DEFAULT 0,UNIQUE(scope,command_id));
        CREATE TABLE risk_tombstones(scope TEXT NOT NULL,label_index TEXT NOT NULL,label TEXT NOT NULL,deleted_at INTEGER NOT NULL,notified_at INTEGER,PRIMARY KEY(scope,label_index));
        CREATE TABLE risk_state(scope TEXT PRIMARY KEY,policy_id TEXT,model TEXT NOT NULL,consent TEXT NOT NULL,paused INTEGER NOT NULL,paused_at INTEGER,last_run INTEGER,scored_count INTEGER NOT NULL,unknown_threads INTEGER NOT NULL,sent_at INTEGER NOT NULL,received_at INTEGER NOT NULL, active INTEGER NOT NULL DEFAULT 0);
        CREATE TABLE sent_log(scope TEXT NOT NULL,kind TEXT NOT NULL,sent_at INTEGER NOT NULL);
        CREATE INDEX sent_log_time ON sent_log(scope,sent_at DESC);
    """.trimIndent().lines().map { it.removeSuffix(";") }
    /** The steps between that release and schema 17, as they were written. */
    private val to14 = listOf("ALTER TABLE risk_store ADD COLUMN analysed INTEGER NOT NULL DEFAULT 0", "ALTER TABLE risk_state ADD COLUMN partly_read INTEGER NOT NULL DEFAULT 0",
        "CREATE TABLE risk_partial(scope TEXT NOT NULL,thread_index TEXT NOT NULL,seen_at INTEGER NOT NULL,pending INTEGER NOT NULL,PRIMARY KEY(scope,thread_index))")
    private val to15 = listOf("ALTER TABLE outbox_lifetimes ADD COLUMN queued INTEGER")
    private val to16 = listOf("ALTER TABLE outbox ADD COLUMN content INTEGER NOT NULL DEFAULT 1", "ALTER TABLE capture_seen ADD COLUMN stored_at INTEGER", "ALTER TABLE risk_tombstones ADD COLUMN up_to INTEGER",
        "CREATE TABLE risk_deleted(scope TEXT PRIMARY KEY,up_to INTEGER NOT NULL)")

    /** Every table with its columns (name, type, not null, default, key place) and unique groups, and every index as written. */
    private fun schema(): Map<String, Any> = FamilyEvidence(ctx).use { store ->
        val db = store.writableDatabase
        fun rows(sql: String) = db.rawQuery(sql, null).use { c -> buildList { while (c.moveToNext()) add((0 until c.columnCount).map { c.getString(it) }) } }
        val named = rows("SELECT type,name,sql FROM sqlite_master WHERE name<>'android_metadata' AND name NOT LIKE 'sqlite_%'")
        named.associate { (type, name, sql) -> "$type $name" to if (type == "table") rows("PRAGMA table_info($name)").map { it.drop(1) }.toSet() to rows("PRAGMA index_list($name)").map { i -> i[2] to rows("PRAGMA index_info(${i[1]})").map { it[2] } }.toSet()
            else sql.orEmpty().replace(Regex("\\s+"), " ").replace(" IF NOT EXISTS", "") } + ("version" to db.version)
    }
    @Test fun everyEarlierStoreBecomesLikeANewOne() {
        val fresh = schema(); assertTrue(fresh.size > 25)
        for ((version, statements) in listOf(13 to released, 14 to released + to14, 15 to released + to14 + to15, 16 to released + to14 + to15 + to16)) {
            val file = ctx.getDatabasePath("family_evidence.db"); ctx.deleteDatabase("family_evidence.db")
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db -> statements.forEach(db::execSQL); db.version = version }
            val upgraded = schema(); assertEquals("from $version", fresh.keys, upgraded.keys)
            for ((name, value) in fresh) assertEquals("from $version: $name", value, upgraded[name])
        }
    }
}
