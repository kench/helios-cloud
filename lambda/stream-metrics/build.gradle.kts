// The stream metrics Lambda (LLD 15, section 5.3): reads devices' stream.metrics windows from the
// SQS queue the IoT rule fills, and stores each window and its session's summary in DynamoDB.

dependencies {
    implementation(project(":common"))
    implementation(libs.aws.sdk.url.connection.client)

    testImplementation(libs.smithy.model)
    testImplementation(libs.mockito.core)
    testImplementation(libs.mockito.junit.jupiter)
}

// Mockito as a Java agent, as in device-api.
val mockitoAgent = configurations.create("mockitoAgent")
dependencies {
    mockitoAgent(libs.mockito.core) { isTransitive = false }
}

tasks.test {
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-javaagent:${mockitoAgent.asPath}") })
    // The stream event vectors from the contract (helios-contract): every valid case is stored,
    // every invalid one dropped.
    val eventVectors = file("../../contract/test-vectors/stream-events-v1.json")
    inputs.file(eventVectors).withPathSensitivity(PathSensitivity.NONE)
    systemProperty("helios.contract.streamEvents", eventVectors.absolutePath)
}

val lambdaZip = tasks.register<Zip>("lambdaZip") {
    archiveFileName = "stream-metrics.zip"
    destinationDirectory = layout.buildDirectory.dir("lambda")
    into("lib") {
        from(tasks.jar)
        from(configurations.runtimeClasspath)
    }
}
tasks.assemble { dependsOn(lambdaZip) }
