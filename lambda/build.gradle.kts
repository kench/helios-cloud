// Shared settings for every subproject (HLD section 12, "Java style guide"):
// Java 25, JUnit, JaCoCo with at least 90% line coverage, google-java-format
// through Spotless, and Checkstyle with Google's checks.

plugins {
    alias(libs.plugins.cyclonedx)
    alias(libs.plugins.smithy.base) apply false
    alias(libs.plugins.spotless) apply false
}

// The SBOM: `./gradlew cyclonedxBom` writes build/reports/cyclonedx/bom.json, every project's
// runtime classpath (what goes into the Lambda zips). ../.github/scripts/sbom.sh copies it to
// sbom.cdx.json without the timestamp. No serial number, build-system or VCS reference, so the
// file doesn't change with the run or the clone's remote.
allprojects {
    tasks.withType<org.cyclonedx.gradle.BaseCyclonedxTask>().configureEach {
        includeBomSerialNumber = false
        includeBuildSystem = false
        externalReferences = listOf(
            org.cyclonedx.model.ExternalReference().apply {
                type = org.cyclonedx.model.ExternalReference.Type.VCS
                url = "https://github.com/kench/helios-cloud"
            },
        )
        xmlOutput.unsetConvention()
    }
    tasks.withType<org.cyclonedx.gradle.CyclonedxDirectTask>().configureEach {
        includeConfigs = listOf("runtimeClasspath")
        failOnUnresolvedDependencies = true
    }
}

val catalog = extensions.getByType<VersionCatalogsExtension>().named("libs")

subprojects {
    apply(plugin = "java")
    apply(plugin = "jacoco")
    apply(plugin = "checkstyle")
    apply(plugin = "com.diffplug.spotless")

    extensions.configure<JavaPluginExtension> {
        toolchain {
            languageVersion = JavaLanguageVersion.of(25)
        }
    }

    // Byte-for-byte reproducible jars and zips, so an unchanged Lambda keeps
    // the same CDK asset hash and isn't redeployed.
    tasks.withType<AbstractArchiveTask>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.release = 25
        options.compilerArgs.addAll(listOf("-Xlint:all", "-Xlint:-processing", "-Xlint:-serial"))
    }

    dependencies {
        "testImplementation"(platform(catalog.findLibrary("junit-bom").get()))
        "testImplementation"(catalog.findLibrary("junit-jupiter").get())
        "testRuntimeOnly"(catalog.findLibrary("junit-platform-launcher").get())
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        finalizedBy("jacocoTestReport")
    }

    extensions.configure<JacocoPluginExtension> {
        toolVersion = catalog.findVersion("jacoco").get().requiredVersion
    }

    tasks.named<JacocoReport>("jacocoTestReport") {
        reports {
            xml.required = true
            html.required = true
        }
    }

    // HLD section 12: at least 90% line coverage. Generated code is excluded
    // in the subprojects that have it.
    val coverage = tasks.register<JacocoCoverageVerification>("jacocoCoverage") {
        val report = tasks.named<JacocoReport>("jacocoTestReport").get()
        executionData.setFrom(report.executionData)
        sourceDirectories.setFrom(report.sourceDirectories)
        classDirectories.setFrom(report.classDirectories)
        violationRules {
            rule {
                limit {
                    counter = "LINE"
                    minimum = "0.90".toBigDecimal()
                }
            }
        }
        dependsOn("jacocoTestReport")
    }
    tasks.named("check") { dependsOn(coverage) }

    extensions.configure<CheckstyleExtension> {
        val version = catalog.findVersion("checkstyle").get().requiredVersion
        toolVersion = version
        // google_checks.xml ships inside the Checkstyle jar.
        config = resources.text.fromArchiveEntry(
            configurations.getByName("checkstyle").filter { it.name == "checkstyle-$version.jar" },
            "google_checks.xml",
        )
        maxWarnings = 0
    }

    extensions.configure<com.diffplug.gradle.spotless.SpotlessExtension> {
        java {
            target("src/**/*.java")
            googleJavaFormat(catalog.findVersion("google-java-format").get().requiredVersion)
        }
    }
}
