package app.family.igguard

import android.content.Context
import org.json.JSONObject

/** For tests of the parent side: a child phone paired by QR code, whose records this parent phone takes. */
internal object PairedChild {
    private val key = FamilySecurity.newSigningIdentity()
    fun pin(ctx: Context) = check(LocalVault.preferences(ctx).edit().putString("pinned_child_key", FamilySecurity.canonicalKeyText(key.publicKey)).commit())
    /** [record] (or the record inside an unsigned control wrapper) as that phone sends it. Pins its key first. */
    fun signed(ctx: Context, record: JSONObject): JSONObject {
        pin(ctx)
        val copy = JSONObject((record.optJSONObject("envelope") ?: record).toString()); val receipt = copy.remove("receipt_requested") as? Boolean
        val id = copy.optString("event_id").ifEmpty { "control:" + copy.optString("command_id") }
        return ChildRecords.wrapForParent(copy.toString(), id, GuardEngine.relayPublicKey(ctx), key.publicKey, { FamilySecurity.signBytes(it, key.privateKey) }, receipt)
    }
}
