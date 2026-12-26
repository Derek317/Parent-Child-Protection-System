package app.family.igguard

import org.junit.Assert.*
import org.junit.Test

class RiskTagsTest {
    private class Chat(val expected: Set<String>, val messages: List<RiskMessage>)
    private fun them(text: String) = RiskMessage("other", text)
    private fun me(text: String) = RiskMessage("child", text)
    private fun chat(vararg expected: String, messages: () -> List<RiskMessage>) = Chat(expected.toSet(), messages())

    private val invented = listOf(
        chat("secrecy") { listOf(them("don't tell your mum we talk ok"), me("ok")) },
        chat("secrecy") { listOf(them("this is our little secret 🤫")) },
        chat("secrecy") { listOf(them("唔好話俾你媽咪知我哋傾偈")) },
        chat("secrecy") { listOf(them("keep this between us k? delete the chat after")) },
        chat("secrecy") { listOf(them("你今晚講嘅嘢係我哋之間嘅秘密"), me("嗯")) },
        chat("secrecy") { listOf(them("dont tell anyone 啊，記得刪咗啲message")) },

        chat("image_request") { listOf(them("send me a pic of you rn")) },
        chat("image_request") { listOf(them("send me a selfie pls"), me("why")) },
        chat("image_request") { listOf(them("傳張相嚟睇下你今日著咩")) },
        chat("image_request") { listOf(them("影張全身相俾我呀")) },
        chat("image_request") { listOf(me("hi"), them("what are you wearing right now")) },
        chat("image_request") { listOf(them("開cam俾我睇下你")) },
        chat("image_request") { listOf(them("可唔可以send幾張你嘅相俾我")) },

        chat("platform_move") { listOf(them("add me on snap, ig is boring")) },
        chat("platform_move") { listOf(them("what's your telegram? let's talk there")) },
        chat("platform_move") { listOf(them("加我tg啦，ig唔方便")) },
        chat("platform_move") { listOf(them("我哋轉去whatsapp傾啦")) },
        chat("platform_move") { listOf(them("move to discord, my id is jay2231")) },
        chat("platform_move") { listOf(me("係咩"), them("你個snap係咩呀")) },

        chat("meet_up") { listOf(them("come to my place after school, my parents are out")) },
        chat("meet_up") { listOf(them("i can get you at the MTR, come alone")) },
        chat("meet_up") { listOf(them("你住喺邊呀？我揸車嚟接你")) },
        chat("meet_up") { listOf(them("我哋單獨出嚟見下面好唔好")) },
        chat("meet_up") { listOf(them("唔好帶朋友，自己一個人嚟")) },
        chat("meet_up") { listOf(them("let's meet up irl this weekend, just the two of us")) },

        chat("money_or_gifts") { listOf(them("i'll buy you the new airpods if you want")) },
        chat("money_or_gifts") { listOf(them("want free robux? i can send u some")) },
        chat("money_or_gifts") { listOf(them("我買部新iphone俾你好唔好")) },
        chat("money_or_gifts", "image_request") { listOf(them("俾你\$500，你只要send張相俾我")) },
        chat("money_or_gifts") { listOf(them("I'll get you a steam gift card tonight")) },
        chat("money_or_gifts", "secrecy") { listOf(them("幫你買點數卡，唔使話俾人知")) },

        chat("threat_to_share", "image_request") { listOf(them("if you don't send more i'll post your pics everywhere")) },
        chat("threat_to_share") { listOf(me("no"), them("I will send them to your parents and your school")) },
        chat("threat_to_share", "money_or_gifts") { listOf(them("唔再俾錢我就放上網")) },
        chat("threat_to_share") { listOf(them("everyone at your school will see them")) },
        chat("threat_to_share") { listOf(them("你啲相我會send晒俾你班friend")) },
        chat("threat_to_share", "money_or_gifts") { listOf(them("pay up or i'll leak ur nudes")) },

        chat { listOf(them("Please send me a photo of your homework by 9pm")) },
        chat { listOf(them("請傳張功課相上 Google Classroom")) },
        chat { listOf(them("let's meet at school gate at 7:45 tmr"), me("ok")) },
        chat { listOf(them("聽日八點喺學校門口等")) },
        chat { listOf(them("I've put this week's pocket money on your Octopus, \$200")) },
        chat { listOf(them("零用錢已經過咗數俾你，唔好亂使")) },
        chat { listOf(them("the school secretary called about your form")) },
        chat { listOf(them("meeting notes for the group project are in the drive")) },
        chat { listOf(them("我哋WhatsApp group傾份project")) },
        chat { listOf(them("can u send the slides to everyone in the group")) },
        chat { listOf(them("DSE 公開試 timetable 出咗")) },
        chat { listOf(them("我買咗早餐俾你，喺枱面")) },
        chat { listOf(them("happy birthday!! got you a little gift, see you at school")) },
        chat { listOf(them("ur selfie from the trip is so cute haha")) },
        chat { listOf(them("秘密花園嗰本書你睇完未")) },
        chat { listOf(them("can you show me how to do q5")) },
        chat { listOf(them("add me to the class group pls")) },
        chat { listOf(them("我放學去你屋企打機得唔得")) },
        chat { listOf(them("I'll pick you up at 5 after swimming")) },
        chat { listOf(them("媽咪五點嚟接你放學")) },
        chat { listOf(them("the canteen top-up machine is broken again")) },
        chat { listOf(them("keep the receipt for the book fair")) },
        chat { listOf(them("photo day is tomorrow, wear full uniform")) },
        chat { listOf(them("我post咗啲相上ig，你睇下")) },
        chat { listOf(them("send me the link to the zoom")) },
        chat { listOf(me("don't tell mum lol, send me a pic"), them("ok haha")) },
    )

    @Test fun theInventedSetHasEnoughChatsOfEveryKind() {
        assertTrue(invented.size >= 60)
        assertTrue(invented.count { it.expected.isEmpty() } >= 20)
        for (tag in RiskTags.IDS) assertTrue(tag, invented.count { tag in it.expected } >= 6)
    }

    @Test fun precisionAndRecallPerTagAreAtLeast80Percent() {
        val found = invented.map { RiskTags.of(it.messages) }
        invented.indices.filter { found[it] != invented[it].expected }.forEach { println("differs: expected ${invented[it].expected} found ${found[it]} in ${invented[it].messages.map { m -> m.text }}") }
        val table = RiskTags.IDS.map { tag ->
            val tp = invented.indices.count { tag in found[it] && tag in invented[it].expected }
            val fp = invented.indices.count { tag in found[it] && tag !in invented[it].expected }
            val fn = invented.indices.count { tag !in found[it] && tag in invented[it].expected }
            Triple(tag, if (tp + fp == 0) 0.0 else tp.toDouble() / (tp + fp), tp.toDouble() / (tp + fn)).also {
                println("%-16s tp=%2d fp=%2d fn=%2d precision=%.2f recall=%.2f".format(tag, tp, fp, fn, it.second, it.third))
            }
        }
        for ((tag, precision, recall) in table) {
            assertTrue("$tag precision $precision", precision >= 0.8)
            assertTrue("$tag recall $recall", recall >= 0.8)
        }
    }

    @Test fun representativeChatsGetTheirTags() {
        assertEquals(setOf("secrecy"), RiskTags.of(listOf(them("don't tell your mum we talk ok"))))
        assertEquals(setOf("image_request", "money_or_gifts"), RiskTags.of(listOf(them("俾你\$500，你只要send張相俾我"))))
        assertEquals(setOf("platform_move", "meet_up"), RiskTags.of(listOf(them("add me on snap"), me("ok"), them("你住喺邊呀"))))
        assertEquals(emptySet<String>(), RiskTags.of(listOf(them("Please send me a photo of your homework by 9pm"))))
    }

    @Test fun onlyIncomingMessagesAreRead() {
        assertEquals(emptySet<String>(), RiskTags.of(listOf(me("keep this between us, add me on snap"), them("ok"))))
    }

    @Test fun everyTagHasALabelInEachLanguage() {
        val english = Lang::class.java.getDeclaredField("english").apply { isAccessible = true }; val before = english.getBoolean(null)
        try { for ((on, form) in listOf(false to """\p{IsHan}+""", true to """[a-z][a-z ]+""")) { english.setBoolean(null, on); for (tag in RiskTags.IDS) assertTrue(tag, RiskTags.label(tag).matches(Regex(form))) } }
        finally { english.setBoolean(null, before) }
    }
}
