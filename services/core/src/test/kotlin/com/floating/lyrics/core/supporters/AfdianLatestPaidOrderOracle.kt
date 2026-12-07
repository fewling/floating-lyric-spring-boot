package com.floating.lyrics.core.supporters

/** Fixed synthetic vectors/literals calculated offline, independently of the product mapper and signer. */
internal object AfdianLatestPaidOrderOracle {
    const val namespace = "synthetic-afdian-latest-338#supporters#v1"
    const val creator = "synthetic-creator-338-lp"
    const val apiToken = "synthetic-only-api-338-lp"
    const val verificationToken = "synthetic-only-hook-338-lp"
    const val canonicalB = "synthetic-order-338-lp-B"
    const val canonicalC = "synthetic-order-338-lp-C"
    data class Hint(val event: String, val callback: String, val digest: String) {
        val key: SupporterEventKey get() = SupporterEventKey(SupporterPlatform.AFDIAN, event)
        val identity: SupporterHintIdentity get() = SupporterHintIdentity(key, digest)
    }
    val a = Hint("synthetic-order-338-lp-A", """{"data":{"type":"order","order":{"out_trade_no":"synthetic-order-338-lp-A","user_id":"CALLBACK_USER_MUST_NOT_WIN","user_name":"CALLBACK_NAME_MUST_NOT_WIN","month":999,"status":0,"amount":"PRIVATE_CALLBACK_AMOUNT"}},"private_canary":"PRIVATE_LATEST_CALLBACK_NOT_PUBLIC"}""",
        "5adbb2adf6f68b832996b8d829a813150e94da0d0b1b0869022732df8d4fb9d2")
    val e = Hint("synthetic-order-338-lp-E", """{"data":{"type":"order","order":{"out_trade_no":"synthetic-order-338-lp-E","user_id":"CALLBACK_USER_MUST_NOT_WIN","user_name":"CALLBACK_NAME_MUST_NOT_WIN","month":999,"status":0,"amount":"PRIVATE_CALLBACK_AMOUNT"}},"private_canary":"PRIVATE_LATEST_CALLBACK_NOT_PUBLIC"}""",
        "d5fd5849c0ba5543f2a612b573a89072d6f2e66de8b383ae683b6a09b18ae865")
    val c = Hint(canonicalC, """{"data":{"type":"order","order":{"out_trade_no":"synthetic-order-338-lp-C","user_id":"CALLBACK_USER_MUST_NOT_WIN","user_name":"CALLBACK_NAME_MUST_NOT_WIN","month":999,"status":0,"amount":"PRIVATE_CALLBACK_AMOUNT"}},"private_canary":"PRIVATE_LATEST_CALLBACK_NOT_PUBLIC"}""",
        "b3a4342b192add9f3d934f36579937320743a4babf07f973a2247b44769d87cd")
    val d = Hint("synthetic-order-338-lp-D", """{"data":{"type":"order","order":{"out_trade_no":"synthetic-order-338-lp-D","user_id":"CALLBACK_USER_MUST_NOT_WIN","user_name":"CALLBACK_NAME_MUST_NOT_WIN","month":999,"status":0,"amount":"PRIVATE_CALLBACK_AMOUNT"}},"private_canary":"PRIVATE_LATEST_CALLBACK_NOT_PUBLIC"}""",
        "36e883b2aee7e6c206a25248915de35de93bd1e5a192cb214aa79ae767d2282a")
    val hints = listOf(a, e, c, d)

    const val orderA = """{"out_trade_no":"synthetic-order-338-lp-A","user_id":"u1","user_name":"OldHint","month":1,"status":2,"total_amount":"PRIVATE_ORDER_AMOUNT"}"""
    const val orderE = """{"out_trade_no":"synthetic-order-338-lp-E","user_id":"u1","user_name":"EarlierHint","month":1,"status":2,"total_amount":"PRIVATE_ORDER_AMOUNT"}"""
    const val orderD = """{"out_trade_no":"synthetic-order-338-lp-D","user_id":"u1","user_name":"DelayedHint","month":1,"status":2,"total_amount":"PRIVATE_ORDER_AMOUNT"}"""
    const val orderB = """{"out_trade_no":"synthetic-order-338-lp-B","user_id":"u1","user_name":"  Renewed  ","month":6,"status":2,"total_amount":"PRIVATE_ORDER_AMOUNT"}"""
    const val orderC = """{"out_trade_no":"synthetic-order-338-lp-C","user_id":"u1","user_name":"MostRecent","month":6,"status":2,"total_amount":"PRIVATE_ORDER_AMOUNT"}"""
    private const val unpaid = """{"out_trade_no":"synthetic-order-338-lp-newer-unpaid","user_id":"u1","user_name":"UNPAID_NAME_MUST_NOT_WIN","month":99,"status":0}"""
    private const val otherUser = """{"out_trade_no":"synthetic-order-338-lp-other-user","user_id":"u2","user_name":"OTHER_USER_NAME_MUST_NOT_WIN","month":99,"status":2}"""
    const val prefixB = """{"ec":200,"data":{"list":[$unpaid,$otherUser,$orderB,$orderA,$orderE,$orderD],"total_page":1,"total_count":6},"em":"PRIVATE_PROVIDER_MESSAGE"}"""
    const val prefixC = """{"ec":200,"data":{"list":[$unpaid,$otherUser,$orderC,$orderB,$orderA,$orderE,$orderD],"total_page":1,"total_count":7},"em":"PRIVATE_PROVIDER_MESSAGE"}"""
    const val sponsorB = """{"ec":200,"data":{"list":[{"user":{"user_id":"u1","name":"PROFILE_NAME_MUST_NOT_WIN","avatar":null},"current_plan":{"name":"Gold","rank":30,"pay_month":1},"first_pay_time":1772323200,"last_pay_time":1793491200,"all_sum_amount":"PRIVATE_SPONSOR_AMOUNT"}],"total_page":1,"total_count":1}}"""
    const val sponsorC = """{"ec":200,"data":{"list":[{"user":{"user_id":"u1","name":"PROFILE_NAME_MUST_NOT_WIN","avatar":null},"current_plan":{"name":"Silver","rank":10,"pay_month":1},"first_pay_time":1772323200,"last_pay_time":1796256000,"all_sum_amount":"PRIVATE_SPONSOR_AMOUNT"}],"total_page":1,"total_count":1}}"""

    // 2026-11-01 + 1 month is lapsed; + 6 months is active within the actual-clock prerequisite.
    const val publicB = """{"schemaVersion":1,"revision":"df3998929a032cde4c18391241a50fafc1b79e1b813563a3bb286e194fa0895e","items":[{"platform":"afdian","userId":"u1","tier":"Gold","rank":30,"supporterSince":"2026-03-01T00:00:00Z","lastSupportAt":"2026-11-01T00:00:00Z","active":true,"displayName":"Renewed","avatarUrl":null}],"nextCursor":null}"""
    const val publicC = """{"schemaVersion":1,"revision":"5cfa470436dcf5ccf03420229db088f7043d620ac309ec03c4225e0ee18e0666","items":[{"platform":"afdian","userId":"u1","tier":"Silver","rank":10,"supporterSince":"2026-03-01T00:00:00Z","lastSupportAt":"2026-12-03T00:00:00Z","active":true,"displayName":"MostRecent","avatarUrl":null}],"nextCursor":null}"""
    const val etagB = "\"889b53961b74de632042ff636efc2a11aa62e0d2717267bff1487b17acfd79e0\""
    const val etagC = "\"e54d474fb63150dd49c259a6e2ec6885958c6862f677b7b0c0b3f8ad42b25741\""
    const val signingVectorParams = """{"out_trade_no":"synthetic-order-338-lp-A"}"""
    const val signingVectorTime = 1781740800L
    const val signingVectorMd5 = "adc2214f1588c7d0dd51582ec2143033"
}
