// The location history Lambda (LLD 17, section 2): reads devices' gps fixes from the SQS queue
// the IoT rule on gps shadow updates fills, and stores each in DynamoDB for 30 days.

dependencies {
    implementation(project(":common"))
    implementation(libs.aws.sdk.url.connection.client)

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
}

val lambdaZip = tasks.register<Zip>("lambdaZip") {
    archiveFileName = "location-history.zip"
    destinationDirectory = layout.buildDirectory.dir("lambda")
    into("lib") {
        from(tasks.jar)
        from(configurations.runtimeClasspath)
    }
}
tasks.assemble { dependsOn(lambdaZip) }
