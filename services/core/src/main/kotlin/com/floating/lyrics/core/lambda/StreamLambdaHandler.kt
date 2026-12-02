package com.floating.lyrics.core.lambda

import com.amazonaws.serverless.proxy.spring.SpringBootLambdaContainerHandler
import com.amazonaws.services.lambda.runtime.Context
import com.amazonaws.services.lambda.runtime.RequestStreamHandler
import com.floating.lyrics.core.CoreApplication
import java.io.InputStream
import java.io.OutputStream

/** HTTP API payload v2 adapter. Spring profiles, including local fixtures, are explicit inputs. */
class StreamLambdaHandler : RequestStreamHandler {

    private val application = SpringBootLambdaContainerHandler
        .getHttpApiV2ProxyHandler(CoreApplication::class.java)

    override fun handleRequest(input: InputStream, output: OutputStream, context: Context) {
        application.proxyStream(input, output, context)
    }
}
