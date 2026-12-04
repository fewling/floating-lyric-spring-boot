package com.floating.lyrics.core.supporters

import java.io.ByteArrayInputStream
import java.net.URI
import java.time.Duration
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.awscore.defaultsmode.DefaultsMode
import software.amazon.awssdk.awscore.endpoints.AccountIdEndpointMode
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.http.urlconnection.ProxyConfiguration
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.profiles.ProfileFile
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.retries.StandardRetryStrategy
import software.amazon.awssdk.services.dynamodb.DynamoDbClient

/** SDK types remain inside this adapter/test infrastructure, not in domain operations. */
internal object LocalSupporterDynamoClient {
    fun connect(endpoint: URI): DynamoDbClient {
        require(endpoint.scheme == "http" && endpoint.host == "127.0.0.1" &&
            endpoint.port in 1..65535 && endpoint.rawAuthority == "127.0.0.1:${endpoint.port}" &&
            endpoint.rawPath in setOf("", "/") && endpoint.rawQuery == null &&
            endpoint.rawFragment == null && endpoint.rawUserInfo == null) {
            "Synthetic DynamoDB requires an explicit literal IPv4 loopback endpoint."
        }
        val emptyProfile = ProfileFile.builder().type(ProfileFile.Type.CONFIGURATION)
            .content(ByteArrayInputStream(ByteArray(0))).build()
        return DynamoDbClient.builder()
            .endpointOverride(endpoint)
            .region(Region.US_EAST_1)
            .credentialsProvider(StaticCredentialsProvider.create(
                AwsBasicCredentials.create("SYNTHETICLOCALONLY", "SYNTHETICLOCALONLY"),
            ))
            .defaultsMode(DefaultsMode.STANDARD)
            .dualstackEnabled(false)
            .fipsEnabled(false)
            .endpointDiscoveryEnabled(false)
            .accountIdEndpointMode(AccountIdEndpointMode.DISABLED)
            .httpClientBuilder(UrlConnectionHttpClient.builder()
                .connectionTimeout(Duration.ofSeconds(1))
                .socketTimeout(Duration.ofSeconds(3))
                .proxyConfiguration(ProxyConfiguration.builder()
                    .useSystemPropertyValues(false).useEnvironmentVariablesValues(false).build()))
            .overrideConfiguration(ClientOverrideConfiguration.builder()
                .apiCallTimeout(Duration.ofSeconds(5))
                .apiCallAttemptTimeout(Duration.ofSeconds(4))
                .retryStrategy(StandardRetryStrategy.builder().maxAttempts(1).build())
                .defaultProfileFile(emptyProfile)
                .defaultProfileName("synthetic-local-only")
                .metricPublishers(emptyList())
                .build())
            .build()
    }
}
