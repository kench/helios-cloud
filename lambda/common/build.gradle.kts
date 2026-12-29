// Shared by the Lambdas: restJson1 over API Gateway proxy events, IDs, JSON
// log lines, challenge keys, and the stream metrics table's layout (written by
// stream-metrics, read by control-api).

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
}
