package app.family.igguard

internal enum class RiskBand(val minimum: Int, private val zhTitle: String, private val enTitle: String, val range: String) {
    LOW(0, "低風險", "Low risk", "0–<25"),
    POTENTIAL(25, "潛在風險", "Potential risk", "25–<50"),
    MODERATE(50, "中度風險", "Moderate risk", "50–<75"),
    HIGH(75, "高風險", "High risk", "75–100");

    val title: String get() = L(zhTitle, enTitle)

    companion object {
        fun forScore(score: Double): RiskBand = entries.last { score >= it.minimum }
    }
}
