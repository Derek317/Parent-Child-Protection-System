package app.family.igguard

import android.content.Context
import org.json.JSONObject
import java.util.UUID

/** For tests of the parent side: a child phone paired by QR code, whose records this parent phone takes. */
internal object PairedChild {
    internal val key = FamilySecurity.newSigningIdentity()
    internal val replacement = FamilySecurity.newSigningIdentity()
    /** The parent phone accepts [child] at [at] on its own clock, through the function that the pairing screen calls. */
    fun accept(ctx: Context, child: FamilySecurity.SigningIdentity, at: Long = System.currentTimeMillis()) {
        val parent = FamilySecurity.loadOrCreateParentIdentity(ctx, null, GuardEngine.relayPublicKey(ctx)); val next = UUID.randomUUID().toString(); val id = UUID.randomUUID().toString()
        val command = JSONObject().put("type", "pair_complete").put("scope", GuardEngine.getChannelTopicForToken(next)).put("command_id", id).put("ts_ms", at)
            .put("new_pin", FamilySecurity.passwordVerifier(QrPairing.PASSWORD)).put("k_hash", Pairing.sha256Hex(child.publicKey))
        checkNotNull(GuardEngine.completeParentPairing(ctx, ParentPairing.Result(child.publicKey, next, "", "Pixel 7", Pairing.rendezvous(next, parent.publicKey),
            Pairing.commandRecord(FamilySecurity.signCommand(command, parent.privateKey), id), ByteArray(32)), at))
    }
    fun pin(ctx: Context) = check(LocalVault.preferences(ctx).edit().putString("pinned_child_key", FamilySecurity.canonicalKeyText(key.publicKey)).commit())
    /** [record] (or the record inside an unsigned control wrapper) as that phone sends it. Pins its key first. */
    fun signed(ctx: Context, record: JSONObject): JSONObject { pin(ctx); return signed(ctx, record, key) }
    fun signed(ctx: Context, record: JSONObject, key: FamilySecurity.SigningIdentity): JSONObject {
        val copy = JSONObject((record.optJSONObject("envelope") ?: record).toString()); val receipt = copy.remove("receipt_requested") as? Boolean
        val id = copy.optString("event_id").ifEmpty { "control:" + copy.optString("command_id") }
        return ChildRecords.wrapForParent(copy.toString(), id, GuardEngine.relayPublicKey(ctx), key.publicKey, { FamilySecurity.signBytes(it, key.privateKey) }, receipt)
    }
}
