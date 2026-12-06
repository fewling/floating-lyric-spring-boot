package com.floating.lyrics.core.supporters

/** Independent synthetic inputs/expected public bytes; never obtained from the product signer or mapper. */
internal object AfdianDurableHintOracle {
    const val namespace = "synthetic-afdian-durable-338#supporters#v1"
    const val creator = "synthetic-creator-338"
    const val apiToken = "synthetic-only-api-338"
    const val verificationToken = "synthetic-only-hook-338-durable"
    const val baselineEvent = "synthetic-order-338-durable-01"
    const val targetEvent = "synthetic-order-338-durable-02"
    const val baselineCallback = """{"data":{"type":"order","order":{"out_trade_no":"synthetic-order-338-durable-01","user_id":"CALLBACK_USER_MUST_NOT_WIN","user_name":"CALLBACK_NAME_MUST_NOT_WIN","month":999,"status":0,"amount":"PRIVATE_CALLBACK_AMOUNT"}},"private_canary":"PRIVATE_CALLBACK_NOT_PUBLIC"}"""
    const val targetCallback = """{"data":{"type":"order","order":{"out_trade_no":"synthetic-order-338-durable-02","user_id":"CALLBACK_USER_MUST_NOT_WIN","user_name":"CALLBACK_NAME_MUST_NOT_WIN","month":999,"status":0,"amount":"PRIVATE_CALLBACK_AMOUNT"}},"private_canary":"PRIVATE_CALLBACK_NOT_PUBLIC"}"""
    const val baselineDigest = "cff8405a948715d9eccaacfca5f9262172c212bb4734ccb9bae984e3f76f78dc"
    const val targetDigest = "c7455e0090c6dca893491315b4ec51da045caca8748490323808ebe8728aca9f"

    const val baselineOrder = """{"ec":200,"data":{"list":[{"out_trade_no":"synthetic-order-338-durable-01","user_id":"u1","user_name":"  nin  ","month":6,"status":2,"total_amount":"PRIVATE_ORDER_AMOUNT"}],"total_page":1,"total_count":1},"em":"PRIVATE_PROVIDER_MESSAGE"}"""
    const val targetOrder = """{"ec":200,"data":{"list":[{"out_trade_no":"synthetic-order-338-durable-02","user_id":"u2","user_name":"Casey","month":6,"status":2,"total_amount":"PRIVATE_ORDER_AMOUNT"}],"total_page":1,"total_count":1},"em":"PRIVATE_PROVIDER_MESSAGE"}"""
    const val baselineSponsor = """{"ec":200,"data":{"list":[{"user":{"user_id":"u1","name":"PROFILE_NAME_MUST_NOT_WIN","avatar":null},"current_plan":{"name":"Gold","rank":30,"pay_month":1},"first_pay_time":1577836800,"last_pay_time":1590969600,"all_sum_amount":"PRIVATE_SPONSOR_AMOUNT"}],"total_page":1,"total_count":1}}"""
    const val targetSponsor = """{"ec":200,"data":{"list":[{"user":{"user_id":"u2","name":"PROFILE_NAME_MUST_NOT_WIN","avatar":null},"current_plan":{"name":"Silver","rank":10,"pay_month":1},"first_pay_time":1580515200,"last_pay_time":1591056000,"all_sum_amount":"PRIVATE_SPONSOR_AMOUNT"}],"total_page":1,"total_count":1}}"""

    // The fixed past dates are lapsed under the actual current clock. Recognition is retained, not deleted.
    const val baselinePublic = """{"schemaVersion":1,"revision":"6a46e3b932707fadc3738ec9e6895a905a472c2654af2ba58da98e376df5cfdd","items":[{"platform":"afdian","userId":"u1","tier":"Gold","rank":30,"supporterSince":"2020-01-01T00:00:00Z","lastSupportAt":"2020-06-01T00:00:00Z","active":false,"displayName":"nin","avatarUrl":null}],"nextCursor":null}"""
    const val finalPublic = """{"schemaVersion":1,"revision":"749860fba8b316af75c311d5ec59c753f4c1b127476ee63672eea4eb21b2321e","items":[{"platform":"afdian","userId":"u1","tier":"Gold","rank":30,"supporterSince":"2020-01-01T00:00:00Z","lastSupportAt":"2020-06-01T00:00:00Z","active":false,"displayName":"nin","avatarUrl":null},{"platform":"afdian","userId":"u2","tier":"Silver","rank":10,"supporterSince":"2020-02-01T00:00:00Z","lastSupportAt":"2020-06-02T00:00:00Z","active":false,"displayName":"Casey","avatarUrl":null}],"nextCursor":null}"""
    const val baselineEtag = "\"bfe2780ce0ddbd64843c0717182b5337ff17d545f92f2d1e31142fc7a8f7a25c\""
    const val finalEtag = "\"7988cbb683d4c9fe9bdcd9f8163d540649103a3834b0b9b0eb51a495d2c15f00\""

    // Legacy/published-formula dummy vector at fixed1781740800; dynamic invocations additionally bind real UTC windows.
    const val signingVectorParams = """{"out_trade_no":"synthetic-order-338-01"}"""
    const val signingVectorTime = 1781740800L
    const val signingVectorMd5 = "86ad865b5d2266ca66784ed37a94dea3"
    const val userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
}
