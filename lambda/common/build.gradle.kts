// Shared by the Lambdas: restJson1 over API Gateway proxy events, IDs, JSON
// log lines, challenge keys, the device lookup by thing name (stream-metrics,
// location-history), and the layouts of the stream metrics table (written by
// stream-metrics, read by control-api) and the location history table (written
// by location-history, read by control-api, purged by admin-api).

plugins {
    `java-library`
}

dependencies {
    api(project(":model"))
    api(libs.aws.lambda.core)
    api(libs.aws.lambda.events)
    api(platform(libs.aws.sdk.bom))
    api(libs.aws.sdk.dynamodb) {
        // As in the Lambdas: the JDK's HTTP client only.
        exclude(group = "software.amazon.awssdk", module = "netty-nio-client")
        exclude(group = "software.amazon.awssdk", module = "apache-client")
        exclude(group = "software.amazon.awssdk", module = "apache5-client")
    }

    testImplementation(libs.smithy.model)
    testImplementation(libs.mockito.core)
}

// Mockito as a Java agent, as in device-api.
val mockitoAgent = configurations.create("mockitoAgent")
dependencies {
    mockitoAgent(libs.mockito.core) { isTransitive = false }
}

tasks.test {
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-javaagent:${mockitoAgent.asPath}") })
}
