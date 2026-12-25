package app.family.igguard

internal object TeenHelp {
    val TITLE get() = both("需要協助 · Get help", "Get help")
    val ROW get() = both("如果你有麻煩或感到不安，這裡有可以做的事。\nThings you can do if something feels wrong.", "Things you can do if something feels wrong.")
    val LINES get() = listOf(
        both("如果你有危險，請即致電 999。\nIf you are in danger, call 999.", "If you are in danger, call 999."),
        both("告訴一位你信任的成年人。\nTell an adult you trust.", "Tell an adult you trust."),
        both("你可以在 Instagram 封鎖並舉報該帳戶。\nYou can block and report the account in Instagram.", "You can block and report the account in Instagram."),
        both("如果有人要你付錢，或威脅要公開你的相片，請不要付款，不要再回覆，並保留訊息。你可以致電反詐騙熱線 18222。\nIf someone demands money or threatens to share images, do not pay, stop replying and keep the messages. You can call the Anti-Scam Helpline 18222.", "If someone demands money or threatens to share images, do not pay, stop replying and keep the messages. You can call the Anti-Scam Helpline 18222.")
    )
    val FLAG_CAN_BE_WRONG get() = both("Convoy 的標記可能出錯，但有疑問時，求助永遠不會錯。\nA flag from Convoy can be wrong, but asking for help is never wrong.", "A flag from Convoy can be wrong, but asking for help is never wrong.")
}
