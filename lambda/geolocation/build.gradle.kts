// The geolocation Lambda (LLD 18, section 5.2): reads devices' gps.network_scan events from the
// SQS queue the IoT rule fills, looks each scan up with the provider (BeaconDB), and stores the
// position in the location history.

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
    // The gps event vectors from the contract (helios-contract): every valid case is accepted,
    // every invalid one dropped.
    val eventVectors = file("../../contract/test-vectors/gps-events-v1.json")
    inputs.file(eventVectors).withPathSensitivity(PathSensitivity.NONE)
    systemProperty("helios.contract.gpsEvents", eventVectors.absolutePath)
}

val lambdaZip = tasks.register<Zip>("lambdaZip") {
    archiveFileName = "geolocation.zip"
    destinationDirectory = layout.buildDirectory.dir("lambda")
    into("lib") {
        from(tasks.jar)
        from(configurations.runtimeClasspath)
    }
}
tasks.assemble { dependsOn(lambdaZip) }
